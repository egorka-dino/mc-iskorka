"""Клиент `codex app-server` (JSON-RPC по stdio), изолированный от личной настройки Codex.

Вход — только подписка ChatGPT, уже выполненный `codex login`. auth.json не читаем и не копируем,
~/.codex не меняем: всё личное (MCP, хуки, плагины, shell) выключается переопределениями запуска.
"""
import asyncio
import json
import logging
import os
import tomllib
from pathlib import Path

log = logging.getLogger("codex")

# Возможности, которых у Искорки быть не должно.
DISABLED_FEATURES = [
    "hooks", "plugins", "apps", "shell_tool", "unified_exec", "browser_use", "browser_use_external",
    "in_app_browser", "computer_use", "image_generation", "multi_agent", "goals", "memories",
    "tool_suggest", "skill_mcp_dependency_install", "remote_plugin", "view_image", "workspace_dependencies",
]


class CodexError(Exception):
    pass


def clean_env(env=None):
    """Окружение без ключей и адресов OpenAI: дочерний процесс может пользоваться только подпиской."""
    src = os.environ if env is None else env
    return {k: v for k, v in src.items() if not k.startswith(("OPENAI_", "CODEX_API"))}


def personal_mcp_servers(codex_home=None):
    path = Path(codex_home or os.environ.get("CODEX_HOME") or Path.home() / ".codex") / "config.toml"
    try:
        return sorted(tomllib.loads(path.read_text("utf-8")).get("mcp_servers", {}))
    except FileNotFoundError:
        return []


def server_command(binary="codex", mcp_names=None):
    cmd = [binary, "app-server"]
    for name in personal_mcp_servers() if mcp_names is None else mcp_names:
        cmd += ["-c", f"mcp_servers.{json.dumps(name) if '.' in name else name}.enabled=false"]
    cmd += ["-c", "notify=[]", "-c", 'web_search="disabled"', "-c", "project_doc_max_bytes=0",
            "-c", 'sandbox_mode="read-only"', "-c", 'forced_login_method="chatgpt"']
    for feature in DISABLED_FEATURES:
        cmd += ["--disable", feature]
    return cmd


class CodexClient:
    """routes[threadId](method, params) получает события потока, on_event — остальные; on_tool отвечает на вызовы инструментов."""

    def __init__(self, cwd, on_event=None, on_tool=None, command=None):
        self.cwd, self.on_event, self.on_tool = str(cwd), on_event, on_tool
        self.command = command
        self.routes = {}
        self.proc = None
        self._id = 0
        self._pending = {}
        self._tasks = set()
        self.closed = asyncio.Event()

    async def start(self):
        Path(self.cwd).mkdir(parents=True, exist_ok=True)
        try:
            self.proc = await asyncio.create_subprocess_exec(
                *(self.command or server_command()), stdin=asyncio.subprocess.PIPE,
                stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.PIPE,
                env=clean_env(), cwd=self.cwd, limit=64 * 1024 * 1024)
        except FileNotFoundError as e:
            raise CodexError("не найдена программа codex") from e
        self._spawn(self._read())
        self._spawn(self._read_err())
        await self.call("initialize", {"clientInfo": {"name": "iskorka", "version": "0.2"},
                                       "capabilities": {"experimentalApi": True}})
        await self._send({"method": "initialized"})

    def _spawn(self, coro):
        t = asyncio.ensure_future(coro)
        self._tasks.add(t)
        t.add_done_callback(self._tasks.discard)
        return t

    async def _send(self, msg):
        if self.closed.is_set() or not self.proc:
            raise CodexError("codex app-server не работает")
        self.proc.stdin.write((json.dumps(msg, ensure_ascii=False) + "\n").encode())
        await self.proc.stdin.drain()

    async def call(self, method, params=None, timeout=40):
        self._id += 1
        mid = self._id
        fut = self._pending[mid] = asyncio.get_running_loop().create_future()
        try:
            await self._send({"id": mid, "method": method, "params": params if params is not None else {}})
            return await asyncio.wait_for(fut, timeout)
        except asyncio.TimeoutError as e:
            raise CodexError(f"{method}: нет ответа за {timeout} с") from e
        finally:
            self._pending.pop(mid, None)

    async def _read(self):
        try:
            while line := await self.proc.stdout.readline():
                try:
                    msg = json.loads(line)
                except ValueError:
                    continue
                if "method" in msg and "id" in msg:
                    self._spawn(self._serve(msg))
                elif "method" in msg:
                    params = msg.get("params") or {}
                    handler = self.routes.get(params.get("threadId")) or self.on_event
                    if handler:
                        r = handler(msg["method"], params)
                        if asyncio.iscoroutine(r):
                            self._spawn(r)
                elif (fut := self._pending.get(msg.get("id"))) and not fut.done():
                    if "error" in msg:
                        fut.set_exception(CodexError(msg["error"].get("message", str(msg["error"]))))
                    else:
                        fut.set_result(msg.get("result"))
        finally:
            self.closed.set()
            for fut in self._pending.values():
                if not fut.done():
                    fut.set_exception(CodexError("codex app-server закрылся"))

    async def _read_err(self):
        while line := await self.proc.stderr.readline():
            log.debug("app-server: %s", line.decode(errors="replace").rstrip()[:500])

    async def _serve(self, msg):
        """Запросы от сервера: отвечаем только на наши инструменты, любые разрешения отклоняем."""
        method = msg["method"]
        if method == "item/tool/call" and self.on_tool:
            try:
                text, ok = await self.on_tool(msg["params"])
            except Exception as e:  # модель должна увидеть ошибку, а не зависнуть
                log.exception("инструмент")
                text, ok = f"Внутренняя ошибка: {e}", False
            result = {"contentItems": [{"type": "inputText", "text": text}], "success": ok}
            await self._send({"id": msg["id"], "result": result})
        else:
            log.warning("отклонён запрос app-server: %s", method)
            await self._send({"id": msg["id"], "error": {"code": -32601, "message": "not allowed"}})

    async def stop(self):
        if self.proc and self.proc.returncode is None:
            self.proc.stdin.close()
            try:
                await asyncio.wait_for(self.proc.wait(), 3)
            except asyncio.TimeoutError:
                self.proc.kill()
                await self.proc.wait()
        for t in list(self._tasks):
            t.cancel()
