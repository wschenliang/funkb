# funKB 总体架构

## 修订记录

| 日期 | 说明 |
| --- | --- |
| 2026-10-29 | 初稿 |
| 2026-10-29 | 业务库改为 PostgreSQL；稠密向量与 BM25 均在 Qdrant |

## 1. 产品定位

funKB 是对 [WeKnora](../WeKnora) 的 **Java + Python 平台级完整复刻**：多租户知识库、文档入库、混合检索 RAG、Agent（工具 / MCP / 沙箱）、渠道接入（IM / Embed / MCP Server）、Wiki / FAQ / 数据源同步等能力一应俱全。

与上游差异（有意为之）：

| 维度 | WeKnora | funKB |
| --- | --- | --- |
| 平台与 API | Go (Gin) | **Java (Spring Boot)** |
| AI / 检索 / Agent | 主要在 Go；docreader 用 Python | **全部在 Python** |
| 业务库 | ParadeDB（同时承担 BM25） | **PostgreSQL 17**（只存业务与分块正文） |
| 检索 | 默认同库 BM25 + pgvector | **Qdrant**（稠密向量 + BM25 + 混合检索） |
| Agent | 自研 ReAct | **AgentScope 2.0** |

## 2. 一句话架构

```
客户端 → Java 平台服务（鉴权 / 元数据 / 编排 / SSE 网关 / 渠道）
              ├─ gRPC/HTTP → Python AI 服务（解析 / 入库 Worker / RAG / Agent / 模型网关）
              ├─ PostgreSQL（业务与分块正文）
              ├─ Qdrant（稠密向量 + BM25）
              └─ Redis（队列 / 流 / 锁 / 限流）
```

**权限与元数据的真相在 Java；模型推理、检索执行、Agent 循环的真相在 Python。**

## 3. 逻辑架构

```mermaid
flowchart TB
    subgraph Clients["客户端"]
        WEB["Web SPA (Vue，可复用/迁移)"]
        CLI["CLI / SDK"]
        IM["IM 渠道"]
        MCP_C["外部 MCP Client"]
        DSH["DeepSeek Harness 插件（可选客户端）"]
    end

    subgraph Platform["Java 平台层 :8080"]
        API["REST / SSE 网关"]
        AUTH["认证鉴权 RBAC"]
        DOM["领域服务：租户 / KB / 会话 / 渠道"]
        ORCH["任务编排：入队 / 状态机 / Housekeeping"]
        CH["IM / Embed / MCP Server 壳"]
    end

    subgraph AI["Python AI 层"]
        DR["docreader gRPC :50051"]
        IW["ingest-worker"]
        RAG["rag-engine"]
        AGT["agent-runtime (AgentScope 2.0)"]
        MGW["model-gateway"]
    end

    subgraph Data["数据与中间件"]
        PG[("PostgreSQL<br/>业务与分块正文")]
        QD[("Qdrant<br/>向量 + BM25")]
        RD[("Redis<br/>队列 / SSE / 锁")]
        OBJ[("对象存储<br/>local/MinIO/S3…")]
        NEO[("Neo4j 可选<br/>图谱")]
    end

    Clients --> API
    API --> AUTH --> DOM
    DOM --> ORCH
    DOM --> CH
    ORCH -->|"Enqueue"| RD
    IW -->|"Consume"| RD
    API -->|"Chat/Agent 转发"| RAG
    API -->|"Agent 转发"| AGT
    IW --> DR
    IW --> MGW
    RAG --> MGW
    AGT --> MGW
    AGT -->|"工具：search_knowledge"| RAG
    DOM --> PG
    DOM --> OBJ
    IW --> PG
    IW --> QD
    IW --> OBJ
    RAG --> PG
    RAG --> QD
    AGT --> NEO
```

## 4. 进程与服务清单

| 服务 | 语言 | 端口（建议） | 职责 |
| --- | --- | --- | --- |
| `funkb-platform` | Java 21 | 8080 | 对外唯一业务入口：REST、SSE、鉴权、元数据、任务入队、渠道接入 |
| `funkb-docreader` | Python | 50051 gRPC | 文档解析（可沿用/改造 WeKnora docreader） |
| `funkb-ai` | Python | 8090 HTTP + 内嵌 worker | 入库消费、RAG、Agent、模型网关；可按负载拆进程 |
| `postgres` | PostgreSQL 17 | 5432 | 业务库与分块正文 |
| `qdrant` | — | 6333/6334 | 稠密向量、BM25 全文、混合检索 |
| `redis` | — | 6379 | 任务队列、SSE 事件流、分布式锁、限流 |
| `frontend` | Vue3 / NGINX | 80 | Web UI（后期迁移） |
| 可选 | Neo4j / MinIO / SearXNG / Sandbox | — | 图谱、对象存储、联网搜索、代码沙箱 |

**部署弹性**：初期允许 `funkb-ai` 单进程同时跑 HTTP API + Worker；规模上来后按 `ingest-worker` / `rag-engine` / `agent-runtime` 水平拆分，共享同一套 Python 包与契约。

## 5. 通信方式

| 链路 | 协议 | 说明 |
| --- | --- | --- |
| 客户端 → Java | HTTPS REST + SSE | 对外契约尽量兼容 WeKnora `/api/v1` |
| Java → Python AI | HTTP/gRPC（内部） | 问答/Agent 流式；入库任务以队列为主 |
| Java / Python → docreader | gRPC | `Read` / `ReadStream` |
| 任务调度 | Redis List/Stream + 自研类型 | 见 [infrastructure/deployment.md](../infrastructure/deployment.md) |
| SSE 续传 | Redis | 事件 append-only；Java 网关轮询推送 |
| 向量与 BM25 | Qdrant SDK（Python） | 稠密检索、关键词检索、混合融合都在 Qdrant；仅 Python 执行 |
| 业务读写 | PostgreSQL | Java 管 DDL 与元数据；Python 写分块正文并回表补全 |

## 6. 核心数据流

### 6.1 文档入库

```mermaid
sequenceDiagram
    participant U as 客户端
    participant J as Java Platform
    participant R as Redis
    participant W as Python ingest-worker
    participant D as docreader
    participant Q as Qdrant
    participant P as PostgreSQL

    U->>J: POST 上传文件
    J->>P: 写 Knowledge(pending) + 对象存储
    J->>R: Enqueue document:process
    J-->>U: 202 + knowledge_id
    R->>W: 派发任务
    W->>D: gRPC ReadStream
    D-->>W: Markdown + 图片
    W->>W: 切块
    W->>W: Embedding (model-gateway)
    W->>Q: Upsert 稠密向量 + BM25 文本
    W->>P: 写 chunks 正文与元数据
    W->>R: 扇出富化任务 (summary/question/graph/wiki…)
    W->>P: parse_status → completed
```

要点：

- **Java** 负责权限校验、去重、落盘、入队、对外进度查询  
- **Python** 负责解析后的全部智能与索引写入（含 Qdrant）  
- 索引完成后即可检索；富化（摘要/问题/图谱/Wiki）异步收敛  

### 6.2 RAG 问答（快速问答）

```mermaid
sequenceDiagram
    participant U as 客户端
    participant J as Java Platform
    participant A as Python rag-engine
    participant Q as Qdrant
    participant P as PostgreSQL
    participant M as model-gateway

    U->>J: POST /knowledge-chat (SSE)
    J->>J: 鉴权 + 解析可访问 KB 范围
    J->>A: 内部 ChatStream(授权后的 kb_ids, query…)
    A->>M: 查询改写 / 意图
    A->>Q: 稠密向量 + BM25 混合检索
    A->>P: 回表补全正文与权限字段
    A->>A: RRF 融合 + Rerank + Merge
    A->>M: ChatStream
    A-->>J: 事件流 (thinking/answer/references…)
    J-->>U: SSE 透传 / 落库消息
```

要点：

- **检索执行全在 Python**，稠密向量与 BM25 都走 Qdrant  
- Java 只做租户边界、会话消息持久化、SSE 协议与断线续传壳  

### 6.3 Agent 问答

```mermaid
sequenceDiagram
    participant U as 客户端
    participant J as Java Platform
    participant AG as agent-runtime<br/>AgentScope 2.0
    participant RAG as rag-engine
    participant MCP as MCP / Sandbox / Web

    U->>J: POST /agent-chat (SSE)
    J->>AG: RunStream(agent_config, tools_policy, kb_scope)
    loop ReAct
        AG->>AG: think
        AG->>RAG: tool: search_knowledge
        AG->>MCP: tool: mcp / shell / web_search…
        AG->>AG: observe
    end
    AG-->>J: tool_call / tool_result / answer / complete
    J-->>U: SSE
```

Agent 框架选型见 [agent-framework.md](./agent-framework.md)。

## 7. 分层原则（Java 平台内）

对齐经典结构，便于从 WeKnora 映射迁移：

```
Controller (Handler) → Application Service → Domain / Repository → Infra
```

- Controller：参数校验、DTO、HTTP 状态  
- Application：用例编排、事务边界、调用 Python / 入队  
- Domain：实体与领域规则（租户隔离、KB 访问）  
- Infra：PostgreSQL、Redis、对象存储、gRPC 客户端  

Python AI 侧按 **服务边界** 分包（`docreader` / `ingest` / `rag` / `agent` / `models`），避免单文件巨石。

## 8. 安全边界

| 关注点 | 策略 |
| --- | --- |
| 对外入口 | 仅 Java 暴露公网；Python AI / docreader / Qdrant 默认仅内网 |
| 鉴权 | JWT / API Key / OIDC 在 Java；转调 Python 携带签名后的内部凭证或短期任务票据 |
| SSRF | URL 导入、Web Fetch、Webhook 出站白名单在 Java 与 Python 双端校验 |
| 密钥 | 模型 Key、存储凭据等 AES 加密落库（Java）；Python 运行时按需解密或经 Java 签发短期令牌 |
| 租户隔离 | 所有查询强制 `tenant_id`；向量 collection / payload 带租户与 KB 维度 |

## 9. 非目标（首期明确不做）

- 不追求与 WeKnora Go 代码结构一一对应  
- 不把 DeepSeek Harness 作为服务端 Agent 运行时（见 Agent 选型文档）  
- 首期不强制多向量引擎热插拔（默认 Qdrant；接口预留扩展）  
- 桌面 Lite / Wails 打包可作为后期里程碑，不阻塞平台复刻主线  

## 10. 相关文档

- [tech-stack.md](./tech-stack.md)  
- [modules.md](./modules.md)  
- [data-and-interfaces.md](./data-and-interfaces.md)  
- [../planning/roadmap.md](../planning/roadmap.md)  
- [../infrastructure/deployment.md](../infrastructure/deployment.md)  
