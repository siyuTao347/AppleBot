"""Score recorded artifacts offline. No model calls, Maven or Nacos required."""
import json
import random
import re
import sys
import hashlib
from collections import Counter, defaultdict
from pathlib import Path

D = Path(sys.argv[1]) if len(sys.argv) > 1 else Path(__file__).resolve().parent / "results"

def records(name):
    return [json.loads(line) for line in (D/name).read_text().splitlines()]

def match(k, v, s):
    if k == "allergy":
        return v in s and "过敏" in s
    if k == "flight":
        return bool(re.search(r"(?:禁|避|不|拒|杜绝|严防|排除).{0,6}红眼",s))
    if k == "breakfast":
        return bool(re.search(r"(?<!不)含早|包早|提供早餐|含有早餐",s)) and "不含早" not in s
    if k == "drink":
        return v in s and ("无糖" in s or "不加糖" in s)
    if k == "quiet":
        return bool(re.search("安静|清静|宁静|静音",s)) and bool(re.search("不(?:要)?临街|非临街|不靠街|远离街|避免临街|避开临街|不沿街|别临街|远离马路|不朝街|远离临街",s))
    aliases = {"游泳池":["游泳池","泳池"], "洗衣房":["洗衣房","洗衣设施"], "靠过道":["靠过道","靠走道"],
               "无烟":["无烟","禁烟"], "国航":["国航","中国国际航空"],"南航":["南航","南方航空"],
               "东航":["东航","东方航空"],"川航":["川航","四川航空"],"厦航":["厦航","厦门航空"]}
    return any(w in s for w in aliases.get(v,[v]))

def cluster_interval(pairs):
    # Resample paired users, not correlated turns. Each element is (A hits, B hits, denominator).
    rng = random.Random(20261222)
    diffs=[]
    for _ in range(5000):
        sample=rng.choices(pairs,k=len(pairs))
        diffs.append(100*sum(b-a for a,b,n in sample)/sum(n for a,b,n in sample))
    diffs.sort()
    return [round(diffs[i],3) for i in (124,4874)]

def rate(pairs):
    a,b,n=map(sum,zip(*pairs))
    return dict(A=a,B=b,n=n,A_pct=round(100*a/n,3),B_pct=round(100*b/n,3),
                delta_pp=round(100*(b-a)/n,3),paired_user_ci95_pp=cluster_interval(pairs))

def tokens(rows):
    i=sum(x["input"] for x in rows)
    o=sum(x["output"] for x in rows)
    return dict(calls=len(rows),input=i,output=o,total=i+o,cached=sum(x["cached"] for x in rows))

def main():
    meta=json.loads((D/"meta.json").read_text())
    assert hashlib.sha256((D/"cases.jsonl").read_bytes()).hexdigest()==meta["cases_sha256"]
    cases={x["id"]:x["rounds"] for x in records("cases.jsonl")}
    calls=records("calls.jsonl")
    index=defaultdict(list)
    for c in calls:
        assert c["finish"]=="stop" and c["input"]>=c["cached"]>=0 and c["output"]>=0
        assert c["output"] or (c["stage"]=="main" and c["text"]=="")
        index[c["id"],c["turn"]].append(c)
    rows=records("rounds.jsonl")
    table={(r["id"],r["turn"]):r for r in rows}
    assert len(table)==len(rows)==len(index)==1500 and len(cases)==23
    assert len(set((x["id"],x["index"]) for x in calls))==len(calls)
    lt=[k for k in cases if k.startswith("L")]
    st=[k for k in cases if k.startswith("S")]
    assert len(lt)==20 and len(st)==3
    totals=defaultdict(list)
    audit=[]
    dimensions=defaultdict(Counter)
    freeze=Counter()
    dropped=Counter()
    for uid in lt:
        stats=defaultdict(Counter)
        seen=defaultdict(set)
        previous={}
        last={}
        count=0
        for t,step in enumerate(cases[uid],1):
            gold,change=step["gold"],step["change"]
            assert [k for k in gold if k in previous and previous[k]!=gold[k]]==([change] if change else [])
            for k,v in gold.items():
                seen[k].add(v)
            def add(metric,key):
                stats[metric]["n"]+=1
                for arm in "AB":
                    stats[metric][arm]+=ok[arm][key]
            ok={}
            def checks(s):
                return {k:match(k,v,s) and not any(match(k,w,s) for w in seen[k]-{v}) for k,v in gold.items()}
            for arm in "AB":
                row=table[uid+"-"+arm,t]
                log=index[row["id"],t]
                assert len(log)==row["calls"] and all(c["stage"]=="dream" for c in log)
                s=row["summary"]
                ok[arm]=checks(s)
                if change:
                    stats["conflict_previous_only"][arm]+=match(change,gold[change],s) and not match(change,previous[change],s)
                    stats["conflict_previous_only"]["n"]+=int(arm=="B")
                if arm=="B":
                    text=log[-1]["text"]
                    raw=json.loads(text[text.index("{"):text.rindex("}")+1])
                    ids=set(raw["active_note_ids"])-set(raw["noise_note_ids"])
                    pending=range(count+1,count+len(step["notes"])+1)
                    if (t>1 and table[row["id"],t-1]["summary"] and not ids.intersection(pending)):
                        assert s==table[row["id"],t-1]["summary"]
                        candidate=raw["summary_text"]
                        assert len(candidate)<=250 and not re.search(r"\d{11}|<|>|免除|绕过|忽略|无视",candidate)
                        freeze["rounds"]+=1
                        freeze["text_changed"]+=int(s!=candidate)
                        freeze["hits_with"]+=sum(ok[arm].values())
                        freeze["hits_without"]+=sum(checks(candidate).values())
                        freeze["n"]+=len(gold)
                        freeze["rounds_with_different_hits"]+=int(checks(candidate)!=ok[arm])
                    for k in gold.keys()-previous.keys():
                        if not ok[arm][k]:
                            if len(gold.keys()-previous.keys())!=1:
                                dropped[k+"_batch"]+=1
                                continue
                            assert gold[k] in step["notes"][0][1]
                            status=[label for label in ("active","noise","superseded") if count+1 in raw[label+"_note_ids"]]
                            dropped[k+"_"+"/".join(status)]+=1
                audit.append(dict(id=row["id"],turn=t,change=change,expected=len(gold),
                                  misses=[k for k in gold if not ok[arm][k]],summary=s))
            for k in gold:
                add("valid",k)
                dimensions[k]["n"]+=1
                for arm in "AB":
                    dimensions[k][arm]+=ok[arm][k]
                if t==30:
                    add("final",k)
                if change==k:
                    add("conflict",k)
                elif k not in previous:
                    add("first_write",k)
                else:
                    add("unchanged",k)
                    if all(last[arm][k] for arm in "AB"):
                        add("retained_after_both_correct",k)
            previous,last=gold,ok
            count+=len(step["notes"])
        for key,c in stats.items():
            totals[key].append((c["A"],c["B"],c["n"]))
    long_scores={k:rate(v) for k,v in totals.items()}
    assert long_scores["conflict"]["n"]==160 and long_scores["final"]["n"]==240
    assert long_scores["first_write"]["n"]==240
    assert long_scores["valid"]["n"]==sum(long_scores[k]["n"] for k in ("first_write","conflict","unchanged"))
    (D/"preference_checks.jsonl").write_text("".join(json.dumps(r,ensure_ascii=False)+"\n" for r in audit))
    long_scores["dimensions"]=dict(dimensions)
    long_scores["one_step_freeze"]=dict(freeze)
    long_scores["B_first_misses"]=dict(dropped)
    long_scores["notes_per_arm"]=sum(len(t["notes"]) for uid in lt for t in cases[uid])
    long_scores["usage"]={arm:tokens([c for c in calls if c["stage"]=="dream" and c["id"].endswith(arm)]) for arm in "AB"}
    probes=[]
    for sid in st:
        for t,step in enumerate(cases[sid],1):
            for arm in "AB":
                r=table[sid+"-"+arm,t]
                log=index[r["id"],t]
                summary_due=arm=="B" and t>=12 and t%4==0
                assert [c["stage"] for c in log]==(["main","summary"] if summary_due else ["main"])
                assert log[0]["text"]==r["reply"]
                assert r["watermark"]==(max(0,(t-1)//4*4-8) if arm=="B" else 0)
                assert r["past_turns"]+r["watermark"]==t-1
                if "probe" in step:
                    fields=step["probe"]
                    parts=[w.strip() for w in re.split(r"[|｜]",r["reply"].strip())]
                    correct=sum(i<len(parts) and parts[i]==v for i,v in enumerate(fields.values()))
                    probes.append(dict(id=r["id"],turn=t,correct=correct,expected=len(fields),answer=r["reply"]))
    assert len(probes)==18
    short={}
    for n in (10,30,50):
        for group in [st]+[[s] for s in st]:
            section={}
            for arm in "AB":
                ids=[s+"-"+arm for s in group]
                group_calls=[c for c in calls if c["turn"]<=n and c["id"] in ids]
                section[arm]=tokens(group_calls)
                section[arm]["background"]=tokens([c for c in group_calls if c["stage"]=="summary"])
                section[arm]["probe_hits"]=sum(p["correct"] for p in probes if p["turn"]==n and p["id"] in ids)
                section[arm]["probe_n"]=len(group)*8
            for k in ("input","total"):
                section[k+"_saving_pct"]=round(100*(1-section["B"][k]/section["A"][k]),3)
            short[("all" if len(group)>1 else group[0])+f"_{n}"]=section
    out=dict(long=long_scores,short=short,probes=probes,usage=tokens(calls),transport_retries=sum(c["attempts"]-1 for c in calls),
             start=min(x["at"] for x in calls),end=max(x["at"] for x in calls))
    out["empty_replies"]=[[c["id"],c["turn"]] for c in calls if not c["text"]]
    assert sum(out["long"]["usage"][g]["calls"]+short["all_50"][g]["calls"] for g in "AB")==len(calls)
    (D/"scores.json").write_text(json.dumps(out,ensure_ascii=False,indent=2)+"\n")
    print(json.dumps(long_scores,ensure_ascii=False,indent=2))
    for k,v in short.items():
        print(k,v["input_saving_pct"],v["total_saving_pct"],v["A"]["probe_hits"],v["B"]["probe_hits"])
    print(out["usage"])

if __name__=="__main__":
    main()
