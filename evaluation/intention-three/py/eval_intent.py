#!/usr/bin/env python3
"""
L1/L2/L3 意图识别离线评测：只做识别，不启动 Spring、不调用任何业务 Agent / 工具。

- L1：从 IntentRuleMatcher.java 读取词表/正则，本地复现 match()
- L2：DashScope embedding + pgvector 只读 SELECT，复现 IntentVectorMatcher.match()
- L3：从 IntentRoutingMiddleWare.java 读取 system prompt，直连 DashScope 大模型（temperature=0）
规则和 prompt 都在运行时从 Java 源码解析，改了 Java 不用改这里。

每条样本评测各层；有历史的简短确认/拒绝按 Java 逻辑直接交给 L3，L2 命中过滤词时放弃。
级联结果取第一个非空的层，同时报告各方案的离线对照；延迟为估算，不是线上压测。

用法:
  pip install openai psycopg2-binary               # psycopg2-binary 只有 L2 需要
  export DASHSCOPE_API_KEY=sk-xxx
  python3 eval_intent.py --pg-url jdbc:postgresql://host:5432/db --pg-user u --pg-password p \
      --pg-table <apple.pgvector.table-name> --l3-model <线上用的模型名> --out result.jsonl
  python3 eval_intent.py --selftest                # 不联网的自检
未配置 pgvector 时 L2 视为未命中；未配置 API Key 时 L2/L3 都视为未命中（与 Java 的降级行为一致）。
"""
import argparse
import hashlib
import json
import os
import re
import string
import sys
import textwrap
import threading
import time
from collections import Counter, defaultdict
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
from pathlib import Path

HERE = Path(__file__).resolve()
JAVA = HERE.parents[3] / "src/main/java/com/example/AppleBot"
DATASET = HERE.parents[1] / "dataset/intent_eval.jsonl"


# ---------------------------------------------------------------- 从 Java 源码同步规则
def _must(m, what):
    if not m:
        sys.exit(f"无法从 Java 源码解析 {what}，请检查源码结构是否变化")
    return m


def _java_str(lit):
    return re.sub(r"\\(.)", r"\1", lit)  # shortcut: 只处理 \\ 和 \"，Java 字面量出现 \n 等转义时需扩展


def _java_pattern(src, name):
    lit = _must(re.search(name + r'\s*=\s*Pattern\.compile\(\s*"((?:[^"\\]|\\.)*)"', src), name).group(1)
    # Python re 不支持 \p{Punct}，展开成 ASCII 标点（与 Java 默认语义一致）
    return re.compile(_java_str(lit).replace(r"\p{Punct}", re.escape(string.punctuation)))


_rule = (JAVA / "intention/component/IntentRuleMatcher.java").read_text(encoding="utf-8")
_vec = (JAVA / "intention/component/IntentVectorMatcher.java").read_text(encoding="utf-8")
_mw = (JAVA / "intention/middle/IntentRoutingMiddleWare.java").read_text(encoding="utf-8")
_enum = (JAVA / "enums/TravelIntentEnum.java").read_text(encoding="utf-8")

INTENTS = _must(re.findall(r'^\s*([A-Z_]+)\("', _enum, re.M), "TravelIntentEnum")
MAX_GREETING_LENGTH = int(_must(re.search(r"MAX_GREETING_LENGTH\s*=\s*(\d+)", _rule), "MAX_GREETING_LENGTH").group(1))
CHITCHAT = set(re.findall(r'"((?:[^"\\]|\\.)*)"',
                          _must(re.search(r"EXACT_CHITCHAT\s*=\s*Set\.of\((.*?)\);", _rule, re.S), "EXACT_CHITCHAT").group(1)))
CONTEXT_REPLIES = set(re.findall(r'"((?:[^"\\]|\\.)*)"',
                               _must(re.search(r"CONTEXT_REPLIES\s*=\s*Set\.of\((.*?)\);", _rule, re.S), "CONTEXT_REPLIES").group(1)))
NOISE = _java_pattern(_rule, "NOISE_PATTERN")
TAIL = _java_pattern(_rule, "TRAILING_PARTICLE")
BYPASS = _java_pattern(_vec, "CONTEXT_OR_MULTI_INTENT_PATTERN")
_prompts = (JAVA / "intention/component/IntentPrompts.java").read_text(encoding="utf-8")


def prompt_constant(name):
    return textwrap.dedent(_must(re.search(name + r'\s*=\s*"""\n(.*?)""";', _prompts, re.S), name).group(1))


INTENT_DESCRIPTIONS = dict(re.findall(r'^\s*([A-Z_]+)\("([^"\n]+)"', _enum, re.M))
INTENT_DEFINITIONS = "\n".join(f"- {intent}: {INTENT_DESCRIPTIONS[intent]}" for intent in INTENTS)
CLASSIFICATION_RULES = prompt_constant("CLASSIFICATION_RULES")
SYSTEM_PROMPT = prompt_constant("L3_TEMPLATE") % (INTENT_DEFINITIONS, CLASSIFICATION_RULES)
DECISION_PROMPT = prompt_constant("DECISION_TEMPLATE") % (INTENT_DEFINITIONS, CLASSIFICATION_RULES)


# ---------------------------------------------------------------- 三层识别（复现 Java）
def normalize(text):
    return TAIL.sub("", NOISE.sub("", text.strip().lower()))


def l1_match(text):
    n = normalize(text)
    if not n or len(n.encode("utf-16-le")) // 2 > MAX_GREETING_LENGTH:  # 按 Java String.length() 计长
        return None
    return ["GENERAL_CHAT"] if n in CHITCHAT else None


def history_text(history):
    """复现 buildHistoryText：最近 6 条 USER/ASSISTANT，单条超 200 字截断"""
    msgs = [m for m in history if m.get("role") in ("USER", "ASSISTANT") and (m.get("content") or "").strip()][-6:]
    lines = []
    for m in msgs:
        c = m["content"].strip()
        lines.append(f'{m["role"]}: {c[:200] + "..." if len(c) > 200 else c}')
    return "\n".join(lines).strip()


def parse_l3(raw):
    """复现 parseL3Output：返回 (intents, rewrittenQuery)；解析失败返回 None（线上即兜底放行）"""
    if not raw or not raw.strip():
        return None
    s = raw.strip()
    a, b = s.find("{"), s.rfind("}")
    if a != -1 and b > a:
        s = s[a:b + 1]
    try:
        root = json.loads(s)
    except ValueError:
        return None
    root = root if isinstance(root, dict) else {}
    node = root.get("intents")
    intents = [str(x).strip().upper() for x in node] if isinstance(node, list) else []
    intents = [x for x in intents if x in INTENTS] or ["GENERAL_CHAT"]
    rq = root.get("rewrittenQuery")
    return intents, (rq.strip() if isinstance(rq, str) and rq.strip() else None)


_local = threading.local()


def _pg(a):
    if not hasattr(_local, "conn") or _local.conn.closed:
        import psycopg2
        # shortcut: 丢弃 jdbc url 的 ?参数（如 currentSchema），依赖 search_path 时需改成 options
        dsn = a.pg_url[5:] if a.pg_url.startswith("jdbc:") else a.pg_url
        _local.conn = psycopg2.connect(dsn.split("?")[0], user=a.pg_user, password=a.pg_password,
                                      connect_timeout=5, options="-c statement_timeout=5000")
        _local.conn.set_session(readonly=True, autocommit=True)  # 评测只读，绝不写库
    return _local.conn


def _ms(t0):
    return round((time.perf_counter() - t0) * 1000, 1)


def run_l2(a, client, text):
    if BYPASS.search(text):
        return {"pred": None, "status": "bypass"}
    if not a.l2_ready:
        return {"pred": None, "status": "disabled"}
    t0 = time.perf_counter()
    input_tokens = None
    try:
        response = client.embeddings.create(model=a.embed_model, input=[text], dimensions=a.embed_dim,
                                            encoding_format="float", timeout=8)
        input_tokens = response.usage.prompt_tokens if response.usage else None
        emb = response.data[0].embedding
        vec = "[" + ",".join(map(str, emb)) + "]"
        with _pg(a).cursor() as cur:
            cur.execute(f"SELECT intent_code, 1 - (embedding <=> %s::vector) AS score FROM {a.pg_table} "
                        "WHERE enabled = TRUE ORDER BY embedding <=> %s::vector LIMIT 1", (vec, vec))
            row = cur.fetchone()
    except Exception as e:  # 与 Java 一致：异常降级放行
        return {"pred": None, "status": "error", "error_type": type(e).__name__, "input_tokens": input_tokens, "ms": _ms(t0)}
    if not row:
        return {"pred": None, "status": "empty", "input_tokens": input_tokens, "ms": _ms(t0)}
    top, score = row[0], float(row[1])
    hit = score >= a.l2_threshold and top in INTENTS
    return {"pred": [top] if hit else None, "top": top, "score": score,
            "status": "hit" if hit else "below", "input_tokens": input_tokens, "ms": _ms(t0)}


def run_l3(a, client, text, history):
    if client is None:
        return {"pred": None, "status": "disabled"}
    h = history_text(history)
    user = f"【历史对话】\n{h}\n\n【用户输入】\n{text}" if h else f"【用户输入】\n{text}"
    t0 = time.perf_counter()
    try:
        r = client.chat.completions.create(model=a.l3_model, temperature=0.0, timeout=15, messages=[
            {"role": "system", "content": SYSTEM_PROMPT}, {"role": "user", "content": user}])
        raw = r.choices[0].message.content or ""
    except Exception as e:
        return {"pred": None, "status": "error", "error": str(e)[:200], "ms": _ms(t0)}
    parsed = parse_l3(raw)
    if parsed is None:
        return {"pred": None, "status": "parse_fail", "raw": raw[:200], "ms": _ms(t0)}
    return {"pred": parsed[0], "rewritten": parsed[1], "status": "hit", "raw": raw, "ms": _ms(t0)}


def run_case(a, client, c):
    q = c["query"].strip()
    history = c.get("history") or []
    context_bypass = bool(history_text(history)) and normalize(q) in CONTEXT_REPLIES
    l1 = None if context_bypass else l1_match(q)
    l2 = {"pred": None, "status": "context_bypass"} if context_bypass else run_l2(a, client, q)
    l3 = run_l3(a, client, q, history)
    src, pred = next(((n, p) for n, p in (("L1", l1), ("L2", l2["pred"]), ("L3", l3["pred"])) if p), ("NONE", None))
    # 级联估算耗时：只累加预计会走到的层，不包含框架开销。
    ms = (l2.get("ms", 0) if not l1 else 0) + (l3.get("ms", 0) if not l1 and not l2["pred"] else 0)
    return {"id": c["id"], "query": c["query"], "history": history, "context_bypass": context_bypass,
            "gold": c["expected_intents"], "acceptable": c.get("acceptable_intents", []),
            "target_layer": c["target_layer"], "difficulty": c["difficulty"], "tags": c.get("tags", []),
            "multi": len(c["expected_intents"]) > 1, "source": src, "pred": pred, "ms": ms, "l1": l1, "l2": l2, "l3": l3}


# ---------------------------------------------------------------- 指标
def correct(pred, r, lenient=False):
    if not pred:
        return False
    golds = [r["gold"]] + (r["acceptable"] if lenient else [])
    return any(set(pred) == set(g) for g in golds)


def pct(n, d):
    return f"{n / d * 100:5.1f}% ({n}/{d})" if d else "   -"


def pctl(xs, p):
    xs = sorted(xs)
    return xs[min(len(xs) - 1, int(round(p * (len(xs) - 1))))] if xs else 0


def prf(rows, key="pred"):
    """多标签逐意图 P/R/F1（以 expected_intents 为准）"""
    stat = {i: Counter() for i in INTENTS}
    for r in rows:
        g, p = set(r["gold"]), set(r[key] or [])
        for i in INTENTS:
            stat[i]["tp"] += i in g and i in p
            stat[i]["fp"] += i in p and i not in g
            stat[i]["fn"] += i in g and i not in p
    f = lambda tp, fp, fn: (tp / (tp + fp) if tp + fp else 0, tp / (tp + fn) if tp + fn else 0)
    out = {}
    for i, s in stat.items():
        p, rc = f(s["tp"], s["fp"], s["fn"])
        out[i] = (p, rc, 2 * p * rc / (p + rc) if p + rc else 0, s["tp"] + s["fn"])
    tot = sum(stat.values(), Counter())
    mp, mr = f(tot["tp"], tot["fp"], tot["fn"])
    return out, (2 * mp * mr / (mp + mr) if mp + mr else 0), sum(v[2] for v in out.values()) / len(out)


def report(rows, a):
    n = len(rows)
    def acc(rs, k="pred", len_=False):
        # k: "pred"=级联结果, "l1"=L1 结果(list), "l2"/"l3"=该层 dict 里的 pred
        get = (lambda r: r[k]) if k in ("pred", "l1") else (lambda r: r[k]["pred"])
        return pct(sum(correct(get(r), r, len_) for r in rs), len(rs))
    print(f"\n数据集 {a.dataset}  样本 {n}  L2={'on' if a.l2_ready else 'off'}  L3={a.l3_model if a.api_key else 'off'}")

    print("\n== 1. 总览（离线模拟级联 L1→L2→L3）==")
    print(f"严格准确率(Exact Match) {acc(rows)}")
    print(f"宽松准确率(含 acceptable) {acc(rows, len_=True)}")
    print(f"无路由兜底率(NONE)      {pct(sum(r['source'] == 'NONE' for r in rows), n)}")
    errs = Counter(f"{k}:{r[k]['status']}" for r in rows for k in ("l2", "l3") if r[k]["status"] in ("error", "parse_fail"))
    if errs:
        sample = next(r[k].get("error") or r[k].get("raw") for r in rows for k in ("l2", "l3") if r[k]["status"] in ("error", "parse_fail"))
        print(f"层异常 {dict(errs)}  示例: {sample}")

    print("\n== 2. 逐意图 P / R / F1（级联预测，多标签）==")
    per, micro, macro = prf(rows)
    print(f"{'intent':<16}{'P':>8}{'R':>8}{'F1':>8}{'support':>9}")
    for i, (p, rc, f1, sup) in per.items():
        print(f"{i:<16}{p:8.3f}{rc:8.3f}{f1:8.3f}{sup:9d}")
    print(f"micro-F1 {micro:.3f}   macro-F1 {macro:.3f}")

    print("\n== 3. 分层承接（级联）==")
    print(f"{'layer':<6}{'承接率':>18}{'层内严格准确率':>22}")
    for L in ("L1", "L2", "L3", "NONE"):
        rs = [r for r in rows if r["source"] == L]
        print(f"{L:<6}{pct(len(rs), n):>20}{acc(rs) if L != 'NONE' else '-':>22}")
    print("路由对照（行=target_layer，列=实际承接层）")
    layers = ("L1", "L2", "L3", "NONE")
    print("      " + "".join(f"{x:>7}" for x in layers))
    for t in ("L1", "L2", "L3"):
        print(f"{t:<6}" + "".join(f"{sum(r['target_layer'] == t and r['source'] == s for r in rows):>7}" for s in layers))

    print("\n== 4. 各层能力（保留上下文保护和 L2 绕过规则）==")
    l1hit = [r for r in rows if r["l1"]]
    print(f"L1 命中精确率 {acc(l1hit, 'l1')}   对 target=L1 的召回 {pct(sum(bool(r['l1']) for r in rows if r['target_layer'] == 'L1'), sum(r['target_layer'] == 'L1' for r in rows))}")
    st = Counter(r["l2"]["status"] for r in rows)
    l2hit = [r for r in rows if r["l2"]["pred"]]
    print(f"L2 状态 {dict(st)}   命中精确率 {acc(l2hit, 'l2')}")
    scored = [r for r in rows if "score" in r["l2"]]
    if scored:
        print("L2 阈值扫描（覆盖率=达阈值/全量，精确率=达阈值中 top1 正确）")
        for th in [0.70 + 0.025 * k for k in range(11)]:
            hit = [r for r in scored if r["l2"]["score"] >= th]
            print(f"  th={th:.3f}{'*' if abs(th - a.l2_threshold) < 1e-9 else ' '} 覆盖 {pct(len(hit), n)}  精确 {pct(sum(correct([r['l2']['top']], r) for r in hit), len(hit))}")
    l3ok = [r for r in rows if r["l3"]["status"] != "disabled"]
    print(f"L3 全量严格 {acc(l3ok, 'l3')}  宽松 {acc(l3ok, 'l3', True)}  多意图 EM {acc([r for r in l3ok if r['multi']], 'l3')}")

    print("\n== 5. 切片准确率（级联，严格）==")
    for name, keyf in (("difficulty", lambda r: [r["difficulty"]]), ("tag", lambda r: r["tags"] or ["(none)"])):
        g = defaultdict(list)
        for r in rows:
            for k in keyf(r):
                g[k].append(r)
        for k, rs in sorted(g.items(), key=lambda kv: sum(correct(r["pred"], r) for r in kv[1]) / len(kv[1])):
            print(f"  {name}={k:<20}{acc(rs)}")

    print("\n== 6. 多意图 ==")
    mg, sg = [r for r in rows if r["multi"]], [r for r in rows if not r["multi"]]
    print(f"多意图样本 EM {acc(mg)}  部分命中 {pct(sum(bool(set(r['pred'] or []) & set(r['gold'])) for r in mg), len(mg))}  "
          f"欠拆分(只给1个) {pct(sum(len(r['pred'] or []) == 1 for r in mg), len(mg))}")
    print(f"单意图样本 过拆分(给出多个) {pct(sum(len(set(r['pred'] or [])) > 1 for r in sg), len(sg))}")

    print("\n== 7. 混淆矩阵（单意图样本，行=gold，列=pred）==")
    cols = INTENTS + ["MULTI", "NONE"]
    lab = lambda p: "NONE" if not p else p[0] if len(set(p)) == 1 else "MULTI"
    short = lambda s: s[:7]
    print(f"{'':<15}" + "".join(f"{short(c):>8}" for c in cols))
    for gi in INTENTS:
        print(f"{gi:<15}" + "".join(f"{sum(r['gold'] == [gi] and lab(r['pred']) == c for r in sg):>8}" for c in cols))

    print("\n== 8. 延迟 ms（p50 / p95；级联为估算）==")
    for name, xs in (("L2", [r["l2"]["ms"] for r in rows if "ms" in r["l2"]]),
                     ("L3", [r["l3"]["ms"] for r in rows if "ms" in r["l3"]]),
                     ("级联", [r["ms"] for r in rows])):
        print(f"  {name:<4} {pctl(xs, .5):8.1f} / {pctl(xs, .95):8.1f}")

    wrong = [r for r in rows if not correct(r["pred"], r, True)]
    print(f"\n== 9. 错例（宽松口径仍错，{len(wrong)} 条）==")
    for r in wrong:
        print(f"  {r['id']} [{r['source']}] {'+'.join(r['gold'])} -> {'+'.join(r['pred'] or ['NONE'])} | {r['query'][:40]}")

    print("\n== 10. 方案对照（同次输出回放，严格口径）==")
    for name, get in (("仅 L3", lambda r: r["l3"]["pred"]),
                      ("L1→L3", lambda r: r["l1"] or r["l3"]["pred"]),
                      ("L2→L3", lambda r: r["l2"]["pred"] or r["l3"]["pred"]),
                      ("L1→L2→L3", lambda r: r["pred"])):
        print(f"  {name:<14}{pct(sum(correct(get(r), r) for r in rows), n)}")
    for layer in ("L1", "L2"):
        handled = [r for r in rows if r["source"] == layer]
        added = [r["id"] for r in handled if not correct(r["pred"], r) and correct(r["l3"]["pred"], r)]
        fixed = [r["id"] for r in handled if correct(r["pred"], r) and not correct(r["l3"]["pred"], r)]
        print(f"  {layer} 提前拦截相对 L3：新增错误 {len(added)} {added}；纠正错误 {len(fixed)} {fixed}")

    print("\n== 11. 关键错误（严格标签口径）==")
    neg = [r for r in rows if "negation" in r["tags"]]
    print(f"否定样本多报标签率 {pct(sum(bool(set(r['pred'] or []) - set(r['gold'])) for r in neg), len(neg))}")
    print(f"多意图漏标签率 {pct(sum(bool(set(r['gold']) - set(r['pred'] or [])) for r in mg), len(mg))}")
    replies = [r for r in rows if r.get("context_bypass")]
    print(f"上下文短回复准确率 {acc(replies)}")


# ---------------------------------------------------------------- 入口
def selftest():
    assert "GENERAL_CHAT" in INTENTS and len(INTENTS) == 5, INTENTS
    assert "【分类边界】" in SYSTEM_PROMPT and "rewrittenQuery" in SYSTEM_PROMPT
    assert l1_match("早上好呀") == ["GENERAL_CHAT"] and l1_match("在吗？？") == ["GENERAL_CHAT"]
    assert l1_match("拜拜啦") is None and l1_match("你好，帮我订张明天去北京的机票") is None
    assert BYPASS.search("查下我这个月提了几个出差单") and not BYPASS.search("帮我订张机票")
    assert BYPASS.search("先问补贴标准，再安排行程") and BYPASS.search("先别订，我问问能否报销")
    assert normalize("OK！") in CONTEXT_REPLIES and normalize("好的呀") in CONTEXT_REPLIES
    assert normalize("你好") not in CONTEXT_REPLIES
    assert parse_l3('```json\n{"intents":["booking","XX"],"rewrittenQuery":"a"}\n```') == (["BOOKING"], "a")
    assert parse_l3('{"intents":[]}') == (["GENERAL_CHAT"], None) and parse_l3("oops") is None
    assert history_text([{"role": "USER", "content": "x" * 201}, {"role": "SYSTEM", "content": "s"}]) == "USER: " + "x" * 200 + "..."
    r = {"gold": ["BOOKING", "TRAVEL_APPLY"], "acceptable": [["BOOKING"]]}
    assert correct(["TRAVEL_APPLY", "BOOKING"], r) and not correct(["BOOKING"], r) and correct(["BOOKING"], r, True)
    per, micro, _ = prf([{"gold": ["BOOKING"], "pred": ["BOOKING", "POLICY_CONSULT"]}])
    assert per["BOOKING"][2] == 1 and per["POLICY_CONSULT"][0] == 0 and abs(micro - 2 / 3) < 1e-9
    from unittest.mock import patch
    case = {"id": "selftest", "query": "OK", "history": [{"role": "ASSISTANT", "content": "确认预订吗？"}],
            "expected_intents": ["BOOKING"], "target_layer": "L3", "difficulty": "hard"}
    with patch.dict(run_case.__globals__, run_l2=lambda *args: {"pred": ["GENERAL_CHAT"], "status": "hit"},
                    run_l3=lambda *args: {"pred": ["BOOKING"], "status": "hit", "ms": 1}):
        result = run_case(None, None, case)
        assert result["source"] == "L3" and result["l2"]["status"] == "context_bypass"
        assert result["pred"] == ["BOOKING"] and result["ms"] == 1
        case["history"] = []
        assert run_case(None, None, case)["source"] == "L1"
    print("selftest ok")


def main():
    env = os.environ.get
    ap = argparse.ArgumentParser(description="L1/L2/L3 意图识别离线评测（不触发业务）")
    ap.add_argument("--dataset", default=str(DATASET))
    ap.add_argument("--pg-url", default=env("PGVECTOR_JDBC_URL"), help="apple.pgvector.jdbc-url，jdbc: 前缀可留")
    ap.add_argument("--pg-user", default=env("PGVECTOR_USERNAME"))
    ap.add_argument("--pg-password", default=env("PGVECTOR_PASSWORD"))
    ap.add_argument("--pg-table", default=env("PGVECTOR_TABLE"), help="apple.pgvector.table-name")
    ap.add_argument("--embed-model", default=env("PGVECTOR_EMBEDDING_MODEL", "text-embedding-v4"))
    ap.add_argument("--embed-dim", type=int, default=int(env("PGVECTOR_DIMENSIONS", "1536")))
    ap.add_argument("--l2-threshold", type=float, default=float(env("PGVECTOR_SIMILARITY_THRESHOLD", "0.8")))
    ap.add_argument("--l3-model", default=env("L3_MODEL", "qwen-plus"), help="与线上 agentscope.dashscope 模型保持一致")
    ap.add_argument("--api-key", default=env("DASHSCOPE_API_KEY"), help="DashScope API Key，默认读环境变量 DASHSCOPE_API_KEY")
    ap.add_argument("--base-url", default=env("DASHSCOPE_BASE_URL", "https://dashscope.aliyuncs.com/compatible-mode/v1"))
    ap.add_argument("--workers", type=int, default=4)
    ap.add_argument("--limit", type=int, default=0, help="只跑前 N 条，调试用")
    ap.add_argument("--out", help="逐条结果写入 jsonl，便于错例分析")
    ap.add_argument("--selftest", action="store_true")
    a = ap.parse_args()
    if a.selftest:
        return selftest()

    client = None
    if a.api_key:
        from openai import OpenAI
        client = OpenAI(api_key=a.api_key, base_url=a.base_url, max_retries=2)
    else:
        print("WARN 未设置 DASHSCOPE_API_KEY，L2/L3 关闭，仅评测 L1", file=sys.stderr)
    a.l2_ready = bool(client and a.pg_url and a.pg_table and re.fullmatch(r"[A-Za-z0-9_]+", a.pg_table))
    if a.l2_ready:
        try:
            import psycopg2  # noqa: F401
        except ImportError:
            a.l2_ready = False
            print("WARN 未安装 psycopg2（pip install psycopg2-binary），L2 关闭", file=sys.stderr)
    elif client:
        print("WARN 未配置 pgvector（--pg-url/--pg-table），L2 关闭", file=sys.stderr)

    dataset_text = Path(a.dataset).read_text(encoding="utf-8")
    cases = [json.loads(l) for l in dataset_text.splitlines() if l.strip()]
    cases = cases[:a.limit] if a.limit else cases
    sha = lambda s: hashlib.sha256(s.encode("utf-8")).hexdigest()
    metadata = {
        "started_at": datetime.now(timezone.utc).isoformat(), "dataset": str(Path(a.dataset).resolve()),
        "dataset_sha256": sha(dataset_text), "sample_count": len(cases), "limit": a.limit,
        "l3_model": a.l3_model, "l3_enabled": client is not None, "temperature": 0.0,
        "base_url": a.base_url, "workers": a.workers, "max_retries": 2,
        "l2_enabled": a.l2_ready, "l2_threshold": a.l2_threshold, "pg_table": a.pg_table,
        "embed_model": a.embed_model, "embed_dim": a.embed_dim,
        "source_sha256": {name: sha(src) for name, src in (
            ("rule", _rule), ("vector", _vec), ("middleware", _mw), ("enum", _enum),
            ("evaluator", HERE.read_text(encoding="utf-8")))},
        "system_prompt_sha256": sha(SYSTEM_PROMPT), "vector_snapshot": "未采集，仅记录配置",
    }
    done = [0]

    def job(c):
        r = run_case(a, client, c)
        done[0] += 1
        if done[0] % 20 == 0:
            print(f"  进度 {done[0]}/{len(cases)}", file=sys.stderr)
        return r

    with ThreadPoolExecutor(max_workers=a.workers) as ex:
        rows = list(ex.map(job, cases))
    if a.out:
        with open(a.out, "w", encoding="utf-8") as f:
            f.writelines(json.dumps(r, ensure_ascii=False) + "\n" for r in rows)
        metadata["finished_at"] = datetime.now(timezone.utc).isoformat()
        Path(a.out + ".meta.json").write_text(json.dumps(metadata, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    report(rows, a)


if __name__ == "__main__":
    main()
