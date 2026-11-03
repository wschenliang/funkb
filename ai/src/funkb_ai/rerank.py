"""综合打分与 MMR。没有独立 Rerank 模型时，用召回分、关键词重合和原文命中按 0.6/0.3/0.1 融合。"""

import re

_WORD = re.compile(r"[a-z0-9]+", re.IGNORECASE)
_CJK = re.compile(r"[\u4e00-\u9fff]")


def rerank(query: str, hits: list[dict], top_k: int) -> list[dict]:
    if not hits or top_k <= 0:
        return []
    query = (query or "").strip()
    q_tokens = _tokens(query)
    max_recall = max((float(hit.get("score") or 0) for hit in hits), default=0) or 1.0
    ranked: list[tuple[float, set[str], dict]] = []
    for hit in hits:
        content = hit.get("content") or ""
        # FAQ 用问题部分打分，避免答案里的词抢走不相关的问题。
        matched = _faq_question(content) if hit.get("chunk_type") == "faq" else content
        doc_tokens = _tokens(matched)
        recall = float(hit.get("score") or 0) / max_recall
        lexical = len(q_tokens & doc_tokens) / len(q_tokens) if q_tokens else 0.0
        exact = 1.0 if query and query in matched else 0.0
        score = 0.6 * recall + 0.3 * lexical + 0.1 * exact
        ranked.append((score, doc_tokens, hit))
    selected = _mmr(ranked, top_k)
    results = []
    for score, hit in selected:
        updated = dict(hit)
        updated["score"] = round(score, 6)
        updated["match_type"] = "rerank"
        results.append(updated)
    return results


def _faq_question(content: str) -> str:
    head, sep, _answer = content.partition("\n答案：")
    return head if sep and head.strip() else content


def _tokens(text: str) -> set[str]:
    tokens = {word.lower() for word in _WORD.findall(text)}
    chars = _CJK.findall(text)
    tokens.update(chars[i] + chars[i + 1] for i in range(len(chars) - 1))
    tokens.update(chars)
    return tokens


def _mmr(ranked: list[tuple[float, set[str], dict]], top_k: int, diversity: float = 0.3) -> list[tuple[float, dict]]:
    pool = list(ranked)
    chosen: list[tuple[float, set[str], dict]] = []
    while pool and len(chosen) < top_k:
        best_index = 0
        best_value = float("-inf")
        for index, (score, tokens, _hit) in enumerate(pool):
            overlap = 0.0
            if chosen:
                overlap = max(_jaccard(tokens, other) for _score, other, _item in chosen)
            value = (1 - diversity) * score - diversity * overlap
            if value > best_value:
                best_value = value
                best_index = index
        chosen.append(pool.pop(best_index))
    return [(score, hit) for score, _tokens, hit in chosen]


def _jaccard(left: set[str], right: set[str]) -> float:
    if not left or not right:
        return 0.0
    union = len(left | right)
    return len(left & right) / union if union else 0.0
