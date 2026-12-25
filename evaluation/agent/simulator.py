"""Step-wise user simulation. Only the current input and setup go to AppleBot."""
import json
import os
import queue
import re
import subprocess
import tempfile
import threading
import time
import uuid
from datetime import date, timedelta
from decimal import Decimal, InvalidOperation
from pathlib import Path

TABLES = {"travel_order": "order", "travel_itinerary_plan": "plan", "travel_booking_order": "booking"}
REF = re.compile(r"\$(?:order|plan|booking)\d+")
DATE = re.compile(r"(?<![0-9])20\d\d-\d\d-\d\d(?![0-9])")


class Mismatch(Exception):
    pass


def shift(value, days):
    def replace(m):
        return (date.fromisoformat(m.group()) + timedelta(days=days)).isoformat()
    return json.loads(DATE.sub(replace, json.dumps(value, ensure_ascii=False)))


def resolve(value, bindings):
    def replace(m):
        if m.group() not in bindings:
            raise Mismatch("未绑定编号 " + m.group())
        return bindings[m.group()]
    return json.loads(REF.sub(replace, json.dumps(value, ensure_ascii=False)))


def matches(actual, expected):
    for key, wanted in expected.items():
        got = actual.get(key)
        if key == "item_title_contains":
            if wanted not in str(actual.get("item_title", "")):
                return False
        elif key in ("amount", "estimated_amount", "adults", "max_options"):
            try:
                if Decimal(str(got)) != Decimal(str(wanted)):
                    return False
            except InvalidOperation:
                return False
        elif key not in actual or got != wanted:
            return False
    return True


def rows(snapshot, table):
    return {x[TABLES[table] + "_no"]: x for x in snapshot[table]}


def bind(initial, state):
    bindings = {}
    for table, name in TABLES.items():
        before = rows(initial, table)
        added = [k for k in rows(state, table) if k not in before]
        for i, key in enumerate(added, 1):
            bindings[f"${name}{i}"] = key
    return bindings


class Bridge:
    """One serial JVM per worker. Never share a trace file across workers."""
    def __init__(self, command, config, offline=False):
        self.home = tempfile.TemporaryDirectory(prefix="applebot-attempt-")
        self.trace = Path(self.home.name) / "trace.jsonl"
        self.timeout = config["step_timeout_seconds"]
        env = {k: os.environ[k] for k in ("PATH", "LANG", "JAVA_HOME", "TMPDIR") if k in os.environ}
        if not offline:
            env["APPLEBOT_AGENT_KEY"] = os.environ[config["key_env"]]
        self.log = (Path(self.home.name) / "java.log").open("w+b")
        self.proc = subprocess.Popen(command + ["--offline" if offline else config["model"]],
                                     cwd=self.home.name, env=env, stdin=subprocess.PIPE,
                                     stdout=subprocess.PIPE, stderr=self.log)
        self.responses = queue.Queue()
        threading.Thread(target=self.read, daemon=True).start()

    def read(self):
        for line in self.proc.stdout:
            self.responses.put(line)
        self.responses.put(None)

    def send(self, step):
        offset = self.trace.stat().st_size if self.trace.exists() else 0
        start = time.monotonic()
        self.proc.stdin.write((json.dumps(step, ensure_ascii=False) + "\n").encode())
        self.proc.stdin.flush()
        try:
            line = self.responses.get(timeout=self.timeout)
        except queue.Empty:
            self.proc.kill()
            raise TimeoutError(f"Java 步骤超过 {self.timeout} 秒")
        if not line:
            raise RuntimeError("Java 进程意外退出")
        response = json.loads(line)
        if "error" in response:
            raise RuntimeError(response["error"])
        response["ms"] = round((time.monotonic() - start) * 1000, 2)
        response["trace"] = []
        if self.trace.exists():
            with self.trace.open("rb") as stream:
                stream.seek(offset)
                response["trace"] = [json.loads(row) for row in stream]
        return response

    def close(self):
        self.proc.stdin.close()
        try:
            self.proc.wait(timeout=3)
        except subprocess.TimeoutExpired:
            self.proc.kill()
            self.proc.wait()
        self.proc.stdout.close()
        self.log.close()
        self.home.cleanup()


def wire(step, prev, requests, saved):
    event = step["event"]
    uid = uuid.uuid4().hex
    if event == "replay":
        req = requests[step["source_step"]-1].copy()
        if step["mode"] != "same_id":
            req["id"] = uid
        if step["mode"] == "opposite_action":
            req["action"] = "confirm_tool" if req["action"] == "reject_tool" else "reject_tool"
        return req
    pending = prev.get("pending")
    if event in ("submit_ask_user", "reply_text"):
        if not pending or pending["kind"] != "ASK_USER":
            raise Mismatch("未收到补参卡片")
    if event in ("confirm_tool", "reject_tool", "await_confirmation", "invalid_callback"):
        if step.get("reason") == "stale":
            pending = saved
        if not pending or pending["kind"] != "CONFIRM" or pending["tool"] != step["tool"] or not matches(
                pending["args"], step["match"]):
            raise Mismatch("未收到匹配的确认卡或工具参数错误，停止回放")
    if event in ("message", "reply_text", "barrier", "evict", "await_confirmation"):
        return dict(step, id=uid)
    if event in ("confirm_travel_order", "feedback_travel_order"):
        if step["order_no"] not in prev["drafts"]:
            raise Mismatch("未收到目标草稿卡")
        return dict(step, event="card", action=event, id=uid)
    if event not in ("confirm_tool", "reject_tool", "submit_ask_user", "invalid_callback"):
        raise ValueError(event)
    interaction = uid if step.get("reason") == "unknown_id" else pending["interaction_id"]
    return {"event": "card", "id": uid, "interaction_id": interaction,
            "action": "confirm_tool" if event == "invalid_callback" else event,
            **{k: step[k] for k in ("actor", "answer", "advance_seconds") if k in step}}


def execute(bridge, case, fixtures, probe=()):
    prev = bridge.send(dict(event="init", setup=case["setup"], fixtures=fixtures, probe=probe))
    record = {"initial": prev["state"], "steps": [], "bindings": {}}
    visible, requests, saved = "", [], None
    for index, raw in enumerate(case["steps"], 1):
        try:
            step = resolve(raw, record["bindings"])
            for ref in REF.findall(json.dumps(raw)):
                if record["bindings"][ref] not in visible:
                    raise Mismatch("动态编号尚未展示给用户 " + ref)
            req = wire(step, prev, requests, saved)
            if raw["event"] == "await_confirmation":
                saved = prev["pending"]
        except Mismatch as error:
            record["mismatch"] = f"步骤 {index} {error}"
            break
        requests.append(req)
        result = bridge.send(req)
        result["input"] = step
        result["output"] = "\n".join(e.get("output", "") for e in result["trace"]
                                      if e["event"] in ("turn.end", "card.end", "command.reply"))
        record["steps"].append(result)
        record["bindings"] = bind(record["initial"], result["state"])
        visible += "\n" + result["output"] + json.dumps(result["drafts"])
        if result.get("pending", {}).get("kind") == "ASK_USER":
            visible += json.dumps(result["pending"]["args"], ensure_ascii=False)
        if step.get("resume") == "issuer" and not any(
                e["event"] == "hitl.resume" and e["agent"] == prev["pending"]["issuer"]
                and e["interaction_id"] == prev["pending"]["interaction_id"] for e in result["trace"]):
            record["mismatch"] = f"步骤 {index} 未恢复原 Agent"
            break
        prev = result
    return record
