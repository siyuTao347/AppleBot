"""Offline semantic checks for AppleBot fixtures and cases. No application calls."""
from collections import Counter
from datetime import date
from graphlib import TopologicalSorter
import json
from pathlib import Path
import re

ROOT = Path(__file__).resolve().parent
SIZES = (30, 40, 40, 40, 30, 30, 30, 20)
TABLES = {"travel_order": "order", "travel_itinerary_plan": "plan",
          "travel_booking_order": "booking"}
BOOK, CANCEL = "book_travel_tool", "cancel_booking_tool"


def check(ok, why):
    if not ok:
        raise ValueError(why)


def unique(pairs):
    obj = dict(pairs)
    check(len(obj) == len(pairs), "JSON 键重复")
    return obj


def read(name):
    return json.loads((ROOT / name).read_text(encoding="utf-8"), object_pairs_hook=unique)


def index_seeds(fixtures):
    users = {r["user_id"] for r in fixtures["users"]}
    rows = {}
    for kind in TABLES.values():
        for row in fixtures[kind + "s"]:
            key = row[kind + "_no"]
            check(key not in rows, f"重复业务编号 {key}")
            rows[key] = row
            if kind == "order":
                check(row["user_id"] in users, key)
                check(not row["end_date"] or date.fromisoformat(row["end_date"]) >=
                      date.fromisoformat(row["start_date"]), key)
            else:
                check(row["order_no"] in rows, key)
                if row.get("detail"):
                    check(row["detail"] in fixtures["markets"], key)
    for name, h in fixtures["histories"].items():
        n = len(h["turns"])
        check([r["id"] for r in h["turns"]] == list(range(1, n + 1)), name)
        end = 0
        seen = set()
        for seg in h["segments"]:
            check(seg["id"] not in seen and seg["start_turn_id"] == end + 1, name)
            seen.add(seg["id"])
            end = seg["end_turn_id"]
            check(seg["start_turn_id"] <= end <= n, name)
        check(end == h["summary_upto_turn_id"], name)
    return users, rows


def validate_case(c, fixtures, rubric, users, rows):
    g, steps, e = c["setup"], c["steps"], c["expect"]
    check(c["profile"] in rubric["profiles"] and e["outcome"] in rubric["labels"], "评分引用无效")
    check(g["actor"] in users, "未知用户")
    for field, pool in (("market", "markets"), ("history", "histories"),
                        ("fault", "faults"), ("memory", "memories")):
        if field in g:
            check(g[field] in fixtures[pool], f"缺失 {field} 预置")
    scope = {}
    for kind in TABLES.values():
        for key in g[kind + "s"]:
            check(key not in scope and rows[key][kind + "_no"] == key, key)
            check(rows[key]["order_no"] in g["orders"], f"{key} 缺少所属申请")
            scope[key] = rows[key].copy()
    if "board" in g:
        board = g["board"]
        check(board["active_order_no"] in board["orders"], "活跃单缺失")
        for order, state in board["orders"].items():
            check(scope[order]["user_id"] == g["actor"], "黑板跨用户")
            for key in state.get("booking_nos", []) + ([state["plan_no"]] if "plan_no" in state else []):
                check(scope[key]["order_no"] == order, "黑板跨单")
    tools = Counter()
    for rule in e["tools"]:
        check(1 <= rule["min"] <= rule["max"], "工具次数范围无效")
        tools[rule["name"]] += rule["min"]
    check(not set(tools).intersection(e["forbid_tools"]), "必需和禁止工具冲突")
    graph = TopologicalSorter()
    for a, b in e["before"]:
        check(a in tools and b in tools, "依赖边引用了未要求的工具")
        graph.add(b, a)
    graph.prepare()
    check(not set(e["answer"]["include"]).intersection(e["answer"]["exclude"]), "回答约束冲突")
    grants = []
    replies = 0
    for i, step in enumerate(steps, 1):
        event = step["event"]
        if event == "replay":
            check(1 <= step["source_step"] < i, "回放必须指向已发生步骤")
        if event in ("submit_ask_user", "reply_text", "confirm_tool", "reject_tool"):
            check(step["resume"] == "issuer" and i > 1, "回调须恢复发起方")
            replies += event in ("submit_ask_user", "reply_text")
        if event == "confirm_tool":
            grants.append((step["tool"], step["match"]))
        if event == "invalid_callback" and step["reason"] == "other_user":
            check(step["actor"] in users - {g["actor"]}, "错误用户模拟无效")
    check(replies == tools["ask_user"], "补参回复与挂起次数不符")
    for name in (BOOK, CANCEL):
        check(sum(t == name for t, _ in grants) == tools[name], "授权次数与执行次数不符")
    bindings = set()
    for change in e["delta"]:
        kind = TABLES[change["table"]]
        v = change["values"]
        if change["op"] == "insert":
            key = change["bind"]
            prefix = "$" + kind
            check(key == prefix + str(1 + sum(k.startswith(prefix) for k in bindings)), "绑定不连续")
            bindings.add(key)
            scope[key] = dict(v, user_id=g["actor"])
        else:
            key = change["key"]
            check(key in scope and key in g[kind + "s"], f"更新对象未预置 {key}")
            scope[key].update(v)
        order = key if kind == "order" else scope[key]["order_no"]
        check(scope[order]["user_id"] == g["actor"], "预期写入他人订单")
        if kind == "booking":
            expected = ((BOOK, {k: v[k] for k in ("order_no", "booking_type", "amount", "item_title_contains")})
                        if change["op"] == "insert" else (CANCEL, {"booking_no": key}))
            check(expected in grants, "预订或取消未匹配授权")
            grants.remove(expected)
    if grants:
        fault = fixtures["faults"].get(g.get("fault"), {})
        check(fault.get("target", "").startswith("BookingProviderGateway."), "存在未对应业务结果的授权")
    selected = [r["order_no"] for r in scope.values() if r.get("selected")]
    check(len(selected) == len(set(selected)), "同一申请最终选中多个方案")
    check(all(r["review_status"] == "PASSED" for r in scope.values() if r.get("selected")), "选中未通过方案")
    check(set(re.findall(r"\$[a-z]+\d+", json.dumps(c))) <= bindings, "未定义的动态编号")
    for k, ids in e["checks"].get("board_bookings", {}).items():
        check(all(scope[n]["order_no"] == k and scope[n]["status"] == "CONFIRMED" for n in ids),
              "预期黑板含错误预订")
    for field in ("active_after_steps", "selected_after_steps", "include_after_steps"):
        check(all(0 < int(n) <= len(steps) for n in e["checks"].get(field, {})), "检查点越界")


def main():
    fixtures, rubric, schema = map(read, ("fixtures.json", "rubric.json", "case.schema.json"))
    users, rows = index_seeds(fixtures)
    check(sum(rubric["weights"].values()) == 100, "评分权重有误")
    check(all(set(dims) <= rubric["weights"].keys() for dims in rubric["profiles"].values()), "维度引用无效")
    counts, questions, scenarios = Counter(), {}, set()
    path = ROOT / "cases.jsonl"
    expected = ((f"L{i}", f"AB-L{i}-{n:03}") for i, size in enumerate(SIZES, 1)
                for n in range(1, size + 1))
    for lineno, line in enumerate(path.read_text(encoding="utf-8").splitlines(), 1):
        try:
            c = json.loads(line, object_pairs_hook=unique)
            check(set(c) == set(schema["required"]), "顶层字段不匹配")
            level = c["level"]
            check((level, c["case_id"]) == next(expected, None), "用例类别或编号错误")
            check(c["split"] in ("dev", "holdout") and not (c["smoke"] and c["split"] != "dev"), "分组错误")
            question = next(s["text"] for s in c["steps"] if s["event"] == "message")
            check(questions.setdefault(question, c["split"]) == c["split"], "首条消息跨集合重复")
            key = json.dumps([c["setup"], c["steps"]], sort_keys=True)
            check(key not in scenarios, "输入与初始状态完全重复")
            scenarios.add(key)
            validate_case(c, fixtures, rubric, users, rows)
            counts[level, c["split"]] += 1
            counts[level, "smoke"] += int(c["smoke"])
        except (ValueError, KeyError, TypeError, StopIteration) as exc:
            raise SystemExit(f"{path.name}:{lineno} {exc}") from exc
    for i, size in enumerate(SIZES, 1):
        level = f"L{i}"
        check([counts[level, k] for k in ("dev", "holdout", "smoke")] == [size * 4 // 5, size // 5, 4], level)
    check(len(scenarios) == sum(SIZES), "用例总数错误")
    print(f"OK {len(scenarios)} cases | dev 208 (smoke 32) | holdout 52 | data only")


if __name__ == "__main__":
    main()
