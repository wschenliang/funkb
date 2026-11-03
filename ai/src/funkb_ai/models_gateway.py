"""模型网关：按 `models` 表的一行配置调用 Ollama 或 OpenAI 兼容服务。"""

import json
import logging
from dataclasses import dataclass
from typing import AsyncIterator

import httpx

from funkb_ai.config import settings
from funkb_ai.secrets import reveal

log = logging.getLogger("funkb.models")


class ModelError(RuntimeError):
    pass


@dataclass(frozen=True)
class ModelConfig:
    id: str
    name: str
    type: str
    source: str
    base_url: str
    api_key: str
    dimension: int | None

    @classmethod
    def from_row(cls, row: dict) -> "ModelConfig":
        params = row.get("parameters") or {}
        if isinstance(params, str):
            params = json.loads(params)
        source = (row.get("source") or "local").lower()
        base_url = (params.get("base_url") or "").strip().rstrip("/")
        if source == "local":
            base_url = base_url or settings.ollama_base_url.rstrip("/")
            if base_url.endswith("/v1"):
                base_url = base_url[: -len("/v1")]
        elif not base_url:
            raise ModelError(f"model {row.get('id')} has no base_url")
        dimension = (params.get("embedding_parameters") or {}).get("dimension")
        return cls(
            id=str(row["id"]),
            name=row["name"],
            type=row.get("type") or "",
            source=source,
            base_url=base_url,
            api_key=reveal(params.get("api_key") or ""),
            dimension=int(dimension) if dimension else None,
        )

    def headers(self) -> dict[str, str]:
        headers = {"Content-Type": "application/json"}
        if self.api_key:
            headers["Authorization"] = f"Bearer {self.api_key}"
        return headers


def embed(model: ModelConfig, texts: list[str]) -> list[list[float]]:
    """批量向量化，返回顺序与输入一致。"""
    if not texts:
        return []
    vectors: list[list[float]] = []
    batch = max(1, settings.embed_batch_size)
    with httpx.Client(timeout=settings.http_timeout) as client:
        for start in range(0, len(texts), batch):
            vectors.extend(_embed_batch(client, model, texts[start : start + batch]))
    if model.dimension and vectors and len(vectors[0]) != model.dimension:
        raise ModelError(
            f"embedding dimension mismatch: model says {model.dimension}, got {len(vectors[0])}"
        )
    return vectors


def _embed_batch(client: httpx.Client, model: ModelConfig, texts: list[str]) -> list[list[float]]:
    if model.source == "local":
        resp = client.post(
            f"{model.base_url}/api/embed",
            json={"model": model.name, "input": texts},
            headers=model.headers(),
        )
        _raise_for_status(resp, model)
        vectors = resp.json().get("embeddings") or []
    else:
        resp = client.post(
            f"{model.base_url}/embeddings",
            json={"model": model.name, "input": texts},
            headers=model.headers(),
        )
        _raise_for_status(resp, model)
        data = sorted(resp.json().get("data") or [], key=lambda item: item.get("index", 0))
        vectors = [item["embedding"] for item in data]
    if len(vectors) != len(texts):
        raise ModelError(f"embedding count mismatch: sent {len(texts)}, got {len(vectors)}")
    return vectors


_THINK_OPEN = "<think>"
_THINK_CLOSE = "</think>"


def _tag_suffix(text: str, tag: str) -> int:
    """文本末尾有多少字符可能是标签的开头，需要先留着。"""
    limit = min(len(text), len(tag) - 1)
    for size in range(limit, 0, -1):
        if tag.startswith(text[-size:]):
            return size
    return 0


class ThinkStripper:
    """丢掉 MiniMax 等模型写进正文的 <think> 段。标签可能被拆在多次增量里。"""

    def __init__(self) -> None:
        self._buf = ""
        self._inside = False

    def feed(self, text: str) -> str:
        if not text:
            return ""
        self._buf += text
        visible: list[str] = []
        while self._buf:
            if self._inside:
                end = self._buf.find(_THINK_CLOSE)
                if end < 0:
                    keep = _tag_suffix(self._buf, _THINK_CLOSE)
                    self._buf = self._buf[-keep:] if keep else ""
                    break
                self._buf = self._buf[end + len(_THINK_CLOSE) :]
                self._inside = False
                continue
            start = self._buf.find(_THINK_OPEN)
            if start < 0:
                keep = _tag_suffix(self._buf, _THINK_OPEN)
                visible.append(self._buf[:-keep] if keep else self._buf)
                self._buf = self._buf[-keep:] if keep else ""
                break
            visible.append(self._buf[:start])
            self._buf = self._buf[start + len(_THINK_OPEN) :]
            self._inside = True
        return "".join(visible)

    def finish(self) -> str:
        if self._inside:
            self._buf = ""
            self._inside = False
            return ""
        rest = self._buf
        self._buf = ""
        return rest


def strip_think(text: str) -> str:
    stripper = ThinkStripper()
    return (stripper.feed(text) + stripper.finish()).strip()


def _raise_for_status(resp: httpx.Response, model: ModelConfig) -> None:
    if resp.status_code >= 400:
        raise ModelError(f"model {model.name} HTTP {resp.status_code}: {resp.text[:300]}")


def chat_complete(
    model: ModelConfig,
    messages: list[dict],
    temperature: float = 0.0,
    max_tokens: int = 128,
) -> str:
    """非流式对话，用于查询改写等短调用。"""
    if model.source == "local":
        url = f"{model.base_url}/v1/chat/completions"
    else:
        url = f"{model.base_url}/chat/completions"
    body = {
        "model": model.name,
        "messages": messages,
        "stream": False,
        "temperature": temperature,
        "max_tokens": max_tokens,
    }
    timeout = httpx.Timeout(settings.http_timeout, connect=10)
    with httpx.Client(timeout=timeout) as client:
        resp = client.post(url, json=body, headers=model.headers())
    if resp.status_code >= 400:
        raise ModelError(f"model {model.name} HTTP {resp.status_code}: {resp.text[:300]}")
    payload = resp.json()
    if payload.get("error"):
        raise ModelError(str(payload["error"]))
    choices = payload.get("choices") or []
    if not choices:
        return ""
    return strip_think((choices[0].get("message") or {}).get("content") or "")


async def chat_stream(
    model: ModelConfig,
    messages: list[dict],
    temperature: float = 0.3,
) -> AsyncIterator[str]:
    """OpenAI 兼容的流式对话，逐段产出增量文本。"""
    if model.source == "local":
        url = f"{model.base_url}/v1/chat/completions"
    else:
        url = f"{model.base_url}/chat/completions"
    body = {"model": model.name, "messages": messages, "stream": True, "temperature": temperature}
    timeout = httpx.Timeout(settings.http_timeout, connect=10)
    stripper = ThinkStripper()
    async with httpx.AsyncClient(timeout=timeout) as client:
        async with client.stream("POST", url, json=body, headers=model.headers()) as resp:
            if resp.status_code >= 400:
                text = (await resp.aread()).decode("utf-8", errors="replace")
                raise ModelError(f"model {model.name} HTTP {resp.status_code}: {text[:300]}")
            async for line in resp.aiter_lines():
                line = line.strip()
                if not line.startswith("data:"):
                    continue
                data = line[len("data:") :].strip()
                if data == "[DONE]":
                    break
                try:
                    event = json.loads(data)
                except json.JSONDecodeError:
                    log.warning("skip non-json stream line: %s", data[:200])
                    continue
                if event.get("error"):
                    raise ModelError(str(event["error"]))
                for choice in event.get("choices") or []:
                    content = (choice.get("delta") or {}).get("content")
                    if content:
                        visible = stripper.feed(content)
                        if visible:
                            yield visible
            tail = stripper.finish()
            if tail:
                yield tail
