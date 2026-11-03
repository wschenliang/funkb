# 平台级完整复刻：路线图与任务规划

## 修订记录

| 日期 | 说明 |
| --- | --- |
| 2026-10-29 | 初稿（P0–P6 七阶段） |
| 2026-10-29 | 业务库改为 PostgreSQL；关键词检索改为 Qdrant BM25 |
| 2026-10-29 | 骨架、Flyway V1/V2、上传入队、文本切块已完成 |
| 2026-10-29 | **重新规划**：改为 5 个大里程碑，每个都以“在 WeKnora 前端里能演示”为验收；新增 V3（模型、会话、消息） |

## 1. 目标与约束

**目标**：平台级完整复刻 WeKnora 能力面（知识库、入库、RAG、Agent、渠道、FAQ/Wiki、数据源、MCP、运维等）。

**已锁定约束**：检索全在 Python；Redis + 自研任务类型；PostgreSQL 17 业务库；Qdrant 负责向量与 BM25；AgentScope 2.0 作为服务端 Agent；DeepSeek Harness 仅可选客户端。

**规划原则（重新规划后）**

1. **直接复用 WeKnora Vue 前端**，后端按其 `/api/v1` 契约实现。每个里程碑的验收都是“打开浏览器能操作”，不是“curl 返回 200”。
2. 每个里程碑是一条完整的垂直链路，Java 和 Python 并行开发，以 [../contracts/](../contracts/) 为接口边界。
3. 本地模型兜底：Embedding 用 Ollama `bge-m3`，对话用 Ollama `qwen2.5:3b`；远程 OpenAI 兼容模型在界面里配置即可替换。

## 2. 里程碑总览

| 里程碑 | 主题 | 浏览器里能看到的效果 |
| --- | --- | --- |
| **M1** | 可用的知识库问答 | 注册登录 → 配模型 → 建知识库 → 上传 PDF/Word/Markdown → 看解析状态 → 提问，流式回答并带引用 |
| **M2** | 检索质量与问答体验 | 查询改写、Rerank、多轮对话、停止与续传、会话标题、分块查看与编辑、知识库检索测试 |
| **M3** | Agent | 智能体列表与编辑；Agent 模式问答（AgentScope 2.0），能看到思考、工具调用、引用；Web 搜索、MCP 工具 |
| **M4** | 富化、FAQ、Wiki 与渠道 | 文档摘要与问题生成、图片 OCR/描述、FAQ 知识库、Wiki 页面、Embed 嵌入页、一个 IM 渠道 |
| **M5** | 平台完备与硬化 | 组织与共享、数据源同步、长期记忆、评估、系统运维面板、性能与安全加固、部署镜像 |

## 3. M1 — 可用的知识库问答（已完成主链路）

接口契约：[../contracts/m1-internal.md](../contracts/m1-internal.md)。

### 3.1 Java 平台

- [x] 认证：注册（同时建租户与 owner 成员）、登录（JWT + refresh token）、`/auth/me`、`/auth/refresh`、`/auth/logout`、`/auth/config`；替换临时 `X-Tenant-ID`
- [x] 模型：`/api/v1/models` 增删改查、`/models/providers`
- [x] 知识库：列表（含文档数、分块数、处理中数）、详情、创建、更新、删除
- [x] 文档：分页列表、批量状态查询、详情、删除、文件上传、分块列表
- [x] 会话：创建、列表、详情、改名、删除；消息历史加载
- [x] `knowledge-chat` SSE 网关：落库、转发 Python 事件、`complete`、停止
- [x] `system/capabilities` 等前端启动时调用的接口返回最小结构

### 3.2 Python AI

- [x] 文档解析：PDF、DOCX、DOC（textutil/LibreOffice 转换）、XLSX/XLS、PPTX、HTML、EPUB、CSV、JSON、TXT、MD 转 Markdown（markitdown，后续可换回 WeKnora docreader）；PNG、JPG、GIF、WEBP 用本机文字识别读出图中文字
- [x] 按知识库 `chunking_config` 切块（标题 / 段落 / 句子边界优先，含中文标点）
- [x] Embedding 网关：Ollama 与 OpenAI 兼容两类
- [x] Qdrant：建 collection、写入 dense + BM25（服务端推理，multilingual 分词）、按文档/知识库删除
- [x] 混合检索：两路召回 + RRF；`/internal/v1/rag/search`
- [x] RAG 生成：拼上下文与历史，流式输出；`/internal/v1/rag/chat/stream`
- [x] Worker 处理 `knowledge:delete`、`kb:delete`
- [x] 不再接入 Ollama `source=local`。对话用外部 OpenAI 兼容模型（MiniMax）测试；文档向量仍用本机 llama.cpp 的 `bge-m3`

### 3.3 联调与验收

- [x] WeKnora 前端拷贝到 `frontend/`，dev 模式默认代理到 `http://localhost:8088`
- [x] 浏览器验收（2026-10-29）：登录 → 知识库列表 → 文档列表显示“已完成” → @知识库提问 → 流式回答 → 历史中显示检索时间线与 8 条引用
- [x] 内置智能体“快速问答 / 智能推理”（`/api/v1/agents`），默认绑定租户的对话模型；知识库返回 `storage_provider_config.provider=local`

### 3.4 M1 遗留（并入 M2）

- 浏览器自动化无法操作文件选择框，界面上传未自动验收（接口上传已验收）
- 本地模型走 llama.cpp CPU 推理，单次回答约 30 秒；换远程模型即可提速

## 4. M2 — 检索质量与问答体验

- [x] 实时流：`query_understand`、`knowledge_search` 的 tool_call/tool_result，回答过程中显示检索时间线与引用
- [x] 会话标题：首问写入后立即发 `session_title`，侧栏不用刷新
- [x] 查询改写：有对话历史时，先把问题改写成可独立检索的问句
- [x] Rerank：召回分、关键词重合、原文命中按 0.6/0.3/0.1 融合，再用 MMR 去重。没有独立 Rerank 模型时走这套打分
- [x] 停止（已有）与 `GET /sessions/continue-stream/{session_id}`：生成过程中断线可以接着收同一条流
- [x] 分块查看、编辑、启停、版本历史与回退；改完会重新写入 Qdrant
- [x] 检索：`POST /knowledge-search` 给命令面板，`GET /knowledge/search` 给 @ 提及的文件搜索
- [x] 切块：`strategy=heading` 按标题成段；`enable_parent_child` 写入父块与子块，检索时同一父块的子块合并，正文回扩成父块。父块不进向量库，分块列表也不展示
- [x] 续传日志写入 Redis（`funkb:sse:{message_id}`，2 小时）。本进程优先用内存；进程重启后从 Redis 接着读，Redis 里也没有时回放已落库正文
- [x] 会话标题：先用问题前 30 字让侧栏立刻出现，同时让对话模型生成不超过 16 字的标题，生成完成后替换并再发一次 `session_title`。模型失败时保留截断标题
- [x] 消息：删除单条、清空会话、回滚到某条消息（用户消息含自身，助手消息保留自身）、从某条消息分叉新会话
- [x] 标签与文件夹：标签增删改、文档打标签、按文件夹移动与重命名；文档列表可按标签和文件夹过滤

## 5. M3 — Agent（AgentScope 2.0）

- [x] 智能体配置：内置快速问答 / 智能推理，自定义智能体可创建、修改、复制、删除
- [x] `POST /agent-chat/{session_id}`：快速问答沿用知识库检索流；智能推理先决定是否 `knowledge_search` / `read_document`，再流式回答。事件含 `thinking`、`tool_call`、`tool_result`、`references`、`answer`
- [x] 网页搜索：租户可添加 DuckDuckGo；智能推理打开网页搜索后，时间线出现 `web_search`，回答同时使用网页摘要
- [x] MCP：工具箱有内置「本地工具」（当前时间、两数相加）。智能推理里 @ 它之后，时间线出现 `call_mcp_tool`。相加会先停住，等输入框上方的确认
- [x] AgentScope 2.0：智能推理改走 `reply_stream`。知识库检索、读文档、网页搜索和本地工具都由它调用。问时间会看到工具和当前时间；两数相加仍先停在确认卡上，通过后再回答

详见 [../architecture/agent-framework.md](../architecture/agent-framework.md)。

## 6. M4 — 富化、FAQ、Wiki 与渠道

- [x] 文档摘要与辅助召回问题：文档抽屉可以生成摘要；分块可以重新生成辅助召回问题。上传图片后，画廊会显示图片、OCR 文字和描述
- [x] Wiki 页面生成与浏览：对已解析文档生成摘要页和知识库概览，知识库的 Wiki 页可以打开阅读
- [x] FAQ 知识库：可新建问答库并填写标准问、相似问、反例和答案。检索只按问题匹配，反例问题不会命中。批量导入支持追加 CSV，导入后新问答出现在列表里
- [x] Embed 渠道：可创建嵌入页。访客不登录就能打开页面，并基于绑定的知识库提问。IM 渠道可以新建 Mattermost Webhook，回调地址收到消息后按绑定知识库回答
- [x] MCP Server（retrieve / ask）：设置里的 MCP Server 可以发布端点。客户端用端点令牌调用 `search_knowledge` 检索，调用 `ask` 得到带引用的回答。写入类工具会拒绝执行

## 7. M5 — 平台完备与硬化

- [x] 组织与知识库共享：可以创建组织。把知识库共享到组织后，知识库列表切到该组织能看到这条知识库，组织卡片上的数量也会增加。需要审批时，申请会出现在「加入申请」里，通过后对方空间成为成员。智能体也可以共享到组织，并在组织设置里看到
- [x] RSS 数据源：知识库设置里可以添加 RSS / Atom 订阅。测试连接后勾选文章并同步，文章会作为文档进入该知识库。打开同步删除后，订阅里消失的文章会从文档列表移除，并按同步周期自动再跑。设置里可以打开长期记忆，手动记下偏好，之后的回答会带上这些记忆。写成自动并选好提炼模型后，对话结束会抽出待确认记忆。自定义智能体默认可以使用全部 MCP 服务，MCP 密钥加密保存。打开按含义匹配并选好记忆向量模型后，换一种说法提问也能召回原来的事实。回答引用过的文档会出现在「常用资料」，并在之后的检索里靠前。嵌入页可以读取渠道知识库里的图片和文件。飞书等其他连接器和评估任务还没有
- [x] 队列面板、死信管理、审计：系统管理员在设置里打开任务队列，能看到排队、执行中、重试和最终失败。打开失败任务可以看到原因，并一次性清除。清除会记入系统审计；知识库的活动记录能看到数据源同步
- [x] 安全：嵌入页按访客 IP 执行每分钟请求上限，超出后页面显示「提问太频繁，请稍后再试」。RSS 订阅会拒绝内网和云元数据地址，本机 `127.0.0.1` 仍可订阅。模型密钥和订阅请求头在库里加密保存
- [x] 性能基线、Docker 镜像与 Helm、WeKnora 数据迁移指南：本机测过健康检查、知识库列表和混合检索。`funkb-platform:0.1.0` 与 `funkb-ai:0.1.0` 已在本机构建。Helm Chart 能渲染出平台、AI、worker、前端和三件基础设施。迁移脚本默认只统计，向量需要重新解析

## 8. 风险与缓解

| 风险 | 缓解 |
| --- | --- |
| 前端依赖的接口比预期多 | 先按 M1 链路逐页联调，缺什么补什么，非核心接口返回空结构 |
| AgentScope 2.x 接口变动 | 锁版本；事件适配层隔离 |
| 自研队列可靠性 | 对标 Asynq：重试、死信、卡死恢复，M5 补齐 |
| Qdrant 与 PostgreSQL 正文不一致 | 删除走任务补偿；回答前回表 |

## 9. 相关文档

- [../architecture/overview.md](../architecture/overview.md)
- [../architecture/modules.md](../architecture/modules.md)
- [../contracts/m1-internal.md](../contracts/m1-internal.md)
- [../infrastructure/deployment.md](../infrastructure/deployment.md)
