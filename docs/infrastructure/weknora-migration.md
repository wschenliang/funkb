# 从 WeKnora 迁到 funKB

## 修订记录

| 日期 | 说明 |
| --- | --- |
| 2026-11-03 | 初稿。覆盖业务表，向量需要重新解析 |

funKB 的表由平台启动时的 Flyway 创建。这份说明只搬业务数据，不改 Flyway 版本。脚本在 `deploy/scripts/migrate_weknora.py`。

先让目标库完成迁移（把平台对空库启动一次即可），再执行：

```text
cd ai
PYTHONPATH=src .venv/bin/python ../deploy/scripts/migrate_weknora.py \
  --source postgresql://USER:PASSWORD@127.0.0.1:5432/weknora \
  --target postgresql://funkb:funkb@127.0.0.1:5432/funkb
```

不加 `--apply` 时只打印每一类能读到的行数，不写目标库。确认后再加 `--apply`。脚本按主键跳过已存在的行，可以重复执行。源库连接被设成只读。

## 会搬什么

| WeKnora | funKB | 处理 |
| --- | --- | --- |
| `tenants` | `tenants` | 保留数字 ID。状态不是 `active` / `suspended` 的记为 `active` |
| `users` | `users` | 保留 UUID。密码哈希原样复制，两边都是 bcrypt，原密码可以登录 |
| `tenant_members` | `tenant_members` | `editor` 记为 `contributor`。源库没有这张表时，用每个用户的 `tenant_id` 生成 `owner` |
| `models` | `models` | 只保留 UUID 主键，以及 `KnowledgeQA`、`Embedding`、`Rerank`、`VLLM`、`ASR`。`parameters.api_key` 若是明文，平台下次启动会加密 |
| `knowledge_bases` | `knowledge_bases` | 保留 UUID。类型不是 `document` / `faq` / `wiki` 的记为 `document` |
| `knowledges` | `knowledges` | `unprocessed` 记为 `pending`。原 `source` 放进 `metadata.weknora_source` |
| `chunks` | `chunks` | 补 `content_hash`。同一文档里重复的 `chunk_index` 只留第一条 |
| `sessions` | `sessions` | 保留 UUID。没有 `user_id` 列时留空 |
| `messages` | `messages` | 用会话补上 `tenant_id`。角色不是 `user` / `assistant` / `system` 的跳过 |

不是 UUID 的用户、模型、知识库、文档、分块、会话会被跳过，并计入统计里的第二个数字。

## 不会搬什么

- `embeddings` 以及 ParadeDB / pgvector 里的向量和 BM25。funKB 的检索在 Qdrant。导入后到文档列表对需要检索的文档重新解析，worker 会重新切块并写入向量。
- 对象存储里的原文件。`file_path` 只是字符串。文件还在原来的磁盘或 MinIO 时，要自己拷到 funKB 的 `FUNKB_STORAGE_LOCAL_DIR`，并保持路径一致。
- 组织、共享、数据源、Embed、IM、MCP、Wiki、审计、刷新令牌。这些表结构对不齐，导入后在界面里重新配置。
- 图数据库、长期记忆、技能、沙箱和自动化任务。funKB 还没有对应数据。

## 导入之后

1. 平台使用的 `FUNKB_AUTH_JWT_SECRET` 要在导入后第一次启动前定下来。它决定模型密钥的加密结果。
2. 用原账号登录。最早写入、且当时还没有系统管理员的用户，会在平台启动时被标成系统管理员；已经有系统管理员时不会改。
3. 打开知识库，确认文档还在。需要提问的文档重新解析，直到状态变成已完成。
4. 在检索或对话里确认能命中导入的正文。命中不了时，先看 embedding 模型的地址在新环境里是否还能访问。
