"""文档摘要和分块推荐问题。模型失败时用原文开头顶上。"""

from funkb_ai import rag
from funkb_ai.models_gateway import chat_complete

SUMMARY_PROMPT = "只根据原文写一句简体中文摘要，不超过 80 字。不要编造原文里没有的事实，不要加标题。"
QUESTION_PROMPT = "根据原文写出 3 个用户可能会问的简体中文问题。每行一个问题，不要编号，不要回答，不要编造。"


def enrich(tenant_id: int, chat_model_id: str | None, title: str, text: str, kind: str) -> dict:
    source = (text or "").strip()[:2500]
    if kind == "questions":
        return {"questions": _questions(tenant_id, chat_model_id, title, source)}
    return {"summary": _summary(tenant_id, chat_model_id, title, source)}


def _summary(tenant_id: int, chat_model_id: str | None, title: str, source: str) -> str:
    fallback = _clip(source or title, 80)
    if not source:
        return fallback
    raw = _ask(tenant_id, chat_model_id, SUMMARY_PROMPT, title, source, 160)
    line = next((line.strip() for line in raw.splitlines() if line.strip()), "")
    return _clip(line, 120) or fallback


def _questions(tenant_id: int, chat_model_id: str | None, title: str, source: str) -> list[str]:
    fallback = [f"{title or '这段内容'}的主要内容是什么？"]
    if not source:
        return fallback
    raw = _ask(tenant_id, chat_model_id, QUESTION_PROMPT, title, source, 240)
    questions = []
    for line in raw.splitlines():
        item = line.strip().lstrip("0123456789.、- ")
        if item and item not in questions:
            questions.append(item[:80])
        if len(questions) >= 3:
            break
    return questions or fallback


def _ask(tenant_id: int, chat_model_id: str | None, prompt: str, title: str, source: str, max_tokens: int) -> str:
    try:
        model = rag.resolve_chat_model(tenant_id, chat_model_id, [])
        return chat_complete(
            model,
            [
                {"role": "system", "content": prompt},
                {"role": "user", "content": f"标题：{title}\n\n原文：\n{source}"},
            ],
            temperature=0.2,
            max_tokens=max_tokens,
        )
    except Exception:
        return ""


def _clip(text: str, limit: int) -> str:
    value = " ".join((text or "").split())
    return value[:limit]
