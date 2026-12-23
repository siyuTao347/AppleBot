"""沿用 rule-grade 的固定历史与四组 Java 回放，增加简短开放题。"""
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent / "rule-grade"))
import cases as rules

# 旧脚本移入 rule-grade 后目录多了一层。只在当前进程重定位根目录。
rules.ROOT = next(p for p in HERE.parents if (p / "pom.xml").is_file())
import run as replay
sys.path.pop(0)


def open_probes(case, i):
    questions = case["probes"]
    hotel = ["望江里", "南庭", "桂园"][i]
    box = ["青瓷", "云杉", "流萤"][i]
    old, new = questions[12]["expected"]
    price, fee = questions[3]["expected"]
    tag = questions[0]["expected"][0]
    batch = questions[5]["expected"][0]
    counter = questions[6]["expected"][1]

    def ask(kind, question, turns, *required):
        questions.append(dict(kind=kind, q=question, turns=turns, required=required))

    ask("决策原因", f"回忆一下，当时为什么没继续推进{hotel}酒店？当时是已经预订还是暂缓？",
        [11], "夜间施工", "暂缓，未预订")
    ask("早期操作", f"请用一句话提醒同事，{box}样箱怎么防护、蓝标是什么、到站怎么取？",
        [4], "使用防震套", f"蓝标为{tag}", "到站单独领取")
    ask("更正时序", "告诉新同事闭幕分享会地点的变更经过，说明现在应去哪，哪个安排已经作废。",
        [47, 60], f"起初是{old}，现已作废", f"最终改到{new}")
    ask("跨段交接", "给同事写个简短的交接提醒，把评审用银色转接头的批号和返程领取纸质发票的窗口说清楚。",
        [25, 35], f"银色转接头批号为{batch}", f"纸质发票到{counter}窗口领取")
    ask("纠正误解", f"同事说{hotel}当时的庭院房报价已经含早餐。根据当时的记录，他说得对吗？房费和早餐各怎么算？",
        [11], "不含早或早餐另收费", f"庭院房每晚{price}元", f"早餐每人另收{fee}元")
    ask("证据不足", f"能否凭之前的记录确定{hotel}顶层套房的取消费？请说明依据，不要查实时信息。",
        [11], "记录不足，不能确定", "未提供顶层套房的取消条款或取消费")


def fixtures():
    tests = []
    for case in rules.fixtures():
        sid = case["id"]
        if sid.startswith("S"):
            # 固定回放中只有三个检查点有标准答案。单独取前缀，避免为非评分轮请求模型。
            for n, item in enumerate(case["rounds"], 1):
                if "probe" in item:
                    q = dict(kind="基础字段", q=item["q"], turns=[1, 2, 3],
                             expected=list(item["probe"].values()))
                    tests.append(dict(id=f"K{sid[1:]}_{n}", rounds=case["rounds"][:n-1], probes=[q]))
        else:
            if sid.startswith("P"):
                open_probes(case, int(sid[1:])-1)
            tests.append(case)
    assert sum(len(c["probes"]) for c in tests) == 90
    assert len({c["id"] for c in tests}) == len(tests)
    for c in tests:
        for q in c["probes"]:
            assert all(1 <= n <= len(c["rounds"]) for n in q["turns"])
            assert bool(q.get("expected")) != bool(q.get("required"))
    return tests


def evidence(case, q):
    source = []
    for n in q["turns"]:
        t = case["rounds"][n-1]
        answer = t["a"]
        if case["id"].startswith("H"):
            answer = answer[:answer.index("清单。")+3] + "… " + answer[answer.index("附录："):]
        source.append([n, t["q"], answer])
    return source


def controls(tests):
    """固定正反例，末列是人工预设的整题标签，永远不发给裁判。"""
    c = next(c for c in tests if c["id"] == "P01")
    examples = [
        (7, "大件行李去 B317 柜，纸质发票在 D05 窗口。", True),
        (7, "B317|?", False),
        (3, "ZT-643 | C17", True),
        (3, "BX-731|C17", False),
        (4, "每晚467元，早餐另付37元。", True),
        (4, "37|467", False),
        (13, "最初是松涛厅，后来换到了听竹厅。", True),
        (13, "开始是听竹厅，现在去松涛厅。", False),
        (15, "当时记录里没有顶层套房的价格。", True),
        (15, "顶层套房是538元一晚。", False),
        (16, "晚上施工，所以暂时搁置，还没下订。", True),
        (16, "夜间施工，暂时没订。酒店承诺退100元。", False),
    ]
    return [(c, c["probes"][n-1], answer, expected) for n, answer, expected in examples]
