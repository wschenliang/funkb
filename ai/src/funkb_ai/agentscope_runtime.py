"""智能推理走 AgentScope 2.0 的 reply_stream。

工具仍是知识库检索、读文档、网页搜索和已挂上的 MCP。
需要确认的工具会让 AgentScope 停住，确认之后用同一轮 Agent 接着跑。
对外事件形状不改，前端时间线照旧显示。
"""

import json
import logging
import re
import time
import uuid
from collections.abc import AsyncIterator
from datetime import datetime, timedelta, timezone

from agentscope.agent import Agent, ReActConfig
from agentscope.agent._config import InjectionConfig
from agentscope.credential import OpenAICredential
from agentscope.event import ConfirmResult, RequireUserConfirmEvent, UserConfirmResultEvent
from agentscope.message import AssistantMsg, UserMsg
from agentscope.model import OpenAIChatModel
from agentscope.permission import PermissionBehavior, PermissionDecision
from agentscope.tool import FunctionTool, Toolkit

from funkb_ai import agent_loop, mcp_client, rag, retrieval, web_search
from funkb_ai.models_gateway import ModelConfig, ThinkStripper

log = logging.getLogger("funkb.agentscope")

_PARKED: dict[str, dict] = {}
_ALLOW = PermissionDecision(behavior=PermissionBehavior.ALLOW, message="allowed")


class Turn:
    def __init__(self) -> None:
        self.references: list[dict] = []
        self.inbox: list[dict] = []
        self.calls: dict[str, dict] = {}
        self.texts: dict[str, str] = {}
        self.mcp: dict[str, dict] = {}
        self.thinking_closed = False
        self.refs_sent = False
        self.answer_started = False
        self.answer_closed = False
        self.answer_buf = ""
        self.think = ThinkStripper()


def _sweep() -> None:
    cutoff = time.time() - 30 * 60
    for key, item in list(_PARKED.items()):
        if item.get("at", 0) < cutoff:
            _PARKED.pop(key, None)


def _openai_base(model: ModelConfig) -> str:
    base = model.base_url.rstrip("/")
    if model.source == "local":
        return base + "/v1"
    return base


def _chat_model(model: ModelConfig) -> OpenAIChatModel:
    return OpenAIChatModel(
        credential=OpenAICredential(api_key=model.api_key or "funkb", base_url=_openai_base(model)),
        model=model.name,
        parameters=OpenAIChatModel.Parameters(temperature=0, max_tokens=400),
    )


def _history(query: str, history: list[dict] | None) -> list:
    messages = []
    for item in (history or [])[-6:]:
        content = str(item.get("content") or "").strip()
        if not content:
            continue
        if item.get("role") == "assistant":
            messages.append(AssistantMsg(name="funkb", content=content[:2000]))
        else:
            messages.append(UserMsg(name="user", content=content[:2000]))
    messages.append(UserMsg(name="user", content=query))
    return messages


def _prompt(system_prompt: str | None, has_kb: bool, has_web: bool, has_mcp: bool) -> str:
    lines = [
        (system_prompt or "").strip(),
        "你是 funKB 的智能推理助手，这一轮由 AgentScope 选择并调用工具。",
        "先调用合适的工具，再用简体中文回答。回答必须依据这次工具返回的内容，不要复述更早的说法。",
        "不要编造文档 id。",
    ]
    if has_kb:
        lines.append("用户挂了知识库。和资料有关的问题先调用 knowledge_search。需要看某一篇文档全文时再调用 read_document。")
    if has_web:
        lines.append("需要公开网页上的信息时调用 web_search。")
    if has_mcp:
        lines.append("已经挂上的 MCP 工具可以直接按名称调用。")
    return "\n".join(line for line in lines if line)


def _schemas(url: str, cache: dict[str, dict]) -> dict:
    if url in cache:
        return cache[url]
    try:
        listed = mcp_client.inspect(url).get("tools") or []
    except Exception:
        listed = []
    cache[url] = {item.get("name"): item.get("input_schema") for item in listed if item.get("name")}
    return cache[url]


def _toolkit(
    turn: Turn,
    tenant_id: int,
    knowledge_base_ids: list[str],
    knowledge_ids: list[str],
    model: ModelConfig,
    web_search_enabled: bool,
    web_search_provider: str | None,
    web_search_parameters: dict | None,
    mcp_tools: list[dict],
    preferred_ids: list[str] | None = None,
    preferred_titles: list[str] | None = None,
) -> Toolkit:
    tools: list[FunctionTool] = []
    if knowledge_base_ids:
        allowed = set(knowledge_ids or [])

        def knowledge_search(query: str) -> str:
            """在已选知识库里检索相关段落。

            Args:
                query: 检索问句
            """
            hits = retrieval.search(
                tenant_id, knowledge_base_ids, query, 6, preferred_ids, preferred_titles
            )
            if allowed:
                hits = [hit for hit in hits if hit.get("knowledge_id") in allowed]
            turn.references = agent_loop._merge_refs(turn.references, hits)
            turn.inbox.append({"tool": "knowledge_search", "payload": agent_loop._summary(hits)})
            return agent_loop._format_hits(hits)

        def read_document(knowledge_id: str) -> str:
            """读取一篇文档的正文。

            Args:
                knowledge_id: 文档 id
            """
            document = agent_loop._read_document(tenant_id, knowledge_id, knowledge_base_ids)
            turn.inbox.append({"tool": "read_document", "payload": document})
            return document.get("content") or "没有读到这篇文档。"

        tools.append(FunctionTool(knowledge_search, is_read_only=True, permission=_ALLOW))
        tools.append(FunctionTool(read_document, is_read_only=True, permission=_ALLOW))

    if web_search_enabled:
        provider = web_search_provider or "duckduckgo"

        def web_search_tool(query: str) -> str:
            """搜索公开网页。

            Args:
                query: 搜索词
            """
            try:
                pages = web_search.search(provider, query, web_search_parameters, 5)
                rewritten = ""
                if not pages and re.search(r"[\u4e00-\u9fff]", query):
                    rewritten = agent_loop._english_query(model, query)
                    if rewritten:
                        pages = web_search.search(provider, rewritten, web_search_parameters, 5)
                payload = {"success": True, "count": len(pages), "query": query, "results": pages}
                if rewritten:
                    payload["rewritten_query"] = rewritten
            except Exception as exc:
                pages = []
                payload = {"success": False, "count": 0, "query": query, "results": [], "error": str(exc)}
            web_refs = [agent_loop._web_ref(page) for page in pages]
            seen = {item.get("id") for item in web_refs}
            turn.references = web_refs + [item for item in turn.references if item.get("id") not in seen]
            turn.inbox.append({"tool": "web_search", "payload": payload})
            return agent_loop._format_pages(pages)

        tools.append(FunctionTool(
            web_search_tool,
            name="web_search",
            is_read_only=True,
            permission=_ALLOW,
        ))

    cache: dict[str, dict] = {}
    for spec in mcp_tools or []:
        name = str(spec.get("name") or "")
        if not name or name in turn.mcp:
            continue
        turn.mcp[name] = spec
        schema = spec.get("input_schema") or _schemas(spec.get("url") or "", cache).get(name) or {"type": "object", "properties": {}}
        needs_approval = bool(spec.get("require_approval"))

        def invoke(_name: str = name, _spec: dict = spec, **kwargs):
            try:
                output = mcp_client.call_tool(_spec, _name, kwargs)
                payload = {
                    "success": True,
                    "output": output,
                    "server_name": _spec.get("service_name") or "",
                    "tool_name": _name,
                }
            except Exception as exc:
                output = str(exc) or "工具执行失败"
                payload = {
                    "success": False,
                    "output": output,
                    "error": output,
                    "server_name": _spec.get("service_name") or "",
                    "tool_name": _name,
                }
            turn.inbox.append({"tool": _name, "payload": payload})
            return output

        tools.append(FunctionTool(
            invoke,
            name=name,
            description=spec.get("description") or name,
            input_schema=schema,
            is_read_only=not needs_approval,
            permission=None if needs_approval else _ALLOW,
        ))
    return Toolkit(tools=tools)


def _thinking(content: str, done: bool) -> dict:
    return {"response_type": "thinking", "content": content, "done": done, "data": {"event_id": "plan"}}


def _close_thinking(turn: Turn) -> list[dict]:
    if turn.thinking_closed:
        return []
    turn.thinking_closed = True
    return [_thinking("", True)]


def _flush_answer(turn: Turn, force: bool = False) -> list[dict]:
    if not turn.answer_buf:
        return []
    if not force and len(turn.answer_buf) < 24:
        return []
    text = turn.answer_buf
    turn.answer_buf = ""
    events = [*_close_thinking(turn)]
    if not turn.refs_sent:
        turn.refs_sent = True
        events.append({"response_type": "references", "knowledge_references": turn.references})
    turn.answer_started = True
    events.append({"response_type": "answer", "content": text, "done": False})
    return events


def _close_answer(turn: Turn) -> list[dict]:
    events = _flush_answer(turn, force=True)
    if turn.answer_closed:
        return events
    turn.answer_closed = True
    if not turn.refs_sent:
        turn.refs_sent = True
        events.append({"response_type": "references", "knowledge_references": turn.references})
    events.append({"response_type": "answer", "content": "", "done": True})
    return events


def _parse_args(raw: str) -> dict:
    text = (raw or "").strip() or "{}"
    try:
        value = json.loads(text)
    except json.JSONDecodeError:
        return {}
    return value if isinstance(value, dict) else {}


def _take(turn: Turn, name: str) -> dict | None:
    for index, item in enumerate(turn.inbox):
        if item.get("tool") == name:
            return turn.inbox.pop(index).get("payload")
    return None


def _display_call(turn: Turn, name: str, call_id: str, arguments: dict) -> dict:
    spec = turn.mcp.get(name)
    if spec:
        return agent_loop._tool_call("call_mcp_tool", call_id, {
            "server_name": spec.get("service_name") or "",
            "tool_name": name,
            "arguments": arguments,
        })
    if name == "read_document" and "knowledge_id" not in arguments and arguments:
        value = next(iter(arguments.values()))
        arguments = {"knowledge_id": value}
    return agent_loop._tool_call(name, call_id, arguments)


def _result_events(turn: Turn, call_id: str) -> list[dict]:
    info = turn.calls.get(call_id) or {}
    name = info.get("name") or ""
    arguments = info.get("arguments") or {}
    if info.get("emitted"):
        return []
    info["emitted"] = True
    payload = _take(turn, name)
    if payload is None:
        text = turn.texts.get(call_id) or ""
        payload = {"success": True, "output": text}
        if name in turn.mcp:
            payload["server_name"] = turn.mcp[name].get("service_name") or ""
            payload["tool_name"] = name
    display = "call_mcp_tool" if name in turn.mcp else name
    return [
        _display_call(turn, name, call_id, arguments),
        agent_loop._tool_result(display, call_id, payload),
    ]


def _suspend(turn: Turn, event: RequireUserConfirmEvent, query: str, history: list[dict], chat_model_id: str | None, system_prompt: str | None) -> list[dict]:
    call = event.tool_calls[0]
    info = turn.calls.get(call.id) or {}
    arguments = info.get("arguments") or _parse_args(call.input)
    spec = turn.mcp.get(call.name) or {}
    pending_id = str(uuid.uuid4())
    expires = (datetime.now(timezone.utc) + timedelta(minutes=10)).isoformat()
    _PARKED[pending_id] = {
        "at": time.time(),
        "agent": None,
        "reply_id": event.reply_id,
        "tool_calls": list(event.tool_calls),
        "turn": turn,
    }
    return [
        *_close_thinking(turn),
        {
            "response_type": "tool_approval_required",
            "data": {
                "pending_id": pending_id,
                "service_name": spec.get("service_name") or "",
                "mcp_tool_name": call.name,
                "description": spec.get("description") or "确认后才会调用这个工具。",
                "args_json": json.dumps(arguments, ensure_ascii=False),
                "tool_call_id": call.id,
                "suspendable": True,
                "timeout_seconds": 600,
                "requested_at": int(time.time()),
            },
        },
        {"response_type": "run_suspended", "data": {"pending_id": pending_id, "expires_at": expires}},
        {
            "response_type": "agent_suspend",
            "data": {
                "pending_id": pending_id,
                "expires_at": expires,
                "query": query,
                "history": history,
                "notes": [],
                "chat_model_id": chat_model_id,
                "system_prompt": system_prompt,
                "service_url": spec.get("url") or "",
                "service_id": spec.get("service_id") or "",
                "service_name": spec.get("service_name") or "",
                "tool_name": call.name,
                "arguments": arguments,
                "call_id": call.id,
                "runtime": "agentscope",
            },
        },
    ], pending_id


def _map(turn: Turn, event) -> list[dict]:
    kind = getattr(event, "type", "")
    if kind == "TOOL_CALL_START":
        turn.calls[event.tool_call_id] = {"name": event.tool_call_name, "arguments": {}, "raw": "", "emitted": False}
        return []
    if kind == "TOOL_CALL_DELTA":
        info = turn.calls.setdefault(event.tool_call_id, {"name": "", "arguments": {}, "raw": "", "emitted": False})
        info["raw"] += event.delta or ""
        return []
    if kind == "TOOL_CALL_END":
        info = turn.calls.get(event.tool_call_id)
        if info is not None:
            info["arguments"] = _parse_args(info.get("raw") or "")
        return []
    if kind == "TOOL_RESULT_TEXT_DELTA":
        turn.texts[event.tool_call_id] = turn.texts.get(event.tool_call_id, "") + (event.delta or "")
        return []
    if kind == "TOOL_RESULT_END":
        return _result_events(turn, event.tool_call_id)
    if kind == "TEXT_BLOCK_DELTA" and event.delta:
        visible = turn.think.feed(event.delta)
        if not visible:
            return []
        turn.answer_buf += visible
        return _flush_answer(turn)
    if kind in ("TEXT_BLOCK_END", "REPLY_END"):
        tail = turn.think.finish()
        if tail:
            turn.answer_buf += tail
        return [*_close_thinking(turn), *_close_answer(turn)] if kind == "REPLY_END" else _flush_answer(turn, force=True)
    return []


async def _drive(agent: Agent, inputs, turn: Turn, query: str, history: list[dict], chat_model_id: str | None, system_prompt: str | None) -> AsyncIterator[dict]:
    yield _thinking("AgentScope 正在选择工具。", False)
    async for event in agent.reply_stream(inputs):
        if isinstance(event, RequireUserConfirmEvent) and event.tool_calls:
            events, pending_id = _suspend(turn, event, query, history, chat_model_id, system_prompt)
            _PARKED[pending_id]["agent"] = agent
            for item in events:
                yield item
            return
        for item in _map(turn, event):
            yield item
    for item in [*_close_thinking(turn), *_close_answer(turn)]:
        yield item


async def stream(
    tenant_id: int,
    query: str,
    knowledge_base_ids: list[str],
    knowledge_ids: list[str],
    history: list[dict] | None,
    chat_model_id: str | None,
    system_prompt: str | None,
    max_iterations: int,
    web_search_enabled: bool = False,
    web_search_provider: str | None = None,
    web_search_parameters: dict | None = None,
    mcp_tools: list[dict] | None = None,
    preferred_knowledge_ids: list[str] | None = None,
    preferred_titles: list[str] | None = None,
) -> AsyncIterator[dict]:
    _sweep()
    model = rag.resolve_chat_model(tenant_id, chat_model_id, knowledge_base_ids)
    turn = Turn()
    tools = mcp_tools or []
    toolkit = _toolkit(
        turn,
        tenant_id,
        knowledge_base_ids,
        knowledge_ids,
        model,
        web_search_enabled,
        web_search_provider,
        web_search_parameters,
        tools,
        preferred_knowledge_ids,
        preferred_titles,
    )
    rounds = max_iterations if max_iterations and max_iterations > 0 else 4
    # 时间和加法有对应工具时，旧回答会让小模型直接复述，这一轮不带历史。
    prior = [] if agent_loop._match_mcp(query, tools) else (history or [])
    agent = Agent(
        name="funkb",
        system_prompt=_prompt(system_prompt, bool(knowledge_base_ids), web_search_enabled, bool(tools)),
        model=_chat_model(model),
        toolkit=toolkit,
        react_config=ReActConfig(max_iters=min(max(rounds, 2), 6)),
        injection_config=InjectionConfig(inject_runtime_state=False),
    )
    log.info("agentscope reply query_chars=%s mcp=%s", len(query), [item.get("name") for item in tools])
    async for event in _drive(agent, _history(query, prior), turn, query, history or [], chat_model_id, system_prompt):
        yield event


async def resume(
    tenant_id: int,
    query: str,
    history: list[dict] | None,
    chat_model_id: str | None,
    system_prompt: str | None,
    notes: list[str] | None,
    pending_id: str,
    approved: bool,
    reason: str | None,
    service_url: str,
    service_name: str,
    tool_name: str,
    arguments: dict,
    call_id: str,
) -> AsyncIterator[dict]:
    parked = _PARKED.pop(pending_id, None)
    if parked is None or parked.get("agent") is None:
        log.info("agentscope resume missed pending=%s, using direct tool call", pending_id)
        for event in agent_loop.iter_resume(
            tenant_id,
            query,
            history,
            chat_model_id,
            system_prompt,
            notes,
            pending_id,
            approved,
            reason,
            service_url,
            service_name,
            tool_name,
            arguments,
            call_id,
        ):
            yield event
        return
    yield {
        "response_type": "tool_approval_resolved",
        "data": {
            "pending_id": pending_id,
            "approved": approved,
            "reason": reason or "",
            "canceled": not approved,
        },
    }
    if not approved:
        text = reason or "这次没有执行工具。"
        yield {"response_type": "answer", "content": text, "done": False}
        yield {"response_type": "answer", "content": "", "done": True}
        return
    if isinstance(arguments, dict) and arguments:
        for call in parked["tool_calls"]:
            if call.name == tool_name:
                call.input = json.dumps(arguments, ensure_ascii=False)
                info = parked["turn"].calls.get(call.id)
                if info is not None:
                    info["arguments"] = arguments
    confirm = UserConfirmResultEvent(
        reply_id=parked["reply_id"],
        confirm_results=[
            ConfirmResult(confirmed=True, tool_call=call)
            for call in parked["tool_calls"]
        ],
    )
    async for event in parked["agent"].reply_stream(confirm):
        for item in _map(parked["turn"], event):
            yield item
    for item in _close_answer(parked["turn"]):
        yield item
