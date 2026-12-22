"""python3 -B evaluation/long-memory/run.py dry|live|replay [output-directory]"""
import hashlib, json, os, shutil, subprocess, sys, tempfile
from pathlib import Path
import yaml
from cases import fixtures

here=Path(__file__).resolve().parent
root=here.parents[1]
java=Path("src/main/java/com/example/AppleBot")
baseline="9d88116"
def encode(rows):
    return "".join(json.dumps(row,ensure_ascii=False)+"\n" for row in rows)

def key():
    if os.getenv("DASHSCOPE_API_KEY"):
        return os.environ["DASHSCOPE_API_KEY"]
    ns=yaml.safe_load((root/"src/main/resources/application.yaml").read_text())["spring"]["cloud"]["nacos"]["config"]["namespace"]
    snapshots=[f for f in (Path.home()/"nacos/config").rglob("AppleBot.yaml") if ns in str(f) and f.stat().st_size]
    if len(snapshots)!=1:
        sys.exit("Set DASHSCOPE_API_KEY for this project.")
    return yaml.safe_load(snapshots[0].read_text())["agentscope"]["dashscope"]["api-key"]

def run(mode,d):
    assert mode in ("dry","live","replay")
    cases=fixtures()
    assert len(cases)==23 and all(len(x["rounds"])==(30 if x["id"][0]=="L" else 50) for x in cases)
    assert sum(bool(s.get("change")) for c in cases for s in c["rounds"])==160
    master=yaml.safe_load((root/"doc/apple-prompts.yaml").read_text())["apple"]["prompts"]["master"]
    for name,text in [("cases.jsonl",encode(cases)),("master.txt",master)]:
        path=d/name
        if mode=="replay" or path.exists():
            assert path.read_text()==text, "Input changed: "+name
        else:
            path.write_text(text)
    with tempfile.TemporaryDirectory(prefix="applebot-memory-") as temp:
        temp=Path(temp)
        shutil.copy(root/"pom.xml",temp)
        shutil.copytree(root/"src/main/java",temp/"src/main/java")
        test=temp/"src/test/java"
        test.mkdir(parents=True)
        shutil.copy(here/"MemoryReplayTest.java",test)
        for name in ("MemoryDreamingService","DreamPromptBuilder"):
            old=subprocess.check_output(["git","show",f"{baseline}:{java}/memory/{name}.java"],cwd=root,text=True)
            old=old.replace("MemoryDreamingService","OldMemoryDreamingService").replace("DreamPromptBuilder","OldDreamPromptBuilder")
            (test/("Old"+name+".java")).write_text(old)
        hashes={str(f.relative_to(temp)):hashlib.sha256(f.read_bytes()).hexdigest() for f in
                [test/"MemoryReplayTest.java", *test.glob("Old*.java"),*(temp/java/"memory").glob("*.java"),
                 *(temp/java/"conversation").glob("*.java"),temp/java/"config/AgentGatewayConfig.java",
                 temp/java/"config/ConversationProperties.java",temp/java/"config/AppleMemoryProperties.java",
                 temp/java/"tools/middleware/travelHook/SessionWorkStateMiddleware.java",
                 temp/java/"tools/middleware/travelHook/PromptInjectionGuardMiddleware.java"]}
        meta=dict(model="qwen3.8-flash",temperature=0,enable_thinking=False,baseline=baseline,
                  cases_sha256=hashlib.sha256((d/"cases.jsonl").read_bytes()).hexdigest(),source_sha256=hashes)
        meta_path=d/"meta.json"
        if meta_path.exists():
            assert meta==json.loads(meta_path.read_text()), "Sources changed. Use a fresh directory."
        else:
            meta_path.write_text(json.dumps(meta,indent=2)+"\n")
        env=dict(os.environ,REPLAY_DIR=str(d),REPLAY_MODE=mode)
        if mode=="live":
            env["DASHSCOPE_API_KEY"]=key()
        agent=Path.home()/".m2/repository/org/mockito/mockito-core/5.20.0/mockito-core-5.20.0.jar"
        result=subprocess.run(["mvn","-o","-q","test","-Dtest=MemoryReplayTest",
            f"-DargLine=-Duser.home={temp} -javaagent:{agent}"],cwd=temp,env=env,
            stdout=subprocess.PIPE,stderr=subprocess.STDOUT,text=True)
        if result.returncode:
            print("\n".join(s[:400] for s in result.stdout.splitlines() if "[ERROR]" in s or "Exception" in s or "Caused by" in s)[:2600])
            sys.exit(result.returncode)
    print(mode,"complete:",sum(1 for _ in open(d/"rounds.jsonl")),"turns")

if __name__=="__main__":
    mode=sys.argv[1] if len(sys.argv)>1 else "dry"
    if mode=="dry":
        with tempfile.TemporaryDirectory() as d:
            run(mode,Path(d))
    else:
        out=Path(sys.argv[2]).resolve() if len(sys.argv)>2 else here/"results"
        out.mkdir(exist_ok=True)
        run(mode,out)
