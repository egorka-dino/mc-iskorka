"""Заглушка `codex app-server`: тот же JSON-RPC, но без сети и расхода лимита.

Поведение по словам просьбы задаёт таблица SCRIPT или сам текст после слова «вызови»; переменная FAKE_MODE включает сбои.
"""
import json
import os
import sys

MODE = os.environ.get("FAKE_MODE", "")
threads, calls, n = {}, {}, 0
SCRIPT = {
    "ночь": [("set_world", {"time": "night", "weather": "thunder"})],
    "сразятся": [("summon", {"mob": "wither"}), ("summon", {"mob": "warden"})],
    "последнее": [("undo", {})],
    "мастер": [("big_task", {"kind": "build", "task": "домик"})],
    "домик": [("build", {"title": "домик", "origin": [0, 0, 0], "parts": []})],
    "бесконечно": [("look_around", {})] * 60,
}


def send(o):
    sys.stdout.write(json.dumps(o, ensure_ascii=False) + "\n")
    sys.stdout.flush()


def step(tid):
    t = threads[tid]
    if t["todo"]:
        global n
        n += 1
        name, args = t["todo"].pop(0)
        calls[f"c{n}"] = tid
        send({"id": f"c{n}", "method": "item/tool/call", "params": {"threadId": tid, "turnId": "t", "callId": "x", "namespace": None, "tool": name, "arguments": args}})
        return
    send({"method": "item/completed", "params": {"threadId": tid, "item": {"type": "agentMessage", "text": "итог: " + t["last"]}}})
    send({"method": "turn/completed", "params": {"threadId": tid, "turn": {"id": "t", "status": "completed", "error": None}}})


for line in sys.stdin:
    m = json.loads(line)
    if "method" not in m:
        tid = calls.pop(m["id"])
        threads[tid]["last"] = m["result"]["contentItems"][0]["text"]
        step(tid)
        continue
    method, p, r = m["method"], m.get("params", {}), {}
    if method == "account/read":
        r = {"account": None if MODE == "logged_out" else {"type": "apiKey" if MODE == "api_key" else "chatgpt", "planType": "plus"}}
    elif method == "account/rateLimits/read":
        r = {"rateLimits": {"primary": {"usedPercent": 99 if MODE == "limit" else 10, "resetsAt": 1798488142}, "secondary": {"usedPercent": 1}}}
    elif method == "thread/start":
        tid = f"th{len(threads)}"
        threads[tid] = {"params": p, "todo": [], "last": ""}
        r = {"thread": {"id": tid}, "instructionSources": []}
    if "id" in m:
        send({"id": m["id"], "result": r if method != "turn/start" else {"turn": {"id": "t"}}})
    if method == "turn/start":
        if MODE == "crash":
            sys.exit(3)
        tid, text = p["threadId"], p["input"][0]["text"].rsplit("[Просьба хозяина]", 1)[-1]
        if MODE == "turn_limit":
            send({"method": "turn/completed", "params": {"threadId": tid, "turn": {"id": "t", "status": "failed", "error": {"message": "x", "codexErrorInfo": "usageLimitExceeded"}}}})
            continue
        # «вызови [["build", {...}], ...]» — точный список вызовов: так проверяется и то, что сделала бы обманутая модель
        exact = text.split("вызови ", 1)[1].strip() if "вызови " in text else None
        threads[tid]["todo"] = json.loads(exact) if exact else next((list(v) for k, v in SCRIPT.items() if k in text), [])
        threads[tid]["last"] = "без действий"
        step(tid)
