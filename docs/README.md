# funKB 文档中心

> 本目录是 funKB 项目的**唯一关键文档入口**。架构、规划、基础设施、接口契约、决策记录等均保存在此处；日常代码注释与临时笔记不替代本目录。

## 文档约定

| 规则 | 说明 |
| --- | --- |
| 语言 | 默认中文 |
| 格式 | Markdown；架构图优先 Mermaid |
| 命名 | 目录按主题；文件用小写短横线，如 `tech-stack.md` |
| 变更 | 重大设计变更需同步更新对应文档，并在文首「修订记录」追加一行 |
| 范围 | 产品决策、系统架构、技术选型、接口、部署、里程碑；不含生成物（Swagger 导出等） |

## 目录索引

### 架构设计

| 文档 | 说明 |
| --- | --- |
| [architecture/overview.md](./architecture/overview.md) | 总体架构、进程边界、核心数据流 |
| [architecture/tech-stack.md](./architecture/tech-stack.md) | 技术栈与选型理由 |
| [architecture/modules.md](./architecture/modules.md) | 功能模块划分与职责归属（Java / Python） |
| [architecture/agent-framework.md](./architecture/agent-framework.md) | Agent 框架选型：AgentScope 2.0 vs DeepSeek Harness |
| [architecture/data-and-interfaces.md](./architecture/data-and-interfaces.md) | 领域模型、存储分工、跨服务接口契约 |

### 规划

| 文档 | 说明 |
| --- | --- |
| [planning/roadmap.md](./planning/roadmap.md) | 平台级完整复刻：M1–M5 里程碑路线图与进度 |
| [contracts/weknora-frontend-api.md](./contracts/weknora-frontend-api.md) | WeKnora 前端依赖的 `/api/v1` 接口（Java 按此实现） |
| [contracts/m1-internal.md](./contracts/m1-internal.md) | Java ↔ Python 内部契约：共享表、任务类型、Qdrant 布局、内部流式接口 |

### 基础设施

| 文档 | 说明 |
| --- | --- |
| [infrastructure/deployment.md](./infrastructure/deployment.md) | PostgreSQL / Qdrant / Redis / 部署拓扑与运维要点 |

## 已确认的关键决策（摘要）

1. **检索执行**：全部在 Python 中完成  
2. **任务队列**：Redis + 自研任务类型（语义对齐 WeKnora Asynq 拓扑）  
3. **业务库**：**PostgreSQL 17**（官方发行版；租户、文档、分块正文、会话、审计）  
4. **检索库**：**Qdrant**（稠密向量 + BM25 关键词 + 混合检索）  
5. **Agent 运行时**：**AgentScope 2.0**（服务端内嵌）；DeepSeek Harness 仅作可选客户端插件  
6. **目标范围**：平台级完整复刻 WeKnora 能力面  

详细论证见各专题文档。

## 与 WeKnora 源码的关系

参考实现位于仓库内 `WeKnora/`（上游 Go + Python docreader）。funKB 为 **Java 平台服务 + Python AI 服务** 的重构实现，不要求字节级兼容，但应尽量保持 **HTTP/SSE API 语义兼容**，以便复用或平滑迁移前端。

## 修订记录

| 日期 | 说明 |
| --- | --- |
| 2026-10-29 | 初稿：建立 docs 目录与完整架构 / 规划 / 基础设施文档 |
| 2026-10-29 | 业务库改为官方 PostgreSQL；BM25 改由 Qdrant 承担。Agent 维持 AgentScope 2.0 |
