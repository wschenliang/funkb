# 基础设施与部署

## 修订记录

| 日期 | 说明 |
| --- | --- |
| 2026-10-29 | 初稿 |
| 2026-10-29 | 增加本地 compose：PostgreSQL / Qdrant / Redis 已可启动；MinIO 因镜像仓库拒绝匿名拉取暂不默认启动 |
| 2026-10-29 | 增加应用进程启动表与本地模型（llama.cpp 替代 Ollama）说明 |
| 2026-11-03 | 补上 platform / AI 镜像、应用 compose 和 Helm Chart |

## 1. 组件一览

| 组件 | 镜像建议 | 端口 | 持久化 | 必需 |
| --- | --- | --- | --- | --- |
| PostgreSQL | `postgres:17` | 5432 | PVC / volume | ✅ |
| Qdrant | `qdrant/qdrant:v1.15.5` | 6333 HTTP / 6334 gRPC | PVC | ✅ |
| Redis | `redis:7-alpine` | 容器 6379，宿主机默认 6380 | AOF volume | ✅ |
| funkb-platform | 自建 | 8088 | 无（无状态） | ✅ |
| funkb-ai | 自建 | 8090 | 临时目录可选 | ✅ |
| funkb-docreader | 自建 / 改造 WeKnora | 50051 | `/tmp/docreader` 共享卷 | ✅ |
| frontend | NGINX + 静态资源 | 80 | 无 | 后期 |
| MinIO | `quay.io/minio/minio`（profile `storage`） | 9000/9001 | PVC | 推荐，当前镜像仓库拒绝匿名拉取 |
| Neo4j | `neo4j` | 7687 | PVC | 可选 |
| SearXNG | searxng | 8080→8888 | 配置 | 可选 |
| Sandbox | Docker-in-Docker / 远端 E2B | — | — | 可选 |

## 2. 推荐拓扑

### 2.1 开发环境

编排文件在 `deploy/docker-compose.yml`。在该目录执行：

```text
docker-compose up -d
```

默认启动 PostgreSQL 17、Qdrant、Redis。宿主机端口：

| 服务 | 地址 | 账号 |
| --- | --- | --- |
| PostgreSQL | `localhost:5432`，库名 `funkb` | `funkb` / `funkb` |
| Qdrant | `http://localhost:6333` | 未启用 API Key |
| Redis | `localhost:6380` | 密码 `funkb` |

Redis 映射到 6380，是为了避开本机已经占用的 6379。容器内部仍是 6379。

MinIO 放在 compose profile `storage` 中。Docker Hub 与 Quay 当前拒绝匿名拉取官方镜像，默认启动不包含它。对象存储可用前，文件先落本地磁盘。镜像可拉取后执行 `docker-compose --profile storage up -d`。

应用进程在宿主机运行（宿主机 8080 被占用，platform 用 8088）：

| 进程 | 启动命令 | 地址 | 日志 |
| --- | --- | --- | --- |
| 本地模型 | `deploy/scripts/local-llm.sh start` | 向量 `:8091/v1`，对话 `:8092/v1` | `/tmp/llama-*.log` |
| platform | `cd platform && mvn -q -DskipTests package && java -jar target/funkb-platform-0.1.0-SNAPSHOT.jar` | `http://localhost:8088` | `/tmp/funkb-platform.log` |
| ai 接口 | `cd ai && PYTHONPATH=src uv run uvicorn funkb_ai.main:app --port 8090` | `http://localhost:8090` | `/tmp/funkb-ai.log` |
| ai worker | `cd ai && PYTHONPATH=src uv run python -m funkb_ai.worker` | — | `/tmp/funkb-worker.log` |
| 前端 | `cd frontend && npm run dev` | `http://localhost:5173`，`/api` 代理到 8088 | `/tmp/funkb-frontend.log` |

#### 本地模型

本机 Homebrew Ollama 0.30.6 只带 MLX 引擎，缺 `llama-server`，`bge-m3` 与 `qwen2.5:3b` 都无法加载。因此改用 llama.cpp 官方预编译包（放在 `~/.funkb/llamacpp`）直接加载 Ollama 已下载的 GGUF 文件，对外提供 OpenAI 兼容接口。Metal 后端在 macOS 14 上初始化失败，目前走 CPU，单次回答约 30 秒。

在界面里配置模型时选 OpenAI 兼容（`source=remote`）：

| 类型 | 模型名 | Base URL |
| --- | --- | --- |
| Embedding | `bge-m3:latest`，维度 1024 | `http://127.0.0.1:8091/v1` |
| KnowledgeQA | `qwen2.5:3b` | `http://127.0.0.1:8092/v1` |

修好 Ollama（例如改装官方 Ollama.app）后，可改回 `source=local`、Base URL `http://127.0.0.1:11434`。

### 2.2 应用镜像（Compose）

基础设施仍用上一节的 `docker-compose.yml`。应用镜像在 `platform/Dockerfile`、`ai/Dockerfile` 和已有的 `frontend/Dockerfile`。`ai` 镜像同时跑 HTTP 接口和入库 worker。

在 `deploy/` 目录，基础设施起来之后：

```text
docker-compose -f docker-compose.app.yml up -d --build
docker-compose -f docker-compose.app.yml --profile ui up -d --build frontend
```

`docker-compose.app.yml` 接入已有网络 `funkb-net`。平台映射到宿主机 8088，容器内监听 8080。AI 映射到 8090。文件卷 `funkb-files` 同时挂给平台、AI 和 worker。`FUNKB_AUTH_JWT_SECRET` 必须和库里已有 `enc:v1` 密钥使用的口令一致，否则模型密钥解不开。

前端容器把 `/api/` 和 `/mcp/` 转到服务名 `platform` 的 8080。不构建前端时，继续用宿主机的 `npm run dev`。

### 2.3 Helm

Chart 在 `deploy/helm/funkb`。它包含 platform、AI、worker，以及可选的 PostgreSQL、Redis、Qdrant 和前端。

```text
helm template funkb deploy/helm/funkb
helm upgrade --install funkb deploy/helm/funkb --set auth.jwtSecret=换成足够长的随机串
```

镜像名默认是 `funkb-platform:0.1.0`、`funkb-ai:0.1.0`、`funkb-frontend:0.1.0`，需要先推到集群能拉到的仓库，再用 `--set image.platform=...` 覆盖。文件卷是 `ReadWriteOnce`，platform、AI 和 worker 默认各 1 个副本，并假定它们能挂同一块盘。数据库、Redis、Qdrant 也可以关掉，改用 `external.*` 指向已有实例。

平台的 `/api/v1/health` 未登录返回 401，所以就绪探针看的是端口，不是这个 HTTP 状态。

## 3. PostgreSQL

### 3.1 职责

- 业务 OLTP：租户、知识库、文档、会话、审计、死信  
- 分块正文的权威存储  
- 迁移脚本由 **Java Flyway** 管理  

关键词检索不在 PostgreSQL 中执行。

### 3.2 配置要点

| 项 | 建议 |
| --- | --- |
| 镜像 | `postgres:17` |
| 连接 | platform 与 ai 分账号：`funkb_app`（DDL+DML）、`funkb_ai`（DML + 回表读取） |
| 池化 | HikariCP（Java）；psycopg pool（Python） |
| 备份 | 日常 pg_dump / PITR |
| 扩展 | 默认可不装 pgvector、不装 pg_search |

### 3.3 与 WeKnora 差异

WeKnora 默认用 ParadeDB 同时做 BM25 和可选向量。funKB 用官方 PostgreSQL 保存业务与正文，稠密向量和 BM25 都放在 Qdrant。若中文关键词验收不通过，再在自建 PostgreSQL 上安装 `pg_search`；托管云数据库通常无法安装该扩展。

## 4. Qdrant

### 4.1 职责

- 唯一检索引擎：稠密向量、BM25 全文、混合检索  
- payload 过滤（租户、知识库、启用状态）  

### 4.2 配置要点

| 项 | 建议 |
| --- | --- |
| 访问 | 仅内网；ai 服务持有 API Key（若开启） |
| Collection | 按 embedding 维度创建；payload 索引：`tenant_id`, `knowledge_base_id`, `knowledge_id`, `enabled`；`text` 字段建全文索引并开启 BM25 |
| 副本 | 生产至少 2 节点或使用 Qdrant Cloud |
| 备份 | snapshots 定期上传对象存储 |
| 超时 | 检索超时与 Java/Python 整体 deadline 对齐 |

### 4.3 运维操作映射

| 业务动作 | Qdrant 操作 |
| --- | --- |
| 文档索引完成 | upsert 稠密向量，并写入可 BM25 检索的 `text` |
| 文档删除 / 重解析 | delete by `knowledge_id` filter |
| KB 删除 | delete by `knowledge_base_id` |
| Chunk 启停 | 更新 payload `enabled` 或重写点 |

## 5. Redis

### 5.1 多用途划分（建议 DB 或 key 前缀）

| 用途 | Key 前缀示例 | 说明 |
| --- | --- | --- |
| 任务队列 | `funkb:q:{queue}` | List；另设 processing / delayed ZSET |
| 任务元数据 | `funkb:task:{id}` | Hash：状态、重试、心跳 |
| SSE 流 | `funkb:stream:{session}:{message}` | List + TTL（如 1h） |
| 锁 | `funkb:lock:*` | SET NX EX |
| 限流 | `funkb:rl:*` | ZSET 滑动窗口 |
| 配置热更 | `funkb:pubsub:settings` | Pub/Sub |

### 5.2 自研任务执行器最低能力

必须实现（对标 WeKnora Asynq 语义）：

1. Enqueue（指定 queue、timeout、max_retry、delay）  
2. Worker 抢占 + heartbeat / visibility timeout  
3. 重试退避 + 最终死信落 PostgreSQL  
4. 按 `knowledge_id` / `knowledge_base_id` 取消排队任务  
5. 队列深度与最老任务年龄（运维面板）  
6. 多队列权重或独立 worker 池（core / enrichment / wiki…）  

### 5.3 Worker 池建议（初值）

| 池 | 消费队列 | 默认并发 |
| --- | --- | --- |
| core | default, chat_attachment | 8 |
| postprocess | postprocess | 2 |
| enrichment | summary, multimodal, question, graph, memory | 12 |
| maintenance | sync, low | 4 |
| wiki | wiki | 8 |
| shared | 弹性借用 core+enrichment | 6 |

可通过环境变量 / system settings 调整。

## 6. 对象存储

| Provider | 用途 |
| --- | --- |
| local | 开发 |
| MinIO | Compose 默认 |
| S3/COS/OSS… | 生产 |

路径约定：`{tenant_id}/{knowledge_id}/{uuid}{ext}`。  
Java 负责上传入口；Python 解析写派生图。

## 7. 网络与安全

| 规则 | 说明 |
| --- | --- |
| 公网入口 | 仅 LB → frontend / platform |
| 内网 | ai、docreader、qdrant、postgres、redis |
| SSRF | 出站白名单；docreader/web_fetch 共用策略配置 |
| 密钥 | K8s Secret / 环境变量；`SYSTEM_AES_KEY` 32 字节 |
| 内部调用 | `INTERNAL_SERVICE_TOKEN` 或 mTLS |

## 8. 可观测性

| 信号 | 方案 |
| --- | --- |
| Metrics | Micrometer（Java）+ Prometheus client（Python） |
| Tracing | OpenTelemetry；`traceparent` 跨 Java/Python/任务 |
| LLM 轨迹 | Langfuse（可选 profile） |
| 日志 | JSON 结构化；强制 `request_id` / `tenant_id` / `task_id` |

关键 SLO 候选：

- 入库 P95（不含超大 PDF OCR）  
- 检索 P95（hybrid search）  
- 问答首 token 时间  
- 队列最老 pending 年龄  

## 9. 环境变量（核心子集）

| 变量 | 说明 |
| --- | --- |
| `DB_URL` | PostgreSQL JDBC/DSN |
| `REDIS_ADDR` | host:port |
| `QDRANT_URL` | http://qdrant:6333 |
| `QDRANT_API_KEY` | 可选 |
| `DOCREADER_ADDR` | docreader:50051 |
| `AI_BASE_URL` | Java → Python |
| `INTERNAL_SERVICE_TOKEN` | 内网鉴权 |
| `SYSTEM_AES_KEY` | 字段加密 |
| `STORAGE_TYPE` | local/minio/s3… |
| `WEKNORA_*` / `FUNKB_*` | 超时、并发等（实现期统一前缀为 `FUNKB_`） |

完整清单在实现期维护于 `deploy/.env.example`。

## 10. 本地启动检查清单

基础设施（当前即可验收）：

1. 在 `deploy/` 执行 `docker-compose ps`，postgres / qdrant / redis 均为 healthy
2. `pg_isready` 接受连接，`redis-cli ping` 返回 `PONG`，`GET http://localhost:6333/healthz` 返回通过

应用起来后再验收：

1. Flyway 迁移成功
2. `GET /health`（platform）200
3. `GET /internal/health`（ai）200
4. docreader `grpc_health_probe` 通过
5. 上传样例文档 → 任务完成 → Qdrant 点数增加 → search 返回命中  

## 11. 相关文档

- [../architecture/overview.md](../architecture/overview.md)  
- [../architecture/tech-stack.md](../architecture/tech-stack.md)  
- [../architecture/data-and-interfaces.md](../architecture/data-and-interfaces.md)  
- [../planning/roadmap.md](../planning/roadmap.md)
- [performance-baseline.md](performance-baseline.md)
- [weknora-migration.md](weknora-migration.md)
