# 技术栈与选型

## 修订记录

| 日期 | 说明 |
| --- | --- |
| 2026-10-29 | 初稿 |
| 2026-10-29 | 业务库改为 PostgreSQL 17；BM25 并入 Qdrant |

## 1. 总览

| 层 | 选型 | 版本基线（建议） |
| --- | --- | --- |
| 平台语言 | Java | 21 (LTS) |
| 平台框架 | Spring Boot | 3.3+ / 3.4+ |
| AI 语言 | Python | 3.11+ |
| AI Web | FastAPI | 最新稳定 |
| Agent | AgentScope | 2.0.x |
| 业务库 | PostgreSQL | 17（官方镜像） |
| 检索库 | Qdrant | 支持 BM25 全文索引的稳定版 |
| 缓存/队列 | Redis | 7.x |
| 前端 | Vue 3 + Vite + TypeScript | 可复用 WeKnora frontend |
| 容器编排 | Docker Compose → Helm | — |

## 2. Java 平台栈

| 能力 | 技术 | 说明 |
| --- | --- | --- |
| Web | Spring MVC + WebFlux（SSE） | REST 用 MVC；SSE/长流优先 WebFlux 或 `SseEmitter` |
| 安全 | Spring Security | JWT Bearer、API Key 过滤器、方法级/路径级 RBAC |
| 持久化 | Spring Data JPA 或 MyBatis-Plus | 团队熟悉度二选一；**迁移用 Flyway** |
| 校验 | Bean Validation | 对齐 Handler 层入参 |
| 文档 | springdoc-openapi | 对外 OpenAPI |
| 内部调用 | WebClient / gRPC stub | 调 Python AI、docreader |
| 配置 | Spring Config + 环境变量 | 敏感项不进仓库 |
| 可观测 | Micrometer + OpenTelemetry | Trace 贯穿 Java→Python |
| 工具 | Lombok（可选）、MapStruct | 按团队规范 |

**不推荐**：把 Spring AI 当作 RAG/Agent 主引擎（与「检索与 Agent 全在 Python」冲突）；至多用其做极薄客户端。

## 3. Python AI 栈

| 能力 | 技术 | 说明 |
| --- | --- | --- |
| API | FastAPI + Uvicorn | rag/agent 同步与流式接口 |
| 解析 | 既有 docreader（grpcio） | 协议尽量兼容 WeKnora proto |
| 任务消费 | 自研 Worker + Redis | 任务类型对齐 WeKnora；可用 `redis-py` + 抢占式 BRPOP |
| Agent | **AgentScope 2.0** | 工具、流式事件、Workspace、MCP、权限中间件 |
| LLM 适配 | 自研 model-gateway 或 LiteLLM | 统一 Chat/Embedding/Rerank/VLM/ASR |
| 检索 | `qdrant-client` | 稠密向量、BM25 全文、混合检索 |
| 业务库访问 | `psycopg` / SQLAlchemy | 读写分块正文与回表，不做全文检索 |
| 切块 | 自研 / 移植 WeKnora chunker 逻辑 | 父子分块、标题策略 |
| 图谱 | `neo4j` 驱动（可选） | GraphRAG |
| 数据分析 | DuckDB | 表格问答工具 |
| 测试 | pytest + httpx | 契约测试对齐 OpenAPI/proto |

## 4. 数据与中间件

| 组件 | 职责 | 不做什么 |
| --- | --- | --- |
| **PostgreSQL** | 租户/KB/文档/会话等业务表、分块正文、任务死信与审计 | 不做向量索引，不做 BM25 |
| **Qdrant** | 稠密向量、BM25 全文、过滤（tenant/kb/chunk）、混合检索 | 不存业务权威状态；正文以 PostgreSQL 为准 |
| **Redis** | 任务队列、SSE 事件、锁、限流、Pub/Sub | 不持久化业务真相 |
| **对象存储** | 源文件、解析图片、导出物 | — |
| **Neo4j（可选）** | 实体关系 | 未启用时图谱管线关闭 |

> 稠密向量与 BM25 都在 Qdrant 内完成，并用 Qdrant 的混合查询融合。PostgreSQL 只保存可事务提交的业务数据与分块正文。若中文关键词效果不足，再在自建 PostgreSQL 上加装 `pg_search`，不换回 ParadeDB 发行版。

## 5. 队列选型说明

**决策**：Redis + 自研任务类型（对齐 WeKnora 的 Asynq 语义，而非引入 Celery 全套）。

| 优点 | 注意点 |
| --- | --- |
| 与现有拓扑（多队列、多池、死信、取消）映射清晰 | 需自实现：重试退避、visibility timeout、死信落库、巡检 |
| 运维面与 Redis SSE/锁复用 | 要有完备的 TaskInspector 运维 API |
| Java 入队、Python 消费，边界干净 | 序列化契约（JSON schema）需版本化 |

任务类型与队列名见 [../infrastructure/deployment.md](../infrastructure/deployment.md)。

可选演进：若后期团队更熟 Celery，可把「自研执行器」换成 Celery，**保留任务类型字符串与 payload 不变**。

## 6. Agent 框架选型摘要

| 候选 | 结论 |
| --- | --- |
| **AgentScope 2.0** | **采用**：Python 原生、可嵌入服务端、多租户/流式/Workspace/MCP 齐备 |
| DeepSeek Harness | **不作为服务端运行时**；可作为可选 **客户端插件**（调用 funKB API） |

完整对比：[agent-framework.md](./agent-framework.md)。

## 7. 前端与客户端

| 客户端 | 策略 |
| --- | --- |
| Web | 优先 **API 兼容** 后复用 WeKnora `frontend/`；不兼容处再改 |
| CLI / Java SDK | 后期提供；可先用 OpenAPI 生成 |
| MCP Server | Java 暴露 Streamable HTTP；工具实现委托 Python 或平台服务 |
| dsh 插件 | 参考 `WeKnora/packages/dsh-weknora`，改为指向 funKB |

## 8. 构建与仓库布局（建议）

```text
funKB/
  docs/                 # 本目录：关键文档
  WeKnora/              # 上游参考（只读参考，不作为运行依赖）
  platform/             # Java (Maven/Gradle 多模块)
  ai/                   # Python (uv workspace)
    packages/
      docreader/
      ingest/
      rag/
      agent/
      models/
      common/
  deploy/
    docker-compose.yml
    helm/
  frontend/             # 或 submodule / 后续迁入
```

## 9. 相关文档

- [overview.md](./overview.md)  
- [modules.md](./modules.md)  
- [../infrastructure/deployment.md](../infrastructure/deployment.md)  
