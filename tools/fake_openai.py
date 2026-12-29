"""Поддельный OpenAI для проверок «Общей Искорки»: Responses API и Realtime API на 127.0.0.1, без сети и денег.

Проверяет запросы строго по документации OpenAI (developers.openai.com/api/docs): лишнее поле, неверный порядок событий или ответ на
несуществующий вызов — это ошибка, как у настоящего API, и строка в `violations`. Речь узнаёт по огибающей громкости среди файлов
tests/audio/shared, отвечает голосом Milena через `say` в файл, наружу ничего не звучит.

  fake_openai.py --port 8787                думает по таблице слов (SCRIPT)
  fake_openai.py --port 8787 --codex        думает подписка через codex app-server (только разработка, тратит лимит)

POST /_control {"fail": "429", "on": "responses", "times": 1, "after": 0}   следующий сбой; "on": "voice" — голос врёт об итоге,
"on": "final" — думающая модель не называет сделанного;
"on": "promise" — голос не передаёт просьбу: "fail" — что он скажет вместо этого, пусто — молчит;
"on": "words" — распознанные слова приходят через "fail" секунд; GET /_log — что пришло; POST /_reset — забыть.
"""
import argparse
import asyncio
import base64
import json
import re
import subprocess
import sys
import tempfile
import time
import wave
from pathlib import Path

import numpy as np
from aiohttp import WSMsgType, web

ROOT = Path(__file__).resolve().parent.parent
KEY = "sk-fake-local-0123456789abcdef"
RATE = 24_000
VOICE_MODELS, TEXT_MODELS = {"gpt-realtime-2.1-mini"}, {"gpt-6.1-terra", "gpt-6.2-sol"}
VOICES = {"alloy", "ash", "ballad", "coral", "echo", "sage", "shimmer", "verse", "marin", "cedar"}
FAILS = {
    "401": (401, "invalid_request_error", "invalid_api_key", f"Incorrect API key provided: {KEY}. You can find your API key at https://platform.openai.com/account/api-keys."),
    "403": (403, "invalid_request_error", "unsupported_country_region_territory", "Country, region, or territory not supported"),
    "404": (404, "invalid_request_error", "model_not_found", "The model does not exist or you do not have access to it."),
    "429": (429, "requests", "rate_limit_exceeded", "Rate limit reached. Please try again in 300ms."),
    "quota": (429, "insufficient_quota", "insufficient_quota", "You exceeded your current quota, please check your plan and billing details."),
    "500": (500, "server_error", "server_error", "The server had an error while processing your request."),
    "503": (503, "server_error", "server_is_overloaded", "The server is overloaded."),
}
num = lambda s: [int(x) for x in s.split(",")]


class Bad(Exception):
    def __init__(self, message, code="invalid_value", param=None):
        super().__init__(message)
        self.code, self.param = code, param


# ---------- строгая проверка полей

def fields(o, allowed, need=(), at="body"):
    if not isinstance(o, dict):
        raise Bad(f"{at}: expected an object", "invalid_type", at)
    for k in o:
        if k not in allowed:
            raise Bad(f"Unknown parameter: '{at}.{k}'.", "unknown_parameter", f"{at}.{k}")
    for k in need:
        if k not in o:
            raise Bad(f"Missing required parameter: '{at}.{k}'.", "missing_required_parameter", f"{at}.{k}")


def one_of(value, allowed, at):
    if value not in allowed:
        raise Bad(f"Invalid value for '{at}': {value!r}.", "invalid_value", at)


def check_tool(t, at, realtime):
    fields(t, {"type", "name", "description", "parameters"} | (set() if realtime else {"strict"}), ("type", "name", "parameters"), at)
    one_of(t["type"], {"function"}, at + ".type")
    if not re.fullmatch(r"[A-Za-z0-9_-]{1,64}", t["name"]):
        raise Bad("Invalid tool name", "invalid_value", at + ".name")
    if t["parameters"].get("type") != "object":
        raise Bad("schema must be an object", "invalid_function_parameters", at + ".parameters")


def check_responses(b):
    fields(b, {"model", "instructions", "input", "tools", "reasoning", "store", "include", "safety_identifier", "max_output_tokens"}, ("model", "input"))
    if b["model"] not in TEXT_MODELS:
        raise Bad("model not found", "model_not_found", "model")
    if b.get("reasoning"):
        fields(b["reasoning"], {"effort"}, (), "reasoning")
        one_of(b["reasoning"]["effort"], {"low", "medium", "high", "xhigh", "max"} | ({"none"} if b["model"] == "gpt-6.1-terra" else set()), "reasoning.effort")
    if not 16 <= b.get("max_output_tokens", 16) <= 128_000:
        raise Bad("max_output_tokens out of range", "integer_below_min_value", "max_output_tokens")
    if len(b.get("safety_identifier", "")) > 64:
        raise Bad("safety_identifier too long", "string_above_max_length", "safety_identifier")
    for x in b.get("include", []):
        one_of(x, {"reasoning.encrypted_content"}, "include")
    for i, t in enumerate(b.get("tools", [])):
        check_tool(t, f"tools[{i}]", False)
    calls, answered = {}, set()
    reasoning_waits = False
    for i, x in enumerate(b["input"]):
        at, kind = f"input[{i}]", x.get("type", "message")
        if kind == "message" and "role" in x and x["role"] == "user":
            fields(x, {"type", "role", "content"}, ("role", "content"), at)
        elif kind == "message":
            fields(x, {"type", "id", "role", "status", "content", "phase"}, ("role", "content"), at)
        elif kind == "reasoning":
            fields(x, {"type", "id", "summary", "encrypted_content", "status"}, ("id", "summary"), at)
            if not str(x.get("encrypted_content", "")).startswith("enc_"):
                raise Bad(f"Item '{x['id']}' of type 'reasoning' was not found. Items are not persisted when `store` is set to false.", "invalid_value", at)
        elif kind == "function_call":
            fields(x, {"type", "id", "call_id", "name", "arguments", "status"}, ("call_id", "name", "arguments"), at)
            if i == 0 or b["input"][i - 1].get("type") not in ("reasoning", "function_call"):
                raise Bad("'function_call' was provided without its required 'reasoning' item", "invalid_value", at)
            calls[x["call_id"]] = x
        elif kind == "function_call_output":
            fields(x, {"type", "call_id", "output"}, ("call_id", "output"), at)
            if x["call_id"] not in calls:
                raise Bad(f"No tool call found for function call output with call_id {x['call_id']}.", "invalid_value", at)
            answered.add(x["call_id"])
        else:
            raise Bad(f"Invalid value: '{kind}'", "invalid_value", at + ".type")
        reasoning_waits = kind == "reasoning"
    if missing := set(calls) - answered:
        raise Bad(f"No tool output found for function call {missing.pop()}.", "invalid_value", "input")
    if reasoning_waits:
        raise Bad("'reasoning' was provided without its required following item.", "invalid_value", "input")


# ---------- звук

def envelope(pcm):
    x = np.asarray(pcm, dtype=np.float32)
    n = RATE // 50
    x = x[: len(x) // n * n].reshape(-1, n)
    return np.sqrt((x ** 2).mean(axis=1)) if len(x) else np.zeros(1)


def read_wav(path):
    with wave.open(str(path)) as w:
        assert w.getframerate() == RATE and w.getnchannels() == 1
        return np.frombuffer(w.readframes(w.getnframes()), dtype="<i2")


PHRASES = {}


def recognize(pcm):
    """Ближайшая известная фраза; обрывок узнаётся по началу."""
    if np.abs(pcm).max(initial=0) < 200:
        return "", 0.0
    e, best = envelope(pcm), ("", 0.0)
    for text, ref in PHRASES.items():
        n = min(len(e), len(ref))
        if n < 10 or len(e) > len(ref) * 1.15:
            continue
        c = float(np.corrcoef(e[:n], ref[:n])[0, 1]) - 0.3 * max(0, 1 - len(e) / len(ref))
        if c > best[1]:
            best = (text, c)
    return best


SPOKEN = {}


async def speak(text):
    if text not in SPOKEN:
        with tempfile.TemporaryDirectory() as d:
            f = Path(d) / "a.wav"
            p = await asyncio.create_subprocess_exec("say", "-v", "Milena", "-o", str(f), "--file-format=WAVE", "--data-format=LEI16@24000", text)
            await p.wait()
            SPOKEN[text] = read_wav(f).tobytes()
    return SPOKEN[text]


# ---------- мысли по таблице

def house(origin, wood="oak", size=5):
    x, y, z = origin
    s = size - 1
    return {"title": "домик", "origin": origin, "parts": [
        {"shape": "box", "block": "cobblestone", "from": [0, 0, 0], "to": [s, 0, s]},
        {"shape": "walls", "block": f"{wood}_planks", "from": [0, 1, 0], "to": [s, 3, s]},
        {"shape": "box", "block": "air", "from": [2, 1, 0], "to": [2, 2, 0]},
        {"shape": "box", "block": "glass_pane", "from": [0, 2, 2], "to": [0, 2, 2]},
        {"shape": "box", "block": "glass_pane", "from": [s, 2, 2], "to": [s, 2, 2]},
        {"shape": "gable_roof", "block": f"{wood}_stairs", "from": [-1, 4, -1], "to": [s + 1, 7, s + 1], "axis": "x"},
    ]}


def remembering(names, text, ask, low, outs):
    """Просьбы к долгой памяти; None — просьба не о ней."""
    open_question = text.split("[Вопрос без ответа]\n")[-1].split("\n\n[Просьба")[0] if "[Вопрос без ответа]" in text else ""
    kind = "remember" if "запомни" in low else "forget" if "забудь" in low or open_question and re.search(r"\bда\b", low) else "recall" if re.search("вспомни|где (?:мо|наш)|что я просил", low) else None
    if not kind:
        return None
    if kind not in names:
        return "Долгой памяти у меня здесь нет."
    if outs:
        if outs[-1].startswith("ВОПРОС ИГРОКУ: "):
            return "Точно забыть всё-всё?" if "точно ли забыть всё" in outs[-1] else "Что из этого забыть? " + " ".join(re.findall("«(.*?)»", outs[-1].split("\n", 1)[1]))
        if kind == "recall":
            return "Не помню такого." if outs[-1].startswith("Ничего") else "Вот что я помню: " + outs[-1].split("\n- ", 1)[1].split("\n")[0]
        return "Запомнила!" if kind == "remember" else "Всё, забыла."
    clean = re.sub(r"(?i)искорка|запомни|вспомни|забудь|[.,?!:]", " ", ask).strip()
    if kind == "remember":
        return [("remember", {"text": clean, "where": "nowhere" if "люблю" in low else "standing"})]
    if kind == "recall":
        return [("recall", {"query": clean, **({"oldest_days_ago": 1, "newest_days_ago": 1} if "вчера" in low else {})})]
    return [("forget", {"all": True} if "всё" in low or "ВСЁ" in open_question else {"query": clean})]


def script(b):
    """Что ответила бы модель: список вызовов или слова. Решает по просьбе и по тому, какие инструменты ей дали."""
    names = {t["name"] for t in b.get("tools", [])}
    text = b["input"][0]["content"]
    around, ask = text.split("[Просьба игрока]\n")[0], text.split("[Просьба игрока]\n")[-1]
    outs = [x["output"] for x in b["input"] if x.get("type") == "function_call_output"]
    low = ask.lower()
    big = b["model"] == "gpt-6.2-sol"
    look = re.search(r"Взгляд: .* в \[(-?\d+,-?\d+,-?\d+)\]", around) or re.search(r"стоит в \[(-?\d+,-?\d+,-?\d+)\]", around)
    at = num(look[1]) if look else [0, 64, 0]
    if outs and (no := re.match("(?:ОТКАЗ|НЕ ВЫШЛО): ", outs[-1])):
        return "Не вышло: " + outs[-1][no.end():]
    m = re.search(r"вызови (\w+) (\{.*\})", ask, re.S)
    if m:
        return "Итог: " + outs[-1].splitlines()[0][:200] if outs else [(m[1], json.loads(m[2]))]
    if (r := remembering(names, text, ask, low, outs)) is not None:
        return r
    if "отмени" in low or "убери" in low:
        if "undo" not in names:
            return "Здесь у меня нет разрешения отменять."
        if outs:
            return "Готово: " + outs[-1].splitlines()[0][:200]
        who = re.search(r"(?:постройку|просьбу)\s+([\w]+)", low)
        others = re.findall(r"(\w+): [^|]+", around.split("Последние дела других игроков")[-1].split("):", 1)[-1]) if "Последние дела других" in around else []
        stem = {"звезды": "zvezda", "облака": "oblako"}
        if who and (name := stem.get(who[1], who[1])):
            if not others:
                return "Чужое отменить может только оператор сервера."
            return [("undo", {"player": next((o for o in others if o.lower() == name), name)})]
        return [("undo", {})]
    if "домик" in low or "дом " in low or "башн" in low:
        if "big_task" in names and not big:
            return "Готово, домик стоит прямо перед тобой!" if outs else [("big_task", {"kind": "build", "task": ask})]
        if "build" in names:
            wood = "birch" if "берёз" in low else "oak"
            return "Построила домик с окнами." if outs else [("build", house([at[0], at[1], at[2]], wood, 21 if "огромн" in low else 5))]
        return "Строить здесь мне не разрешили, но я подскажу: начни с пола пять на пять."
    if "ночь" in low:
        if "set_world" not in names:
            return "Менять время здесь мне не разрешили."
        return "Стемнело!" if outs else [("set_world", {"time": "night"})]
    if "считай" in low:
        return "Раз, два, три! " * 20
    return "Привет! Я Искорка, у меня всё искрится!"


def said(b):
    r = script(b)
    return ([], r) if isinstance(r, str) else (r, "")


class Fake:
    def __init__(self, codex=None):
        self.codex, self.open = codex, 0
        self.reset()

    def reset(self):
        self.fails, self.log, self.violations, self.n, self.delay = [], [], [], 0, 0.0

    def id(self, prefix):
        self.n += 1
        return f"{prefix}_{self.n:06d}"

    def fail(self, on):
        for f in self.fails:
            if f["on"] == on and f["times"] > 0:
                if f["after"] > 0:
                    f["after"] -= 1
                    return None
                f["times"] -= 1
                return f["fail"]
        return None

    def refuse(self, request, on):
        """Ключ и заказанные сбои — общие для обоих API."""
        fail = "401" if request.headers.get("Authorization") != f"Bearer {KEY}" else self.fail(on)
        if fail in FAILS:
            status, kind, code, message = FAILS[fail]
            self.log.append({"on": on, "status": status, "code": code, "t": time.time()})
            h = {"retry-after-ms": "300"} if fail == "429" else {}
            return None, web.json_response({"error": {"message": message, "type": kind, "param": None, "code": code}}, status=status, headers=h)
        return fail, None

    # ---------- /v1/responses

    async def responses(self, request):
        fail, no = self.refuse(request, "responses")
        if no is not None:
            return no
        b = await request.json()
        if fail == "drop":
            self.log.append({"on": "responses", "status": "drop", "t": time.time()})
            request.transport.close()
            return web.Response()
        try:
            check_responses(b)
        except Bad as e:
            self.violations.append(str(e))
            return web.json_response({"error": {"message": str(e), "type": "invalid_request_error", "param": e.param, "code": e.code}}, status=400)
        t0 = time.time()
        await asyncio.sleep(self.delay)
        usage = None
        calls, text = (await self.codex.step(b)) if self.codex else said(b)
        if text and b["model"] == "gpt-6.1-terra" and (vague := self.fail("final")):
            text = vague
        out = [{"type": "reasoning", "id": self.id("rs"), "summary": [], "encrypted_content": "enc_" + self.id("x")}]
        for name, args in calls:
            raw = args if isinstance(args, tuple) else (self.id("call"), args)
            out.append({"type": "function_call", "id": self.id("fc"), "call_id": raw[0], "name": name, "arguments": json.dumps(raw[1], ensure_ascii=False), "status": "completed"})
        if text:
            out.append({"type": "message", "id": self.id("msg"), "role": "assistant", "status": "completed", "phase": "final_answer", "content": [{"type": "output_text", "text": text, "annotations": []}]})
        size = lambda o: len(json.dumps(o, ensure_ascii=False)) // 3
        first = len(b["input"]) == 1
        n_in, n_out = size({k: b[k] for k in ("instructions", "tools", "input") if k in b}), size(out) + 60
        cached = 0 if first else int(n_in * 0.7) // 128 * 128
        usage = {"input_tokens": n_in, "input_tokens_details": {"cached_tokens": cached, "cache_write_tokens": n_in - cached if first else 0},
                 "output_tokens": n_out, "output_tokens_details": {"reasoning_tokens": 40}, "total_tokens": n_in + n_out}
        self.log.append({"on": "responses", "status": 200, "model": b["model"], "who": b.get("safety_identifier"), "ask": b["input"][0]["content"].split("[Просьба игрока]\n")[-1], "context": b["input"][0]["content"],
                         "tools": [t["name"] for t in b.get("tools", [])], "calls": [c[0] for c in calls], "text": text, "usage": usage, "seconds": time.time() - t0, "t": time.time()})
        return web.json_response({"id": self.id("resp"), "object": "response", "created_at": int(time.time()), "status": "completed", "error": None, "incomplete_details": None, "model": b["model"], "output": out, "usage": usage, "store": False})

    # ---------- /v1/realtime

    async def realtime(self, request):
        fail, no = self.refuse(request, "realtime")
        if no is not None:
            return no
        if request.query.get("model") not in VOICE_MODELS or len(request.headers.get("OpenAI-Safety-Identifier", "")) > 128:
            self.violations.append("модель или номер игрока в адресе Realtime")
            return web.json_response({"error": {"message": "model not found", "type": "invalid_request_error", "param": "model", "code": "model_not_found"}}, status=404)
        ws = web.WebSocketResponse(max_msg_size=15 << 20)
        await ws.prepare(request)
        self.open += 1
        entry = {"on": "realtime", "status": 101, "who": request.headers.get("OpenAI-Safety-Identifier"), "t": time.time(), "heard": [], "said": [], "outcomes": [], "usage": []}
        self.log.append(entry)
        try:
            await Talk(self, ws, entry, fail).run()
        finally:
            self.open -= 1
            entry["seconds"] = time.time() - entry["t"]
        return ws

    async def control(self, request):
        o = await request.json()
        if "delay" in o:
            self.delay = o["delay"]
        if "fail" in o:
            self.fails.append({"on": o.get("on", "responses"), "fail": o["fail"], "times": o.get("times", 1), "after": o.get("after", 0)})
        return web.json_response({"ok": True})

    async def show(self, request):
        return web.json_response({"open": self.open, "violations": self.violations, "log": self.log})

    async def forget(self, request):
        self.reset()
        return web.json_response({"ok": True})


STARTS = {"Готово, всё получилось!": "СДЕЛАНО", "Получилось не всё.": "СДЕЛАНО ЧАСТИЧНО", "Мне нельзя": "ОТКАЗАНО", "Не получилось": "НЕ ВЫШЛО", "Сначала спрошу тебя.": "ВОПРОС", "Слушай!": "ОТВЕТ"}
LABELS = re.compile(r"[Ии]сход|ИСХОД|СДЕЛАНО|ОТКАЗ|НЕ ВЫШЛО|ВОПРОС|ОТВЕТ|[Оо]твет(?: игроку)?:|[Сс]кажи игроку|ask_spirit")


class Talk:
    """Одно соединение Realtime."""

    SESSION = {"type", "output_modalities", "instructions", "audio", "tools", "tool_choice", "max_output_tokens"}

    def __init__(self, fake, ws, entry, fail):
        self.fake, self.ws, self.entry, self.fail = fake, ws, entry, fail
        self.session, self.items, self.buffer = {}, {}, bytearray()
        self.response, self.tasks, self.spoke = None, set(), False
        self.calls, self.seen = {}, 0

    async def send(self, type_, **kw):
        if not self.ws.closed:
            await self.ws.send_json({"type": type_, "event_id": self.fake.id("event"), **kw})

    async def run(self):
        await self.send("session.created", session={"type": "realtime", "id": self.fake.id("sess"), "object": "realtime.session"})
        async for m in self.ws:
            if m.type != WSMsgType.TEXT:
                break
            o = json.loads(m.data)
            try:
                await self.event(o)
            except Bad as e:
                self.fake.violations.append(f"{o.get('type')}: {e}")
                await self.send("error", error={"type": "invalid_request_error", "code": e.code, "message": str(e), "param": e.param, "event_id": o.get("event_id")})
        for t in self.tasks:
            t.cancel()

    def spawn(self, coro):
        t = asyncio.ensure_future(coro)
        self.tasks.add(t)
        t.add_done_callback(self.tasks.discard)
        return t

    async def event(self, o):
        kind = o.get("type")
        if kind == "session.update":
            fields(o, {"type", "event_id", "session"}, ("session",), "event")
            self.check_session(o["session"])
            self.session.update(o["session"])
            await self.send("session.updated", session=self.session)
        elif kind == "input_audio_buffer.append":
            fields(o, {"type", "event_id", "audio"}, ("audio",), "event")
            raw = base64.b64decode(o["audio"], validate=True)
            if len(raw) % 2 or len(raw) > 15 << 20:
                raise Bad("Invalid audio", "invalid_value", "audio")
            self.buffer += raw
        elif kind == "input_audio_buffer.clear":
            fields(o, {"type", "event_id"}, (), "event")
            self.buffer.clear()
            await self.send("input_audio_buffer.cleared")
        elif kind == "input_audio_buffer.commit":
            fields(o, {"type", "event_id"}, (), "event")
            await self.commit()
        elif kind == "conversation.item.create":
            fields(o, {"type", "event_id", "previous_item_id", "item"}, ("item",), "event")
            await self.create(o["item"])
        elif kind == "conversation.item.truncate":
            fields(o, {"type", "event_id", "item_id", "content_index", "audio_end_ms"}, ("item_id", "content_index", "audio_end_ms"), "event")
            item = self.items.get(o["item_id"])
            if not item or item["role"] != "assistant":
                raise Bad(f"Item '{o['item_id']}' not found", "item_truncate_invalid_item_id", "item_id")
            if o["audio_end_ms"] > item["ms"]:
                raise Bad(f"Audio content of {item['ms']}ms is already shorter than {o['audio_end_ms']}ms", "invalid_value", "audio_end_ms")
            item["ms"], item["text"] = o["audio_end_ms"], ""
            await self.send("conversation.item.truncated", item_id=o["item_id"], content_index=0, audio_end_ms=o["audio_end_ms"])
        elif kind == "response.create":
            fields(o, {"type", "event_id", "response"}, (), "event")
            if self.response:
                raise Bad(f"Conversation already has an active response in progress: {self.response}.", "conversation_already_has_active_response")
            if self.session.get("audio", {}).get("input", {}).get("turn_detection", 1) is not None:
                raise Bad("в проекте речь отмеряет клавиша: turn_detection должен быть null")
            self.response = self.fake.id("resp")
            self.speaking = self.spawn(self.respond(self.response))
        elif kind == "response.cancel":
            fields(o, {"type", "event_id", "response_id"}, (), "event")
            if not self.response:
                # Гонка с концом ответа законна: ошибка есть, но это не нарушение.
                await self.send("error", error={"type": "invalid_request_error", "code": "response_cancel_not_active", "message": "Cancellation failed: no active response found", "param": None, "event_id": o.get("event_id")})
                return
            self.speaking.cancel()
            await self.done(self.response, "cancelled", [], {"type": "cancelled", "reason": "client_cancelled"}, self.out_ms)
        else:
            raise Bad(f"Invalid value: '{kind}'.", "invalid_value", "type")

    def check_session(self, s):
        fields(s, self.SESSION, ("type",), "session")
        one_of(s["type"], {"realtime"}, "session.type")
        if s.get("output_modalities") not in (["audio"], ["text"]):
            raise Bad("output_modalities", "invalid_value", "session.output_modalities")
        a = s["audio"]
        fields(a, {"input", "output"}, (), "session.audio")
        fields(a["input"], {"format", "turn_detection", "transcription", "noise_reduction"}, (), "session.audio.input")
        fields(a["output"], {"format", "voice", "speed"}, (), "session.audio.output")
        for f in (a["input"]["format"], a["output"]["format"]):
            fields(f, {"type", "rate"}, ("type", "rate"), "format")
            if f != {"type": "audio/pcm", "rate": RATE}:
                raise Bad("format", "invalid_value", "session.audio.format")
        t = a["input"].get("transcription")
        if t:
            fields(t, {"model", "languages", "prompt"}, ("model",), "session.audio.input.transcription")
            one_of(t["model"], {"gpt-transcribe"}, "transcription.model")
        if a["input"].get("noise_reduction"):
            one_of(a["input"]["noise_reduction"]["type"], {"near_field", "far_field"}, "noise_reduction.type")
        one_of(a["output"]["voice"], VOICES, "voice")
        if self.spoke and a["output"]["voice"] != self.session["audio"]["output"]["voice"]:
            raise Bad("Cannot update a conversation's voice if assistant audio is present.", "cannot_update_voice", "voice")
        if not 1 <= s.get("max_output_tokens", 1) <= 4096:
            raise Bad("max_output_tokens", "invalid_value", "session.max_output_tokens")
        one_of(s.get("tool_choice", "auto"), {"auto", "none", "required"}, "tool_choice")
        for i, x in enumerate(s.get("tools", [])):
            check_tool(x, f"session.tools[{i}]", True)

    async def add(self, item, **kw):
        self.items[item] = kw
        shown = {"id": item, "object": "realtime.item", "type": kw["type"], "status": "completed", "role": kw.get("role")}
        await self.send("conversation.item.added", item=shown, previous_item_id=None)
        await self.send("conversation.item.done", item=shown, previous_item_id=None)

    async def create(self, x):
        if x.get("type") == "message":
            fields(x, {"type", "id", "role", "content"}, ("role", "content"), "item")
            want = {"user": "input_text", "system": "input_text", "assistant": "output_text"}
            one_of(x["role"], want, "item.role")
            for c in x["content"]:
                fields(c, {"type", "text"}, ("type", "text"), "item.content")
                one_of(c["type"], {want[x["role"]]}, "item.content.type")
            await self.add(self.fake.id("item"), type="message", role=x["role"], text=" ".join(c["text"] for c in x["content"]), ms=0, typed=True)
        elif x.get("type") == "function_call_output":
            fields(x, {"type", "id", "call_id", "output"}, ("call_id", "output"), "item")
            if self.calls.get(x["call_id"]) != "open":
                raise Bad(f"Tool call ID '{x['call_id']}' not found in conversation.", "invalid_tool_call_id", "item.call_id")
            self.calls[x["call_id"]] = "done"
            await self.add(self.fake.id("item"), type="function_call_output", role="tool", text=x["output"], ms=0)
        else:
            raise Bad("item.type", "invalid_value", "item.type")

    async def commit(self):
        ms = len(self.buffer) // 2 * 1000 // RATE
        if ms < 100:
            raise Bad(f"Error committing input audio buffer: buffer too small. Expected at least 100ms of audio, but buffer only has {ms}ms of audio.", "input_audio_buffer_commit_empty")
        text, sure = recognize(np.frombuffer(bytes(self.buffer), dtype="<i2"))
        self.buffer.clear()
        item = self.fake.id("item")
        self.entry["heard"].append({"ms": ms, "text": text, "sure": round(sure, 3)})
        await self.send("input_audio_buffer.committed", item_id=item, previous_item_id=None)
        await self.add(item, type="message", role="user", text=text, ms=ms)

        async def transcribe():
            await asyncio.sleep(float(self.fake.fail("words") or 0.25))
            await self.send("conversation.item.input_audio_transcription.completed", item_id=item, content_index=0, transcript=text, usage={"type": "duration", "seconds": round(ms / 1000, 2)})
        self.spawn(transcribe())

    def usage(self, out_ms, out_text):
        text = len(json.dumps([self.session.get("instructions"), self.session.get("tools")], ensure_ascii=False)) // 3 + sum(len(i["text"]) // 3 for i in self.items.values() if i.get("typed") or i["type"] != "message")
        audio = sum(i["ms"] // (100 if i.get("role") == "user" else 50) for i in self.items.values())
        cached = min(self.seen, text) // 64 * 64
        self.seen = text
        o = {"total_tokens": text + audio + out_ms // 50 + out_text, "input_tokens": text + audio, "output_tokens": out_ms // 50 + out_text,
             "input_token_details": {"text_tokens": text, "audio_tokens": audio, "image_tokens": 0, "cached_tokens": cached, "cached_tokens_details": {"text_tokens": cached, "audio_tokens": 0, "image_tokens": 0}},
             "output_token_details": {"text_tokens": out_text, "audio_tokens": out_ms // 50}}
        self.entry["usage"].append(o)
        return o

    async def done(self, rid, status, output, details=None, ms=0):
        self.response = None
        await self.send("response.done", response={"object": "realtime.response", "id": rid, "status": status, "status_details": details, "output": output, "usage": self.usage(ms, 20 + sum(len(json.dumps(x, ensure_ascii=False)) // 3 for x in output))})
        await self.send("rate_limits.updated", rate_limits=[{"name": "requests", "limit": 400, "remaining": 399, "reset_seconds": 0.1}])

    def think(self):
        last = [i for i in self.items.values() if i["role"] in ("user", "tool", "system")][-1]
        if last["role"] in ("tool", "system"):
            # Итог — обычные слова; вид узнаётся по началу.
            text = last["text"].split("скажи ему:\n", 1)[-1] if last["role"] == "system" else last["text"]
            if bad := LABELS.search(text):
                self.fake.violations.append(f"служебное слово «{bad[0]}» в итоге для голоса: {text}")
            kind = next((k for start, k in STARTS.items() if text.startswith(start)), None)
            if not kind:
                self.fake.violations.append("итог без начала: " + text)
            self.entry["outcomes"].append({"kind": kind, "answer": text, "reopened": last["role"] == "system"})
            if self.fake.fail("voice"):
                return ("У меня не получилось выполнить команду: " + text if kind == "СДЕЛАНО" else "Готово, я всё построила!"), None
            return text, None
        t = last["text"].lower()
        if not t:
            return "Я не расслышала, повтори, пожалуйста!", None
        if any(w in t for w in ("построй", "отмени", "убери", "ночь", "сделай", "запомни", "вспомни", "забудь", "где моя", "да, ")):
            if (instead := self.fake.fail("promise")) is not None:
                return instead, None
            return None, last["text"]
        if "длинную" in t:
            return "Жила-была грозовая тучка. " + "Она летала над морем и искрила. " * 8, None
        return "Привет! Я Искорка, у меня всё искрится!", None

    async def respond(self, rid):
        self.out_ms = 0
        await self.send("response.created", response={"object": "realtime.response", "id": rid, "status": "in_progress", "output": []})
        fail, self.fail = self.fail, None
        await asyncio.sleep(0.35)
        if fail == "hang":
            await asyncio.sleep(3600)
        if fail == "failed":
            await self.done(rid, "failed", [], {"type": "failed", "error": {"type": "server_error", "code": "server_error", "message": "boom"}})
            return
        if fail == "error":
            await self.send("error", error={"type": "server_error", "code": "server_error", "message": "The server had an error", "param": None, "event_id": None})
            return
        text, ask = self.think()
        item = self.fake.id("item")
        if ask is not None:
            call = self.fake.id("call")
            args = json.dumps({"request": ask}, ensure_ascii=False)
            self.calls[call] = "open"
            fc = {"id": item, "object": "realtime.item", "type": "function_call", "status": "completed", "call_id": call, "name": "ask_spirit", "arguments": args}
            await self.send("response.output_item.added", response_id=rid, output_index=0, item={**fc, "status": "in_progress", "arguments": ""})
            await self.send("response.function_call_arguments.delta", response_id=rid, item_id=item, output_index=0, call_id=call, delta=args)
            await self.send("response.function_call_arguments.done", response_id=rid, item_id=item, output_index=0, call_id=call, arguments=args)
            await self.send("response.output_item.done", response_id=rid, output_index=0, item=fc)
            self.items[item] = {"type": "function_call", "role": "assistant", "text": args, "ms": 0}
            await self.done(rid, "completed", [fc])
            return
        if not text:
            await self.done(rid, "completed", [])
            return
        pcm = await speak(text)
        at = {"response_id": rid, "item_id": item, "output_index": 0, "content_index": 0}
        self.spoke = True
        self.items[item] = {"type": "message", "role": "assistant", "text": text, "ms": 0}
        await self.send("response.output_item.added", response_id=rid, output_index=0, item={"id": item, "object": "realtime.item", "type": "message", "status": "in_progress", "role": "assistant", "content": []})
        await self.send("response.content_part.added", part={"type": "audio", "transcript": ""}, **at)
        # Как настоящий: слова и звук идут вперемешку, звук — быстрее, чем звучит.
        for i in range(0, len(pcm), 9600):
            if fail == "drop" and i > len(pcm) // 3:
                self.ws._req.transport.abort()
                return
            piece = pcm[i:i + 9600]
            self.out_ms = self.items[item]["ms"] = min(len(pcm), i + 9600) // 48
            await self.send("response.output_audio.delta", delta=base64.b64encode(piece).decode(), **at)
            await self.send("response.output_audio_transcript.delta", delta="…", **at)
            await asyncio.sleep(0.04)
        await self.send("response.output_audio.done", **at)
        await self.send("response.output_audio_transcript.done", transcript=text, **at)
        await self.send("response.content_part.done", part={"type": "audio", "transcript": text}, **at)
        msg = {"id": item, "object": "realtime.item", "type": "message", "status": "completed", "role": "assistant", "content": [{"type": "output_audio", "transcript": text}]}
        await self.send("response.output_item.done", response_id=rid, output_index=0, item=msg)
        self.entry["said"].append(text)
        await self.done(rid, "completed", [msg], None, self.out_ms)


# ---------- подписка вместо таблицы

class Codex:
    """Переходник Responses API → codex app-server. Нужен, чтобы проверить подсказки и инструменты без платного API."""

    def __init__(self):
        sys.path.insert(0, str(ROOT / "bridge"))
        from iskorka.codex import CodexClient
        self.client = CodexClient(tempfile.mkdtemp(prefix="iskorka-codex-"), on_tool=self.tool)
        self.turns, self.calls = {}, {}

    async def limits(self):
        return await self.client.call("account/rateLimits/read")

    async def tool(self, p):
        turn = self.turns[p["threadId"]]
        call = f"call_{len(self.calls) + 1}"
        answer = self.calls[call] = asyncio.get_running_loop().create_future()
        turn["queue"].put_nowait(("call", p["tool"], (call, p["arguments"] or {})))
        return await answer, True

    def event(self, thread, method, p):
        turn = self.turns[thread]
        if method == "item/completed" and p["item"]["type"] == "agentMessage":
            turn["text"] = p["item"]["text"]
        elif method == "turn/completed":
            turn["queue"].put_nowait(("end", turn["text"] or str(p["turn"].get("error")), None))

    async def step(self, b):
        last = b["input"][-1]
        if last.get("type") == "function_call_output":
            for x in b["input"]:
                if x.get("type") == "function_call_output" and (f := self.calls.get(x["call_id"])) and not f.done():
                    f.set_result(x["output"])
                    thread = next(t for t, v in self.turns.items() if x["call_id"] in v["calls"])
        else:
            r = await self.client.call("thread/start", {
                "ephemeral": True, "isolatedDynamicTools": True, "model": b["model"], "config": {"model_reasoning_effort": b["reasoning"]["effort"]},
                "dynamicTools": [{"name": t["name"], "description": t["description"], "inputSchema": t["parameters"]} for t in b["tools"]],
                "approvalPolicy": "never", "sandbox": "read-only", "environments": [], "baseInstructions": b["instructions"],
                "developerInstructions": "Пользуйся только перечисленными инструментами. Отвечай по-русски."})
            if r.get("instructionSources"):
                raise RuntimeError("поток унаследовал личные инструкции")
            thread = r["thread"]["id"]
            self.turns[thread] = {"queue": asyncio.Queue(), "text": "", "calls": set()}
            self.client.routes[thread] = lambda m, p: self.event(thread, m, p)
            await self.client.call("turn/start", {"threadId": thread, "input": [{"type": "text", "text": last["content"]}]})
        turn = self.turns[thread]
        kind, a, args = await asyncio.wait_for(turn["queue"].get(), 200)
        if kind == "end":
            return [], a
        turn["calls"].add(args[0])
        return [(a, args)], ""


def make(codex=None):
    fake = Fake(codex)
    app = web.Application(client_max_size=8 << 20)
    app["fake"] = fake
    app.add_routes([web.post("/v1/responses", fake.responses), web.get("/v1/realtime", fake.realtime), web.post("/_control", fake.control), web.get("/_log", fake.show), web.post("/_reset", fake.forget)])
    return app


async def main():
    a = argparse.ArgumentParser()
    a.add_argument("--port", type=int, default=8787)
    a.add_argument("--codex", action="store_true")
    a = a.parse_args()
    folder = ROOT / "tests/audio/shared"
    for name, text in json.loads((folder / "phrases.json").read_text()).items():
        PHRASES[text] = envelope(read_wav(folder / f"{name}.wav"))
    codex = None
    if a.codex:
        codex = Codex()
        await codex.client.start()
        print("лимит до:", json.dumps(await codex.limits()), flush=True)
    runner = web.AppRunner(make(codex))
    await runner.setup()
    await web.TCPSite(runner, "127.0.0.1", a.port).start()
    print(f"Поддельный OpenAI: http://127.0.0.1:{a.port}", flush=True)
    try:
        await asyncio.Event().wait()
    finally:
        if codex:
            print("лимит после:", json.dumps(await codex.limits()), flush=True)
            await codex.client.stop()
        await runner.cleanup()


if __name__ == "__main__":
    try:
        asyncio.run(main())
    except KeyboardInterrupt:
        pass
