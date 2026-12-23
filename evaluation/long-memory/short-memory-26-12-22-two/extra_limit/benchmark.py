"""Run outside the tracked Maven target. Only live mode contacts the model provider."""
import hashlib
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[3]
mode = sys.argv[1] if len(sys.argv) > 1 else "offline"
if mode not in ("offline", "live", "replay"):
    raise SystemExit("python3 -B benchmark.py [offline [rounds>=60]|live [dense]|replay [dense]]")
dense = sys.argv[2:] == ["dense"] or (mode == "replay" and len(sys.argv) == 2)
n = int(sys.argv[2]) if mode == 'offline' and len(sys.argv) > 2 else 10000
if n < 60:
    raise SystemExit("at least 60 rounds required")

with tempfile.TemporaryDirectory(prefix="applebot-memory-limit-") as tmp:
    work = Path(tmp)
    pom = (ROOT/"pom.xml").read_text()
    dep = """    <dependency>
        <groupId>com.h2database</groupId><artifactId>h2</artifactId>
        <version>2.3.232</version><scope>test</scope>
    </dependency>
"""
    (work/"pom.xml").write_text(pom.replace("    </dependencies>\n\n    <build>", dep+"    </dependencies>\n\n    <build>"))
    shutil.copytree(ROOT/"src/main/java", work/"src/main/java")
    (work/"doc").mkdir()
    shutil.copy(ROOT/"doc/apple-prompts.yaml", work/"doc")
    (work/"src/test/java").mkdir(parents=True)
    for file in HERE.glob("*.java"):
        shutil.copy(file, work/"src/test/java")
    h = hashlib.sha256()
    for f in sorted([*work.rglob("*.java"), work/"pom.xml", work/"doc/apple-prompts.yaml"]):
        h.update(f.read_bytes())
    env = dict(os.environ, LIMIT_DIR=str(HERE), LIMIT_MODE=mode, LIMIT_N=str(n), LIMIT_DENSE=str(dense), LIMIT_SHA=h.hexdigest())
    if mode == "live":
        sys.path.insert(0, str(HERE.parent/"rule-grade"))
        import run
        run.ROOT = ROOT
        env["DASHSCOPE_API_KEY"] = run.key()
    else:
        env.pop("DASHSCOPE_API_KEY", None)
    agent = Path.home()/".m2/repository/org/mockito/mockito-core/5.20.0/mockito-core-5.20.0.jar"
    args = ["mvn","-q","-o","test","-Dtest=MemoryLimitTest",
            f"-DargLine=-Duser.home={work} -Xmx1g -javaagent:{agent}"]
    p = subprocess.Popen(args, cwd=work, env=env, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
    for line in p.stdout:
        if line.startswith("LIMIT ") or "[ERROR]" in line or "Caused by:" in line or "MemoryLimitTest.java:" in line:
            print(line.rstrip()[:400], flush=True)
    sys.exit(p.wait())
