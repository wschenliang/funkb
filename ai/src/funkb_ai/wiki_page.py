"""把一篇文档收成一页 Wiki：先写一句摘要，再写正文。模型失败时用原文开头顶上。"""

from funkb_ai import rag
from funkb_ai.models_gateway import chat_complete

PROMPT = """你在整理知识库 Wiki。只根据给出的原文写，不要编造原文里没有的事实。
第一行是不超过 40 字的摘要。
空一行之后，用简体中文写 Markdown 正文，保留关键事实，控制在 400 字以内。"""


def write_page(tenant_id: int, chat_model_id: str | None, title: str, text: str) -> dict:
    source = (text or "").strip()[:2500]
    fallback = _extractive(title, source)
    if not source:
        return fallback
    try:
        model = rag.resolve_chat_model(tenant_id, chat_model_id, [])
        raw = chat_complete(
            model,
            [
                {"role": "system", "content": PROMPT},
                {"role": "user", "content": f"标题：{title}\n\n原文：\n{source}"},
            ],
            temperature=0.2,
            max_tokens=480,
        )
    except Exception:
        return fallback
    summary, body = _split(raw)
    if not body:
        return fallback
    return {"summary": summary or fallback["summary"], "content": body}


def _split(raw: str) -> tuple[str, str]:
    lines = [line.strip() for line in (raw or "").splitlines()]
    summary = ""
    rest: list[str] = []
    for line in lines:
        if not summary and line:
            summary = line.lstrip("#").strip()
            continue
        if summary and not rest and not line:
            continue
        if summary:
            rest.append(line)
    return summary[:80], "\n".join(rest).strip()


def _extractive(title: str, source: str) -> dict:
    compact = " ".join(source.split())
    summary = compact[:80] or title
    body = f"# {title}\n\n{source[:1200]}".strip()
    return {"summary": summary, "content": body}
