"""Мышление: изолированные потоки Codex, у которых есть только инструменты Искорки."""
import asyncio
import logging
import time

from . import prompts, tools
from .codex import CodexError

log = logging.getLogger("thinker")
FAST_MODEL, MASTER_MODEL = "gpt-6.1-terra", "gpt-6.2-sol"
MAX_STEPS = 25
MAX_SECONDS = 240
REQUESTS_PER_THREAD = 12
LINES = 16
MEMORY = {t["name"] for t in tools.MEMORY}


class Refused(Exception):
    """Ошибка, которую можно показать хозяину как есть."""


class Thinker:
    """game_tool(name, args, request) -> (text, ok); on_stage(stage) — 'thinking' | 'building'; clock() стоит, пока игра на паузе;
    memory(name, args) -> (text, ok) — долгая память; lines — сколько последних реплик помнить дословно."""

    def __init__(self, codex, game_tool, on_stage=lambda s: None, version="26.4", abilities=None, clock=time.monotonic,
                 fast=FAST_MODEL, master=MASTER_MODEL, max_blocks=tools.MAX_BLOCKS, memory=None, lines=LINES):
        self.memory, self.lines = memory, lines
        self.fast, self.master, self.max_blocks = fast, master, max_blocks
        self.abilities, self.clock = abilities or tools.HOME, clock
        self.codex, self.game_tool, self.on_stage, self.version = codex, game_tool, on_stage, version
        self.thread = None
        self.used = 0
        self.turns = {}  # threadId -> состояние хода
        self.log = []

    def set_abilities(self, abilities):
        """Другие права — другой набор инструментов, а у потока он неизменен."""
        self.abilities, self.thread = abilities, None

    def forget(self):
        """Из долгой памяти что-то удалено: в начатом разговоре оно ещё есть, поэтому следующий начинаем с чистого листа."""
        self.thread, self.log = None, []

    async def _start_thread(self, model, effort, instructions, specs):
        r = await self.codex.call("thread/start", {
            "ephemeral": True, "isolatedDynamicTools": True, "dynamicTools": specs, "model": model,
            "config": {"model_reasoning_effort": effort}, "approvalPolicy": "never", "sandbox": "read-only", "environments": [],
            "baseInstructions": instructions, "developerInstructions": "Пользуйся только перечисленными инструментами. Отвечай по-русски."})
        if r.get("instructionSources"):
            raise CodexError("поток унаследовал личные инструкции, прекращаю")
        return r["thread"]["id"]

    async def ask(self, text, context, request):
        if self.thread is None or self.used >= REQUESTS_PER_THREAD:
            self.thread, self.used = await self._start_thread(self.fast, "low", prompts.fast(self.abilities), tools.allowed(tools.FAST, self.abilities, self.max_blocks) + (tools.MEMORY if self.memory else [])), 0
            if self.log:
                context += "\n\n[Недавние просьбы и итоги, уже выполнены]\n" + "\n".join(self.log[-(self.lines // 2):])  # просьба и итог — две реплики
        self.used += 1
        budget = {"steps": 0, "deadline": self.clock() + MAX_SECONDS, "request": request}
        try:
            answer = await self._turn(self.thread, f"[Обстановка]\n{context}\n\n[Просьба хозяина]\n{text}", budget)
        except Exception:
            self.thread = None  # испорченный поток не переиспользуем
            raise
        self.log.append(f"- {text} → {answer}")
        return answer

    async def _turn(self, thread, text, budget):
        done = asyncio.get_running_loop().create_future()
        self.turns[thread] = {"done": done, "text": "", "budget": budget}
        self.codex.routes[thread] = lambda m, p: self._event(thread, m, p)
        try:
            r = await self.codex.call("turn/start", {"threadId": thread, "input": [{"type": "text", "text": text}]})
            died = asyncio.ensure_future(self.codex.closed.wait())
            while not done.done() and not died.done() and self.clock() < budget["deadline"]:
                await asyncio.wait({done, died}, timeout=min(1, max(0.05, budget["deadline"] - self.clock())), return_when=asyncio.FIRST_COMPLETED)
            died.cancel()
            if done.done():
                return done.result()
            if self.codex.closed.is_set():
                raise CodexError("codex app-server закрылся посреди дела")
            await self.codex.call("turn/interrupt", {"threadId": thread, "turnId": r["turn"]["id"]})
            raise Refused("Слишком долгое дело, я остановилась.")
        finally:
            self.turns.pop(thread, None)
            self.codex.routes.pop(thread, None)

    def _event(self, thread, method, p):
        t = self.turns.get(thread)
        if not t:
            return
        if method == "item/completed" and p["item"]["type"] == "agentMessage":
            t["text"] = p["item"]["text"]
        elif method == "turn/completed" and not t["done"].done():
            turn = p["turn"]
            if turn["status"] == "completed":
                t["done"].set_result(t["text"].strip() or "Готово.")
            else:
                t["done"].set_exception(explain(turn.get("error")))

    async def on_tool(self, p):
        """Вызов инструмента от любого нашего потока."""
        t = self.turns.get(p["threadId"])
        if not t:
            return "Этот поток уже закончен.", False
        b, name, args = t["budget"], p["tool"], p["arguments"] or {}
        b["steps"] += 1
        if b["steps"] > MAX_STEPS or self.clock() > b["deadline"]:
            return "Предел шагов на одну просьбу исчерпан. Больше не вызывай инструменты, скажи, что успела.", False
        if name == "big_task":
            return await self._master(args, b)
        if self.memory and name in MEMORY:
            text, ok = self.memory(name, args)
            log.info("%s → %s", name, "ok" if ok else "ОТКАЗ")
            return text, ok
        if name not in self.abilities["tools"]:
            return f"Здесь нет инструмента {name}", False
        if name == "build":
            self.on_stage("building")
        text, ok = await self.game_tool(name, args, b["request"])
        log.info("%s → %s %s", name, "ok" if ok else "ОТКАЗ", text.splitlines()[0][:200] if text else "")
        if name == "build":
            self.on_stage("thinking")
        return text, ok

    async def _master(self, args, budget):
        self.on_stage("building")
        try:
            build = args.get("kind") == "build"
            if ("build" if build else "rule_write") not in self.abilities["tools"]:
                return "Здесь этого нельзя: датапаков и правил на чужом сервере нет." if not build else "Здесь строить нельзя: у хозяина нет прав.", False
            brief = prompts.MASTER_BUILD if build else prompts.master_rule(self.version)
            thread = await self._start_thread(self.master, "low", brief + prompts.for_place(self.abilities), tools.allowed(tools.MASTER, self.abilities, self.max_blocks))
            context, _ = await self.game_tool("look_around", {"radius": 10 if build else 4}, budget["request"])
            return await self._turn(thread, f"[Обстановка]\n{context}\n\n[Просьба хозяина]\n{args.get('task', '')}", budget), True
        except (CodexError, Refused) as e:
            return f"Мастер не справился: {e}", False
        finally:
            self.on_stage("thinking")


def explain(error):
    info = str((error or {}).get("codexErrorInfo"))
    text = (error or {}).get("message", "ход прерван")
    if "usageLimit" in info or "usage limit" in text.lower():
        return Refused("Силы кончились: лимит Codex исчерпан.")
    if "unauthorized" in info.lower():
        return Refused("Codex не вошёл в подписку: выполни codex login.")
    return CodexError(text)
