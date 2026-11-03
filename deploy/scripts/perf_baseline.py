#!/usr/bin/env python3
"""测量本机 funKB 的接口和检索耗时。

不打印令牌。检索会调用当前知识库的 embedding 模型，CPU 模型会比较慢。

    PYTHONPATH=src .venv/bin/python ../deploy/scripts/perf_baseline.py
"""

from __future__ import annotations

import json
import os
import statistics
import time
import urllib.error
import urllib.request

PLATFORM = os.getenv("FUNKB_PLATFORM_URL", "http://127.0.0.1:8088")
AI = os.getenv("FUNKB_AI_URL", "http://127.0.0.1:8090")
EMAIL = os.getenv("FUNKB_EMAIL", "")
PASSWORD = os.getenv("FUNKB_PASSWORD", "")
TENANT_ID = int(os.getenv("FUNKB_TENANT_ID", "10001"))
KB_ID = os.getenv("FUNKB_KB_ID", "e79c0ab9-080c-484b-bf1b-e8413637b927")
QUERY = os.getenv("FUNKB_PERF_QUERY", "RSS 订阅如何进入文档列表")


def request(method: str, url: str, body: dict | None = None, headers: dict | None = None) -> tuple[int, bytes]:
    data = None if body is None else json.dumps(body).encode()
    req = urllib.request.Request(url, data=data, method=method)
    for key, value in (headers or {}).items():
        req.add_header(key, value)
    if body is not None:
        req.add_header("Content-Type", "application/json")
    try:
        with urllib.request.urlopen(req, timeout=120) as response:
            return response.status, response.read()
    except urllib.error.HTTPError as exc:
        return exc.code, exc.read()


def sample(fn, rounds: int = 5) -> dict:
    values = []
    last_status = None
    last_error = ""
    for _ in range(rounds):
        started = time.perf_counter()
        try:
            last_status = fn()
            last_error = ""
        except Exception as exc:  # 单次失败仍记入耗时，方便看出超时。
            last_status = 0
            last_error = str(exc)
        values.append(round((time.perf_counter() - started) * 1000, 1))
    ordered = sorted(values)
    return {
        "rounds": rounds,
        "status": last_status,
        "error": last_error,
        "min_ms": ordered[0],
        "p50_ms": ordered[len(ordered) // 2],
        "max_ms": ordered[-1],
        "mean_ms": round(statistics.fmean(values), 1),
    }


def main() -> None:
    report = {
        "platform_health": sample(lambda: request("GET", f"{PLATFORM}/api/v1/health")[0]),
        "ai_health": sample(lambda: request("GET", f"{AI}/internal/health")[0]),
    }
    if EMAIL and PASSWORD:
        status, raw = request("POST", f"{PLATFORM}/api/v1/auth/login", {"email": EMAIL, "password": PASSWORD})
        token = ""
        if status == 200:
            payload = json.loads(raw)
            token = ((payload.get("data") or {}).get("token")) or payload.get("token") or ""
            if not token and isinstance(payload.get("data"), dict):
                token = payload["data"].get("access_token") or ""
        report["login"] = {"status": status, "ok": bool(token)}
        if token:
            auth = {"Authorization": f"Bearer {token}"}
            report["knowledge_bases"] = sample(
                lambda: request("GET", f"{PLATFORM}/api/v1/knowledge-bases", headers=auth)[0]
            )
    report["hybrid_search"] = sample(
        lambda: request(
            "POST",
            f"{AI}/internal/v1/rag/search",
            {"tenant_id": TENANT_ID, "knowledge_base_ids": [KB_ID], "query": QUERY, "top_k": 5},
        )[0],
        rounds=3,
    )
    print(json.dumps(report, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
