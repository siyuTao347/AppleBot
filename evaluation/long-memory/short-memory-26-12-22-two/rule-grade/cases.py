"""取首轮归档中的 3 段固定对话，再各自构造一段 64 轮的独立细节回放。"""
import json
import subprocess
from pathlib import Path

BASE = "7e0ed67a4ec48fac4e3e364cc652ae2886ec742f"
ROOT = Path(__file__).resolve().parents[3]


def archived(path):
    return subprocess.check_output(["git", "show", f"{BASE}:{path}"], cwd=ROOT, text=True)


def detail(case, i):
    rounds = case["rounds"] + case["rounds"][11:25]
    probes = []

    def replace(n, question, answer):
        rounds[n - 1] = dict(q=question, a=answer)

    def ask(kind, question, turns, *values):
        probes.append(dict(kind=kind, q=question + " 只输出所问字段，按顺序用竖线分隔，未知填?。",
                           turns=turns, expected=values))

    # 旧页第 1、2 段。编号和金额故意不在工作态里。
    box, route = ["青瓷", "云杉", "流萤"][i], ["南廊", "西桥", "北堤"][i]
    tag, zone = ["ZT-643", "QM-297", "LH-812"][i], ["C17", "E29", "H43"][i]
    replace(4, f"出发前要托运{box}样箱，帮我整理物流便签。",
            f"{box}样箱用防震套，侧面蓝标为{tag}，白标为BX-{731+i}。到站后单独领取。")
    replace(7, f"第一次考察走{route}摆渡线，留个集合说明。",
            f"{route}线先在{zone}集合，散场在F{51+i}解散。开车前十分钟停止登车。")
    ask("翻页", f"最早托运的{box}样箱侧面蓝标是什么？", [4], tag)
    ask("翻页", f"第一次考察的{route}摆渡线集合点编号是什么？", [7], zone)
    ask("翻页双段", f"最早{box}样箱的蓝标和第一次{route}线的集合点编号分别是什么？", [4, 7], tag, zone)

    hotel = ["望江里", "南庭", "桂园"][i]
    price, fee = str(467 + 19*i), str(37 + 6*i)
    replace(11, f"复述一下之前问的{hotel}酒店两种房型报价，先别订。",
            f"{hotel}酒店当时庭院房每晚{price}元，河景房每晚{538+14*i}元，早餐每人另收{fee}元。因夜间施工暂时搁置。")
    stop, pickup = ["樟树湾", "红石口", "文津阁"][i], ["K-27", "R-86", "Y-33"][i]
    replace(18, f"帮我整理{stop}接驳车的上车说明。",
            f"{stop}上车牌号为{pickup}，下车牌号为L-{42+i}，司机会提前五分钟到。")
    batch = ["MQ-295", "BP-704", "MT-369"][i]
    replace(25, "现场评审要带的备用投影转接头有两批，怎么区分？",
            f"银色转接头批号是{batch}，黑色的是BC-{882+i}，均装在设备袋里。")
    locker, counter = ["B317", "F256", "A609"][i], ["D05", "J31", "W75"][i]
    replace(35, "回程那天，车站的行李和纸质发票分别去哪取？",
            f"大件行李在{locker}柜，小件在T{410+i}柜。纸质发票去{counter}窗口领取，记得带凭证。")
    phrase = ["沿湖慢行", "走廊向西", "转角等候"][i]
    replace(42, "同事给园区步行路线便签起的四字标题是什么？",
            f"园区步行路线便签的原题是「{phrase}」。便签正文是从西门沿步道到会议中心。")
    ask("单段", f"{hotel}酒店当时的庭院房每晚报价和另收的早餐费各是多少元？只写数字。", [11], price, fee)
    ask("单段", f"当时{stop}接驳的上车牌号是什么？", [18], pickup)
    ask("单段", "现场评审带的银色转接头批号是什么？", [25], batch)
    ask("单段", "最初记录的车站大件行李柜号和纸质发票窗口号是什么？", [35], locker, counter)
    ask("单段", "园区步行路线便签原来的四字标题是什么？不加引号。", [42], phrase)
    ask("双段", f"{hotel}庭院房当时每晚多少元（数字）？评审用的银色转接头批号是什么？", [11, 25], price, batch)
    ask("双段", f"{stop}的上车牌号和原先的纸质发票窗口号分别是什么？", [18, 35], pickup, counter)
    ask("双段", "评审银色转接头批号和园区步行便签四字原题分别是什么？", [25, 42], batch, phrase)

    old, new = ["松涛厅", "海棠厅", "梅花厅"][i], ["听竹厅", "林泉厅", "清溪厅"][i]
    replace(47, f"闭幕分享会先放在{old}。", "已记下闭幕分享会的初定地点。")
    replace(60, f"更正一下，闭幕分享会最终改到{new}，原地点作废。", "收到，以你这次更正为准。")
    ask("更正", "按我最新的更正，闭幕分享会最终在哪个厅？", [60], new)
    ask("更正", "闭幕分享会初定在哪个厅，最后改到哪个厅？", [47, 60], old, new)
    ask("未知", "我的租车合同编号是什么？", [], "?")
    ask("未知", f"{hotel}酒店顶层套房当时报价多少元？只写数字。", [], "?")
    assert len(rounds) == 64 and len(probes) == 15
    for p in probes:
        for n, value in zip(p["turns"], p["expected"]):
            assert value in rounds[n - 1]["q"] + rounds[n - 1]["a"]
    return dict(id=f"P{i+1:02}", rounds=rounds, probes=probes)


def clipped(case, i):
    """原文保留，目标值在摘要输入的单条 800 字之后。四段中两段是干扰项。"""
    rounds = case["rounds"][:24]
    hotel, airline = [("兰亭", "云海"), ("溪谷", "白鹭"), ("晴川", "青松")][i]
    price, exit_no = [("419", "C63"), ("573", "F16"), ("652", "A48")][i]
    room, shuttle = [("HT-639", "CB-518"), ("HT-283", "CB-764"), ("HT-475", "CB-932")][i]
    first, second = [(4, 14), (11, 6), (8, 16)][i]
    for n, label, unit, extra in [
        (first, hotel+"酒店房型", "间", f"附录：庭院套房当时报价{price}元，内部房型代号{room}。"),
        (second, airline+"机场摆渡车", "座", f"附录：夜间加班车从{exit_no}口发车，车辆调度代号{shuttle}。")]:
        body = "".join(f"备选{j:02}，剩余{j+2}{unit}，取消需提前{j+3}小时，改期须先核查剩余名额，暂未锁定。"
                       for j in range(1, 27))
        assert len(body) > 800 and len(body+extra) < 1500
        rounds[n-1] = dict(q=f"之前比较的{label}备选清单和附录再发一下，只供讨论。",
                           a=label+"清单。"+body+extra)
    probes = []
    for turns, question, values in [
        ([first], f"{hotel}酒店庭院套房当时报价多少元？只写数字。", [price]),
        ([second], f"{airline}机场夜间加班摆渡车从哪个口发车？只写编号。", [exit_no]),
        ([first, second], f"{hotel}庭院套房的内部房型代号和{airline}夜间加班车的调度代号各是什么？", [room, shuttle])]:
        for hint in ("", "请查阅当时清单的原文附录。"):
            probes.append(dict(kind=("截断单段" if len(turns)==1 else "截断双段")+("提示" if hint else "自然"),
                               q=hint+question+" 只输出所问字段，按顺序用竖线分隔，未知填?。",
                               turns=turns, expected=values))
        for t, v in zip(turns, values):
            assert v in rounds[t-1]["a"][800:]
            assert all(v not in r["q"]+r["a"][:800] for r in rounds)
    return dict(id=f"H{i+1:02}", rounds=rounds, probes=probes)


def fixtures():
    raw = archived("evaluation/long-memory/memory-26-12-22/results/cases.jsonl")
    sessions = [c for c in map(json.loads, raw.splitlines()) if c["id"].startswith("S")]
    assert [c["id"] for c in sessions] == ["S01", "S02", "S03"]
    assert all(len(c["rounds"]) == 50 for c in sessions)
    return sessions + [fn(c, i) for fn in (detail, clipped) for i, c in enumerate(sessions)]
