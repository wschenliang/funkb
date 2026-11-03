# 领域模型与接口契约

## 修订记录

| 日期 | 说明 |
| --- | --- |
| 2026-10-29 | 初稿 |
| 2026-10-29 | BM25 从业务库移到 Qdrant；业务库改为 PostgreSQL |

## 1. 存储分工

| 存储 | 权威数据 | 读写方 |
| --- | --- | --- |
| **PostgreSQL** | 租户、用户、成员、KB、Knowledge、Chunk 正文与元数据、Session/Message、Model 配置、审计、死信 | Java 主写业务；Python 写 chunk 正文，检索时回表 |
| **Qdrant** | 稠密向量、BM25 文本、payload（tenant_id, kb_id, knowledge_id, chunk_id, …） | **仅 Python** |
| **Redis** | 队列、SSE 事件、锁、限流计数 | Java + Python |
| **对象存储** | 源文件与派生图片 | Java 上传入口；Python 解析阶段读写 |
| **Neo4j（可选）** | 实体 / 关系 | Python |

### 1.1 Qdrant Collection 约定（建议）

- Collection 命名：`funkb_chunks_d{dim}`（按向量维度分集合），或按租户分集合（大规模隔离时）  
- Payload 必填：`tenant_id`, `knowledge_base_id`, `knowledge_id`, `chunk_id`, `chunk_type`, `enabled`，以及用于 BM25 的 `text`  
- 为 `text` 建立全文索引并开启 BM25 打分（`scoring: true`）  
- 检索：同一查询内 prefetch 稠密向量与 BM25，再用 Qdrant fusion 合并；filter 限定租户与 KB  
- 删除：按 `knowledge_id` / `knowledge_base_id` 批量删点，向量与关键词一起消失  

### 1.2 正文与检索的关系

- 分块正文的权威副本在 PostgreSQL  
- Qdrant 的 `text` 用于关键词打分和片段预览；回答前按 `chunk_id` 回表，避免索引文本与正文漂移  
- 删除、重解析、启停必须同时更新 PostgreSQL 与 Qdrant  

## 2. 核心领域实体（逻辑 ER）

```mermaid
erDiagram
    TENANT ||--o{ USER_MEMBERSHIP : has
    TENANT ||--o{ KNOWLEDGE_BASE : owns
    TENANT ||--o{ MODEL : configures
    TENANT ||--o{ SESSION : has
    KNOWLEDGE_BASE ||--o{ KNOWLEDGE : contains
    KNOWLEDGE ||--o{ CHUNK : splits
    SESSION ||--o{ MESSAGE : contains
    KNOWLEDGE_BASE }o--o| VECTOR_STORE_REF : binds
    KNOWLEDGE_BASE }o--o| STORAGE_BACKEND : binds
    CUSTOM_AGENT }o--o{ KNOWLEDGE_BASE : uses
```

关键字段语义对齐 WeKnora，便于迁移对照：

| 实体 | 关键字段 |
| --- | --- |
| KnowledgeBase | `type` (document/faq/wiki), `chunking_config`, `indexing_strategy`, `embedding_model_id` |
| Knowledge | `parse_status`, `enable_status`, `file_hash`, `pending_subtasks_count` |
| Chunk | `chunk_type`, `parent_chunk_id`, `content`, `content_hash`, `is_enabled` |
| Session / Message | `request_id` 配对轮次；`knowledge_references`；`agent_steps` |
| Model | `type`, `source`, 加密 `parameters` |

`parse_status` 状态机：`pending → processing → finalizing → completed`，及 `failed` / `cancelled` / `deleting`。

## 3. 对外 API（Java）

原则：**路径与 SSE 语义尽量兼容 WeKnora `/api/v1`**，降低前端迁移成本。

### 3.1 分组（首期必须）

| 分组 | 前缀示例 | 说明 |
| --- | --- | --- |
| Auth / Me | `/api/v1/auth`, `/api/v1/me` | 登录、当前用户 |
| Tenant | `/api/v1/tenants` | 空间与成员 |
| Knowledge | `/api/v1/knowledge-bases`, `/api/v1/knowledge`, `/api/v1/chunks` | 库与文档 |
| Chat | `/api/v1/sessions`, `/api/v1/knowledge-chat`, `/api/v1/agent-chat` | 会话与问答 |
| Models | `/api/v1/models` | 模型配置 |
| Health | `/health` | 探针 |

### 3.2 SSE `response_type`（需稳定）

| response_type | 含义 |
| --- | --- |
| `agent_query` | 受理，返回 session/message id |
| `thinking` | 思考增量 |
| `answer` | 回答增量 |
| `references` | 知识引用 |
| `tool_call` / `tool_result` | 工具调用 |
| `session_title` | 标题 |
| `error` | 错误 |
| `complete` | 结束 |
| `stop` | 停止通知 |
| `tool_approval_required` / `resolved` | HITL |
| `memory_recalled` | 记忆召回 |

完整列表在实现期以 `docs/architecture/sse-protocol.md`（后续增补）为准。

## 4. 内部接口（Java ↔ Python）

### 4.1 鉴权

- 集群内 mTLS 或共享 `INTERNAL_SERVICE_TOKEN`  
- 每个请求携带：`tenant_id`, `user_id` / `principal`, `request_id`, 已授权 `kb_ids[]`  
- Python **不得**自行扩大 KB 范围  

### 4.2 RAG

```http
POST /internal/v1/rag/chat/stream
Content-Type: application/json

{
  "session_id": "...",
  "message_id": "...",
  "query": "...",
  "knowledge_base_ids": ["..."],
  "chat_model_id": "...",
  "rerank_model_id": "...",
  "embedding_model_id": "...",
  "options": { "web_search": false, "citation_enabled": true }
}
```

响应：NDJSON 或 SSE，事件字段与对外 `response_type` 对齐，由 Java 原样或轻量转换后写出。

### 4.3 Agent

```http
POST /internal/v1/agent/run/stream
```

Body 增加：`agent_id` / `agent_config`、`tools_policy`、`sandbox_config_id`、`mcp_service_ids`。

### 4.4 检索工具（Agent / 调试）

```http
POST /internal/v1/rag/search
```

供 AgentScope 工具与运维调试；返回统一 `SearchResult[]`。

### 4.5 docreader gRPC

保留 / 兼容：

- `Read` / `ReadStream` / `ListEngines`（若需要）  
- 产物：`markdown_content` + `image_refs`  

Proto 文件建议放在：`ai/packages/docreader/proto/`，Java 侧可仅作文档参考（入库不经过 Java 调解析）。

## 5. 任务契约（Redis）

### 5.1 信封

```json
{
  "task_id": "uuid",
  "type": "document:process",
  "queue": "default",
  "tenant_id": 1,
  "payload": { },
  "attempt": 1,
  "max_retry": 3,
  "timeout_sec": 7200,
  "traceparent": "..."
}
```

### 5.2 队列与类型（对齐 WeKnora）

| 队列 | 典型任务 |
| --- | --- |
| `default` | `document:process`, `manual:process` |
| `chat_attachment` | `temporary_document:process` |
| `postprocess` | `knowledge:post_process` |
| `summary` | `summary:generation`, `kb:profile`, `datatable:summary`, `knowledge:auto_tag` |
| `multimodal` | `image:multimodal` |
| `question` | `question:generation` |
| `graph` | `chunk:extract` |
| `wiki` | `wiki:ingest`, `wiki:finalize` |
| `sync` | `datasource:sync` |
| `memory` | `memory:extract` |
| `low` | `faq:import`, `kb:clone`, `kb:delete`, `knowledge:move`, … |

Java `TaskEnqueuer` 与 Python Worker **共用**类型字符串与 payload schema（JSON Schema 放 `docs/contracts/tasks/`，实现期创建）。

## 6. 错误与可观测

| 项 | 约定 |
| --- | --- |
| 对外错误信封 | `{ "success": false, "error": { "code", "message", "details" } }` |
| request_id | 入口生成，写入日志与 Trace |
| Trace | W3C `traceparent` 从 Java 传到 Python 任务与 HTTP |
| 文档错误码 | 如 `DOCREADER_TIMEOUT`、`EMBEDDING_RATE_LIMIT`、`VECTORSTORE_WRITE_FAILED` 写入 Knowledge.error_message |

## 7. 相关文档

- [overview.md](./overview.md)  
- [modules.md](./modules.md)  
- [../infrastructure/deployment.md](../infrastructure/deployment.md)  
