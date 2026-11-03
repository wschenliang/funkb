# M1 内部契约：Java 平台 ↔ Python AI

本文件是 M1「可用的知识库问答」里两端共同遵守的约定。改接口先改这里。

## 1. 共享数据库（PostgreSQL，Flyway 由 Java 管理）

| 表 | 写入方 | 读取方 | 说明 |
| --- | --- | --- | --- |
| `tenants` / `users` / `tenant_members` | Java | — | 注册时一次性创建用户、租户、owner 成员 |
| `models` | Java | Python | 模型配置；Python 按 id 读取调用参数 |
| `knowledge_bases` | Java | Python | Python 读 `chunking_config`、`embedding_model_id`、`summary_model_id` |
| `knowledges` | Java 建行；Python 改状态 | 双方 | Python 负责 `parse_status`、`enable_status`、`error_message` |
| `chunks` | Python | 双方 | 正文权威存储 |
| `sessions` / `messages` | Java | Java | Java 组装历史后传给 Python |

### 1.1 `models.parameters`（JSONB）

与 WeKnora `ModelConfig.parameters` 对齐：

```json
{
  "base_url": "http://127.0.0.1:11434",
  "api_key": "",
  "provider": "ollama",
  "embedding_parameters": { "dimension": 1024 }
}
```

- `source = local`：Ollama。`base_url` 为空时 Python 用环境变量 `FUNKB_OLLAMA_BASE_URL`，默认 `http://127.0.0.1:11434`。
- `source = remote`：OpenAI 兼容服务，`base_url` 形如 `https://api.openai.com/v1`。
- `name` 字段即调用时的模型名（如 `bge-m3:latest`、`qwen2.5:3b`）。

## 2. 任务队列（Redis List `funkb:q:{queue}`）

信封不变（见 [../architecture/data-and-interfaces.md](../architecture/data-and-interfaces.md)）。M1 任务类型：

| type | queue | payload | Python 行为 |
| --- | --- | --- | --- |
| `document:process` | default | `knowledge_id, knowledge_base_id, file_path, file_name, file_type` | 解析 → 切块 → 写 chunks → 向量化 → 写 Qdrant → `completed` + `enabled` |
| `knowledge:delete` | default | `knowledge_ids[]` | 删除这些文档在 Qdrant 中的点 |
| `kb:delete` | default | `knowledge_base_id` | 删除该知识库在 Qdrant 中的点 |

Java 删除文档/知识库时：软删业务行、硬删 `chunks`，然后入队对应删除任务。

## 3. Qdrant

- Collection：`funkb_chunks_d{dim}`，dense 向量名 `dense`（cosine），稀疏向量名 `bm25`（Qdrant 内置 BM25 推理 `Qdrant/bm25`，modifier IDF）。
  - BM25 走 Qdrant 服务端推理（v1.15.5 已验证，客户端不装 fastembed），写入与查询都带 `options: {"tokenizer": "multilingual"}`；默认 `word` 分词会把连续汉字当成一个词，中文关键词召回为空。改分词参数必须重建索引。
- Point id = `chunks.id`（UUID）。
- Payload：`tenant_id, knowledge_base_id, knowledge_id, chunk_id, chunk_index, chunk_type, enabled, text`。
- 检索：dense 与 bm25 两路 prefetch，RRF 融合，按 `tenant_id`、`knowledge_base_id ∈ ids`、`enabled = true` 过滤。

## 4. Python 内部 HTTP（默认 `http://localhost:8090`）

### 4.1 `POST /internal/v1/rag/search`

```json
{ "tenant_id": 10000, "knowledge_base_ids": ["kb-uuid"], "query": "问题", "top_k": 8 }
```

返回 `{ "results": [SearchResult] }`。召回先取 `top_k * 4` 条混合结果，再按召回分 0.6、词面重合 0.3、原文包含 0.1 融合，并用 MMR 去重。`match_type` 为 `rerank`。

### 4.2 `POST /internal/v1/rag/chat/stream`

请求：

```json
{
  "tenant_id": 10000,
  "session_id": "uuid",
  "request_id": "uuid",
  "query": "问题",
  "knowledge_base_ids": ["kb-uuid"],
  "chat_model_id": "可选；为空时取第一个知识库的 summary_model_id，再为空取租户首个 KnowledgeQA 模型",
  "history": [{ "role": "user", "content": "..." }, { "role": "assistant", "content": "..." }]
}
```

响应 `text/event-stream`，每条 `data: <json>\n\n`，顺序：

1. `tool_call` / `tool_result`：`query_understand`（有历史时先改写成可独立检索的问句），有知识库时再跟 `knowledge_search`。事件体在 `data` 里：`tool_name`、`tool_call_id`、`arguments` 或 `success`、`count`、`doc_count`、`kb_counts`、`results`
2. `{"response_type":"references","knowledge_references":[SearchResult...]}`（可为空数组）
3. 多条 `{"response_type":"answer","content":"增量","done":false}`
4. `{"response_type":"answer","content":"","done":true}`

Java 在转发前，若本次写入了会话标题，先发 `session_title`：`content` 为标题，`data.session_id` 与 `data.title` 同值。

出错：`{"response_type":"error","content":"原因","done":true}`。客户端断开即停止生成。

### 4.3 SearchResult

与 WeKnora 前端引用组件对齐：

```json
{
  "id": "chunk-uuid",
  "content": "分块正文",
  "knowledge_id": "uuid",
  "knowledge_base_id": "uuid",
  "knowledge_title": "文档标题",
  "knowledge_filename": "a.pdf",
  "chunk_index": 0,
  "chunk_type": "text",
  "score": 0.83,
  "match_type": "rerank"
}
```

### 4.4 `POST /internal/v1/chunks/reindex`

```json
{ "tenant_id": 10000, "chunk_id": "chunk-uuid" }
```

分块停用时只把 Qdrant payload 的 `enabled` 写成 false；启用时按知识库的向量模型重嵌并覆盖该点。返回 `{ "index_status": "indexed" }`，失败仍是 HTTP 200 且 `index_status` 为 `failed`。Java 必须在 PostgreSQL 提交后再调用，否则 Python 读到的还是旧正文。

### 4.5 `POST /internal/v1/rag/title`

```json
{ "tenant_id": 10000, "query": "用户问题", "chat_model_id": "可选", "knowledge_base_ids": [] }
```

返回 `{ "title": "不超过 30 字" }`。模型失败时 `title` 为空字符串。

入库切块读取知识库 `chunking_config`：`strategy=heading` 按 Markdown 标题成段；`enable_parent_child=true` 时按 `parent_chunk_size` / `child_chunk_size` 生成父块和子块。只有子块写入 Qdrant。检索命中后，同一父块的多条子块合并为一条，正文换成父块。

## 5. Java 对外 SSE（`POST /api/v1/knowledge-chat/{session_id}`）

Java 落库 user 消息与 assistant 占位消息，调用 4.2，把每个事件补上 `id`（assistant 消息 id）、`session_id`、`assistant_message_id` 后转发给前端；结束时发 `{"response_type":"complete","done":true}` 并把正文与引用写回 assistant 消息。转发时把每条 SSE 同时记在进程内存和 Redis 列表 `funkb:sse:{message_id}`。`GET /api/v1/sessions/continue-stream/{session_id}?message_id=` 本进程优先读内存，否则读 Redis；两边都没有时把已落库的正文一次回放。首问会先发截断标题，模型生成短标题后再发一次 `session_title`。
