#!/usr/bin/env python3
"""不加决策层 / 加决策层的真实串行意图路由对照，Python 3.9+。

A: L1 -> L2 -> L3；B: L1 -> L2 -> DECISION -> L3。
两个方案分别实际执行，命中即停止，不回放其他方案的结果。每轮交替方案顺序。
Java 提示词、枚举、规则与默认决策配置从源码读取；有历史时跳过决策层，保留 L3 改写。
只读 pgvector，不启动 Spring、业务 Agent 或工具；QPS 是指定并发下观测值，不是容量上限。
--selftest 离线自检；未提供 --api-key 时隐藏输入，不写入环境或文件。
--out 保存逐条 JSONL 以及不含凭证的 .meta.json；原数据集保持不变。
复用 intention-three 的规则、向量查询与指标函数；本文件只保留加入决策层前后的 A/B 测试。
"""
import argparse
import asyncio
import getpass
import hashlib
import importlib.util
import json
import math
import os
import re
import sys
import time
from collections import Counter
from contextlib import AsyncExitStack, ExitStack
from datetime import datetime, timezone
from itertools import combinations
from pathlib import Path
from urllib.parse import urlsplit

sys.dont_write_bytecode = True
HERE = Path(__file__).resolve()
ROOT = HERE.parents[2]
BASE_SCRIPT = ROOT / "evaluation/intention-three/py/eval_intent.py"
spec = importlib.util.spec_from_file_location("intent_three_eval", BASE_SCRIPT)
base = importlib.util.module_from_spec(spec)
spec.loader.exec_module(base)
DATASET = base.DATASET
PROPERTIES_SOURCE = (base.JAVA / "config/AppleDecisionProperties.java").read_text(encoding="utf-8")
DECISION_SOURCE = (base.JAVA / "intention/component/IntentDecisionMatcher.java").read_text(encoding="utf-8")
DEFAULT_THRESHOLD = float(base._must(re.search(r'probabilityThreshold\s*=\s*([\d.]+)', PROPERTIES_SOURCE), "决策阈值").group(1))
DEFAULT_TIMEOUT = float(base._must(re.search(r'timeout\s*=\s*Duration.ofSeconds\((\d+)\)', PROPERTIES_SOURCE), "决策超时").group(1))
DEFAULT_FALLBACK = re.findall(r'TravelIntentEnum\.([A-Z_]+)', base._must(
    re.search(r'fallbackIntents\s*=\s*EnumSet.of\((.*?)\)', PROPERTIES_SOURCE), "复核类别").group(1))
L3_TIMEOUT = float(base._must(re.search(r'\.timeout\(Duration.ofSeconds\((\d+)\)\)', base._mw), "L3 超时").group(1))
SCHEMES = {"A": "不加决策层 L1→L2→L3", "B": "加入决策层 L1→L2→DECISION→L3"}
FAILURES = {"error", "timeout", "http_error", "parse_fail", "invalid_response"}


BUSINESS_INTENTS = [intent for intent in base.INTENTS if intent != "GENERAL_CHAT"]
OPTION_LABELS = {intent: [intent] for intent in base.INTENTS}
OPTION_LABELS.update({"+".join(pair): list(pair) for pair in combinations(BUSINESS_INTENTS, 2)})
CRITERIA = {key: "本轮有效意图仅包含：" + "、".join(labels) for key, labels in OPTION_LABELS.items()}
INSTRUCTIONS = base.DECISION_PROMPT


def state_text(case):
    history = base.history_text(case.get("history") or [])
    query = case["query"].strip()
    return f"【历史对话】\n{history}\n\n【用户输入】\n{query}" if history else f"【用户输入】\n{query}"


def decision_request(model, state):
    return {"model": model, "state": state,
            "questions": {"intent": {"type": "choice", "instructions": INSTRUCTIONS, "criteria": CRITERIA}}}


def parse_decision(payload):
    """校验响应结构和完整概率分布，接收阈值由路由层判断。"""
    invalid = {"pred": None, "status": "invalid_response"}
    answers = payload.get("answers") if isinstance(payload, dict) else None
    answer = answers.get("intent") if isinstance(answers, dict) else None
    if not isinstance(answer, dict) or answer.get("type") != "choice":
        return invalid
    choice, probabilities = answer.get("choice"), answer.get("probabilities")
    if not isinstance(choice, str) or choice not in OPTION_LABELS or not isinstance(probabilities, dict):
        return invalid
    if set(probabilities) != set(OPTION_LABELS):
        return invalid
    if any(type(p) not in (int, float) or not math.isfinite(p) or not 0 <= p <= 1 for p in probabilities.values()):
        return invalid
    if not math.isclose(sum(probabilities.values()), 1, abs_tol=.001):
        return invalid
    selected = probabilities[choice]
    if selected < max(probabilities.values()):
        return invalid
    return {"pred": OPTION_LABELS[choice], "choice": choice, "probability": selected,
            "probabilities": probabilities, "status": "ok"}


def token_count(value):
    return value if type(value) is int and value >= 0 else None


def failure(error):
    # 不输出异常正文：供应商错误可能包含请求头或敏感回显。
    result = {"pred": None, "status": "timeout" if isinstance(error, (TimeoutError, asyncio.TimeoutError)) else "error",
              "error_type": type(error).__name__}
    code = getattr(error, "status_code", None)
    if type(code) is int:
        result["http_status"] = code
    return result


async def call_decision(a, client, state):
    started = time.perf_counter()
    usage = {"input_tokens": None, "output_tokens": 0}
    try:
        response = await asyncio.wait_for(client.post(
            a.decision_endpoint, headers={"Authorization": f"Bearer {a.decision_api_key}"},
            json=decision_request(a.decision_model, state), timeout=a.decision_timeout), a.decision_timeout)
        if response.status_code != 200:
            result = {"pred": None, "status": "http_error", "http_status": response.status_code}
        else:
            payload = response.json()
            result = parse_decision(payload)
            counts = payload.get("usage") if isinstance(payload, dict) else None
            if isinstance(counts, dict):
                usage["input_tokens"] = token_count(counts.get("input_tokens"))
    except Exception as error:
        result = failure(error)
    return result | usage | {"ms": base._ms(started)}


async def run_decision(a, client, text):
    result = await call_decision(a, client, f"【用户输入】\n{text}")
    if result["status"] != "ok":
        return result
    candidate = result["pred"]
    if result["probability"] < a.decision_threshold:
        return result | {"pred": None, "candidate": candidate, "status": "below"}
    if set(candidate).intersection(a.fallback_intents):
        return result | {"pred": None, "candidate": candidate, "status": "needs_review"}
    return result | {"status": "hit", "rewritten": text}


async def run_l3(a, client, text, history):
    started = time.perf_counter()
    usage = {"input_tokens": None, "output_tokens": None}
    try:
        async def collect():
            # 与 Java GenerateOptions 一致，只设置 temperature；沿用服务端 thinking 默认值。
            stream = await client.chat.completions.create(
                model=a.l3_model, temperature=0.0, stream=True, stream_options={"include_usage": True},
                timeout=L3_TIMEOUT, messages=[{"role": "system", "content": base.SYSTEM_PROMPT},
                                             {"role": "user", "content": state_text({"query": text, "history": history})}])
            parts = []
            async with stream:
                async for chunk in stream:
                    counts = getattr(chunk, "usage", None)
                    if counts is not None:
                        usage["input_tokens"] = token_count(counts.prompt_tokens)
                        usage["output_tokens"] = token_count(counts.completion_tokens)
                    if chunk.choices and chunk.choices[0].delta.content:
                        parts.append(chunk.choices[0].delta.content)
            return "".join(parts)
        raw = await asyncio.wait_for(collect(), L3_TIMEOUT)
        parsed = base.parse_l3(raw)
        result = ({"pred": parsed[0], "rewritten": parsed[1] or text, "status": "hit"} if parsed else
                  {"pred": None, "status": "parse_fail"})
    except Exception as error:
        result = failure(error)
    return result | usage | {"ms": base._ms(started)}


async def run_pipeline(a, embedding, chat, decision, case, scheme):
    started = time.perf_counter()
    text, history = case["query"].strip(), case.get("history") or []
    has_history = bool(base.history_text(history))
    stages = {}

    def finish(source, result):
        return {"pred": result["pred"], "source": source if result["pred"] else "NONE",
                "rewritten": result.get("rewritten", text), "ms": base._ms(started), "stages": stages}

    if not (has_history and base.normalize(text) in base.CONTEXT_REPLIES):
        l1 = base.l1_match(text)
        if l1:
            return finish("L1", {"pred": l1})
        stages["L2"] = await asyncio.to_thread(base.run_l2, a, embedding, text)
        if stages["L2"]["pred"]:
            return finish("L2", stages["L2"])
        if scheme == "B" and a.decision_enabled:
            if has_history:
                stages["DECISION"] = {"pred": None, "status": "context_bypass"}
            else:
                stages["DECISION"] = await run_decision(a, decision, text)
                if stages["DECISION"]["pred"]:
                    return finish("DECISION", stages["DECISION"])
    stages["L3"] = await run_l3(a, chat, text, history)
    return finish("L3", stages["L3"])


async def evaluate(a, cases):
    import httpx
    from openai import AsyncOpenAI, OpenAI
    rows, phases = [], []
    with ExitStack() as sync_stack:
        embedding = sync_stack.enter_context(OpenAI(api_key=a.api_key, base_url=a.base_url, max_retries=0)) if a.l2_ready else None
        async with AsyncExitStack() as stack:
            chat = await stack.enter_async_context(AsyncOpenAI(api_key=a.api_key, base_url=a.base_url, max_retries=0))
            decision = await stack.enter_async_context(httpx.AsyncClient(follow_redirects=False))
            semaphore = asyncio.Semaphore(a.workers)
            for number in range(1, a.repeats + 1):
                paired = [{"id": c["id"], "round": number, "query": c["query"], "history": c.get("history") or [],
                           "gold": c["expected_intents"], "acceptable": c.get("acceptable_intents", []),
                           "tags": c.get("tags", []), "difficulty": c.get("difficulty", "unknown")} for c in cases]
                for scheme in ("A", "B") if number % 2 else ("B", "A"):
                    started, done = time.perf_counter(), 0
                    async def job(index, case):
                        nonlocal done
                        async with semaphore:
                            paired[index][scheme] = await run_pipeline(a, embedding, chat, decision, case, scheme)
                            done += 1
                            if done % 20 == 0 or done == len(cases):
                                print(f"第{number}/{a.repeats}轮 {scheme}: {done}/{len(cases)}", file=sys.stderr)
                    await asyncio.gather(*(job(i, c) for i, c in enumerate(cases)))
                    phases.append({"round": number, "scheme": scheme, "seconds": time.perf_counter()-started,
                                   "requests": len(cases)})
                rows.extend(paired)
    return rows, phases


def usage(rows, scheme, a):
    counts, input_tokens, output_tokens, unknown, cost = Counter(), 0, 0, 0, 0.0
    for row in rows:
        for layer, result in row[scheme]["stages"].items():
            if "ms" not in result:
                continue
            counts[layer] += 1
            inp = result.get("input_tokens")
            out = result.get("output_tokens") if layer == "L3" else 0
            input_tokens += inp or 0
            output_tokens += out or 0
            pi = {"L2": a.embedding_input_price, "DECISION": a.decision_input_price, "L3": a.qwen_input_price}[layer]
            po = a.qwen_output_price if layer == "L3" else 0
            if inp is None or out is None:
                unknown += 1
            if inp is None or out is None or pi is None or po is None:
                cost = None
            elif cost is not None:
                cost += (inp*pi + out*po) / 1_000_000
    return {"calls": dict(counts), "input_tokens": input_tokens, "output_tokens": output_tokens,
            "unknown_usage": unknown, "cost_cny": cost}


def wilson(success, total):
    if not total:
        return "-"
    p, z = success/total, 1.96
    mid = (p + z*z/(2*total)) / (1+z*z/total)
    half = z*math.sqrt(p*(1-p)/total+z*z/(4*total*total)) / (1+z*z/total)
    return f"[{(mid-half)*100:.2f}%, {(mid+half)*100:.2f}%]"


def report(rows, phases, a):
    def acc(rs, scheme, lenient=False):
        return base.pct(sum(base.correct(r[scheme]["pred"], r, lenient) for r in rs), len(rs))
    print("\n== 1. 真实路由对照：不是模型结果回放，也不是 Spring 压测 ==")
    for scheme, name in SCHEMES.items():
        times = [r[scheme]["ms"] for r in rows]
        per, micro, macro = base.prf([r | {"pred": r[scheme]["pred"]} for r in rows])
        first = [r for r in rows if r["round"] == 1]
        correct = sum(base.correct(r[scheme]["pred"],r) for r in first)
        wall = sum(p["seconds"] for p in phases if p["scheme"] == scheme)
        none = sum(r[scheme]["source"] == "NONE" for r in rows)
        degraded = sum(any(s["status"] in FAILURES for s in r[scheme]["stages"].values()) for r in rows)
        print(f"{scheme} {name}: 严格EM={acc(rows,scheme)} 宽松EM={acc(rows,scheme,True)} micro-F1={micro:.4f} macro-F1={macro:.4f}")
        print(f"  首轮准确率Wilson95%区间={wilson(correct,len(first))}（重复轮次不当成独立样本）")
        print(f"  平均={sum(times)/len(times):.1f} ms p50/p95/p99=" + "/".join(f"{base.pctl(times,p):.1f}" for p in (.5,.95,.99)) + " ms")
        print(f"  并发={a.workers} 观测吞吐={len(rows)/wall:.3f} 请求/秒（非最大QPS） 无路由={base.pct(none,len(rows))} 发生API/数据库失败的请求={base.pct(degraded,len(rows))}")
        print("  路由分布：" + str(dict(Counter(r[scheme]["source"] for r in rows))))
        errors = Counter(f"{layer}:{s['status']}:{s.get('http_status',s.get('error_type',''))}"
                         for r in rows for layer,s in r[scheme]["stages"].items() if s["status"] in FAILURES)
        print("  异常：" + str(dict(errors)))
        u = usage(rows,scheme,a)
        price = f"{u['cost_cny']:.6f}元；每千请求={u['cost_cny']/len(rows)*1000:.4f}元" if u['cost_cny'] is not None else "未知（价格或usage缺失）"
        print(f"  模型调用={u['calls']} 输入Token={u['input_tokens']} 输出Token={u['output_tokens']} 缺usage请求={u['unknown_usage']} 估算费用={price}")
        for intent,(precision,recall,f1,support) in per.items():
            print(f"    {intent}: P={precision:.3f} R={recall:.3f} F1={f1:.3f} support={support}")
    print("\n== 2. 决策层增量与配对错误 ==")
    attempted = [r for r in rows if "ms" in r["B"]["stages"].get("DECISION",{})]
    accepted = [r for r in rows if r["B"]["source"] == "DECISION"]
    print(f"决策承接/全量={base.pct(len(accepted),len(rows))} 承接/实际尝试决策={base.pct(len(accepted),len(attempted))} 承接精确率={acc(accepted,'B')}")
    print("决策状态："+str(dict(Counter(r['B']['stages'].get('DECISION',{}).get('status','not_reached') for r in rows))))
    for label, predicate in (("新增错误",lambda x,y:x and not y),("纠正错误",lambda x,y:not x and y)):
        ids=[f"r{r['round']}:{r['id']}" for r in rows if predicate(base.correct(r['A']['pred'],r),base.correct(r['B']['pred'],r))]
        print(f"{label} {len(ids)} {ids}")
    first=[r for r in rows if r['round']==1]
    b=sum(base.correct(r['A']['pred'],r) and not base.correct(r['B']['pred'],r) for r in first)
    c=sum(not base.correct(r['A']['pred'],r) and base.correct(r['B']['pred'],r) for r in first)
    n=b+c
    p=min(1,2*sum(math.comb(n,k) for k in range(min(b,c)+1))/2**n) if n else 1
    print(f"首轮 McNemar 精确双侧 p={p:.4f}；样本少时不显著不等于已经证明不劣。")
    ua,ub=usage(rows,'A',a),usage(rows,'B',a)
    l3a,l3b=ua['calls'].get('L3',0),ub['calls'].get('L3',0)
    print(f"L3调用 {l3a}→{l3b}，减少 {base.pct(l3a-l3b,l3a)}")
    if ua['cost_cny'] and ub['cost_cny'] is not None:
        print(f"估算费用变化={(ub['cost_cny']/ua['cost_cny']-1)*100:+.2f}%")
    else:
        complete = [r for r in rows if all(usage([r],s,a)['cost_cny'] is not None for s in SCHEMES)]
        if complete:
            cost_a = usage(complete,'A',a)['cost_cny']
            cost_b = usage(complete,'B',a)['cost_cny']
            if cost_a:
                print(f"双方案usage齐全的配对请求 {len(complete)}/{len(rows)}：A={cost_a:.6f}元 B={cost_b:.6f}元，变化={(cost_b/cost_a-1)*100:+.2f}%")
                print("此费用比较排除了usage不全的配对请求，不代表全部请求的总账单。")
    print("\n== 3. 业务切片 ==")
    slices={'单意图':[r for r in rows if len(r['gold'])==1], '多意图':[r for r in rows if len(r['gold'])>1],
            '有历史':[r for r in rows if r['history']], '无历史':[r for r in rows if not r['history']]}
    for tag in ('out_of_domain','boundary','negation','context_dependent'):
        slices[tag]=[r for r in rows if tag in r['tags']]
    for label,rs in slices.items():
        print(f"{label}: A={acc(rs,'A')} B={acc(rs,'B')}")
    print("\n== 4. 每轮与错例 ==")
    for number in sorted({r['round'] for r in rows}):
        group=[r for r in rows if r['round']==number]
        print(f"第{number}轮 A={acc(group,'A')} B={acc(group,'B')}")
    for r in rows:
        if not all(base.correct(r[s]['pred'],r) for s in SCHEMES):
            print(f"r{r['round']} {r['id']} gold={r['gold']} A={r['A']['pred']}({r['A']['source']}) B={r['B']['pred']}({r['B']['source']}) | {r['query']}")
    print("费用按传入单价估算，未计缓存折扣/免费额度；超时缺usage不按零费用计算。")
    print("各方案独立请求，分类差异可能包含服务抖动；仅测试意图识别，不评估业务Agent及改写质量。")


def selftest():
    from types import SimpleNamespace
    from unittest.mock import AsyncMock, Mock, patch
    base.selftest()
    contract_path = ROOT / "target/intent-eval-contract.json"
    if contract_path.exists():
        contract = json.loads(contract_path.read_text())
        request = contract["request"]
        assert decision_request(request["model"], request["state"]) == request
        assert base.SYSTEM_PROMPT == contract["routing_prompt"]
    cases = [json.loads(line) for line in DATASET.read_text().splitlines() if line.strip()]
    assert all(any(set(c["expected_intents"]) == set(labels) for labels in OPTION_LABELS.values()) for c in cases)
    assert len(OPTION_LABELS) == len(base.INTENTS) + len(list(combinations(BUSINESS_INTENTS, 2)))
    choice = "TRAVEL_APPLY+BOOKING"

    def payload(selected=choice, probability=.96):
        probabilities = {key: (1-probability)/(len(OPTION_LABELS)-1) for key in OPTION_LABELS}
        probabilities[selected] = probability
        return {"answers": {"intent": {"type": "choice", "choice": selected, "probabilities": probabilities}},
                "usage": {"input_tokens": 120}}

    assert parse_decision(payload())["pred"] == ["TRAVEL_APPLY", "BOOKING"]
    assert parse_decision(payload("BOOKING", .6))["pred"] == ["BOOKING"]
    for value in (None, True, "0.96", -1, 1.5, float("nan"), float("inf")):
        bad = payload()
        bad["answers"]["intent"]["probabilities"][choice] = value
        assert parse_decision(bad)["pred"] is None
    for bad in (None, {}, {"answers": []}):
        assert parse_decision(bad)["pred"] is None
    bad = payload()
    bad["answers"]["intent"]["choice"] = "BOOKING"
    assert parse_decision(bad)["pred"] is None
    a=SimpleNamespace(decision_enabled=True,decision_threshold=.9,fallback_intents=['BOOKING'])
    case={'query':'申请一次出差','history':[]}
    ok={'pred':['TRAVEL_APPLY'],'status':'hit','ms':1,'input_tokens':10,'output_tokens':0}
    miss={'pred':None,'status':'below','ms':1,'input_tokens':10}
    async def checks():
        request_config = SimpleNamespace(decision_api_key="test-secret", decision_model="test-model",
                                         decision_endpoint="https://example.invalid/systemone", decision_timeout=.05)
        http = SimpleNamespace(post=AsyncMock(return_value=SimpleNamespace(status_code=200, json=lambda: payload())))
        response = await call_decision(request_config, http, "申请出差并查询高铁票")
        assert response["status"] == "ok" and response["input_tokens"] == 120
        assert http.post.call_args.kwargs["json"] == decision_request(request_config.decision_model, "申请出差并查询高铁票")
        for status in (401, 429, 500):
            http.post.return_value = SimpleNamespace(status_code=status)
            assert (await call_decision(request_config, http, "q"))["http_status"] == status
        http.post.return_value = SimpleNamespace(status_code=200, json=Mock(side_effect=ValueError("test-secret")))
        failed = await call_decision(request_config, http, "q")
        assert failed["pred"] is None and "test-secret" not in json.dumps(failed)

        async def slow(*args, **kwargs):
            await asyncio.sleep(1)
        http.post.side_effect = slow
        assert (await call_decision(request_config, http, "q"))["status"] == "timeout"
        with patch.object(base,'run_l2',return_value=miss) as l2, patch.dict(run_pipeline.__globals__,
                run_decision=AsyncMock(return_value=ok),run_l3=AsyncMock(return_value=ok)):
            assert (await run_pipeline(a,None,None,None,case,'A'))['source']=='L3'
            run_decision.assert_not_called()
            run_l3.reset_mock()
            assert (await run_pipeline(a,None,None,None,case,'B'))['source']=='DECISION'
            run_l3.assert_not_called()
            run_decision.return_value=miss
            assert (await run_pipeline(a,None,None,None,case,'B'))['source']=='L3'
            case['history']=[{'role':'ASSISTANT','content':'需要发起申请吗？'}]
            run_decision.reset_mock()
            assert (await run_pipeline(a,None,None,None,case,'B'))['source']=='L3'
            run_decision.assert_not_called()
            case['query']='好的'
            l2.reset_mock()
            await run_pipeline(a,None,None,None,case,'B')
            l2.assert_not_called()
            case.update(query='你好',history=[])
            assert (await run_pipeline(a,None,None,None,case,'B'))['source']=='L1'
            l2.assert_not_called()
            case['query']='查询差旅单'
            l2.return_value=ok
            run_decision.reset_mock()
            assert (await run_pipeline(a,None,None,None,case,'B'))['source']=='L2'
            run_decision.assert_not_called()
        with patch.dict(run_decision.__globals__, call_decision=AsyncMock(return_value=ok|{'status':'ok','probability':.99,'pred':['BOOKING']})):
            assert (await run_decision(a,None,'订票'))['status']=='needs_review'
    asyncio.run(checks())
    a.embedding_input_price=.5
    a.qwen_input_price=.8
    a.qwen_output_price=2.7
    a.decision_input_price=.3
    rows=[{'A':{'stages':{'L2':miss,'L3':ok|{'output_tokens':2}}}}]
    assert math.isclose(usage(rows,'A',a)['cost_cny'],(10*.5+10*.8+2*2.7)/1e6)
    rows[0]['A']['stages']['L3']['input_tokens']=None
    assert usage(rows,'A',a)['cost_cny'] is None
    print('pipeline selftest ok：短路、上下文、复核和异常费用检查通过；存在 Java 测试fixture时同时比对请求契约；未联网。')


def main():
    env = os.environ.get
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument('--api-key')
    p.add_argument('--decision-api-key')
    p.add_argument('--base-url',default='https://dashscope.aliyuncs.com/compatible-mode/v1')
    p.add_argument('--l3-model',default='qwen3.8-flash')
    p.add_argument('--pg-url')
    p.add_argument('--pg-user')
    p.add_argument('--pg-password')
    p.add_argument('--pg-table')
    p.add_argument('--embed-model',default='text-embedding-v4')
    p.add_argument('--embed-dim',type=int,default=1536)
    p.add_argument('--l2-threshold',type=float,default=.8)
    p.add_argument('--decision-endpoint')
    p.add_argument('--decision-model',default='decision-model')
    p.add_argument('--decision-enabled',action=argparse.BooleanOptionalAction,default=True)
    p.add_argument('--decision-timeout',type=float,default=DEFAULT_TIMEOUT)
    p.add_argument('--decision-threshold',type=float,default=DEFAULT_THRESHOLD)
    p.add_argument('--fallback-intents',nargs='*',choices=base.INTENTS,default=DEFAULT_FALLBACK)
    p.add_argument('--dataset',type=Path,default=DATASET)
    p.add_argument('--workers',type=int,default=4)
    p.add_argument('--repeats',type=int,default=1)
    p.add_argument('--limit',type=int,default=0)
    p.add_argument('--out')
    p.add_argument('--selftest',action='store_true')
    for name in ('embedding-input-price','qwen-input-price','qwen-output-price','decision-input-price'):
        p.add_argument('--'+name,type=float)
    # 保留旧脚本的环境配置入口；显式 CLI 参数仍优先，交互输入不会写入环境变量。
    env_names = {'api_key':'DASHSCOPE_API_KEY','decision_api_key':'DECISION_API_KEY',
                 'base_url':'DASHSCOPE_BASE_URL','l3_model':'L3_MODEL','pg_url':'PGVECTOR_JDBC_URL',
                 'pg_user':'PGVECTOR_USERNAME','pg_password':'PGVECTOR_PASSWORD','pg_table':'PGVECTOR_TABLE',
                 'embed_model':'PGVECTOR_EMBEDDING_MODEL','embed_dim':'PGVECTOR_DIMENSIONS',
                 'l2_threshold':'PGVECTOR_SIMILARITY_THRESHOLD','decision_endpoint':'DECISION_ENDPOINT',
                 'decision_model':'DECISION_MODEL','decision_timeout':'DECISION_TIMEOUT',
                 'decision_threshold':'DECISION_PROBABILITY_THRESHOLD'}
    p.set_defaults(**{name: env(key) for name,key in env_names.items() if env(key) is not None})
    if env('DECISION_ENABLED') is not None:
        p.set_defaults(decision_enabled=env('DECISION_ENABLED').lower()=='true')
    a=p.parse_args()
    if a.selftest:return selftest()
    if a.workers<1 or a.repeats<1 or a.limit<0 or a.embed_dim<1:p.error('workers/repeats/embed-dim 必须为正数')
    if not .5<a.decision_threshold<=1 or not 0<=a.l2_threshold<=1:p.error('阈值无效')
    if not math.isfinite(a.decision_timeout) or a.decision_timeout<=0:p.error('超时必须为有限正数')
    for price in (a.embedding_input_price,a.qwen_input_price,a.qwen_output_price,a.decision_input_price):
        if price is not None and (not math.isfinite(price) or price<0):p.error('价格必须为有限非负数')
    for url in (a.base_url,a.decision_endpoint if a.decision_enabled else a.base_url):
        parsed=urlsplit(url or '')
        if parsed.scheme not in ('https','http') or not parsed.hostname or parsed.username or parsed.password:p.error('模型地址必须是无凭证的 HTTP(S) 地址')
    if a.pg_table and not re.fullmatch(r'[A-Za-z0-9_]+',a.pg_table):p.error('pg-table 只允许字母、数字、下划线')
    if a.out and (Path(a.out).suffix!='.jsonl' or Path(a.out).resolve() in (DATASET.resolve(),a.dataset.resolve())):p.error('--out 不能覆盖数据集')
    if not a.api_key:
        if not sys.stdin.isatty():p.error('非交互运行需要 --api-key')
        a.api_key=getpass.getpass('请输入百炼 API Key（输入不显示）：').strip()
    if not a.api_key:p.error('API Key 不能为空')
    a.decision_api_key=a.decision_api_key or a.api_key
    a.l2_ready=bool(a.pg_url and a.pg_table)
    vector_counts={}
    if a.l2_ready:
        try:
            with base._pg(a).cursor() as cur:
                cur.execute(f'SELECT intent_code,count(*) FROM {a.pg_table} WHERE enabled=TRUE GROUP BY intent_code ORDER BY intent_code')
                vector_counts=dict(cur.fetchall())
        except Exception as error:
            p.error(f'pgvector 只读连通检查失败：{type(error).__name__}；未开始付费模型测试')
    else:
        print('WARN L2未配置，结果不代表完整线上链路',file=sys.stderr)
    data=a.dataset.read_bytes()
    cases=[json.loads(line) for line in data.decode().splitlines() if line.strip()]
    cases=cases[:a.limit] if a.limit else cases
    if not cases:p.error('数据集为空')
    metadata={'started_at':datetime.now(timezone.utc).isoformat(),'dataset':str(a.dataset.resolve()),
              'dataset_sha256':hashlib.sha256(data).hexdigest(),'samples_per_round':len(cases),'repeats':a.repeats,
              'workers':a.workers,'l2_enabled':a.l2_ready,'vector_counts_before':vector_counts,'l2_threshold':a.l2_threshold,
              'embed_model':a.embed_model,'embed_dim':a.embed_dim,'decision_enabled':a.decision_enabled,
              'decision_model':a.decision_model,'decision_threshold':a.decision_threshold,'fallback_intents':a.fallback_intents,
              'decision_timeout':a.decision_timeout,'l3_model':a.l3_model,'l3_timeout':L3_TIMEOUT,
              'history_policy':'L2未命中且有历史时直接L3改写','temperature':0,'thinking':'沿用服务端默认','max_retries':0,
              'prices_cny_per_million':{k:getattr(a,k) for k in ('embedding_input_price','qwen_input_price','qwen_output_price','decision_input_price')},
              'source_sha256':{k:hashlib.sha256(v.encode()).hexdigest() for k,v in
                 {'java_prompts':base._prompts,'middleware':base._mw,'decision':DECISION_SOURCE,'properties':PROPERTIES_SOURCE,
                  'enum':base._enum,'vector':base._vec,'rule':base._rule,'evaluator':HERE.read_text(),
                  'base_evaluator':BASE_SCRIPT.read_text()}.items()}}
    print('评测配置（无凭证）：'+json.dumps(metadata,ensure_ascii=False),flush=True)
    rows,phases=asyncio.run(evaluate(a,cases))
    metadata['phases']=phases
    if a.out:
        Path(a.out).write_text(''.join(json.dumps(row,ensure_ascii=False)+'\n' for row in rows),encoding='utf-8')
        Path(a.out+'.meta.json').write_text(json.dumps(metadata,ensure_ascii=False,indent=2)+'\n',encoding='utf-8')
    report(rows,phases,a)


if __name__=='__main__':
    main()
