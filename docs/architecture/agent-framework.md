# Agent 框架选型：AgentScope 2.0 vs DeepSeek Harness

## 修订记录

| 日期 | 说明 |
| --- | --- |
| 2026-10-29 | 初稿；结论：服务端采用 AgentScope 2.0 |
| 2026-10-29 | 复核 LangGraph 与 OpenAI Agents SDK 后，服务端仍采用 AgentScope 2.0 |

## 1. 决策结论

| 角色 | 选型 | 理由一句话 |
| --- | --- | --- |
| **服务端 Agent 运行时（必选）** | **AgentScope 2.0** | Python 原生、可嵌入 funKB AI 服务，具备流式事件、工具/MCP、Workspace 沙箱、多会话能力，与「检索全在 Python」同进程协作 |
| **客户端 Harness（可选）** | DeepSeek Harness + funKB 插件 | dsh 是独立 Agent 产品/插件运行时（TypeScript），适合「用户在 dsh 里调用知识库」，不适合作为我们后端的 Agent 引擎 |

**一句话**：用 AgentScope 实现 `/agent-chat`；用 DeepSeek Harness 做生态客户端（对标 WeKnora 的 `dsh-weknora` 插件）。

复核过 LangGraph 与 OpenAI Agents SDK 后维持该选择。LangGraph 适合把 RAG 和 Agent 都画成状态图，但会带上 LangChain。OpenAI Agents SDK 的主路径围绕 OpenAI。funKB 的检索和模型网关是自研的，Agent 只负责工具循环，AgentScope 2.0 更贴合。

## 2. 我们真正需要什么

平台级复刻要求服务端 Agent 至少具备：

1. **可嵌入 Python 服务**：由 Java SSE 网关转发，多租户、多会话并发  
2. **流式事件**：thinking / tool_call / tool_result / answer / approval，可映射到现有 SSE 协议  
3. **工具生态**：知识检索、读文档、Web、MCP、数据分析、审批  
4. **执行环境**：Docker / E2B 等沙箱（Skills / shell）  
5. **可控性**：权限策略、HITL、取消、超时、上下文压缩  
6. **与检索闭环**：`search_knowledge` 直接调本仓 `rag-engine`，无额外网络跳

## 3. 候选对比

### 3.1 AgentScope 2.0（阿里开源）

| 维度 | 情况 |
| --- | --- |
| 语言 | **Python 3.11+**，与 AI 层一致 |
| 定位 | Production-ready **Agent 框架 / 运行时库** |
| 核心能力 | 统一 `Agent`、`Toolkit`、中间件、权限、上下文压缩、`reply_stream` 事件流 |
| Workspace | Local / Docker / E2B，对齐沙箱需求 |
| MCP | 内置 MCPClient 整合进 Toolkit |
| 服务化 | 提供 FastAPI Agent Service 参考实现，利于多租户多会话 |
| 风险 | 2.0 与 1.0 **不兼容**；需锁定小版本并做事件→SSE 适配层 |

官方文档：[AgentScope 2.0](https://docs.agentscope.io/) · [GitHub Release v2.0.0](https://github.com/agentscope-ai/agentscope/releases/tag/v2.0.0)

### 3.2 DeepSeek Harness（dsh）

| 维度 | 情况 |
| --- | --- |
| 语言 | **TypeScript / Node.js**（Cordis 插件体系） |
| 定位 | 「Everything is a Plugin」的 **Agent Harness 产品**（web / headless / sdk profile） |
| 与知识库关系 | **本身不做向量检索**；WeKnora 通过插件 `dsh-weknora` **HTTP 调用知识库 API** |
| 嵌入后端 | 若用作 funKB 服务端引擎，会引入 **Node 运行时 + 与 Java/Python 三语言**，架构复杂 |
| 成熟度 | Developer preview，文档明确提示 **兼容性破坏变更** |
| 适合场景 | 终端用户在 dsh Web/CLI 中工作，把 funKB 当工具后端 |

参考：

- [deepseek-ai/deepseek-harness](https://github.com/deepseek-ai/deepseek-harness)  
- 仓库内 `WeKnora/packages/dsh-weknora`、`WeKnora/website-docs/05-clients/08-deepseek-harness.md`

### 3.3 对照表

| 需求 | AgentScope 2.0 | DeepSeek Harness |
| --- | --- | --- |
| 作为 Python AI 服务内嵌运行时 | ✅ | ❌（TS 主栈） |
| 与 Qdrant/RAG 同进程工具调用 | ✅ | 需再开 HTTP 回环 |
| 流式事件供 Java SSE 转发 | ✅ `reply_stream` | ✅ 但是在 dsh 进程内 |
| Docker/E2B Workspace | ✅ | ✅（产品侧工作区） |
| MCP | ✅ | ✅（插件生态） |
| 多租户知识库平台后端 | ✅ 贴合 | ⚠️ 更像客户端壳 |
| 团队栈（Java + Python） | ✅ | 增加 Node |
| 上游 WeKnora 已有集成形态 | 无（需新写） | 有插件范例（客户端） |

## 4. 推荐架构中的位置

```mermaid
flowchart LR
    subgraph OptionalClient["可选客户端"]
        DSH["DeepSeek Harness"]
        PLUGIN["funkb-dsh 插件"]
        DSH --> PLUGIN
    end

    subgraph funKB["funKB 平台"]
        JAVA["Java Platform<br/>/agent-chat SSE"]
        AS["Python agent-runtime<br/>AgentScope 2.0"]
        RAG["rag-engine"]
        JAVA --> AS
        AS -->|"tool: search_knowledge"| RAG
    end

    PLUGIN -->|"REST: search / ask / read"| JAVA
```

- **主路径**：浏览器 / IM → Java → **AgentScope**  
- **旁路**：高级用户用 dsh → 插件 → Java API（检索证据或托管 ask）

## 5. 落地要点（AgentScope）

1. **适配层**：`agentscope.event.EventType` → funKB `StreamResponse.response_type`（`thinking` / `tool_call` / `tool_result` / `answer` / `complete` / `tool_approval_required`…）  
2. **工具注册**：知识类工具只调本地 `rag-engine`；禁止工具绕过租户 `kb_scope`  
3. **模型**：经 `model-gateway`，不在 Agent 内写死厂商 SDK  
4. **Workspace**：默认 Docker；配置对齐 Java 侧 `sandbox-configs`  
5. **版本锁定**：`agentscope==2.0.x` 写入锁文件；升级需回归 Agent 契约测试  
6. **降级**：AgentScope 不可用时，可暂时只提供 RAG 快速问答（不影响入库）

## 6. DeepSeek Harness 如何用（可选里程碑）

- 复制/改造 `dsh-weknora` 为 `@funKB/dsh-plugin`（或同名新包）  
- 工具保持：`list_knowledge_bases` / `search` / `read_document` / `ask`  
- `ask` 可指向 funKB 的 knowledge-chat 或 agent-chat  
- **不**在服务端 `docker-compose` 中把 dsh 列为核心进程  

## 7. 明确不选的方案

| 方案 | 原因 |
| --- | --- |
| 服务端用 dsh，Python 只做检索 | 三运行时、SSE/会话模型难对齐、运维成本高 |
| 自研全新 Agent 框架 | 平台复刻工期长；AgentScope 已覆盖主需求 |
| LangGraph 作为默认 | 可用作备选实验，但默认选 AgentScope 以减少双框架 |

## 8. 相关文档

- [overview.md](./overview.md)  
- [modules.md](./modules.md)  
- [../planning/roadmap.md](../planning/roadmap.md)  
