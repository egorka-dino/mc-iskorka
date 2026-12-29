"""Мост: принимает мод (клиент и сервер) на 127.0.0.1 и связывает его с Codex."""
import argparse
import asyncio
import hmac
import itertools
import json
import logging
import os
import secrets
import shlex
import signal
import sys
import threading
import time
from datetime import datetime
from pathlib import Path

from websockets.asyncio.server import serve
from websockets.exceptions import ConnectionClosed

from . import prompts, tools
from .codex import CodexClient, CodexError, server_command
from .diary import Diary
from .memory import Memory
from .thinker import FAST_MODEL, LINES, MASTER_MODEL, Refused, Thinker
from .voice import PITCH, Voice, new_thread, peak

log = logging.getLogger("bridge")
IDLE_CLOSE = 15          # тишина, после которой связь закрывается: лимит тратит время связи
BUSY_KEEP = 90           # столько держим связь ради итога долгого дела
LIMIT = 95               # занято % окна лимита, после которых новые просьбы не начинаем
QUIET = 250              # ниже этого пика кадр считается тишиной
ROLES = ("client", "server") + (("test",) if os.environ.get("ISKORKA_TEST") == "true" else ())


class Bridge:
    def __init__(self, run_dir, codex_command=None, idle_close=IDLE_CLOSE, link_file=None, limit=LIMIT, pitch=PITCH, memory=None, lines=LINES, **thinking):
        self.diary, self.lines = Diary(memory or Memory()), lines
        self.place = None           # где хозяин был при последнем ответе игры
        self.clean_voice = False    # в открытой связи ещё звучало то, что велено забыть
        self.limit, self.pitch, self.thinking = limit, pitch, thinking
        self.run = Path(run_dir)
        self.link_file = Path(link_file) if link_file else self.run / "bridge.json"
        self.abilities = tools.HOME
        self.problem = ""           # что мешает работать, пока хозяин это не исправит
        self.paused_at, self.paused_for = None, 0.0
        self.command, self.idle_close = codex_command, idle_close
        self.token = secrets.token_urlsafe(32)
        self.links = {}
        self.pending = {}
        self.ids = itertools.count(1)
        self.codex = self.thinker = self.voice = None
        self.codex_lock, self.voice_lock = asyncio.Lock(), asyncio.Lock()
        self.queue = asyncio.Queue()
        self.busy = False
        self.stage = "idle"
        self.talking = False        # V зажата
        self.speaking_until = 0.0
        self.stale = None           # перебитая фраза: 'old' — ещё звучит, 'gap' — кончилась, ждём новую
        self.last_activity = time.monotonic()
        self.released_at = None
        self.history = []
        self.limits = None
        self.limits_at = 0.0
        self.spare = None           # поток, созданный заранее ради быстрого ответа
        self.usage_at_open = None
        self.last_state = None
        self.press = bytearray()    # звук, записанный до открытия связи

    # ---------- запуск

    async def serve(self, port=0):
        self.run.mkdir(parents=True, exist_ok=True)
        # origins=[None]: страницы из браузера всегда шлют Origin и будут отвергнуты.
        async with serve(self._link, "127.0.0.1", port, origins=[None], max_size=2 ** 22) as server:
            port = server.sockets[0].getsockname()[1]
            path = self.link_file
            tmp = path.with_suffix(".tmp")
            tmp.unlink(missing_ok=True)
            with os.fdopen(os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), "w") as f:
                json.dump({"port": port, "token": self.token}, f)
            tmp.replace(path)
            log.info("мост слушает 127.0.0.1:%s", port)
            worker, ticker = asyncio.ensure_future(self._worker()), asyncio.ensure_future(self._ticker())
            asyncio.ensure_future(self._warm_up())
            try:
                await asyncio.gather(worker, ticker)
            finally:
                worker.cancel()
                ticker.cancel()
                await self.close_voice()
                self.diary.flush()
                if self.codex:
                    await self.codex.stop()
                path.unlink(missing_ok=True)

    async def _warm_up(self):
        try:
            await self.ensure_codex()
        except Exception as e:
            log.error("Codex не готов: %s", e)

    async def ensure_codex(self):
        try:
            codex = await self._ensure_codex()
        except Exception as e:
            self._set_problem(human(e))
            raise
        self._set_problem("")
        return codex

    def _set_problem(self, text):
        if text != self.problem:
            self.problem = text
            self.post("client", type="problem", text=text)

    async def _ensure_codex(self):
        async with self.codex_lock:
            if self.codex and not self.codex.closed.is_set():
                return self.codex
            if self.codex:
                log.warning("codex app-server закрылся, запускаю заново")
                await self.codex.stop()
            self.voice = self.spare = None
            codex = CodexClient(self.run / "codex-cwd", self._codex_event, None, self.command)
            await codex.start()
            try:
                account = (await codex.call("account/read")).get("account")
                if not account:
                    raise Refused("Codex не вошёл в подписку. Выполни в Терминале: codex login")
                if account.get("type") != "chatgpt":
                    raise Refused("Codex вошёл по ключу API, а нужна подписка ChatGPT. Выполни: codex logout, затем codex login")
                self.limits = (await codex.call("account/rateLimits/read"))["rateLimits"]
            except BaseException:
                await codex.stop()
                raise
            self.codex = codex
            self.thinker = Thinker(codex, self.game_tool, self._set_stage, abilities=self.abilities, clock=self.clock, memory=self.diary.tool, lines=self.lines, **self.thinking)
            codex.on_tool = self.thinker.on_tool
            self.limits_at = time.monotonic()
            await self._prepare_spare()
            log.info("Codex готов, план %s, занято окна %s%%", account.get("planType"), self.used())
            return codex

    async def _prepare_spare(self):
        try:
            self.spare = await new_thread(self.codex)
        except CodexError as e:
            log.warning("запасной поток не создан: %s", e)

    def _codex_event(self, method, p):
        if method == "account/rateLimits/updated" and p["rateLimits"].get("primary"):
            self.limits = p["rateLimits"]
            self.limits_at = time.monotonic()

    def used(self):
        return ((self.limits or {}).get("primary") or {}).get("usedPercent", 0)

    async def read_limits(self):
        try:
            self.limits = (await self.codex.call("account/rateLimits/read", timeout=8))["rateLimits"]
            self.limits_at = time.monotonic()
        except CodexError as e:
            log.warning("лимит не прочитан: %s", e)

    async def check_limit(self):
        await self.ensure_codex()
        if time.monotonic() - self.limits_at > 120:
            await self.read_limits()
        for window in ("primary", "secondary"):
            w = (self.limits or {}).get(window) or {}
            if w.get("usedPercent", 0) > self.limit:
                at = datetime.fromtimestamp(w["resetsAt"]).strftime("%d.%m в %H:%M") if w.get("resetsAt") else "позже"
                raise Refused(f"Силы кончились: лимит Codex почти исчерпан. Вернусь {at}.")

    # ---------- связь с модом

    async def _link(self, ws):
        role = None
        try:
            hello = json.loads(await asyncio.wait_for(ws.recv(), 3))
            if hello.get("type") != "hello" or hello.get("role") not in ROLES or not hmac.compare_digest(str(hello.get("token", "")).encode(), self.token.encode()):
                log.warning("отклонено подключение без верного токена")
                await ws.close(4001, "bad token")
                return
            role = hello["role"]
            if (old := self.links.get(role)) and role != "test":
                await old.close(4002, "replaced")
            self.links[role] = ws
            log.info("подключён %s", role)
            self.last_state = None
            self._push_state()
            if role == "client" and self.problem:
                self.post("client", type="problem", text=self.problem)
            if role == "client":
                self._memory_warning()
            async for raw in ws:
                if isinstance(raw, bytes):
                    if role == "client" and self.talking:
                        self._mic(raw)
                    continue
                m = json.loads(raw)
                handler = getattr(self, f"_{role}_{m.get('type')}", None)
                if handler:
                    r = handler(m)
                    if asyncio.iscoroutine(r):
                        asyncio.ensure_future(self._safe(r))
                else:
                    log.warning("неизвестное сообщение %s от %s", m.get("type"), role)
        except (ConnectionClosed, asyncio.TimeoutError, ValueError, AttributeError) as e:
            log.debug("связь: %r", e)
        finally:
            if role and self.links.get(role) is ws:
                del self.links[role]
                log.info("отключён %s", role)
                if role == "server":
                    for f in self.pending.values():
                        if not f.done():
                            f.set_result(("Мир закрылся.", False))
                if role == "client":
                    self.talking = False
                    self._pause(False)

    async def _safe(self, coro):
        try:
            await coro
        except Exception as e:
            if not isinstance(e, (Refused, CodexError)):
                log.exception("сбой")
            self.notice(human(e))

    def post(self, role, **msg):
        if ws := self.links.get(role):
            asyncio.ensure_future(self._send(ws, json.dumps(msg, ensure_ascii=False)))

    @staticmethod
    async def _send(ws, data):
        try:
            await ws.send(data)
        except ConnectionClosed:
            pass

    def _memory_warning(self):
        if text := self.diary.store.warning:
            self.diary.store.warning = ""
            self.notice(text)

    def notice(self, text):
        log.info("сообщение хозяину: %s", text)
        self.post("client", type="notice", text=text)
        self.post("client", type="chat", text=text)

    # ---------- пауза

    def clock(self):
        """Часы игры: на паузе (Esc) стоят, чтобы дело не считалось зависшим."""
        now = time.monotonic()
        return now - self.paused_for - (now - self.paused_at if self.paused_at else 0)

    def _pause(self, on):
        now = time.monotonic()
        if on and not self.paused_at:
            self.paused_at = now
        elif not on and self.paused_at:
            self.paused_for += now - self.paused_at
            self.paused_at = None

    def _client_paused(self, m):
        self._pause(bool(m["on"]))

    async def _ask_server(self, timeout, **msg):
        if "server" not in self.links:
            return "Мир ещё не готов, попробуй через несколько секунд.", False
        i = str(next(self.ids))
        fut = self.pending[i] = asyncio.get_running_loop().create_future()
        self.post("server", id=i, **msg)
        deadline = self.clock() + timeout
        try:
            while (left := deadline - self.clock()) > 0:
                await asyncio.wait({fut}, timeout=min(1, left))
                if fut.done():
                    return fut.result()
            return "Игра не ответила вовремя, результат неизвестен.", False
        finally:
            self.pending.pop(i, None)

    async def game_tool(self, name, args, request):
        if name == "confirm_loss" and self.diary.recalled():
            return "НЕ выполнено: согласие должно быть в нынешних словах хозяина, а не в памяти. Спроси его ещё раз", False
        origin = args.get("origin") if name == "build" else None
        if isinstance(origin, list) and len(origin) == 3:
            self.post("client", type="focus", pos=origin)
        try:
            text, ok = await self._ask_server(120, type="tool", name=name, args=args, request=request)
            self.diary.result(request, name, args, text, ok, self.place)
            return text, ok
        finally:
            if origin:
                self.post("client", type="focus")

    def _server_result(self, m):
        self.place = m.get("place") or self.place
        if m.get("undone"):
            self.diary.undone(m["undone"], bool(m.get("whole")))
        f = self.pending.get(m["id"])
        if f and not f.done():
            f.set_result((m["text"], m["ok"]))

    async def _server_abilities(self, m):
        now = {k: m[k] for k in ("mode", "tools", "commands")}
        if now == self.abilities:
            return
        log.info("здесь можно: %s, инструментов %s, команд %s", now["mode"], len(now["tools"]), len(now["commands"]))
        self.abilities = now
        if self.thinker:
            self.thinker.set_abilities(now)
        if self.voice and self.voice.ready and not self.talking:
            await self.close_voice()  # голосу тоже нужно знать, где мы

    def _client_chat(self, m):
        log.info("чат: %s", m["text"])
        self.queue.put_nowait((m["text"], "chat"))

    # ---------- состояние

    def _set_stage(self, stage):
        self.stage = stage
        self._push_state()

    def _push_state(self):
        now = time.monotonic()
        state = "listening" if self.talking else "speaking" if now < self.speaking_until else self.stage if self.busy else "thinking" if self.released_at else "idle"
        if state != self.last_state:
            self.last_state = state
            self.post("client", type="state", state=state)

    async def _ticker(self):
        while True:
            await asyncio.sleep(0.1)
            now = time.monotonic()
            if self.released_at and now - self.released_at > 12:
                self.released_at = None
                if not self.busy and self.voice and self.voice.ready:
                    self.notice("Не расслышала, скажи ещё раз.")
            self._push_state()
            quiet = now - max(self.last_activity, self.speaking_until)
            limit = BUSY_KEEP if self.busy else self.idle_close
            if self.clean_voice and not self.busy:
                limit = 4  # успеть договорить «забыла»
            if self.voice and self.voice.ready and not self.talking and quiet > limit:
                await self.close_voice()

    # ---------- голос

    def _client_ptt_start(self, m):
        self.talking, self.released_at = True, None
        self.speaking_until = 0
        self.stale = "old" if self.voice and self.voice.parts["assistant"] else None
        self.last_activity = time.monotonic()
        self.press = bytearray()
        self.post("client", type="stop_audio")
        self._push_state()
        return self._listen()

    async def _listen(self):
        if self.clean_voice:
            await self.close_voice()
        await self.ensure_voice()

    def _mic(self, pcm):
        if self.voice and self.voice.track:
            if self.press:
                self.voice.feed(bytes(self.press))
                self.press.clear()
            self.voice.feed(pcm)
        else:
            self.press += pcm  # связь ещё открывается

    def _client_ptt_end(self, m):
        self.talking = False
        self.last_activity = time.monotonic()
        if m.get("problem"):
            self.press.clear()
        else:
            self.released_at = time.monotonic()
            self.metric("released", millis=m["millis"], warm=bool(self.voice and self.voice.ready))
        self._push_state()

    def _client_playback_started(self, m):
        self.metric("playback_started")

    async def ensure_voice(self):
        async with self.voice_lock:
            if self.voice and self.voice.ready:
                return self.voice
            await self.check_limit()
            self.usage_at_open = self.used()
            voice = self.voice = Voice(self.codex, self._voice_event, self.pitch)
            try:
                spare, self.spare = self.spare, None
                await voice.open(self.history[-self.lines:], spare, prompts.voice(self.abilities))
            except Exception:
                self.voice, self.released_at = None, None
                await voice.close()
                raise
            if self.press:
                voice.feed(bytes(self.press))
                self.press.clear()
            return voice

    async def close_voice(self):
        async with self.voice_lock:
            v, self.voice = self.voice, None
            self.clean_voice = False
            self.diary.flush()
            if not v:
                return
            seconds = time.monotonic() - v.opened_at if v.opened_at else 0
            await v.close()
            if not self.codex.closed.is_set():
                await self.read_limits()
                await self._prepare_spare()
            self.metric("voice_closed", seconds=round(seconds, 1), used_before=self.usage_at_open, used_after=self.used())

    def _voice_event(self, kind, value):
        now = time.monotonic()
        if kind == "audio":
            loud = peak(value) > QUIET
            if self.talking or (self.stale and not (self.released_at and now - self.released_at > 5)):
                return  # хозяин перебил: хвост старой фразы не играем
            if loud:
                if self.released_at:
                    self.metric("first_audio", pause_ms=round((now - self.released_at) * 1000))
                    self.released_at = None
                self.speaking_until = now + 0.5
            if now < self.speaking_until and (ws := self.links.get("client")):
                asyncio.ensure_future(self._send(ws, value))
        elif kind == "heard":
            text, final = value
            self.last_activity = now
            self.post("client", type="heard", text=text)
            if final:
                log.info("хозяин: %s", text)
                self.diary.heard(text, self.busy)
                self.history.append(("user", text))
        elif kind == "said":
            text, final = value
            self.last_activity = now
            if self.stale == "gap" and text:
                self.stale = None
            elif self.stale == "old" and final:
                self.stale = "gap"
            if self.stale != "old":
                self.post("client", type="subtitle", text=text)
            if final:
                log.info("Искорка: %s", text)
                self.diary.said(text, self.busy)
                self.history.append(("assistant", text))
                self.post("client", type="chat", text=text)
        elif kind == "task":
            log.info("делегировано: %s", value)
            self.diary.handed_over(value)
            self.queue.put_nowait((value, "voice"))
        elif kind == "closed":
            log.info("realtime закрыт: %s", value)
        self._push_state()

    # ---------- просьбы

    async def _worker(self):
        while True:
            text, source = await self.queue.get()
            self.busy, self.stage = True, "thinking"
            self._push_state()
            request, t0 = f"r{int(time.time() * 1000)}", time.monotonic()
            before, ok = self.used(), True
            try:
                await self.check_limit()
                before = self.used()
                context, there = await self._ask_server(10, type="context")
                if not there:
                    raise Refused(context)
                self.diary.begin(request, text, self.place)
                answer = await self.thinker.ask(text, context, request)
            except Exception as e:
                if not isinstance(e, (Refused, CodexError)):
                    log.exception("просьба сорвалась")
                answer, ok = "Не вышло. " + human(e), False
            forgot = self.diary.end(answer, ok)
            if forgot:
                self.history.clear()
                self.thinker.forget()
                self.clean_voice = bool(self.voice)
            self._memory_warning()
            self.busy = False
            self.last_activity = time.monotonic()
            self.metric("request", text=text, answer=answer, ok=ok, source=source, seconds=round(time.monotonic() - t0, 1), used_before=before, used_after=self.used())
            await self._deliver(text, answer, source, forgot)
            self._push_state()

    async def _deliver(self, text, answer, source, forgot=False):
        if source == "voice" and self.voice and self.voice.ready:
            self.diary.told()
            try:
                await self.voice.tell(answer)
                return
            except CodexError as e:
                log.warning("итог не озвучен: %s", e)
        if source == "chat" and not forgot:
            self.history += [("user", text), ("assistant", answer)]  # голос должен знать, о чём говорили в чате
        self.post("client", type="subtitle", text=answer)
        self.post("client", type="chat", text=answer)

    def metric(self, event, **data):
        row = {"t": round(time.time(), 3), "event": event, **data}
        log.info("замер %s", json.dumps(row, ensure_ascii=False))
        with open(self.run / "metrics.jsonl", "a", encoding="utf-8") as f:
            f.write(json.dumps(row, ensure_ascii=False) + "\n")

    # ---------- проверки (роль test, тот же токен)

    def _test_forward(self, m):
        self.post(m["to"], **m["message"])

    async def _test_tool(self, m):
        text, ok = await self.game_tool(m["name"], m.get("args", {}), m.get("request", "test"))
        self.post("test", type="result", id=m.get("id"), ok=ok, text=text)

    def _test_status(self, m):
        self.post("test", type="status", busy=self.busy or not self.queue.empty() or bool(self.released_at), state=self.last_state, links=sorted(self.links),
                  voice=bool(self.voice and self.voice.ready), used=self.used())


def human(e):
    if isinstance(e, Refused):
        return str(e)
    if isinstance(e, CodexError) and "codex" in str(e) and "не найдена" in str(e):
        return "Не найдена программа Codex. Установи Codex CLI и выполни в Терминале: codex login"
    if isinstance(e, asyncio.TimeoutError):
        return "Связь с Codex не открылась вовремя. Проверь интернет."
    if isinstance(e, CodexError):
        return f"Сбой Codex: {str(e)[:160]}"
    return "Внутренняя ошибка, подробности в журнале моста"


def main():
    ap = argparse.ArgumentParser(prog="iskorka")
    ap.add_argument("--run-dir", default="run")
    ap.add_argument("--codex-cmd", help="подменить codex app-server (для проверок без расхода лимита)")
    ap.add_argument("--codex", default="codex", help="где лежит программа codex")
    ap.add_argument("--link-file", help="куда записать порт и токен для мода; по умолчанию <run-dir>/bridge.json")
    ap.add_argument("--with-parent", action="store_true", help="закрыться вместе с игрой: когда закроется стандартный ввод")
    ap.add_argument("--idle-seconds", type=int, default=IDLE_CLOSE)
    ap.add_argument("--limit-percent", type=int, default=LIMIT)
    ap.add_argument("--pitch", type=float, default=PITCH)
    ap.add_argument("--fast-model", default=FAST_MODEL)
    ap.add_argument("--master-model", default=MASTER_MODEL)
    ap.add_argument("--max-blocks", type=int, default=tools.MAX_BLOCKS)
    ap.add_argument("--memory-file", help="где лежит долгая память этого мира или сервера; без него — помнить только до выхода")
    ap.add_argument("--memory-title", default="", help="чья это память, словами для хозяина")
    ap.add_argument("--history-lines", type=int, default=LINES, help="сколько последних реплик помнить дословно")
    a = ap.parse_args()
    logging.basicConfig(level=logging.INFO, format="%(asctime)s.%(msecs)03d %(name)s %(levelname)s %(message)s", datefmt="%H:%M:%S")
    logging.getLogger("aioice").setLevel(logging.WARNING)
    logging.getLogger("websockets").setLevel(logging.WARNING)

    async def run():
        command = shlex.split(a.codex_cmd) if a.codex_cmd else server_command(a.codex)
        bridge = Bridge(a.run_dir, command, a.idle_seconds, a.link_file, a.limit_percent, a.pitch, Memory(a.memory_file, a.memory_title), a.history_lines, fast=a.fast_model, master=a.master_model, max_blocks=a.max_blocks)
        task = asyncio.ensure_future(bridge.serve())
        if a.with_parent:
            loop = asyncio.get_running_loop()

            def until_parent_is_gone():
                while sys.stdin.buffer.read(4096):
                    pass
                loop.call_soon_threadsafe(task.cancel)
            threading.Thread(target=until_parent_is_gone, daemon=True).start()
        for s in (signal.SIGTERM, signal.SIGINT):
            asyncio.get_running_loop().add_signal_handler(s, task.cancel)
        try:
            await task
        except asyncio.CancelledError:
            log.info("мост остановлен")

    asyncio.run(run())
