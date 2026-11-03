# WeKnora 前端依赖的 HTTP 接口（M1 最小集）

来源：对 `WeKnora/frontend` 与 `WeKnora/internal/handler` 的梳理。funKB Java 平台按此实现，即可复用 WeKnora 前端。

## 0. 通用约定

- 开发时 vite 把 `/api` 代理到 `VITE_DEV_PROXY_TARGET`（funKB 用 `http://localhost:8088`）。
- 成功：`{ "success": true, "data": ... }`；分页再加 `total`、`page`、`page_size`。
- 错误：前端读 `error.message`；HTTP 401 时用 refresh token 刷新后重试。
- 已登录请求头：`Authorization: Bearer <token>`、`Accept-Language`、`X-Request-ID`；选择过空间时带 `X-Tenant-ID`。
- 时间字段用 ISO8601；JSON 字段 snake_case。

## 1. 启动与路由守卫

- 有 token 时调 `GET /api/v1/auth/me`；失败回登录页。无全局“系统初始化”接口。
- `/auth/me` 返回的 `tenant` 为空时前端跳空间创建页（`POST /api/v1/tenants`）。
- 进入平台页时 best-effort 调 `GET /api/v1/system/capabilities`，失败不阻塞。

## 2. 认证

| 方法 | 路径 | 请求 | 响应 |
| --- | --- | --- | --- |
| GET | `/api/v1/auth/config` | — | `{success, registration_mode:"self_serve", complex_password_enabled:false}` |
| POST | `/api/v1/auth/register` | `{username, email, password}` | 201，`{success, message, user, tenant}`（无 data 包装） |
| POST | `/api/v1/auth/login` | `{email, password}` | `{success, user, active_tenant, memberships:[{tenant_id, tenant_name, role}], token, refresh_token}` |
| GET | `/api/v1/auth/me` | — | `{success, data:{user, tenant, memberships, capabilities:{can_create_tenant, auto_accept_invitation}}}` |
| POST | `/api/v1/auth/refresh` | `{refreshToken}` | `{success, access_token, refresh_token}` |
| POST | `/api/v1/auth/logout` | `{}` | `{success:true}` |
| POST | `/api/v1/tenants` | `{name, description?}` | `{success, data:{id, name, ...}}` |

`user`：`id, username, email, tenant_id, is_active, can_access_all_tenants, is_system_admin, created_at, updated_at`。
`tenant`：`id, name, owner_id, created_at, updated_at`。

## 3. 知识库

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| GET | `/api/v1/knowledge-bases` | `data[]` |
| POST | `/api/v1/knowledge-bases` | body：`name, description, type, summary_model_id, embedding_model_id, chunking_config` |
| GET | `/api/v1/knowledge-bases/:id` | 详情 |
| PUT | `/api/v1/knowledge-bases/:id` | 更新名称、描述、`config.*` |
| DELETE | `/api/v1/knowledge-bases/:id` | `{success:true}` |

知识库对象最小字段：`id, name, description, type, summary_model_id, embedding_model_id, indexing_strategy{vector_enabled, keyword_enabled, wiki_enabled, graph_enabled}, chunking_config, knowledge_count, chunk_count, processing_count, is_processing, is_pinned, creator_id, creator_name, tenant_id, created_at, updated_at`。

前端判定“已初始化”：`summary_model_id` 非空，且开启向量或关键词索引时 `embedding_model_id` 非空。未初始化的知识库点击会打开设置向导。

`type=faq` 的知识库打开问答管理页。条目接口在 `/api/v1/knowledge-bases/:id/faq`：列表 `GET /entries` 的 `data` 是 `{data, total}`；新建 `POST /entry`；更新 `PUT /entries/:entryId`；删除 `DELETE /entries`，body `{ids}`；检索 `POST /search`，body `{query_text, vector_threshold, match_count}`，`data` 直接是条目数组。批量导入是 `POST /entries`，body `{entries, mode}`，`mode` 为 `append` 或 `replace`，响应 `data.task_id`。进度写在 Redis，`GET /api/v1/faq/import/progress/:taskId` 在平台重启后仍能查到，完成后 `status` 为 `completed`。向量和关键词只索引标准问和相似问。反例问相似度更高时，这条问答不会返回。

嵌入页管理接口在 `/api/v1/embed-channels` 和 `/api/v1/agents/:agentId/embed-channels`，需要登录。访客页打开 `/embed/:channelId#token=`，用 `Authorization: Embed {token}` 调 `/api/v1/embed/:channelId/` 下的 `exchange`、`config`、`sessions` 和 `knowledge-chat/:sessionId`。这些访客接口按渠道的 `rate_limit_per_minute` 和来源 IP 计数，超出后返回 HTTP 429，`error.message` 是「提问太频繁，请稍后再试」。问答走快速问答，只检索渠道上绑定的知识库。引用里的 `local://` 图片由 `GET /api/v1/embed/:channelId/files?file_path=` 读取，同样使用 Embed 凭证，但这次读取不计入每分钟提问次数。文件必须属于该渠道绑定的知识库，其他空间或其他库的路径会拒绝。

IM 渠道：列表 `GET /api/v1/im-channels`，创建 `POST /api/v1/agents/:agentId/im-channels`。Mattermost 使用 Webhook，回调是免登录的 `POST /api/v1/im/callback/:id`。请求里的 `token` 要和渠道凭证 `outgoing_token` 一致，`text` 是问题。响应是 Mattermost 要的 `{"text":"..."}`，内容来自渠道绑定的知识库。

文档摘要：`POST /api/v1/knowledge/:id/regenerate-summary` 同步返回 `{summary_status, description}`；`PUT /api/v1/knowledge/:id` 的 body `{description}` 用于手改摘要。辅助召回问题存在分块 `metadata.generated_questions`，`POST /api/v1/chunks/by-id/:chunkId/questions/regenerate` 的 `data` 直接是问题数组，每项带 `id`、`question` 和与分块一致的 `content_revision`。

图片画廊：`GET /api/v1/knowledge-bases/:id/gallery-config` 返回可搜索、可排序的属性。`GET /api/v1/knowledge-bases/:id/images` 的 `data` 是图片数组，另有 `total`、`page`、`page_size`。上传 PNG、JPG、GIF 或 WEBP 后，入库会识别图中文字；卡片上的 `caption` 由识别结果写成一句描述，`ocr_text` 是原文。图片地址是 `local://`，页面通过 `GET /api/v1/knowledge-bases/:id/files?file_path=` 读取。

长期记忆：空间配置是 `GET/PUT /api/v1/tenants/kv/memory-config`。个人开关是 `GET/PUT /api/v1/memory/settings`，`data.effective` 为真时才能新增。条目在 `/api/v1/memory/items`，列表的 `data` 是数组，`total` 在顶层。对话里以「请记住」开头的句子会记成一条生效记忆。空间写成自动并选了提炼模型后，回答结束会等一段延迟，再用该模型抽出待确认记忆；两次提炼之间有最短间隔。短句「我喜欢 / 我是 / 我叫」仍会直接进入待确认。自定义智能体未指定 MCP 范围时，默认使用全部已启用的 MCP 服务。MCP 服务的密钥和鉴权请求头会加密保存，接口只返回是否已配置。stdio 传输只能由空间管理员保存，命令限于 uvx、npx 或 python3，python3 只能运行一个 .py 脚本，不能带 -c 这类执行代码的参数。测试连接和对话里调用工具都会拉起这个进程。OAuth 没填 Client ID 时，会按授权服务器的注册地址动态注册并记住客户端；填了就直接用。授权完成后按用户保存令牌，并回到发起授权的前端地址。助手消息会保存工具步骤，重新打开对话时时间线还在。回答时，资料和偏好会放进系统提示，和当前问题有关的事实也会放进去。空间打开按含义匹配并选了记忆向量模型后，换一种说法提问也能召回原来的事实；向量服务超时时退回字面匹配。回答引用过的文档会记入「常用资料」，再次提问时这些文档会在检索里靠前。

组织：`GET /api/v1/organizations` 返回当前空间加入的组织，`data.resource_counts` 里有各组织的知识库和智能体数量。创建是 `POST /api/v1/organizations`。需要审批时，`POST /api/v1/organizations/join-request`（邀请码）或 `POST /api/v1/organizations/join-by-id` 会生成待审核申请，而不是直接加入。管理员用 `GET /api/v1/organizations/:id/join-requests` 查看，`PUT /api/v1/organizations/:id/join-requests/:requestId/review`，body `{approved, role}` 通过或拒绝。把知识库共享给组织用 `POST /api/v1/knowledge-bases/:id/shares`，智能体用 `POST /api/v1/agents/:id/shares`，body 都是 `{organization_id, permission}`。选中某个组织时，`GET /api/v1/organizations/:id/shared-knowledge-bases` 和 `GET /api/v1/organizations/:id/shared-agents` 返回共享内容，自己共享出去的条目标 `is_mine: true`。

数据源：目前只支持 `type=rss`。创建是 `POST /api/v1/datasource`，订阅地址放在 `config.settings.feed_urls`。测试连接是 `POST /api/v1/datasource/validate-credentials`，把 `feed_urls` 放进 `credentials`。指向内网、链路本地或云元数据主机的地址会被拒绝，`error.message` 是「订阅地址不允许访问内网或元数据主机」；`127.0.0.1` 和 `localhost` 仍允许。自定义请求头存在 `credentials.auth_headers`，入库前加密，读取接口不返回原文。`GET /datasource/:id/resources` 返回文章列表。`POST /datasource/:id/sync` 把勾选的文章写成 Markdown 并入库；没勾选时同步订阅里的全部文章。`sync_deletions` 为真时，订阅里已经不存在的文章会从知识库删除。`sync_schedule` 使用六段 cron，平台按其中的小时间隔自动同步。同步会写一条知识库活动记录。模型 `parameters.api_key` 同样加密保存，管理接口读回明文。

队列与审计：系统管理员打开设置里的任务队列，`GET /api/v1/system/admin/runtime/queues` 直接返回队列快照（没有 `data` 包装）。待处理在 `funkb:q:{queue}`，重试在 `funkb:q:{queue}:retry`，执行中在哈希 `funkb:q:{queue}:active`，最终失败在 `funkb:dlq:{queue}`。`DELETE /system/admin/runtime/queues/:queue/archived` 只清掉该队列的失败记录，并写一条 `system.queue_archived_purged`。系统审计是 `GET /api/v1/system/admin/audit-log`；知识库活动记录是 `GET /api/v1/knowledge-bases/:id/activity`。最早注册的用户是系统管理员，`/auth/me` 的 `user.is_system_admin` 为 true。

MCP Server：管理接口在 `/api/v1/mcp-endpoints`。创建和轮换令牌时，响应里的 `token` 只出现一次。客户端连接 `POST /mcp/:endpointId`，请求头 `Authorization: Bearer {token}`，按 JSON-RPC 调用 `initialize`、`tools/list` 和 `tools/call`。默认可检索、阅读、问答和查 Wiki；`search_knowledge` 返回相关片段，`ask` 返回答案、`session_id` 和引用。端点设置了 `default_agent_id` 且该智能体属于当前空间时，`ask` 改用智能体的知识库范围和模型；模式是智能推理时走 Agent 流，知识库范围仍不会超出端点自己勾选的库。未勾选的工具返回 JSON-RPC `-32602`。超过 `rate_limit_per_minute` 时，`tools/call` 返回 HTTP 429，错误信息是「调用过于频繁」，不会把限流包进工具结果。

## 4. 文档

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| GET | `/api/v1/knowledge-bases/:kbId/knowledge?page=&page_size=&keyword=&parse_status=` | 分页 |
| POST | `/api/v1/knowledge-bases/:kbId/knowledge/file` | multipart：`file`，可选 `fileName`、`tag_ids`、`process_config` |
| GET | `/api/v1/knowledge/batch?ids=..&ids=..&kb_id=..` | 轮询状态 |
| GET | `/api/v1/knowledge/:id` | 详情 |
| GET | `/api/v1/knowledge/:id/preview` | 原文件字节，供文档抽屉预览 |
| GET | `/api/v1/knowledge/:id/spans` | 解析轨迹；当前返回空对象 |
| DELETE | `/api/v1/knowledge/:id` | 删除 |
| GET | `/api/v1/chunks/:knowledgeId?page=&page_size=` | 分块列表，含 `content_revision` |
| PUT | `/api/v1/chunks/:knowledgeId/:chunkId` | `{content, is_enabled, expected_revision}`，版本不符返回 409 |
| GET | `/api/v1/chunks/:knowledgeId/:chunkId/revisions` | 编辑前的版本 |
| POST | `/api/v1/chunks/:knowledgeId/:chunkId/revert` | `{revision, expected_revision}` |
| GET | `/api/v1/knowledge/search?keyword=&offset=&limit=` | @ 提及的文件搜索 |
| POST | `/api/v1/knowledge-search` | `{query, knowledge_base_ids}`，命令面板检索 |
| GET | `/api/v1/knowledge-bases/:kbId/knowledge/folders` | 文件夹树 |
| PUT | `/api/v1/knowledge-bases/:kbId/knowledge/folders` | `{from, to}` 重命名文件夹 |
| POST | `/api/v1/knowledge/folder` | `{kb_id, knowledge_ids, folder_path}` 移动文档 |
| GET / POST | `/api/v1/knowledge-bases/:kbId/tags` | 标签分页在 `data.data`，创建体 `{name, color?}` |
| PUT / DELETE | `/api/v1/knowledge-bases/:kbId/tags/:id` | 删除用数字 `seq_id`，`?force=true` 可删仍在使用的标签 |
| PUT | `/api/v1/knowledge/tags` | `{updates:{knowledgeId:[tagId]}}` 替换文档标签 |
| POST | `/api/v1/knowledge/:id/reparse` | 按当前切块配置重新入库 |

文档对象最小字段：`id, knowledge_base_id, file_name, title, type, file_type, file_size, parse_status, enable_status, summary_status, error_message, folder_path, source, channel, created_at, updated_at`。`parse_status`：`pending/processing/finalizing/completed/failed/cancelled/draft`。

## 5. 模型

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| GET | `/api/v1/models` | `data[]`：`id, name, type, source, description, parameters, is_default, status` |
| POST | `/api/v1/models` | `name, type, source, description, parameters` |
| GET / PUT / DELETE | `/api/v1/models/:id` | |
| GET | `/api/v1/models/providers?model_type=` | 厂商下拉 |

`type`：`KnowledgeQA / Embedding / Rerank / VLLM / ASR`。文档知识库需要租户至少有一个 KnowledgeQA 和一个 Embedding 模型。

## 6. 会话与问答

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| POST | `/api/v1/sessions` | 201，`data.id` |
| GET | `/api/v1/sessions?page=&page_size=` | 分页，`id, title, created_at, updated_at` |
| GET / PUT / DELETE | `/api/v1/sessions/:id` | |
| GET | `/api/v1/messages/:session_id/load?limit=&before_time=` | `data[]`：`id, session_id, request_id, role, content, is_completed, knowledge_references, created_at` |
| POST | `/api/v1/knowledge-chat/:session_id` | SSE，body：`query, knowledge_base_ids, agent_enabled:false, channel` |
| POST | `/api/v1/sessions/:session_id/stop` | body：`{message_id}` |
| GET | `/api/v1/sessions/continue-stream/:session_id?message_id=` | 接着收未完成回答的 SSE，日志在 Redis |
| POST / DELETE | `/api/v1/sessions/:id/pin` | 置顶 |
| DELETE | `/api/v1/sessions/:id/messages` | 清空消息 |
| DELETE | `/api/v1/messages/:session_id/:id` | 删除一条消息 |
| POST | `/api/v1/sessions/:id/rewind` | `{message_id}`，返回 `{deleted_messages, workspace_reset:false}` |
| POST | `/api/v1/sessions/:id/fork` | `{message_id, title?}`，返回 `{session_id}` |
| POST | `/api/v1/sessions/:id/generate_title` | 用模型重写标题，`data` 为标题字符串 |

SSE 每条 `data` 为 JSON：`id, response_type, content, done, knowledge_references, session_id, assistant_message_id, data`。
需支持的 `response_type`：`session_title`、`thinking`、`tool_call`、`tool_result`、`references`、`answer`、`complete`、`stop`、`error`；`heartbeat` 前端忽略。

引用项最小字段：`id, content, knowledge_id, knowledge_base_id, knowledge_title, knowledge_filename, chunk_type`。

## 7. 最小联调顺序

注册 → 登录 → `/auth/me` → 创建 KnowledgeQA 与 Embedding 模型 → 创建知识库（带两个模型 id）→ 上传 → `knowledge/batch` 轮询到 `completed` → 建会话 → `knowledge-chat` 流式问答 → 加载历史。

## 8. 智能体

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| GET | `/api/v1/agents` | `data[]` 含内置快速问答、智能推理，以及本租户自定义智能体；另有 `disabled_own_agent_ids` |
| GET | `/api/v1/agents/placeholders`、`/type-presets`、`/tools` | 编辑器下拉 |
| POST / PUT / DELETE | `/api/v1/agents`、`/api/v1/agents/:id` | 内置智能体不能改、不能删 |
| POST | `/api/v1/agents/:id/copy` | 名称加「 副本」 |
| POST | `/api/v1/agent-chat/:session_id` | body：`query, agent_id, agent_enabled, knowledge_base_ids, knowledge_ids`。`builtin-quick-answer` 走知识库检索流；`builtin-smart-reasoning` 与自定义智能推理先检索再回答 |

智能推理由 AgentScope 2.0 的 `reply_stream` 选择并调用工具，事件仍是 `thinking`、`tool_call`、`tool_result`、`references`、`answer`。挂了知识库时可以 `knowledge_search` / `read_document`；请求里 `web_search_enabled: true` 时可以 `web_search`。请求里带了 `mcp_service_ids` 时，已挂上的 MCP 工具会放进同一轮。问当前时间或两数相加时，这一轮不带更早的回答，避免小模型直接复述。相加会先发 `tool_approval_required` 和 `run_suspended`，用户 `POST /api/v1/agent/tool-approvals/:id` 后再用 `resume_pending_id` 接上同一条回答。确认记录还在内存里时，继续跑的是刚才停下的那个 AgentScope Agent。

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| GET | `/api/v1/web-search-providers` | 本租户搜索引擎，不回传 `api_key` |
| GET | `/api/v1/web-search-providers/types` | 目前只有 `duckduckgo` |
| POST / PUT / DELETE | `/api/v1/web-search-providers` | 创建时若没有默认引擎，新引擎成为默认 |
| POST | `/api/v1/web-search-providers/:id/test` | 用查询 `funKB` 试一次 |
| GET | `/api/v1/mcp-services` | 含内置 `builtin-mcp-tools`（本地工具）和本租户登记的服务 |
| POST | `/api/v1/mcp-services/:id/metadata/refresh` | 连接服务并缓存工具目录 |
| GET / PUT | `/api/v1/mcp-services/:id/tool-approvals` | 工具是否启用、是否要确认。内置 `add_numbers` 默认要确认 |
| POST | `/api/v1/agent/tool-approvals/:pending_id` | body：`decision=approve\|reject`，返回 `{resumed:true}` |
