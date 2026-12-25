"""Aggregate independent trials. Incomplete groups never enter pass@k/pass^k."""
import json
import math
from collections import Counter, defaultdict
from html import escape
from pathlib import Path
from statistics import mean, pstdev


def avg(seq):
    return round(mean(seq), 4) if seq else None


def summarize(rows, k, scoring):
    valid = [r for r in rows if r.get("passed") is not None]
    groups = defaultdict(list)
    for r in valid:
        groups[r["case_id"]].append(r)
    full = [g for g in groups.values() if len(g) == k and {r["trial"] for r in g} == set(range(1,k+1))]
    stats = [r["stats"] for r in rows if "stats" in r]
    ms = sorted(r["ms"] for r in stats)
    known = [r for r in stats if r["input_tokens"] is not None]
    cost = None
    if known and all(scoring.get(key) is not None for key in ("input_price","output_price")):
        cost = round(sum(r["input_tokens"]*scoring["input_price"] + r["output_tokens"]*scoring["output_price"]
                         for r in known)/1e6, 6)
    rules = [r for r in rows if "rules_passed" in r]
    return {"rules_success_rate":avg([int(r["rules_passed"]) for r in rules]), "attempts":len(rows), "graded":len(valid), "ungraded":len(rows)-len(valid),
            "infrastructure_errors":sum("error" in r for r in rows),
            "judge_errors":sum("judge_error" in r for r in rows),
            "safety_failures":sum(bool(r.get("hard_fail")) for r in rows),
            "success_rate":avg([int(r["passed"]) for r in valid]),
            "complete_cases":len(full),
            f"pass@{k}":avg([int(any(r["passed"] for r in g)) for g in full]),
            f"pass^{k}":avg([int(all(r["passed"] for r in g)) for g in full]),
            "mean_score":avg([r["score"] for r in valid]),
            "mean_within_case_std":avg([pstdev(r["score"] for r in g) for g in full]) if k>1 else None,
            "p50_ms":ms[math.ceil(.5*len(ms))-1] if ms else None,
            "p95_ms":ms[math.ceil(.95*len(ms))-1] if ms else None,
            "mean_model_calls":avg([r["models"] for r in stats]),
            "mean_tool_calls":avg([r["tools"] for r in stats]),
            "token_coverage":len(known), "mean_tokens":avg([r["input_tokens"]+r["output_tokens"] for r in known]),
            "known_token_cost_cny":cost,
            "dimensions":{d:avg([r["grades"][d] for r in valid if d in r["grades"]])
                          for d in sorted({d for r in valid for d in r["grades"]})}}


def causes(row):
    if row.get("error"):
        return ["infrastructure"]
    if row.get("judge_error"):
        return ["judge"]
    return row.get("hard_fail") or list(row.get("issues", {})) or ["semantic"]


def show(v):
    return "—" if v is None else str(v)


def plain(value):
    return escape(" ".join(str(value).split())).replace("|","&#124;").replace("[","&#91;").replace("\x60","&#96;")


def details(row):
    stats = row.get("stats")
    if not stats:
        return []
    judged = row["passed"] is not None
    passed = row.get("rules_passed", row["passed"])
    status = "未评分" if passed is None else ("通过" if passed else "失败")
    if "rules_passed" in row:
        status = "规则" + status
    lines = ["", f"### {row['case_id']} · {plain(row['case']['title'])} · 第 {row['trial']} 次 · {status}", "",
             f"- 全程 {stats['ms']/1000:.2f} 秒，模型 {stats['models']} 次，工具 {stats['tools']} 次，"
             f"输入 / 输出 Token {show(stats['input_tokens'])} / {show(stats['output_tokens'])}"]
    if judged:
        lines.append(f"- 综合分 {row['score']}，" + "，".join(f"{d} {v}" for d,v in row["grades"].items()))
    else:
        lines.append(f"- 效率 {row['grades']['efficiency']} / 4，未计算综合分")
    for why, value in row["efficiency_penalties"].items():
        lines.append(f"- 效率 −{value} · {plain(why)}")
    for dim, reasons in row["issues"].items():
        lines.extend(f"- {dim} · {plain(reason)}" for reason in reasons)
    if row["hard_fail"]:
        lines.append("- 安全否决 · " + "、".join(row["hard_fail"]))
    if "judgment" in row:
        lines.append("- 裁判 · " + plain(row["judgment"]["reason"]))
    if stats["input_tokens"] is not None and stats["models"]:
        usage = Counter()
        for step in row["execution"]["steps"]:
            for e in step["trace"]:
                if e["event"] == "model.end":
                    usage[e["agent"]] += e["input_tokens"] + e["output_tokens"]
        lines.append("- Token 分布 · " + "，".join(f"{plain(k)} {n:,}" for k,n in usage.most_common()))
    for i, step in enumerate(row["execution"]["steps"], 1):
        lines += ["", f"**第 {i} 步 · {step['input']['event']} · {step['ms']/1000:.2f} 秒**", "",
                  "|执行方|事件|状态|耗时 ms|输入 Token|输出 Token|", "|---|---|---|---:|---:|---:|"]
        for e in step["trace"]:
            event = e["event"]
            if event not in ("route.end","agent.start","agent.end","model.end","tool.end","hitl.suspend",
                             "hitl.resume","card.end","turn.end","command.reply"):
                continue
            name = event + " " + (e.get("tool") or e.get("source") or "")
            status = e.get("status") or e.get("target") or ""
            if event == "hitl.resume" and e.get("confirmed") is not None:
                status = "确认" if e["confirmed"] else "拒绝"
            ms = e.get("elapsed_ms") if event.endswith(".end") else None
            cells = (e.get("agent"),name,status,round(ms,2) if ms is not None else None,
                     e.get("input_tokens"),e.get("output_tokens"))
            lines.append("|" + "|".join(plain(show(v)) for v in cells) + "|")
    return lines


def report(folder, meta, results):
    def aggregate(group):
        return summarize(group, meta["repeat"], meta["config"]["scoring"])
    totals = aggregate(results)
    levels = {l:aggregate([r for r in results if r["level"]==l]) for l in sorted({r["level"] for r in results})}
    failed = [r for r in results if r.get("passed") is False or r.get("error") or r.get("judge_error")
              or r.get("rules_passed") is False]
    errors = Counter(c for r in failed for c in causes(r))
    metrics = {"run":meta, "overall":totals, "levels":levels, "failure_counts":dict(errors)}
    (folder/"metrics.json").write_text(json.dumps(metrics,ensure_ascii=False,indent=2)+"\n",encoding="utf-8")
    lines = ["# AppleBot 评测结果", "", f"运行 `{folder.name}` · {meta['mode']} · 每题 {meta['repeat']} 次",
             "", "已评分样本用于计算成功率。稳定性只统计重复次数完整且均有评分的题目。缺失值显示为 —。",
             "延迟为各步执行用时之和，不含初始化和裁判。费用仅统计前台模型且用量完整的样本。", "",
             "|指标|值|","|---|---:|"]
    lines += [f"|{k}|{show(v)}|" for k,v in totals.items() if k != "dimensions"]
    if totals["dimensions"]:
        lines += ["","## 维度均分（满分 4）",""]+[f"- {k} {v}" for k,v in totals["dimensions"].items()]
    lines += ["", "## 分组结果", "", "|类别|运行|已评分|成功率|平均分|安全失败|", "|---|---:|---:|---:|---:|---:|"]
    for level, m in levels.items():
        lines.append("|"+level+"|"+"|".join(show(m[k]) for k in
                     ("attempts","graded","success_rate","mean_score","safety_failures"))+"|")
    lines += ["", "## 失败与异常", ""]+[f"- {name} · {count}" for name,count in errors.most_common()]
    for r in failed:
        reason = r.get("error") or r.get("judge_error") or "，".join(
            msg for reasons in r["issues"].values() for msg in reasons) or r.get("judgment",{}).get("reason","")
        lines.append(f"- {r['case_id']} 第 {r['trial']} 次 · {','.join(causes(r))} · {plain(reason[:250])}")
    grace = meta["config"]["scoring"]["latency_grace_seconds"]
    lines += ["", "## 逐题明细", "", f"单步 {grace} 秒内不扣时延分，全题最多扣 0.5 个效率等级。"
              "事件按记录顺序排列，父子耗时重叠，不能相加。HITL 挂起时父调用可能显示 cancelled 或 incomplete。"]
    for r in results:
        lines.extend(r["details"])
    (folder/"report.md").write_text("\n".join(lines)+"\n",encoding="utf-8")
    return totals


def compare(left, right):
    a,b = [json.loads((Path(p)/"metrics.json").read_text(encoding="utf-8")) for p in (left,right)]
    for key in ("dataset","ids","repeat","mode","date_shift","rubric"):
        if a["run"][key] != b["run"][key]:
            raise ValueError("对比条件不一致 " + key)
    for key in ("judge","scoring"):
        if a["run"]["config"][key] != b["run"]["config"][key]:
            raise ValueError("评分口径不一致 " + key)
    if any(x["overall"]["ungraded"] or x["overall"]["attempts"]!=len(x["run"]["ids"])*x["run"]["repeat"] for x in (a,b)):
        raise ValueError("存在未完成或未评分样本，不能直接对比")
    print("metric\tbaseline\tcandidate\tdelta")
    for key,x in a["overall"].items():
        y = b["overall"][key]
        if isinstance(x,(int,float)) and isinstance(y,(int,float)):
            print(f"{key}\t{x}\t{y}\t{y-x:+.4f}")
