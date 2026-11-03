"""智能推理的工具实现，以及进程重启后确认中断时的直接补跑。

正常一轮由 AgentScope 的 reply_stream 驱动，见 agentscope_runtime。
这里保留检索、读文档、网页搜索和 MCP 的具体做法，以及确认记录丢失时的补答。
"""

import json
import re
import time
import uuid
from collections.abc import Iterator
from datetime import datetime, timedelta, timezone

from funkb_ai import db, mcp_client, rag, retrieval, web_search
from funkb_ai.models_gateway import ModelConfig, chat_complete

MAX_TOOL_ROUNDS = 4
READ_CHARS = 4000

ROUTER_PROMPT = """你是 funKB 的智能推理助手。你可以查知识库，也可以先查再读某一篇文档。
需要查资料时，只输出一行，不要解释：
TOOL knowledge_search 要检索的问句
已经知道文档 id、还想看正文时，只输出一行：
TOOL read_document 文档id
信息足够时，只输出一行 ANSWER，然后换行写出给用户的回答。
不要编造文档 id。默认使用简体中文。"""


def iter_events(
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
    preferred_ids: list[str] | None = None,
    preferred_titles: list[str] | None = None,
) -> Iterator[dict]:
    model = rag.resolve_chat_model(tenant_id, chat_model_id, knowledge_base_ids)
    rounds = max_iterations if max_iterations and max_iterations > 0 else MAX_TOOL_ROUNDS
    rounds = min(rounds, MAX_TOOL_ROUNDS)
    notes: list[str] = []
    references: list[dict] = []
    searched_web = False
    tools = mcp_tools or []
    yield {
        "response_type": "thinking",
        "content": "先判断要不要查知识库或调用工具。",
        "done": False,
        "data": {"event_id": "plan"},
    }
    matched = _match_mcp(query, tools)
    if matched:
        tool, arguments = matched
        if tool.get("require_approval"):
            yield {"response_type": "thinking", "content": "", "done": True, "data": {"event_id": "plan"}}
            yield from _suspend(query, history or [], notes, chat_model_id, system_prompt, tool, arguments)
            return
        output = _execute_mcp(tool, arguments)
        notes.append(output["output"] if output["success"] else "工具没有执行成功：" + output["output"])
        yield from _mcp_call_events(tool, arguments, output)
        yield {"response_type": "thinking", "content": "", "done": True, "data": {"event_id": "plan"}}
        yield {"response_type": "references", "knowledge_references": references}
        messages = _answer_messages(query, history or [], notes, references, system_prompt)
        for delta in _stream_answer(model, messages):
            yield {"response_type": "answer", "content": delta, "done": False}
        yield {"response_type": "answer", "content": "", "done": True}
        return

    for step in range(rounds):
        decision = _decide(model, query, history or [], notes, system_prompt)
        kind, argument = parse_decision(decision)
        if kind == "answer" and step == 0 and knowledge_base_ids and not references:
            kind, argument = "knowledge_search", query
        elif kind in ("answer", "web_search") and web_search_enabled and not searched_web:
            kind, argument = "web_search", argument or query
        if kind == "web_search":
            search_query = argument or query
            call_id = f"web-search-{step}"
            searched_web = True
            yield _tool_call("web_search", call_id, {"query": search_query})
            try:
                pages = web_search.search(
                    web_search_provider or "duckduckgo",
                    search_query,
                    web_search_parameters,
                    5,
                )
                rewritten = ""
                if not pages and re.search(r"[\u4e00-\u9fff]", search_query):
                    rewritten = _english_query(model, search_query)
                    if rewritten:
                        pages = web_search.search(
                            web_search_provider or "duckduckgo",
                            rewritten,
                            web_search_parameters,
                            5,
                        )
                payload = {
                    "success": True,
                    "count": len(pages),
                    "query": search_query,
                    "results": pages,
                }
                if rewritten:
                    payload["rewritten_query"] = rewritten
            except Exception as exc:
                pages = []
                payload = {"success": False, "count": 0, "query": search_query, "results": [], "error": str(exc)}
            web_refs = [_web_ref(page) for page in pages]
            seen = {item.get("id") for item in web_refs}
            references = web_refs + [item for item in references if item.get("id") not in seen]
            yield _tool_result("web_search", call_id, payload)
            notes.append(_format_pages(pages))
            continue
        if kind == "knowledge_search":
            search_query = argument or query
            call_id = f"knowledge-search-{step}"
            yield _tool_call("knowledge_search", call_id, {"query": search_query})
            hits = (
                retrieval.search(tenant_id, knowledge_base_ids, search_query, 6, preferred_ids, preferred_titles)
                if knowledge_base_ids
                else []
            )
            if knowledge_ids:
                allowed = set(knowledge_ids)
                hits = [hit for hit in hits if hit.get("knowledge_id") in allowed]
            references = _merge_refs(references, hits)
            yield _tool_result("knowledge_search", call_id, _summary(hits))
            notes.append(_format_hits(hits))
            continue
        if kind == "read_document":
            call_id = f"read-document-{step}"
            yield _tool_call("read_document", call_id, {"knowledge_id": argument})
            document = _read_document(tenant_id, argument, knowledge_base_ids)
            yield _tool_result("read_document", call_id, document)
            notes.append(document.get("content") or "没有读到这篇文档。")
            continue
        break

    yield {"response_type": "thinking", "content": "", "done": True, "data": {"event_id": "plan"}}
    yield {"response_type": "references", "knowledge_references": references}
    messages = _answer_messages(query, history or [], notes, references, system_prompt)
    for delta in _stream_answer(model, messages):
        yield {"response_type": "answer", "content": delta, "done": False}
    yield {"response_type": "answer", "content": "", "done": True}


def _match_mcp(query: str, tools: list[dict]) -> tuple[dict, dict] | None:
    by_name: dict[str, dict] = {}
    for tool in tools:
        name = str(tool.get("name") or "")
        if name and name not in by_name:
            by_name[name] = tool
    if "current_datetime" in by_name and re.search(r"几点|几号|星期几|当前时间|现在几点|今天几号|什么时间|现在的时间", query):
        return by_name["current_datetime"], {}
    if "add_numbers" in by_name and re.search(r"相加|加上|求和|加起来|\d+\s*加\s*\d+", query):
        numbers = []
        for raw in re.findall(r"-?\d+(?:\.\d+)?", query):
            value = float(raw)
            numbers.append(int(value) if value.is_integer() else value)
        if len(numbers) >= 2:
            return by_name["add_numbers"], {"a": numbers[0], "b": numbers[1]}
    if "echo" in by_name and re.search(r"echo|回声|原样", query, re.IGNORECASE):
        quoted = re.findall(r"[「\"'“](.+?)[」\"'”]", query)
        text = quoted[0] if quoted else query.strip()
        return by_name["echo"], {"text": text}
    return None


def _execute_mcp(tool: dict, arguments: dict) -> dict:
    service_name = tool.get("service_name") or ""
    tool_name = tool.get("name") or ""
    try:
        output = mcp_client.call_tool(tool, tool_name, arguments)
        return {"success": True, "output": output, "server_name": service_name, "tool_name": tool_name}
    except Exception as exc:
        text = str(exc) or "工具执行失败"
        return {"success": False, "output": text, "error": text, "server_name": service_name, "tool_name": tool_name}


def _mcp_call_events(tool: dict, arguments: dict, payload: dict) -> Iterator[dict]:
    call_id = "mcp-" + str(tool.get("name") or "tool")
    yield _tool_call("call_mcp_tool", call_id, {
        "server_name": tool.get("service_name") or "",
        "tool_name": tool.get("name") or "",
        "arguments": arguments,
    })
    yield _tool_result("call_mcp_tool", call_id, payload)


def _suspend(query, history, notes, chat_model_id, system_prompt, tool, arguments) -> Iterator[dict]:
    pending_id = str(uuid.uuid4())
    call_id = "mcp-" + str(tool.get("name") or "tool")
    expires = (datetime.now(timezone.utc) + timedelta(minutes=10)).isoformat()
    yield {
        "response_type": "tool_approval_required",
        "data": {
            "pending_id": pending_id,
            "service_name": tool.get("service_name") or "",
            "mcp_tool_name": tool.get("name") or "",
            "description": tool.get("description") or "确认后才会调用这个工具。",
            "args_json": json.dumps(arguments, ensure_ascii=False),
            "tool_call_id": call_id,
            "suspendable": True,
            "timeout_seconds": 600,
            "requested_at": int(time.time()),
        },
    }
    yield {"response_type": "run_suspended", "data": {"pending_id": pending_id, "expires_at": expires}}
    yield {
        "response_type": "agent_suspend",
        "data": {
            "pending_id": pending_id,
            "expires_at": expires,
            "query": query,
            "history": history,
            "notes": notes,
            "chat_model_id": chat_model_id,
            "system_prompt": system_prompt,
            "service_url": tool.get("url") or "",
            "service_id": tool.get("service_id") or "",
            "service_name": tool.get("service_name") or "",
            "tool_name": tool.get("name") or "",
            "arguments": arguments,
            "call_id": call_id,
        },
    }


def iter_resume(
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
) -> Iterator[dict]:
    """用户确认或拒绝后，接着把工具结果写进回答。"""
    yield {
        "response_type": "tool_approval_resolved",
        "data": {
            "pending_id": pending_id,
            "approved": approved,
            "reason": reason or "",
            "canceled": not approved,
        },
    }
    kept = list(notes or [])
    if not approved:
        text = reason or "这次没有执行工具。"
        yield {"response_type": "answer", "content": text, "done": False}
        yield {"response_type": "answer", "content": "", "done": True}
        return
    try:
        output = mcp_client.call(service_url, tool_name, arguments or {})
        payload = {"success": True, "output": output, "server_name": service_name, "tool_name": tool_name}
        kept.append(output)
    except Exception as exc:
        output = str(exc)
        payload = {"success": False, "output": output, "error": output, "server_name": service_name, "tool_name": tool_name}
        kept.append("工具没有执行成功：" + output)
    yield _tool_call("call_mcp_tool", call_id, {
        "server_name": service_name,
        "tool_name": tool_name,
        "arguments": arguments or {},
    })
    yield _tool_result("call_mcp_tool", call_id, payload)
    model = rag.resolve_chat_model(tenant_id, chat_model_id, [])
    messages = _answer_messages(query, history or [], kept, [], system_prompt)
    for delta in _stream_answer(model, messages):
        yield {"response_type": "answer", "content": delta, "done": False}
    yield {"response_type": "answer", "content": "", "done": True}


def parse_decision(text: str) -> tuple[str, str]:
    """返回 (knowledge_search|read_document|answer, 参数)。无法识别时视为直接回答。"""
    line = ""
    for raw in (text or "").splitlines():
        stripped = raw.strip()
        if stripped:
            line = stripped
            break
    match = re.match(r"TOOL\s+(knowledge_search|read_document)\s+(.+)$", line, re.IGNORECASE)
    if match:
        return match.group(1).lower(), match.group(2).strip()
    return "answer", ""


def _decide(model: ModelConfig, query: str, history: list[dict], notes: list[str], system_prompt: str | None) -> str:
    messages = [{"role": "system", "content": (system_prompt or "").strip() or ROUTER_PROMPT}]
    messages.extend(rag._trim_history(history))
    if notes:
        messages.append({"role": "user", "content": "已获得的资料：\n" + "\n\n".join(notes)[:6000]})
    messages.append({"role": "user", "content": query})
    return chat_complete(model, messages, temperature=0.0, max_tokens=256)


def _answer_messages(query, history, notes, references, system_prompt) -> list[dict]:
    if references or notes:
        return rag.build_messages(query, references, history, use_kb=True)
    prompt = (system_prompt or "").strip() or rag.GENERAL_SYSTEM_PROMPT
    messages = [{"role": "system", "content": prompt}]
    messages.extend(rag._trim_history(history))
    if notes:
        messages.append({"role": "user", "content": "补充资料：\n" + "\n\n".join(notes)[:6000]})
    messages.append({"role": "user", "content": query})
    return messages


def _stream_answer(model: ModelConfig, messages: list[dict]) -> Iterator[str]:
    # chat_stream 是异步生成器，工具循环在线程里跑，这里用同步补全再切成小段。
    text = chat_complete(model, messages, temperature=0.3, max_tokens=512)
    step = 24
    for start in range(0, len(text), step):
        yield text[start : start + step]


def _read_document(tenant_id: int, knowledge_id: str, knowledge_base_ids: list[str]) -> dict:
    if not knowledge_id or not re.fullmatch(r"[0-9a-fA-F-]{36}", knowledge_id):
        return {"success": False, "content": "文档 id 无效"}
    with db.connect() as conn:
        with conn.cursor() as cur:
            cur.execute(
                """
                SELECT k.id::text AS id, k.title, k.file_name, k.knowledge_base_id::text AS knowledge_base_id,
                       string_agg(c.content, E'\n\n' ORDER BY c.chunk_index) AS content
                FROM knowledges k
                LEFT JOIN chunks c ON c.knowledge_id = k.id AND c.chunk_type <> 'parent' AND c.is_enabled
                WHERE k.tenant_id = %s AND k.id::text = %s AND k.deleted_at IS NULL
                GROUP BY k.id, k.title, k.file_name, k.knowledge_base_id
                """,
                (tenant_id, knowledge_id),
            )
            row = cur.fetchone()
    if row is None:
        return {"success": False, "content": "文档不存在"}
    if knowledge_base_ids and row["knowledge_base_id"] not in knowledge_base_ids:
        return {"success": False, "content": "这篇文档不在当前智能体可用的知识库里"}
    content = (row["content"] or "")[:READ_CHARS]
    return {
        "success": True,
        "knowledge_id": row["id"],
        "title": row["title"] or row["file_name"],
        "content": content,
    }


def _english_query(model: ModelConfig, query: str) -> str:
    try:
        text = chat_complete(
            model,
            [{"role": "user", "content": "把这个问题改写成一条英文网页搜索词，只输出搜索词，不要解释：\n" + query}],
            temperature=0.0,
            max_tokens=40,
        )
    except Exception:
        return ""
    line = ""
    for raw in (text or "").splitlines():
        if raw.strip():
            line = raw.strip().strip("\"'")
            break
    return line[:120]


def _web_ref(page: dict) -> dict:
    return {
        "id": page.get("url"),
        "content": page.get("snippet") or "",
        "knowledge_title": page.get("title") or page.get("url"),
        "knowledge_filename": page.get("url"),
        "chunk_type": "web_search",
    }


def _format_pages(pages: list[dict]) -> str:
    if not pages:
        return "没有检索到公开网页。"
    lines = []
    for index, page in enumerate(pages, start=1):
        lines.append(f"[{index}] {page.get('title')}\n{page.get('url')}\n{page.get('snippet') or ''}")
    return "\n\n".join(lines)[:6000]


def _format_hits(hits: list[dict]) -> str:
    if not hits:
        return "没有检索到相关分块。"
    lines = []
    for index, hit in enumerate(hits, start=1):
        lines.append(
            f"[{index}] {hit.get('knowledge_title') or '文档'} id={hit.get('knowledge_id')}\n{hit.get('content') or ''}"
        )
    return "\n\n".join(lines)[:6000]


def _merge_refs(current: list[dict], hits: list[dict]) -> list[dict]:
    seen = {item.get("id") for item in current}
    merged = list(current)
    for hit in hits:
        if hit.get("id") not in seen:
            merged.append(hit)
            seen.add(hit.get("id"))
    return merged


def _summary(hits: list[dict]) -> dict:
    kb_counts: dict[str, int] = {}
    for hit in hits:
        key = hit.get("knowledge_id") or "document"
        kb_counts[key] = kb_counts.get(key, 0) + 1
    return {
        "success": True,
        "count": len(hits),
        "doc_count": len(hits),
        "web_count": 0,
        "search_source": "knowledge",
        "kb_counts": kb_counts,
        "results": hits,
    }


def _tool_call(name: str, call_id: str, arguments: dict) -> dict:
    return {
        "response_type": "tool_call",
        "data": {"tool_name": name, "tool_call_id": call_id, "arguments": arguments},
    }


def _tool_result(name: str, call_id: str, data: dict) -> dict:
    payload = {"tool_name": name, "tool_call_id": call_id, "success": data.get("success", True)}
    payload.update(data)
    return {"response_type": "tool_result", "data": payload}
