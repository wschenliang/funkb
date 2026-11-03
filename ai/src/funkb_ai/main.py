import asyncio
import json
import logging
import os

import redis
from fastapi import FastAPI, Request
from fastapi.concurrency import run_in_threadpool
from fastapi.responses import JSONResponse, StreamingResponse
from pydantic import BaseModel, Field

from funkb_ai import agentscope_runtime, db, indexing, knowledge_enrich, mcp_builtin, mcp_client, rag, retrieval, vectorstore, web_search, wiki_page
from funkb_ai.config import settings
from funkb_ai.models_gateway import ModelConfig, chat_complete, chat_stream, embed

logging.basicConfig(
    level=os.getenv("LOG_LEVEL", "INFO"),
    format="%(asctime)s %(levelname)s %(name)s %(message)s",
)
log = logging.getLogger("funkb.api")

app = FastAPI(title="funkb-ai")

CHAT_TOP_K = 8


class SearchRequest(BaseModel):
    tenant_id: int
    knowledge_base_ids: list[str] = Field(default_factory=list)
    query: str
    top_k: int = 8
    preferred_knowledge_ids: list[str] = Field(default_factory=list)
    preferred_titles: list[str] = Field(default_factory=list)


class HistoryMessage(BaseModel):
    role: str
    content: str = ""


class ChatRequest(BaseModel):
    tenant_id: int
    session_id: str | None = None
    request_id: str | None = None
    query: str
    knowledge_base_ids: list[str] = Field(default_factory=list)
    chat_model_id: str | None = None
    history: list[HistoryMessage] = Field(default_factory=list)
    memory: str = ""
    preferred_knowledge_ids: list[str] = Field(default_factory=list)
    preferred_titles: list[str] = Field(default_factory=list)


def _redis_status() -> str:
    client = redis.Redis(
        host=settings.redis_host,
        port=settings.redis_port,
        password=settings.redis_password,
        socket_connect_timeout=2,
        socket_timeout=2,
    )
    client.ping()
    return "up"


def _qdrant_status() -> str:
    vectorstore.client().get_collections()
    return "up"


@app.get("/internal/health")
def health():
    checks = {"redis": "down", "qdrant": "down"}
    try:
        checks["redis"] = _redis_status()
    except Exception:
        checks["redis"] = "down"
    try:
        checks["qdrant"] = _qdrant_status()
    except Exception:
        checks["qdrant"] = "down"

    ok = all(value == "up" for value in checks.values())
    body = {"status": "up" if ok else "down", **checks}
    return JSONResponse(status_code=200 if ok else 503, content=body)


@app.post("/internal/v1/rag/search")
def rag_search(req: SearchRequest):
    results = retrieval.search(
        req.tenant_id,
        req.knowledge_base_ids,
        req.query,
        req.top_k,
        req.preferred_knowledge_ids,
        req.preferred_titles,
    )
    return {"results": results}


class TitleRequest(BaseModel):
    tenant_id: int
    query: str
    chat_model_id: str | None = None
    knowledge_base_ids: list[str] = Field(default_factory=list)


@app.post("/internal/v1/rag/title")
def rag_title(req: TitleRequest):
    try:
        model = rag.resolve_chat_model(req.tenant_id, req.chat_model_id, req.knowledge_base_ids)
        title = rag.generate_title(model, req.query)
    except Exception as exc:
        return {"title": "", "error": str(exc)}
    return {"title": title}


class CompleteRequest(BaseModel):
    tenant_id: int
    model_id: str
    system: str = ""
    prompt: str
    max_tokens: int = 500


@app.post("/internal/v1/chat/complete")
def chat_once(req: CompleteRequest):
    prompt = (req.prompt or "").strip()
    if not prompt or not req.model_id:
        return {"content": ""}
    with db.connect() as conn:
        row = db.get_model(conn, req.tenant_id, req.model_id)
    if row is None:
        return JSONResponse({"error": "chat model not found", "content": ""}, status_code=404)
    model = ModelConfig.from_row(row)
    messages = []
    if req.system.strip():
        messages.append({"role": "system", "content": req.system.strip()})
    messages.append({"role": "user", "content": prompt})
    try:
        content = chat_complete(model, messages, temperature=0.0, max_tokens=max(32, min(req.max_tokens, 800)))
    except Exception as exc:
        return JSONResponse({"error": str(exc), "content": ""}, status_code=502)
    return {"content": content}


class EmbedRequest(BaseModel):
    tenant_id: int
    model_id: str
    texts: list[str] = Field(default_factory=list)


@app.post("/internal/v1/embed")
def embed_texts(req: EmbedRequest):
    texts = [text.strip() for text in req.texts if text and text.strip()]
    if not texts or not req.model_id:
        return {"vectors": []}
    with db.connect() as conn:
        row = db.get_model(conn, req.tenant_id, req.model_id)
    if row is None:
        return JSONResponse({"error": "embedding model not found", "vectors": []}, status_code=404)
    model = ModelConfig.from_row(row)
    if (model.type or "").lower() != "embedding":
        return JSONResponse({"error": "model is not an embedding model", "vectors": []}, status_code=400)
    try:
        vectors = embed(model, texts)
    except Exception as exc:
        return JSONResponse({"error": str(exc), "vectors": []}, status_code=502)
    return {"vectors": vectors}


class ReindexRequest(BaseModel):
    tenant_id: int
    chunk_id: str


@app.post("/internal/v1/chunks/reindex")
def reindex_chunk(req: ReindexRequest):
    try:
        status = indexing.reindex_chunk(req.tenant_id, req.chunk_id)
    except indexing.IndexError as exc:
        return JSONResponse(status_code=200, content={"index_status": "failed", "error": str(exc)})
    return {"index_status": status}


def _sse(event: dict) -> str:
    return f"data: {json.dumps(event, ensure_ascii=False)}\n\n"


def _tool_call(name: str, call_id: str, arguments: dict) -> dict:
    return {
        "response_type": "tool_call",
        "data": {"tool_name": name, "tool_call_id": call_id, "arguments": arguments},
    }


def _tool_result(name: str, call_id: str, data: dict) -> dict:
    return {
        "response_type": "tool_result",
        "data": {"tool_name": name, "tool_call_id": call_id, "success": True, **data},
    }


def _search_summary(references: list[dict]) -> dict:
    kb_counts: dict[str, int] = {}
    for ref in references:
        key = ref.get("knowledge_id") or ref.get("knowledge_title") or "document"
        kb_counts[key] = kb_counts.get(key, 0) + 1
    return {
        "count": len(references),
        "doc_count": len(references),
        "web_count": 0,
        "search_source": "knowledge",
        "kb_counts": kb_counts,
        "results": references,
    }


class McpTool(BaseModel):
    service_id: str = ""
    service_name: str = ""
    url: str = ""
    name: str
    description: str = ""
    require_approval: bool = False
    command: str = ""
    args: list[str] = Field(default_factory=list)
    input_schema: dict = Field(default_factory=dict)


class AgentStreamRequest(BaseModel):
    tenant_id: int
    query: str
    knowledge_base_ids: list[str] = Field(default_factory=list)
    knowledge_ids: list[str] = Field(default_factory=list)
    chat_model_id: str | None = None
    system_prompt: str | None = None
    max_iterations: int = 3
    history: list[HistoryMessage] = Field(default_factory=list)
    web_search_enabled: bool = False
    web_search_provider: str | None = None
    web_search_parameters: dict = Field(default_factory=dict)
    mcp_tools: list[McpTool] = Field(default_factory=list)
    preferred_knowledge_ids: list[str] = Field(default_factory=list)
    preferred_titles: list[str] = Field(default_factory=list)


class AgentResumeRequest(BaseModel):
    tenant_id: int
    query: str
    history: list[HistoryMessage] = Field(default_factory=list)
    chat_model_id: str | None = None
    system_prompt: str | None = None
    notes: list[str] = Field(default_factory=list)
    pending_id: str
    approved: bool = False
    reason: str | None = None
    service_url: str = ""
    service_name: str = ""
    tool_name: str
    arguments: dict = Field(default_factory=dict)
    call_id: str = "mcp-tool"


class McpInspectRequest(BaseModel):
    url: str = ""
    command: str = ""
    args: list[str] = Field(default_factory=list)


class WebSearchRequest(BaseModel):
    provider: str = "duckduckgo"
    query: str
    parameters: dict = Field(default_factory=dict)


@app.post("/internal/v1/web/search")
def web_search_api(req: WebSearchRequest):
    try:
        results = web_search.search(req.provider, req.query, req.parameters)
    except Exception as exc:
        return JSONResponse({"error": str(exc), "results": []}, status_code=502)
    return {"results": results}


@app.post("/internal/v1/agent/stream")
async def agent_stream(req: AgentStreamRequest, request: Request):
    async def events():
        try:
            async for event in agentscope_runtime.stream(
                req.tenant_id,
                req.query,
                req.knowledge_base_ids,
                req.knowledge_ids,
                [item.model_dump() for item in req.history],
                req.chat_model_id,
                req.system_prompt,
                req.max_iterations,
                req.web_search_enabled,
                req.web_search_provider,
                req.web_search_parameters,
                [item.model_dump() for item in req.mcp_tools],
                req.preferred_knowledge_ids,
                req.preferred_titles,
            ):
                if await request.is_disconnected():
                    return
                yield _sse(event)
        except Exception as exc:
            log.exception("agent stream failed")
            yield _sse({"response_type": "error", "content": str(exc) or type(exc).__name__, "done": True})

    return StreamingResponse(
        events(),
        media_type="text/event-stream",
        headers={"Cache-Control": "no-cache", "X-Accel-Buffering": "no"},
    )


@app.post("/internal/mcp")
async def builtin_mcp(request: Request):
    body = await request.json()
    if body.get("method") == "notifications/initialized":
        return JSONResponse(status_code=202, content={})
    return mcp_builtin.handle(body if isinstance(body, dict) else {})


@app.post("/internal/v1/mcp/inspect")
def inspect_mcp(req: McpInspectRequest):
    try:
        if req.command:
            return mcp_client.inspect_stdio(req.command, req.args)
        return mcp_client.inspect(req.url)
    except Exception as exc:
        return JSONResponse({"error": str(exc)}, status_code=502)


@app.post("/internal/v1/agent/resume")
async def agent_resume(req: AgentResumeRequest, request: Request):
    async def events():
        try:
            async for event in agentscope_runtime.resume(
                req.tenant_id,
                req.query,
                [item.model_dump() for item in req.history],
                req.chat_model_id,
                req.system_prompt,
                req.notes,
                req.pending_id,
                req.approved,
                req.reason,
                req.service_url,
                req.service_name,
                req.tool_name,
                req.arguments,
                req.call_id,
            ):
                if await request.is_disconnected():
                    return
                yield _sse(event)
        except Exception as exc:
            log.exception("agent resume failed")
            yield _sse({"response_type": "error", "content": str(exc) or type(exc).__name__, "done": True})

    return StreamingResponse(
        events(),
        media_type="text/event-stream",
        headers={"Cache-Control": "no-cache", "X-Accel-Buffering": "no"},
    )


@app.post("/internal/v1/rag/chat/stream")
async def rag_chat_stream(req: ChatRequest, request: Request):
    async def events():
        deltas = None
        try:
            history = [m.model_dump() for m in req.history]
            yield _sse(_tool_call("query_understand", "query-understand", {"query": req.query}))
            search_query = req.query
            model = await run_in_threadpool(
                rag.resolve_chat_model, req.tenant_id, req.chat_model_id, req.knowledge_base_ids
            )
            if history:
                search_query = await run_in_threadpool(rag.rewrite_query, model, req.query, history)
            yield _sse(
                _tool_result(
                    "query_understand",
                    "query-understand",
                    {"query": search_query, "rewritten": search_query != req.query},
                )
            )

            references: list[dict] = []
            if req.knowledge_base_ids:
                yield _sse(
                    _tool_call(
                        "knowledge_search",
                        "knowledge-search",
                        {"query": search_query, "search_source": "knowledge"},
                    )
                )
                references = await run_in_threadpool(
                    retrieval.search,
                    req.tenant_id,
                    req.knowledge_base_ids,
                    search_query,
                    CHAT_TOP_K,
                    req.preferred_knowledge_ids,
                    req.preferred_titles,
                )
                yield _sse(_tool_result("knowledge_search", "knowledge-search", _search_summary(references)))
            yield _sse({"response_type": "references", "knowledge_references": references})

            messages = rag.build_messages(
                req.query,
                references,
                history,
                use_kb=bool(references),
                memory=req.memory,
            )
            deltas = chat_stream(model, messages)
            async for delta in deltas:
                if await request.is_disconnected():
                    log.info("client disconnected, stop request_id=%s", req.request_id)
                    return
                yield _sse({"response_type": "answer", "content": delta, "done": False})
            yield _sse({"response_type": "answer", "content": "", "done": True})
        except Exception as exc:
            log.exception("chat stream failed request_id=%s", req.request_id)
            yield _sse({"response_type": "error", "content": str(exc) or type(exc).__name__, "done": True})
        finally:
            if deltas is not None:
                await deltas.aclose()

    return StreamingResponse(
        events(),
        media_type="text/event-stream",
        headers={"Cache-Control": "no-cache", "X-Accel-Buffering": "no"},
    )


class WikiPageRequest(BaseModel):
    tenant_id: int
    chat_model_id: str | None = None
    title: str
    text: str = ""


@app.post("/internal/v1/wiki/page")
def wiki_page_api(req: WikiPageRequest):
    return wiki_page.write_page(req.tenant_id, req.chat_model_id, req.title, req.text)


class EnrichRequest(BaseModel):
    tenant_id: int
    chat_model_id: str | None = None
    title: str = ""
    text: str = ""
    kind: str = "summary"


@app.post("/internal/v1/knowledge/enrich")
def knowledge_enrich_api(req: EnrichRequest):
    return knowledge_enrich.enrich(req.tenant_id, req.chat_model_id, req.title, req.text, req.kind)
