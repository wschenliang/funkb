# 功能模块划分

## 修订记录

| 日期 | 说明 |
| --- | --- |
| 2026-10-29 | 初稿 |
| 2026-10-29 | 关键词检索改为 Qdrant BM25；业务库为 PostgreSQL |

## 1. 归属总原则

| 归属 | 模块类型 |
| --- | --- |
| **Java** | 多租户、鉴权、RBAC、元数据 CRUD、对象存储适配、任务入队与状态机门面、SSE/渠道接入、审计、系统设置 |
| **Python** | 文档解析、切块、Embedding、Qdrant 稠密/BM25 读写、Rerank、RAG 流水线、Agent 运行时、模型协议适配、富化（摘要/问题/图谱/Wiki 生成） |
| **共享契约** | OpenAPI（对外）、内部 HTTP/gRPC schema、任务 payload JSON Schema、SSE `response_type` 枚举 |

## 2. 模块地图

```mermaid
mindmap
  root((funKB))
    平台核心 Java
      租户与成员
      认证鉴权
      知识库与文档元数据
      会话与消息
      模型配置
      渠道 IM Embed MCP壳
      任务编排与运维面板
    智能核心 Python
      文档解析
      入库与富化
      混合检索 RAG
      AgentScope Agent
      模型网关
    数据面
      PostgreSQL
      Qdrant
      Redis
      对象存储
```

## 3. 平台模块（Java）

### 3.1 身份与租户

| 能力 | 说明 | WeKnora 对照 |
| --- | --- | --- |
| 用户注册/登录 | 本地账号、OIDC | `auth`、OIDC |
| JWT / API Key | Bearer、`X-API-Key`、能力位 | `middleware/auth`、`api_key_gate` |
| 租户（空间） | 创建、切换、配额 | `tenant` |
| 成员与角色 | owner/admin/contributor/viewer | `tenant_member` + RBAC |
| 组织共享 | KB/Agent 跨组织共享 | `organization`、KB access |

### 3.2 知识库与内容元数据

| 能力 | 说明 |
| --- | --- |
| KnowledgeBase | document / faq / wiki；chunking、indexing_strategy、绑定存储与向量配置 |
| Knowledge | 上传/URL/手动；`parse_status` 状态机；去重 |
| Chunk | CRUD、启停、编辑后触发重索引任务 |
| Tag / 分享 | 标签、KB 分享策略 |
| FAQ | 条目元数据与导入任务入队（执行在 Python） |
| Wiki | 页面/目录元数据；生成任务入队 |

### 3.3 会话与聊天门面

| 能力 | 说明 |
| --- | --- |
| Session / Message | CRUD、分叉、回退、标题 |
| knowledge-chat / agent-chat | 鉴权后转发 Python，SSE 透传 |
| continue-stream / stop | Redis 事件流续传与取消 |
| 引用落库 | 将 Python 返回的 references 写入 Message |

### 3.4 模型与基础设施配置

| 能力 | 说明 |
| --- | --- |
| Model 配置 | Chat/Embedding/Rerank/VLM/ASR；密钥加密存储 |
| VectorStore 配置 | 默认指向集群 Qdrant；预留多实例 |
| StorageBackend | local/MinIO/S3/COS… |
| System Settings | 并发、超时、功能开关；Redis Pub/Sub 热更新 |

### 3.5 渠道与集成

| 能力 | 说明 |
| --- | --- |
| IM | 企微/飞书/钉钉/Slack/Telegram… Webhook 验签后转会话 |
| Embed | 公开嵌入渠道 + 发布 Token + 限流 |
| MCP Server | `/mcp/:endpoint_id` 鉴权与工具路由 |
| 数据源 | 连接器配置与同步任务入队 |
| 评估 / 审计 / 运维面板 | 评测任务、审计日志、队列巡检 API |

### 3.6 任务编排

| 能力 | 说明 |
| --- | --- |
| TaskEnqueuer | 统一入队接口；Lite 模式可退化为进程内（后期） |
| 状态机门面 | 更新 `parse_status`、进度查询 |
| Housekeeping | 定时扫描卡死任务（可 Java 调度触发，或 Python 协作） |
| Dead letter | 死信表读写与运维动作 |

## 4. 智能模块（Python）

### 4.1 docreader

- 输入：文件字节 / URL  
- 输出：Markdown + 图片引用  
- 协议：gRPC（兼容或演进自 `WeKnora/docreader/proto`）  
- 引擎：pdf/docx/excel/web/markitdown/opendataloader…  

### 4.2 ingest-worker

| 阶段 | 职责 |
| --- | --- |
| convert | 调 docreader / ASR |
| image resolve | 图片落对象存储、改写 Markdown |
| chunking | 普通 / 父子 / 标题策略 |
| index | Embedding 与 BM25 文本一并写入 **Qdrant**；正文写入 **PostgreSQL** |
| multimodal | OCR / VLM Caption 子块 |
| enrich | summary / question / graph / wiki / auto_tag / kb profile |

任务类型建议对齐：`document:process`、`image:multimodal`、`knowledge:post_process`、`summary:generation`、`question:generation`、`chunk:extract`、`wiki:ingest`、`faq:import`、`datasource:sync`、`memory:extract` 等。

### 4.3 rag-engine

事件/插件链（逻辑对齐 WeKnora `chat_pipeline`）：

1. LOAD_HISTORY / MEMORY_RECALL  
2. QUERY_UNDERSTAND（改写 + 意图）  
3. CHUNK_SEARCH_PARALLEL（**Qdrant 稠密向量 + Qdrant BM25** ± 图谱 ± Web）  
4. CHUNK_RERANK（模型分 + 复合分 + MMR + FAQ/Wiki boost）  
5. WEB_FETCH（可选）  
6. CHUNK_MERGE / FILTER_TOP_K  
7. DATA_ANALYSIS（可选 DuckDB）  
8. INTO_CHAT_MESSAGE  
9. CHAT_COMPLETION_STREAM  

对外：内部 `POST /internal/v1/rag/chat/stream`（仅集群内）。

### 4.4 agent-runtime（AgentScope 2.0）

| 能力 | 说明 |
| --- | --- |
| 运行循环 | AgentScope `Agent.reply_stream` |
| 内置工具 | `search_knowledge`、`read_document`、`web_search`、`web_fetch`、`data_analysis`、`ask_user`… |
| MCP | AgentScope MCPClient + 平台登记的 MCP 服务 |
| Workspace | Docker / E2B / Local（对齐沙箱需求） |
| 权限 / HITL | 中间件映射审批闸门 |
| 事件映射 | AgentScope Event → funKB SSE `response_type` |

### 4.5 model-gateway

- 统一 Chat / ChatStream / Embed / Rerank / VLM / ASR  
- 厂商目录与租户模型配置（配置实体在 Java，运行时解析在 Python）  
- 并发闸、超时、重试、Langfuse/OTel span  

## 5. 跨模块依赖规则

```text
允许：
  Java → Python（内部 API / 入队）
  Python ingest/rag/agent → model-gateway
  agent-runtime → rag-engine（工具调用）
  Python → PostgreSQL / Qdrant / Redis / Object Storage

禁止：
  Python 直接对外暴露租户管理 API
  Java 直接执行向量检索或 Embedding 批量写入
  前端直连 Python AI 或 Qdrant
```

## 6. 平台级完整复刻：功能清单对照

| 功能域 | 优先级 | 阶段建议 |
| --- | --- | --- |
| 租户/鉴权/KB/文档入库/可检索 | P0 | Phase 1–2 |
| RAG 问答 + SSE + 引用 | P0 | Phase 2 |
| 模型管理 + Qdrant 混合检索（向量 + BM25） | P0 | Phase 1–2 |
| AgentScope Agent + 核心工具 | P0 | Phase 3 |
| FAQ / Wiki / 多模态富化 | P1 | Phase 3–4 |
| MCP Server/Client、IM、Embed | P1 | Phase 4 |
| 数据源同步、记忆、评估、组织共享 | P1 | Phase 4–5 |
| 沙箱 Skills、本机浏览器、运维面板完善 | P2 | Phase 5 |
| 桌面 Lite、多向量引擎 | P2 | Phase 6+ |

详细里程碑见 [../planning/roadmap.md](../planning/roadmap.md)。

## 7. 相关文档

- [overview.md](./overview.md)  
- [data-and-interfaces.md](./data-and-interfaces.md)  
- [agent-framework.md](./agent-framework.md)  
