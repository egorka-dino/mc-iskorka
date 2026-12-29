"""Характер и подсказки. Тексты — в prompts.json: их же читает «Общая Искорка» на сервере."""
import json
from pathlib import Path

_T = {k: v if isinstance(v, str) else "\n".join(v) for k, v in json.loads(Path(__file__).with_name("prompts.json").read_text("utf-8")).items()}
VOICE = _T["character"] + "\n" + _T["voice"]
FAST = _T["character"] + "\n" + _T["fast"]
MASTER_BUILD = _T["master_build"]


def master_rule(version):
    return _T["master_rule"].replace("{version}", version)


def fast(abilities):
    return FAST + "\n\n" + _T["memory"] + for_place(abilities)


def for_place(abilities):
    """Где мы: в своём мире, на чужом сервере с правами или без них."""
    if abilities["mode"] == "commands":
        return "\n\n" + _T["abroad"].replace("{commands}", ", ".join(abilities["commands"]) or "никаких")
    return "\n\n" + _T["looking"] if abilities["mode"] == "view" else ""


def voice(abilities):
    return VOICE + "\n" + _T["voice_memory"] + ("\n" + _T["voice_looking"] if abilities["mode"] == "view" else "")
