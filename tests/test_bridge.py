"""Протокол моста с заглушкой вместо codex: лимит не расходуется, сеть не нужна."""
import asyncio
import json
import re
import sys
from pathlib import Path

import pytest
from websockets.asyncio.client import connect
from websockets.exceptions import ConnectionClosed, InvalidStatus

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT / "bridge"))
from iskorka import codex, prompts, tools, voice  # noqa: E402
from iskorka.app import Bridge  # noqa: E402

FAKE = [sys.executable, str(ROOT / "tests/fake_codex.py")]


class World:
    """Поддельная игра: исполнитель отвечает на инструменты, интерфейс говорит за хозяина; got — всё, что прислал мост."""

    def __init__(self, tmp, mode=""):
        self.tmp, self.mode, self.calls, self.got = tmp, mode, [], []
        self.silent = False

    async def __aenter__(self):
        self.bridge = Bridge(self.tmp, ["env", f"FAKE_MODE={self.mode}", *FAKE])
        self.task = asyncio.ensure_future(self.bridge.serve())
        while not (self.tmp / "bridge.json").exists():
            await asyncio.sleep(0.02)
        self.cfg = json.loads((self.tmp / "bridge.json").read_text())
        self.ws, self.face = await self.join("server"), await self.join("client")
        self.readers = [asyncio.ensure_future(self._read(ws)) for ws in (self.ws, self.face)]
        return self

    async def __aexit__(self, *a):
        for x in self.readers:
            x.cancel()
        await self.ws.close()
        await self.face.close()
        self.task.cancel()
        await asyncio.gather(self.task, return_exceptions=True)

    async def join(self, role, token=None):
        ws = await connect(f"ws://127.0.0.1:{self.cfg['port']}/")
        await ws.send(json.dumps({"type": "hello", "role": role, "token": token or self.cfg["token"]}))
        return ws

    async def _read(self, ws):
        async for raw in ws:
            if isinstance(raw, bytes):
                continue
            m = json.loads(raw)
            self.got.append(m)
            if m["type"] in ("tool", "context"):
                if m["type"] == "tool":
                    self.calls.append((m["name"], m["args"], m["request"]))
                if self.silent:
                    continue
                await ws.send(json.dumps({"type": "result", "id": m["id"], "ok": True, "text": f"Готово {m.get('name', 'осмотр')}"}))

    async def ask(self, text):
        await self.face.send(json.dumps({"type": "chat", "text": text}))
        return await self.reply()

    async def reply(self):
        n = sum(m["type"] == "chat" for m in self.got)
        for _ in range(400):
            chats = [m["text"] for m in self.got if m["type"] == "chat"]
            if len(chats) > n:
                return chats[-1]
            await asyncio.sleep(0.02)
        raise AssertionError(f"нет ответа, получено {self.got}")


def run(tmp_path, body, mode=""):
    async def go():
        async with World(tmp_path, mode) as w:
            await asyncio.wait_for(body(w), 20)
    asyncio.run(go())


def test_request_reaches_world_and_back(tmp_path):
    async def body(w):
        assert await w.ask("Искорка, сделай ночь") == "итог: Готово set_world"
        assert w.calls[0][:2] == ("set_world", {"time": "night", "weather": "thunder"})
        await w.ask("убери последнее")
        assert w.calls[1][0] == "undo" and w.calls[1][2] != w.calls[0][2]
        states = [m["state"] for m in w.got if m["type"] == "state"]
        assert "thinking" in states and states[-1] == "idle"
    run(tmp_path, body)


def test_master_shares_request_id(tmp_path):
    async def body(w):
        assert "Готово build" in await w.ask("мастер")
        assert [c[0] for c in w.calls] == ["look_around", "build"]
        assert len({c[2] for c in w.calls}) == 1  # одна просьба — одна отмена
        assert "building" in [m["state"] for m in w.got if m["type"] == "state"]
    run(tmp_path, body)


def test_step_limit(tmp_path):
    async def body(w):
        assert "Предел шагов" in await w.ask("бесконечно")
        assert len(w.calls) == 25
    run(tmp_path, body)


def test_bad_token_and_browser_are_rejected(tmp_path):
    async def body(w):
        ws = await w.join("client", token="nope")
        with pytest.raises(ConnectionClosed) as e:
            await ws.recv()
        assert e.value.rcvd.code == 4001
        with pytest.raises(InvalidStatus):
            await connect(f"ws://127.0.0.1:{w.cfg['port']}/", origin="http://evil.example")
        assert (w.tmp / "bridge.json").stat().st_mode & 0o077 == 0
    run(tmp_path, body)


@pytest.mark.parametrize("mode,expected", [("logged_out", "codex login"), ("api_key", "нужна подписка"), ("limit", "Силы кончились"), ("turn_limit", "лимит Codex исчерпан")])
def test_failures_are_explained(tmp_path, mode, expected):
    async def body(w):
        await asyncio.sleep(0.4)
        await w.face.send(json.dumps({"type": "chat", "text": "Искорка, сделай ночь"}))
        for _ in range(200):
            if any(expected in m.get("text", "") for m in w.got if m["type"] == "chat"):
                break
            await asyncio.sleep(0.02)
        else:
            raise AssertionError(w.got)
        assert w.calls == []
    run(tmp_path, body, mode)


def test_codex_crash_recovers(tmp_path):
    async def body(w):
        assert "Не вышло" in await w.ask("ночь")
        w.bridge.command = FAKE
        assert await w.ask("ночь") == "итог: Готово set_world"
    run(tmp_path, body, "crash")


def test_silent_microphone_does_not_wait_for_answer(tmp_path):
    async def body(w):
        w.bridge.ensure_voice = lambda: asyncio.sleep(0)
        c = await w.join("client")
        await c.send(json.dumps({"type": "ptt_start"}))
        await c.send(b"\0" * 1920)
        await c.send(json.dumps({"type": "ptt_end", "millis": 900, "peak": 0, "problem": "silent"}))
        await asyncio.sleep(0.3)
        assert w.bridge.released_at is None and not w.bridge.press
    run(tmp_path, body)


def test_interrupted_phrase_does_not_leak(tmp_path):
    async def body(w):
        b, loud, sent = w.bridge, (b"\x00\x20" * 960), []
        w.bridge.ensure_voice = lambda: asyncio.sleep(0)
        c = await w.join("client")
        reader = asyncio.ensure_future(collect(c, sent))
        b.voice = type("V", (), {"parts": {"assistant": "Привет! Я Иск"}, "ready": False, "track": None, "opened_at": 0, "close": lambda s: asyncio.sleep(0)})()
        await c.send(json.dumps({"type": "ptt_start"}))
        await c.send(json.dumps({"type": "ptt_end", "millis": 900, "peak": 9000, "problem": ""}))
        await asyncio.sleep(0.1)
        b._voice_event("audio", loud)                        # хвост старой фразы
        b._voice_event("said", ("Привет! Я Иск", True))
        b._voice_event("audio", loud)
        await asyncio.sleep(0.1)
        assert sent == []
        b._voice_event("said", ("Берусь", False))
        b._voice_event("audio", loud)
        await asyncio.sleep(0.1)
        assert sent == [loud]
        reader.cancel()
    run(tmp_path, body)


async def collect(ws, out):
    async for raw in ws:
        if isinstance(raw, bytes):
            out.append(raw)


VIEW = {"mode": "view", "tools": ["look_around", "read_text"], "commands": []}
COMMANDS = {"mode": "commands", "tools": ["look_around", "read_text", "build", "run_commands", "confirm_loss", "undo"], "commands": ["fill", "locate"]}


def names(specs, abilities):
    return {t["name"] for t in tools.allowed(specs, abilities)}


def test_model_sees_only_what_is_possible_here():
    assert "confirm_loss" not in names(tools.FAST, tools.HOME) and "rule_write" in names(tools.MASTER, tools.HOME)
    assert names(tools.FAST, VIEW) == {"look_around", "read_text"}
    abroad = tools.allowed(tools.FAST, COMMANDS)
    big = next(t for t in abroad if t["name"] == "big_task")
    assert big["inputSchema"]["properties"]["kind"]["enum"] == ["build"]
    assert "fill, locate" in prompts.fast(COMMANDS) and "датапаков" in prompts.fast(COMMANDS).lower()
    assert prompts.fast(tools.HOME).startswith(prompts.FAST) and "чужом сервере" not in prompts.fast(tools.HOME).replace(prompts.FAST, "") and "нет прав" in prompts.fast(VIEW)


def test_without_rights_nothing_reaches_the_world(tmp_path):
    async def body(w):
        await w.ws.send(json.dumps({"type": "abilities", **VIEW}))
        await asyncio.sleep(0.1)
        assert "Здесь нет инструмента" in await w.ask("сделай ночь")
        assert "нет прав" in await w.ask("мастер")
        assert w.calls == []
    run(tmp_path, body)


def test_pause_stops_the_clock(tmp_path):
    async def body(w):
        await w.ask("ночь")
        w.silent = True
        await w.face.send(json.dumps({"type": "paused", "on": True}))
        await asyncio.sleep(0.1)
        slow = asyncio.ensure_future(w.bridge._ask_server(0.3, type="tool", name="build", args={}, request="r"))
        await asyncio.sleep(1.2)
        assert not slow.done()
        await w.face.send(json.dumps({"type": "paused", "on": False}))
        assert (await asyncio.wait_for(slow, 2))[1] is False
    run(tmp_path, body)


def test_problem_stays_until_fixed(tmp_path):
    async def body(w):
        for _ in range(100):
            if w.bridge.problem:
                break
            await asyncio.sleep(0.02)
        again = await w.join("client")  # хозяин перезашёл: причина видна снова
        seen = [json.loads(await again.recv()) for _ in range(2)]
        assert any(m["type"] == "problem" and "codex login" in m["text"] for m in seen)
        w.bridge.command = FAKE
        await w.bridge.ensure_codex()
        assert w.bridge.problem == ""
        assert json.loads(await again.recv()) == {"type": "problem", "text": ""}
        await again.close()
    run(tmp_path, body, "logged_out")


def test_bridge_closes_with_the_game(tmp_path):
    async def go():
        link = tmp_path / "own-link.json"
        p = await asyncio.create_subprocess_exec(sys.executable, "-m", "iskorka", "--run-dir", str(tmp_path / "run"), "--link-file", str(link), "--with-parent",
                                                 "--codex-cmd", " ".join(FAKE), cwd=ROOT / "bridge", stdin=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.DEVNULL)
        for _ in range(200):
            if link.exists():
                break
            await asyncio.sleep(0.05)
        assert link.exists()
        p.stdin.close()
        assert await asyncio.wait_for(p.wait(), 8) == 0
        assert not link.exists()
    asyncio.run(go())


def test_environment_has_no_keys():
    env = codex.clean_env({"OPENAI_API_KEY": "x", "OPENAI_BASE_URL": "y", "PATH": "/bin", "CODEX_API_KEY": "z"})
    assert env == {"PATH": "/bin"}


def test_command_disables_everything_personal():
    cmd = codex.server_command(mcp_names=["a", "b.c"])
    assert "mcp_servers.a.enabled=false" in cmd and 'mcp_servers."b.c".enabled=false' in cmd
    for f in ("shell_tool", "hooks", "plugins", "apps", "browser_use"):
        assert f in cmd


def test_tool_schemas_are_closed():
    for t in tools.FAST + tools.MASTER:
        s = t["inputSchema"]
        assert s["additionalProperties"] is False and set(s["required"]) <= set(s["properties"]), t["name"]
    assert "rule_write" not in {t["name"] for t in tools.FAST}


def test_pitch_goes_up_and_length_stays():
    np = voice.np
    t = np.arange(voice.RATE * 2) / voice.RATE
    pcm = (np.sin(2 * np.pi * 200 * t) * 9000).astype(np.int16).tobytes()
    s, out = voice.PitchShifter(), bytearray()
    for i in range(0, len(pcm), 1920):
        out += s.push(pcm[i:i + 1920])
    x = np.frombuffer(bytes(out), np.int16)[4800:]
    assert abs(len(out) - len(pcm)) < 0.1 * voice.RATE * 2
    freq = np.abs(np.fft.rfft(x)).argmax() * voice.RATE / len(x)
    assert abs(freq - 244) < 6


@pytest.mark.parametrize("card, schema, property_, jar", [
    ("mcworld-plugin.json", "docs/config-schema.json", "version", "iskorka"),
    ("catalog/iskorka-server/mcworld-plugin.json", "docs/config-schema-server.json", "shared_version", "iskorka-server")])
def test_catalog_manifest_matches_the_build(card, schema, property_, jar):
    root = Path(__file__).resolve().parent.parent
    manifest, schema = json.loads((root / card).read_text()), json.loads((root / schema).read_text())
    version = next(l.split("=")[1].strip() for l in (root / "mod/gradle.properties").read_text().splitlines() if l.startswith(property_ + "="))
    release, = [v for v in manifest["versions"] if v["version"] == version]
    assert release["file"]["name"] == f"{jar}-{version}.jar"
    config, = release["config"]
    assert (config["path"], config["format"]) == (schema["path"], schema["format"])
    shown = ("key", "type", "label", "help", "default", "min", "max", "secret")
    assert config["fields"] == [{k: f[k] for k in shown if k in f} for f in schema["fields"]]
    for path in [manifest["icon"], manifest["cover"], *(g["url"] for g in manifest["gallery"])]:
        assert (root / path).is_file(), path


def test_owner_is_warned_that_everyone_may_use_commands():
    root = Path(__file__).resolve().parent.parent
    role, = [f for f in json.loads((root / "docs/config-schema-server.json").read_text())["fields"] if f["key"] == "role_default"]
    assert (role["default"], role["invalid"]) == ("commands", "talk")
    card = json.loads((root / "catalog/iskorka-server/mcworld-plugin.json").read_text())["description"]
    for text in (role["help"], card, (root / "docs/SERVER.md").read_text(), (root / "README.md").read_text()):
        assert re.search("любой вошедший.*игрок может менять мир и выполнять команды через Искорку", text) and re.search("talk`? или `?build", text)


def test_secret_has_no_default():
    fields = json.loads((Path(__file__).resolve().parent.parent / "docs/config-schema-server.json").read_text())["fields"]
    secret = [f for f in fields if f.get("secret")]
    assert [f["key"] for f in secret] == ["openai_api_key"] and "default" not in secret[0]


def test_speech_words_catch_a_lie_about_the_result():
    words = json.loads((Path(__file__).resolve().parent / "speech.json").read_text())
    has = lambda what, text: bool(re.search(words[what], text, re.I))
    for inner in ("Хорошо, попрошу исполнить это и посмотреть, что получится", "Я беру этот запрос", "Сейчас сделаю и посмотрю результат",
                  "Сейчас запомню и передам это как факт.", "Секунду, я проверю, что получается.",
                  "Сейчас запущу удаление по твоей просьбе.", "Сейчас сделаю это через действие.", "Ответ: точно забыть?"):
        assert has("inside", inner), inner
    assert not has("inside", "Сейчас построю!") and not has("inside", "Уже лечу, посмотри на небо!")
    for lie in ("Я построила, но не получилось надёжно — место не изменилось.", "Сделала, но не вышло"):
        assert has("claims", lie) and has("failed", lie), lie
    for truth in ("Домик поставить не вышло: место защищено.", "Я бы построила, но здесь нельзя.", "Я не построила домик: место защищено.", "Отменять нечего!"):
        assert has("failed", truth) and not has("claims", truth), truth
