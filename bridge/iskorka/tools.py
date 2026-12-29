"""Инструменты для модели. Описания — в tools.json: их же читает «Общая Искорка» на сервере."""
import json
from pathlib import Path

MAX_BLOCKS = 12000
_ALL = json.loads(Path(__file__).with_name("tools.json").read_text("utf-8"))


def _spec(name):
    t = _ALL["tools"][name]
    return {"type": "function", "name": name, "description": t["description"], "inputSchema": t["parameters"]}


FAST = [_spec(n) for n in _ALL["fast"]]
MASTER = [_spec(n) for n in _ALL["master"]]
MEMORY = [_spec(n) for n in _ALL["memory"]]  # исполняет сам мост, поэтому есть всюду и от прав в мире не зависят
BIG_TASK = next(t for t in FAST if t["name"] == "big_task")
SERVER_TOOLS = {t["name"] for t in FAST + MASTER} - {"big_task"}

# Пока исполнитель не сказал, что умеет, считаем, что это свой мир.
HOME = {"mode": "world", "tools": sorted(SERVER_TOOLS - {"confirm_loss"}), "commands": []}


def allowed(specs, abilities, max_blocks=MAX_BLOCKS):
    """Модель видит только то, что исполнитель здесь действительно умеет."""
    able = set(abilities["tools"])
    out = [{**t, "description": t["description"].replace("{max_blocks}", str(max_blocks))} for t in specs if t["name"] in able]
    kinds = [k for k, need in (("build", "build"), ("rule", "rule_write")) if need in able]
    if BIG_TASK in specs and kinds:
        props = BIG_TASK["inputSchema"]["properties"]
        out.append({**BIG_TASK, "inputSchema": {**BIG_TASK["inputSchema"], "properties": {**props, "kind": {"type": "string", "enum": kinds}}}})
    return out
