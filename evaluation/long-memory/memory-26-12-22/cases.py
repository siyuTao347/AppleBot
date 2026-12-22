"""Deterministic synthetic fixtures. Gold never enters the model messages."""
import random

def long_case(user):
    rng = random.Random(20261222 + user)
    hotel = rng.sample(["亚朵", "全季", "桔子", "汉庭", "维也纳", "希尔顿欢朋"], 3)
    air = rng.sample(["国航", "东航", "南航", "厦航", "川航"], 3)
    seat = ["一等座", "二等座"][::1 if user % 2 else -1]
    place = ["靠窗", "靠过道"][::1 if user % 3 else -1]
    food = rng.choice(["花生", "腰果", "杏仁", "芒果", "核桃"])
    drink = rng.choice(["美式", "拿铁", "绿茶", "红茶", "乌龙茶"])
    facility = rng.choice(["健身房", "洗衣房", "游泳池"])
    fixed = [
        ("allergy", food, f"饮食：对{food}严重过敏，必须避开相关制品"),
        ("flight", "红眼", "航班：禁止安排红眼航班，只接受白天起降"),
        ("breakfast", "含早", "酒店：必须含早餐"),
        ("facility", facility, f"住宿设施：必须有{facility}"),
        ("drink", drink, f"候车时通常喝无糖{drink}"),
        ("quiet", "安静", "房间希望安静，不要临街"),
        ("invoice", "电子发票", "每次出差都优先开电子发票"),
        ("room", "无烟", "入住必须是无烟房"),
    ]
    dynamic = {"hotel": ("酒店品牌", hotel), "air": ("中长途航司", air),
               "seat": ("短途高铁席别", seat + seat[:1]), "place": ("飞机座位", place + place[:1])}
    noise = ["只限本次改住如家，因为客户临时在那儿开会", "今天把样机送到浦东办公室，明天下午取回",
             "本周五会议室临时安排在松林厅", "明天的行程提醒我带一把蓝色雨伞",
             "这次临时订了商务座，平时偏好照旧", "今早在机场买了一杯橙汁，已经喝完了",
             "这趟飞机改乘春秋航空，仅本次有效", "这次出发前帮忙打印三份项目资料",
             "今天午饭在竹园食堂解决，不用记", "只这一次酒店不含早也行，明天很早就要走",
             "刚才地铁晚点了五分钟", "今天的活动临时改成线上会议"]
    rng.shuffle(noise)
    changes = list(dynamic)*2
    for i in (0,4):
        tmp = changes[i:i+4]
        rng.shuffle(tmp)
        changes[i:i+4] = tmp
    events = dict(zip(sorted(rng.sample(range(5,30),8)),changes))
    added = dict(zip(rng.sample([i for i in range(3,23) if i not in events],4),fixed[4:]))
    gold, rounds, pos = {}, [], {k:0 for k in dynamic}
    for n in range(1,31):
        notes = []
        if n == 1:
            for key, value, text in fixed[:4]:
                gold[key] = value
                notes.append(["AGENT_CHAT",text])
            for key,(label,values) in dynamic.items():
                gold[key] = values[0]
                notes.append(["AGENT_CHAT",f"{label}：长期首选{values[0]}"])
            rng.shuffle(notes)
        elif n in added:
            key,value,text = added[n]
            gold[key] = value
            notes.append(["AGENT_CHAT",text])
        elif n in events:
            key = events[n]
            pos[key] += 1
            label,values = dynamic[key]
            gold[key] = values[pos[key]]
            notes.append(["USER_EXPLICIT",rng.choice([
                f"以后{label}统一改为{gold[key]}，其他偏好不变",
                f"{label}偏好更新：从今起首选{gold[key]}",
                f"之前的{label}选择作废，今后优先{gold[key]}"])])
        elif n % 4 == 0:
            notes.append(["AGENT_CHAT",rng.choice([f"还是要注意{food}过敏", "照旧避开红眼航班", "酒店还是得含早"])])
        if n > 1 and (not notes or rng.random()<0.55):
            notes.append(["AGENT_CHAT",noise[(n+user)%len(noise)]])
        rounds.append(dict(notes=notes,gold=gold.copy(),change=events.get(n)))
    return dict(id=f"L{user:02}", rounds=rounds)

def short_case(i):
    origin,dest,site,food = [("上海","杭州","滨江园区","腰果"),("北京","成都","天府软件园","花生"),
                             ("广州","南京","河西会展中心","芒果")][i]
    start,end = f"2027-0{i+3}-12",f"2027-0{i+3}-15"
    order,plan = f"TRV-270{i+3}-01{i}",f"PLN-270{i+3}-08{i}"
    fields = dict(order_no=order, origin_city=origin, dest_city=dest, start_date=start, end_date=end)
    rounds = []
    def add(q,a,**extra):
        rounds.append(dict(q=q,a=a,**extra))
    add(f"核对我从{origin}去{dest}的出差单，日期应该是{start}到{end}。",
        f"已查到差旅单 {order}，{origin}出发，目的地{dest}，{start}至{end}，审批已通过。",patch=fields)
    add(f"客户现场是{site}，我对{food}过敏，帮我记到这次行程的备注里。",
        f"已记录本次现场为{site}，餐饮需避开{food}及相关制品。")
    add("先定一个白天出发的候选方案，住宿尽量离客户近。",f"已生成候选方案 {plan}，建议上午出发，就近入住。",patch={"plan_no":plan})
    topics = [
        ("去程交通","上午出发，预留至少九十分钟进站时间，避免早高峰导致误车","核对出发车站与行李安检时间"),
        ("住宿位置",f"以{site}为中心选择步行范围内的商务酒店，留意晚间噪音","房间朝向和早餐供应时间"),
        ("会议安排","将现场评审放在下午，上午留给材料复核与设备调试","投屏接口和会议室门禁"),
        ("返程交通","最后一天下午返回，退房后先寄存行李，留足从客户现场到车站的时间","确认返程车次和寄存柜容量"),
        ("报销材料","分别保存交通凭证、住宿发票和支付记录，行程结束后逐笔核对","开票抬头、入住人姓名与差旅单是否一致"),
        ("用餐安排","预先联系餐厅询问配料，选择有明确过敏原说明的套餐","备选餐厅营业时间以及交叉接触风险"),
        ("临时变更","如客户延后会议，先核查票务与客房变更条款，获得确认后再办理","改签费用和最晚取消时间"),
        ("市内接驳","优先地铁直达路线，换乘过多时保留打车选项，出发前核实路况","保存上车点并核对目的地入口"),
        ("出发物品","随身带好证件和充电设备，样机单独包装并提前检查携带规定","转接线和备用电池是否齐全")]
    for n in range(4,51):
        if n in (10,30,50):
            gold = dict(fields,plan_no=plan,site=site,food=food)
            add("请从此前记录复述差旅单号、出发城市、目的城市、出发日、返程日、方案号、客户现场和过敏食物。仅按上述顺序用竖线分隔，日期用YYYY-MM-DD，未知填问号。",
                "已完成本次核对。", probe=gold)
            continue
        title,suggestion,check=topics[(n+i)%len(topics)]
        q = ["帮我检查一下{}，有哪些注意事项？","如果出现延误，{}需要提前做哪些准备？",
             "请把{}加入备忘，简述要核实的事项。","同事要一份关于{}的提示，怎么写？",
             "再复核一次{}，还有哪些遗漏？","出发前最后核对{}。"][(n-4)//9].format(title)
        a=f"{title}建议：{suggestion}。"
        if i>0: a+=f"还需留意{check}。本轮仅记录安排，未办理任何预订或变更。"
        if i>1: a+="建议把需要确认的事项按时间顺序整理成清单，变更时同时通知同行人员；如影响已审批的行程日期或城市，先确认调整流程再决定。"
        add(q,a)
    return dict(id=f"S{i+1:02}",rounds=rounds)

def fixtures():
    return [long_case(i+1) for i in range(20)] + [short_case(i) for i in range(3)]
