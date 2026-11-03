"""本进程内的 MCP 服务。只提供当前时间和两数相加，供工具箱和智能体调用。"""

from datetime import datetime
from zoneinfo import ZoneInfo

SERVER = {
    "name": "funkb-tools",
    "version": "0.1.0",
    "description": "查询当前时间，或把两个数字相加。",
    "instructions": "current_datetime 返回北京时间。add_numbers 把 a 和 b 相加，调用前需要用户确认。",
}

TOOLS = [
    {
        "name": "current_datetime",
        "description": "返回当前北京时间",
        "input_schema": {"type": "object", "properties": {}},
        "require_approval": False,
    },
    {
        "name": "add_numbers",
        "description": "把两个数字相加。调用前需要用户确认。",
        "input_schema": {
            "type": "object",
            "properties": {
                "a": {"type": "number", "description": "第一个数"},
                "b": {"type": "number", "description": "第二个数"},
            },
            "required": ["a", "b"],
        },
        "require_approval": True,
    },
]


def inspect_payload() -> dict:
    return {
        "server_name": SERVER["name"],
        "server_version": SERVER["version"],
        "server_description": SERVER["description"],
        "instructions": SERVER["instructions"],
        "tools": TOOLS,
    }


def handle(body: dict) -> dict:
    method = str((body or {}).get("method") or "")
    request_id = (body or {}).get("id", 1)
    params = (body or {}).get("params") or {}
    if method == "initialize":
        return _ok(request_id, {
            "protocolVersion": "2025-03-26",
            "capabilities": {"tools": {}},
            "serverInfo": {"name": SERVER["name"], "version": SERVER["version"]},
            "instructions": SERVER["instructions"],
        })
    if method == "tools/list":
        listed = []
        for tool in TOOLS:
            listed.append({
                "name": tool["name"],
                "description": tool["description"],
                "inputSchema": tool["input_schema"],
            })
        return _ok(request_id, {"tools": listed})
    if method == "tools/call":
        name = str(params.get("name") or "")
        arguments = params.get("arguments") or {}
        try:
            text = call_tool(name, arguments)
        except ValueError as exc:
            return _ok(request_id, {"content": [{"type": "text", "text": str(exc)}], "isError": True})
        return _ok(request_id, {"content": [{"type": "text", "text": text}], "isError": False})
    return _err(request_id, -32601, f"不支持的方法 {method}")


def call_tool(name: str, arguments: dict) -> str:
    if name == "current_datetime":
        now = datetime.now(ZoneInfo("Asia/Shanghai"))
        return now.strftime("%Y-%m-%d %H:%M:%S") + " 北京时间"
    if name == "add_numbers":
        try:
            left = float(arguments.get("a"))
            right = float(arguments.get("b"))
        except (TypeError, ValueError) as exc:
            raise ValueError("a 和 b 必须是数字") from exc
        total = left + right
        if left.is_integer() and right.is_integer() and total.is_integer():
            return f"{int(left)} + {int(right)} = {int(total)}"
        return f"{left} + {right} = {total}"
    raise ValueError(f"没有工具 {name}")


def is_builtin_url(url: str) -> bool:
    path = (url or "").split("?", 1)[0].rstrip("/")
    return path.endswith("/internal/mcp")


def _ok(request_id, result: dict) -> dict:
    return {"jsonrpc": "2.0", "id": request_id, "result": result}


def _err(request_id, code: int, message: str) -> dict:
    return {"jsonrpc": "2.0", "id": request_id, "error": {"code": code, "message": message}}
