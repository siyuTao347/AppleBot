"""python3 -B run.py [dry|live|replay] [临时缓存目录]。默认离线，不覆盖报告。"""
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
from collections import Counter
from pathlib import Path

import yaml
from cases import ROOT, archived, fixtures

HERE = Path(__file__).resolve().parent
JAVA = Path("src/main/java/com/example/AppleBot")


def key():
    if os.getenv("DASHSCOPE_API_KEY"):
        return os.environ["DASHSCOPE_API_KEY"]
    config = yaml.safe_load((ROOT/"src/main/resources/application.yaml").read_text())
    ns = config["spring"]["cloud"]["nacos"]["config"]["namespace"]
    snapshots = [f for f in (Path.home()/"nacos/config").rglob("AppleBot.yaml")
                 if ns in str(f) and f.stat().st_size]
    if len(snapshots) != 1:
        sys.exit("请通过 DASHSCOPE_API_KEY 提供项目密钥")
    return yaml.safe_load(snapshots[0].read_text())["agentscope"]["dashscope"]["api-key"]


def run(mode, directory, cases):
    if mode not in ("dry", "live", "replay"):
        sys.exit(__doc__)
    with tempfile.TemporaryDirectory(prefix="applebot-stm-") as tmp:
        work = Path(tmp)
        shutil.copy(ROOT/"pom.xml", work)
        shutil.copytree(ROOT/"src/main/java", work/"src/main/java")
        tests = work/"src/test/java"
        tests.mkdir(parents=True)
        shutil.copy(HERE/"SegmentMemoryTest.java", tests)
        for name in ("SessionSummaryService", "ConversationHistoryMiddleware"):
            src = archived(f"{JAVA}/conversation/{name}.java")
            (tests/f"Old{name}.java").write_text(src.replace(name, "Old"+name))
        master = yaml.safe_load(archived("doc/apple-prompts.yaml"))["apple"]["prompts"]["master"]
        (work/"master.txt").write_text(master)
        (work/"cases.json").write_text(json.dumps(cases, ensure_ascii=False))
        digest = hashlib.sha256()
        for f in sorted([work/"master.txt", work/"cases.json", *tests.glob("*.java"),
                         *(work/JAVA/"conversation").glob("*.java"), work/JAVA/"config/AgentGatewayConfig.java",
                         work/JAVA/"config/ConversationProperties.java", work/JAVA/"tools/HistoryRecallTools.java",
                         work/JAVA/"entity/record/ChatSummarySegment.java",
                         work/JAVA/"tools/middleware/travelHook/PromptInjectionGuardMiddleware.java",
                         work/JAVA/"tools/middleware/travelHook/SessionWorkStateMiddleware.java"]):
            digest.update(f.read_bytes())
        print("输入和关键源码 SHA256", digest.hexdigest(), flush=True)
        env = dict(os.environ, BENCH_DIR=str(directory), BENCH_MODE=mode)
        if mode == "live":
            env["DASHSCOPE_API_KEY"] = key()
        agent = Path.home()/".m2/repository/org/mockito/mockito-core/5.20.0/mockito-core-5.20.0.jar"
        proc = subprocess.run(["mvn","-o","-q","test","-Dtest=SegmentMemoryTest",
                               f"-DargLine=-Duser.home={work} -javaagent:{agent}"],
                              cwd=work, env=env, text=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
        if proc.returncode:
            if mode == "dry":
                print(proc.stdout[-6200:])
                sys.exit(proc.returncode)
            print("\n".join(line[:320] for line in proc.stdout.splitlines() if
                            "[ERROR]" in line or "Exception" in line or "Caused by" in line or
                            "SegmentMemoryTest.java:" in line)[:3500])
            sys.exit(proc.returncode)


def score(directory, cases):
    rows, calls = [], {}

    def read(name):
        return json.loads((directory/(name+".json")).read_text())

    def usage(name):
        if name not in calls:
            call = calls[name] = read(name)
            u = call["usage"]
            assert u["total_tokens"] == u["prompt_tokens"] + u["completion_tokens"]
            assert call["model"] == "qwen3.8-flash"
        return calls[name]

    for case in cases:
        sid = case["id"]
        for arm in "ABCD":
            for n, q in enumerate(case.get("probes", case["rounds"]), 1):
                key = f"{sid}-{arm}-ask-{n}"
                row = read(key)
                assert row["key"] == key and 0 <= row["steps"] <= 4
                requests = [usage(f"{key}-{i}") for i in range(row["steps"]+1)]
                if not row.get("capped"):
                    assert row["answer"] == (requests[-1]["message"].get("content") or "")
                expected = list(q.get("expected", q.get("probe", {}).values()))
                actual = [x.strip().replace("？", "?") for x in re.split("[|｜]", row["answer"].strip())]
                correct = sum(x == y for x, y in zip(expected, actual))
                targets = {101 + 7*((t-1)//4) for t in q.get("turns", []) if t <= len(case["rounds"])-8}
                rows.append(dict(**row, sid=sid, arm=arm, n=n, kind=q.get("kind"), expected=expected,
                                 correct=correct, exact=expected == actual, targets=targets, requests=requests))

    def total(group, stop):
        # 共享的分段索引在 C、D 各自的独立部署成本里均计一次。
        main = [r["requests"][0] for r in group]
        follow = [c for r in group for c in r["requests"][1:]]
        arm = group[0]["arm"]
        sums = [usage(f"{sid}-{'B' if arm == 'B' else 'C'}-sum-{t}")
                for sid in sorted({r["sid"] for r in group}) if arm != "A"
                for t in range(12, stop+1, 4)]
        all_calls = main + follow + sums
        def tokens(items, field="total_tokens"):
            return sum(c["usage"][field] for c in items)
        cached = sum(c["usage"]["prompt_tokens_details"]["cached_tokens"] for c in all_calls)
        print(stop, arm, len(main), len(follow), len(sums), tokens(main), tokens(follow), tokens(sums),
              tokens(all_calls, "prompt_tokens"), tokens(all_calls, "completion_tokens"), cached, tokens(all_calls),
              sum(r["correct"] for r in group), sum(len(r["expected"]) for r in group),
              sum(r["exact"] for r in group), sum(r.get("paged", False) for r in group),
              sum(bool(r.get("loaded")) for r in group), sum(not r["answer"].strip() for r in group))

    print("轮次 组 首答数 续答数 摘要数 首答Token 续答Token 摘要Token 输入 输出 缓存输入 总量 命中字段 总字段 全对题 翻页题 回查题 空答")
    for n in (10, 30, 50, 64, 24):
        for arm in "ABCD":
            total([r for r in rows if r["arm"] == arm and r["n"] <= n and
                   r["sid"].startswith({64:"P", 24:"H"}.get(n, "S"))], n)
    print("D 相对 C 每次首次推理的输入增量及次数", Counter(
        calls[k.replace("-C-", "-D-")]["usage"]["prompt_tokens"] - c["usage"]["prompt_tokens"]
        for k, c in calls.items() if "-C-ask-" in k and k.endswith("-0")))
    for prefix in "SPH":
        sample = [r for r in rows if r["sid"].startswith(prefix) and r["arm"] == "D"]
        print(prefix, "D 工具请求", Counter(t["function"]["name"] for r in sample for c in r["requests"]
                                        for t in c["message"].get("tool_calls", [])))
    for case in cases:
        sid = case["id"]
        print(sid, "ABCD 逐题命中", *("".join(str(int(r["exact"])) for r in rows
              if r["arm"] == a and r["sid"] == sid and r["expected"]) for a in "ABCD"))
    probes = [r for r in rows if r["kind"]]
    print("类别 题数 A B C D D翻页 D调原文 D载入全部来源段")
    for kind in dict.fromkeys(r["kind"] for r in probes):
        group = [r for r in probes if r["kind"] == kind]
        d = [r for r in group if r["arm"] == "D"]
        print(kind, len(d), *(sum(r["exact"] for r in group if r["arm"] == a) for a in "ABCD"),
              sum(r["paged"] for r in d), sum(bool(r["loaded"]) for r in d),
              sum(bool(r["targets"]) and r["targets"].issubset(r["loaded"]) for r in d))
    print("题号 类别 期望值 ABCD整题命中 D答案 D翻页 D实载段 D推理总Token")
    for d in probes:
        if d["arm"] != "D":
            continue
        paired = [r for r in probes if (r["sid"],r["n"]) == (d["sid"],d["n"])]
        assert [r["arm"] for r in paired] == list("ABCD")
        print(d["sid"],d["n"],d["kind"],"|".join(d["expected"]),
              "".join(str(int(r["exact"])) for r in paired), d["answer"].strip(), int(d["paged"]),
              d["loaded"], sum(c["usage"]["total_tokens"] for c in d["requests"]))
    print("收到用量的请求数",len(calls),"额外尝试",sum(c["attempt"]-1 for c in calls.values()),
          "触顶题数",sum(bool(r.get("capped")) for r in rows),
          "实际总Token",sum(c["usage"]["total_tokens"] for c in calls.values()))
    return rows, calls


if __name__ == "__main__":
    cases = fixtures()
    mode = sys.argv[1] if len(sys.argv) > 1 else "dry"
    if mode == "replay" and len(sys.argv) != 3:
        sys.exit("replay 需指定上一轮 live 保留的临时目录")
    with tempfile.TemporaryDirectory(prefix="applebot-usage-") as tmp:
        directory = Path(sys.argv[2]).resolve() if len(sys.argv) > 2 else Path(tmp)
        directory.mkdir(exist_ok=True, mode=0o700)
        run(mode, directory, cases)
        if mode != "dry":
            score(directory, cases)
        print(mode, "完成")
