# 性能基线

## 修订记录

| 日期 | 说明 |
| --- | --- |
| 2026-11-03 | 本机第一次测量。数字来自当时已经在跑的平台和 AI，不是容器，也不是生产容量 |

测量脚本是 `deploy/scripts/perf_baseline.py`。它统计平台健康检查、AI 健康检查、知识库列表，以及一次混合检索。检索走 `/internal/v1/rag/search`，会调用该知识库的 embedding 模型。

2026-11-03 在本机测的是租户 `10001`、知识库 `e79c0ab9-080c-484b-bf1b-e8413637b927`，问题是「RSS 订阅如何进入文档列表」。对话模型没有参与，所以这里没有首 token 时间。

| 项目 | 次数 | 最小 | 中位 | 最大 | 结果 |
| --- | --- | --- | --- | --- | --- |
| `GET /api/v1/health` | 5 | 0.3 ms | 0.4 ms | 6.3 ms | 401，服务在听 |
| `GET /internal/health` | 5 | 8.5 ms | 10.8 ms | 120.1 ms | 200，Redis 和 Qdrant 都是 up |
| `GET /api/v1/knowledge-bases` | 5 | 3.4 ms | 3.9 ms | 6.4 ms | 200 |
| 混合检索 | 3 | 104.4 ms | 110.4 ms | 1214.3 ms | 200。第一次要加载 embedding，后面两次大约 110 ms |

重复测量：

```text
cd ai
FUNKB_EMAIL=账号 FUNKB_PASSWORD=密码 PYTHONPATH=src .venv/bin/python ../deploy/scripts/perf_baseline.py
```

脚本只打印状态码和毫秒，不打印令牌。换知识库时设置 `FUNKB_TENANT_ID` 和 `FUNKB_KB_ID`。
