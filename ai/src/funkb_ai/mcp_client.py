"""调用 MCP 的 JSON-RPC。本机内置服务不走 HTTP，避免打到自己的进程上卡住。"""

import json
import shutil
import subprocess
import threading
import urllib.request

from funkb_ai import mcp_builtin

TIMEOUT = 20
STDIO_COMMANDS = {"uvx", "npx", "python3"}


def inspect_stdio(command: str, args: list[str] | None) -> dict:
    proc = _stdio_process(command, args or [])
    timer = threading.Timer(15, proc.kill)
    timer.daemon = True
    timer.start()
    try:
        _stdio_rpc(proc, "initialize", {
            "protocolVersion": "2025-03-26",
            "capabilities": {},
            "clientInfo": {"name": "funkb", "version": "0.1.0"},
        })
        _stdio_notify(proc, "notifications/initialized", {})
        listed = _stdio_rpc(proc, "tools/list", {})
    finally:
        timer.cancel()
        proc.kill()
        try:
            proc.wait(timeout=2)
        except subprocess.TimeoutExpired:
            pass
    tools = []
    for tool in listed.get("tools") or []:
        if not isinstance(tool, dict) or not tool.get("name"):
            continue
        tools.append({
            "name": tool.get("name"),
            "description": tool.get("description") or "",
            "input_schema": tool.get("inputSchema") or {"type": "object", "properties": {}},
            "require_approval": bool(tool.get("require_approval")),
        })
    return {
        "server_name": "",
        "server_version": "",
        "server_description": "",
        "instructions": "",
        "tools": tools,
    }


def inspect(url: str) -> dict:
    if mcp_builtin.is_builtin_url(url):
        return mcp_builtin.inspect_payload()
    _rpc(url, "initialize", {
        "protocolVersion": "2025-03-26",
        "capabilities": {},
        "clientInfo": {"name": "funkb", "version": "0.1.0"},
    })
    listed = _rpc(url, "tools/list", {})
    tools = []
    for tool in listed.get("tools") or []:
        if not isinstance(tool, dict) or not tool.get("name"):
            continue
        tools.append({
            "name": tool.get("name"),
            "description": tool.get("description") or "",
            "input_schema": tool.get("inputSchema") or {"type": "object", "properties": {}},
            "require_approval": bool(tool.get("require_approval")),
        })
    info = {}
    return {
        "server_name": info.get("name") or "",
        "server_version": info.get("version") or "",
        "server_description": "",
        "instructions": "",
        "tools": tools,
    }


def call_tool(spec: dict, name: str, arguments: dict) -> str:
    command = str((spec or {}).get("command") or "")
    if command:
        return call_stdio(command, (spec or {}).get("args") or [], name, arguments)
    return call(str((spec or {}).get("url") or ""), name, arguments)


def call_stdio(command: str, args: list[str] | None, name: str, arguments: dict) -> str:
    proc = _stdio_process(command, args or [])
    timer = threading.Timer(15, proc.kill)
    timer.daemon = True
    timer.start()
    try:
        _stdio_rpc(proc, "initialize", {
            "protocolVersion": "2025-03-26",
            "capabilities": {},
            "clientInfo": {"name": "funkb", "version": "0.1.0"},
        })
        _stdio_notify(proc, "notifications/initialized", {})
        result = _stdio_rpc(proc, "tools/call", {"name": name, "arguments": arguments or {}})
    finally:
        timer.cancel()
        proc.kill()
        try:
            proc.wait(timeout=2)
        except subprocess.TimeoutExpired:
            pass
    if result.get("isError"):
        raise ValueError(_text(result) or "工具执行失败")
    return _text(result)


def call(url: str, name: str, arguments: dict) -> str:
    if mcp_builtin.is_builtin_url(url):
        return mcp_builtin.call_tool(name, arguments or {})
    result = _rpc(url, "tools/call", {"name": name, "arguments": arguments or {}})
    if result.get("isError"):
        raise ValueError(_text(result) or "工具执行失败")
    return _text(result)


def _text(result: dict) -> str:
    parts = []
    for block in result.get("content") or []:
        if isinstance(block, dict) and block.get("type") == "text":
            parts.append(str(block.get("text") or ""))
    return "\n".join(part for part in parts if part).strip()


def _stdio_process(command: str, args: list[str]) -> subprocess.Popen:
    if command not in STDIO_COMMANDS:
        raise ValueError("stdio 只允许 uvx、npx 或 python3")
    if shutil.which(command) is None:
        raise ValueError(f"找不到命令 {command}")
    cleaned = []
    for arg in args[:8]:
        text = str(arg)
        lower = text.lower()
        if (
            not text
            or any(char in text for char in "\n\r;&|`$")
            or lower in {"-c", "--command", "-m", "--module"}
            or lower.startswith("-c")
            or lower.startswith("--command")
            or (command == "python3" and text.startswith("-"))
        ):
            raise ValueError("stdio 参数无效")
        cleaned.append(text)
    if command == "python3" and (not cleaned or not cleaned[0].endswith(".py") or ".." in cleaned[0]):
        raise ValueError("python3 只能运行一个 .py 脚本")
    return subprocess.Popen(
        [command, *cleaned],
        stdin=subprocess.PIPE,
        stdout=subprocess.PIPE,
        stderr=subprocess.DEVNULL,
    )


def _stdio_notify(proc: subprocess.Popen, method: str, params: dict) -> None:
    _stdio_write(proc, {"jsonrpc": "2.0", "method": method, "params": params})


def _stdio_rpc(proc: subprocess.Popen, method: str, params: dict) -> dict:
    _stdio_write(proc, {"jsonrpc": "2.0", "id": 1, "method": method, "params": params})
    body = _stdio_read(proc)
    if body.get("error"):
        message = body["error"].get("message") if isinstance(body["error"], dict) else str(body["error"])
        raise ValueError(message or "MCP 调用失败")
    result = body.get("result")
    if not isinstance(result, dict):
        raise ValueError("MCP 没有返回结果")
    return result


def _stdio_write(proc: subprocess.Popen, payload: dict) -> None:
    if proc.stdin is None:
        raise ValueError("stdio MCP 无法写入")
    raw = json.dumps(payload).encode()
    proc.stdin.write(f"Content-Length: {len(raw)}\r\n\r\n".encode() + raw)
    proc.stdin.flush()


def _stdio_read(proc: subprocess.Popen) -> dict:
    if proc.stdout is None:
        raise ValueError("stdio MCP 没有输出")
    first = proc.stdout.read(1)
    if not first:
        raise ValueError("stdio MCP 没有返回")
    if first == b"{":
        line = first + proc.stdout.readline()
        return json.loads(line.decode("utf-8", errors="replace"))
    header = first
    while b"\r\n\r\n" not in header:
        chunk = proc.stdout.read(1)
        if not chunk:
            raise ValueError("stdio MCP 响应不完整")
        header += chunk
        if len(header) > 4096:
            raise ValueError("stdio MCP 响应头过长")
    length = 0
    for line in header.decode("utf-8", errors="replace").split("\r\n"):
        if line.lower().startswith("content-length:"):
            length = int(line.split(":", 1)[1].strip())
    if length <= 0 or length > 1_000_000:
        raise ValueError("stdio MCP 响应长度无效")
    raw = proc.stdout.read(length)
    return json.loads(raw.decode("utf-8", errors="replace"))


def _rpc(url: str, method: str, params: dict) -> dict:
    payload = json.dumps({
        "jsonrpc": "2.0",
        "id": 1,
        "method": method,
        "params": params,
    }).encode()
    request = urllib.request.Request(
        url,
        data=payload,
        headers={"Content-Type": "application/json", "Accept": "application/json, text/event-stream"},
        method="POST",
    )
    try:
        with urllib.request.urlopen(request, timeout=TIMEOUT) as response:
            raw = response.read().decode("utf-8", errors="replace")
    except Exception as exc:
        raise ValueError(f"连接 MCP 失败：{exc}") from exc
    try:
        body = json.loads(raw)
    except json.JSONDecodeError as exc:
        raise ValueError("MCP 返回的不是 JSON") from exc
    if body.get("error"):
        message = body["error"].get("message") if isinstance(body["error"], dict) else str(body["error"])
        raise ValueError(message or "MCP 调用失败")
    result = body.get("result")
    if not isinstance(result, dict):
        raise ValueError("MCP 没有返回结果")
    return result
