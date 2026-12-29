"""Слух и голос: realtime-сессия Codex через WebRTC. Думать и действовать ей нечем — только делегировать."""
import asyncio
import fractions
import json
import logging
import time

import av
import numpy as np
from aiortc import MediaStreamTrack, RTCConfiguration, RTCPeerConnection, RTCSessionDescription

from . import prompts

log = logging.getLogger("voice")
RATE = 48000
FRAME = 960  # 20 мс
PITCH = 1.22  # детский тон; темп не меняется


class PitchShifter:
    """Поднимает высоту, сохраняя длительность: asetrate ускоряет, atempo возвращает темп."""

    def __init__(self, factor=PITCH):
        g = av.filter.Graph()
        src = g.add_abuffer(format="s16", sample_rate=RATE, layout="mono", time_base=fractions.Fraction(1, RATE))
        chain = [src, g.add("asetrate", str(int(RATE * factor))), g.add("aresample", str(RATE)),
                 g.add("atempo", f"{1 / factor:.5f}"), g.add("aformat", "sample_fmts=s16:channel_layouts=mono"), g.add("abuffersink")]
        for a, b in zip(chain, chain[1:]):
            a.link_to(b)
        g.configure()
        self.graph, self.pts = g, 0

    def push(self, pcm: bytes) -> bytes:
        n = len(pcm) // 2
        frame = av.AudioFrame(format="s16", layout="mono", samples=n)
        frame.planes[0].update(pcm)
        frame.sample_rate, frame.pts, frame.time_base = RATE, self.pts, fractions.Fraction(1, RATE)
        self.pts += n
        self.graph.push(frame)
        out = bytearray()
        while True:
            try:
                f = self.graph.pull()
            except (av.error.BlockingIOError, av.error.EOFError):
                return bytes(out)
            out += bytes(f.planes[0])[:f.samples * 2]


def peak(pcm):
    return int(np.abs(np.frombuffer(pcm, np.int16).astype(np.int32)).max(initial=0))


class MicTrack(MediaStreamTrack):
    kind = "audio"

    def __init__(self):
        super().__init__()
        self.buf = bytearray()
        self.pts = 0
        self.next = None

    async def recv(self):
        now = time.monotonic()
        self.next = max(self.next + 0.02, now - 0.1) if self.next else now
        # Накопленное за время подключения отдаём вдвое быстрее, чтобы догнать живую речь.
        if len(self.buf) > FRAME * 2 * 5:
            self.next -= 0.01
        if self.next > now:
            await asyncio.sleep(self.next - now)
        chunk = bytes(self.buf[:FRAME * 2]).ljust(FRAME * 2, b"\0")
        del self.buf[:FRAME * 2]
        f = av.AudioFrame(format="s16", layout="mono", samples=FRAME)
        f.planes[0].update(chunk)
        f.sample_rate, f.pts, f.time_base = RATE, self.pts, fractions.Fraction(1, RATE)
        self.pts += FRAME
        return f


async def new_thread(codex):
    """Поток-хозяин realtime. Его модель не существует намеренно: собственный ход невозможен, а
    инструментов у обычного потока больше, чем разрешено Искорке. Думает изолированный поток (thinker.py)."""
    r = await codex.call("thread/start", {"ephemeral": True, "environments": [], "model": "iskorka-ears-only",
                                          "approvalPolicy": "never", "sandbox": "read-only",
                                          "baseInstructions": "Ничего не делай.", "developerInstructions": "Ничего не делай."})
    return r["thread"]["id"]


class Voice:
    """on(kind, value): audio(pcm) | heard(text, final) | said(text, final) | task(text) | closed(reason)."""

    def __init__(self, codex, on, pitch=PITCH):
        self.codex, self.on, self.pitch = codex, on, pitch
        self.pc = self.track = self.thread = None
        self.ready = False
        self.opened_at = 0
        self.parts = {"user": "", "assistant": ""}

    async def open(self, history=(), thread=None, prompt=prompts.VOICE):
        t0 = time.monotonic()
        self.track = MicTrack()
        # Без STUN: сервер сам публичный, а сбор внешних адресов стоил бы 5 секунд.
        self.pc = RTCPeerConnection(RTCConfiguration(iceServers=[]))
        self.pc.addTrack(self.track)
        channel = self.pc.createDataChannel("oai-events")
        opened = asyncio.Event()
        channel.on("open", lambda: opened.set())
        self.pc.on("track", lambda t: asyncio.ensure_future(self._listen(t)))
        self.thread = thread or await new_thread(self.codex)
        self.codex.routes[self.thread] = self._event
        await self.pc.setLocalDescription(await self.pc.createOffer())
        items = [{"role": "developer", "text": prompt}] + [{"role": r, "text": t} for r, t in history]
        await self.codex.call("thread/realtime/start", {
            "threadId": self.thread, "version": "v3", "outputModality": "audio", "includeStartupContext": False,
            "clientManagedHandoffs": True, "initialItems": items,
            "transport": {"type": "webrtc", "sdp": self.pc.localDescription.sdp}})
        await asyncio.wait_for(opened.wait(), 12)
        self.ready, self.opened_at = True, time.monotonic()
        log.info("связь открыта за %.2f с", time.monotonic() - t0)

    async def _event(self, method, p):
        if method == "thread/realtime/sdp":
            await self.pc.setRemoteDescription(RTCSessionDescription(p["sdp"], "answer"))
        elif method == "thread/realtime/transcript/delta":
            self.parts[p["role"]] = self.parts.get(p["role"], "") + p["delta"]
            self._text(p["role"], self.parts[p["role"]], False)
        elif method == "thread/realtime/transcript/done":
            self.parts[p["role"]] = ""
            self._text(p["role"], p["text"], True)
        elif method == "thread/realtime/itemAdded" and p["item"].get("type") == "handoff_request":
            self.on("task", p["item"]["input_transcript"].strip())
        elif method == "turn/started":
            try:
                await self.codex.call("turn/interrupt", {"threadId": self.thread, "turnId": p["turn"]["id"]})
            except Exception as e:
                log.debug("ход хозяина уже закончен: %s", e)
        elif method == "thread/realtime/error":
            log.warning("ошибка связи: %s", p.get("message"))
            self.on("error", p.get("message", ""))
        elif method == "thread/realtime/closed":
            self.ready = False
            self.on("closed", p.get("reason"))

    def _text(self, role, text, final):
        self.on("heard" if role == "user" else "said", (text.strip(), final))

    async def _listen(self, track):
        shifter = PitchShifter(self.pitch)
        resampler = av.AudioResampler(format="s16", layout="mono", rate=RATE)
        while True:
            try:
                frame = await track.recv()
            except Exception:
                return
            for f in resampler.resample(frame):
                out = shifter.push(bytes(f.planes[0])[:f.samples * 2])
                if out:
                    self.on("audio", out)

    def feed(self, pcm):
        if self.track:
            self.track.buf += pcm

    async def tell(self, text):
        await self.codex.call("thread/realtime/appendSpeech", {"threadId": self.thread, "text": text})

    async def close(self):
        self.ready = False
        if self.thread:
            self.codex.routes.pop(self.thread, None)
            try:
                await self.codex.call("thread/realtime/stop", {"threadId": self.thread}, 4)
            except Exception as e:
                log.debug("stop: %s", e)
        if self.pc:
            await self.pc.close()
        if self.opened_at:
            log.info("связь закрыта, длилась %.0f с", time.monotonic() - self.opened_at)
            self.opened_at = 0
