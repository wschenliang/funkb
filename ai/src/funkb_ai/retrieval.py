"""混合检索：按知识库的 embedding 模型分组，各组在对应维度的 collection 里做 dense+BM25 RRF。"""

import logging
from collections import defaultdict

from funkb_ai import db, rerank, vectorstore
from funkb_ai.models_gateway import ModelConfig, embed

log = logging.getLogger("funkb.retrieval")


def search(
    tenant_id: int,
    kb_ids: list[str],
    query: str,
    top_k: int = 8,
    preferred_ids: list[str] | None = None,
    preferred_titles: list[str] | None = None,
) -> list[dict]:
    query = (query or "").strip()
    if not query or not kb_ids:
        return []
    top_k = max(1, min(int(top_k or 8), 50))
    preferred = {item for item in (preferred_ids or []) if item}
    titles = [item.strip() for item in (preferred_titles or []) if isinstance(item, str) and item.strip()]
    sparse_query = f"{query} {' '.join(titles[:5])}".strip() if titles else query

    with db.connect() as conn:
        kbs = db.get_knowledge_bases(conn, tenant_id, kb_ids)
        groups: dict[str, list[str]] = defaultdict(list)
        for kb in kbs:
            if kb.get("embedding_model_id"):
                groups[kb["embedding_model_id"]].append(kb["id"])
            else:
                log.warning("kb %s has no embedding model, skipped", kb["id"])
        model_rows = {model_id: db.get_model(conn, tenant_id, model_id) for model_id in groups}

    hits: list[vectorstore.Hit] = []
    for model_id, group_kb_ids in groups.items():
        row = model_rows.get(model_id)
        if row is None:
            log.warning("embedding model %s not found for kbs %s", model_id, group_kb_ids)
            continue
        model = ModelConfig.from_row(row)
        vector = embed(model, [query])[0]
        hits.extend(
            vectorstore.hybrid_search(
                len(vector), vector, query, tenant_id, group_kb_ids, top_k * 4, sparse_text=sparse_query
            )
        )

    hits.sort(key=lambda h: h.score, reverse=True)
    hits = hits[: top_k * 4]
    with db.connect() as conn:
        rows = db.fetch_chunks(conn, tenant_id, [h.chunk_id for h in hits])

    results: list[dict] = []
    for hit in hits:
        row = rows.get(hit.chunk_id)
        if row is None:
            continue
        results.append(
            {
                "id": row["id"],
                "content": row["content"],
                "knowledge_id": row["knowledge_id"],
                "knowledge_base_id": row["knowledge_base_id"],
                "knowledge_title": row["knowledge_title"],
                "knowledge_filename": row["knowledge_filename"],
                "chunk_index": row["chunk_index"],
                "chunk_type": row["chunk_type"],
                "score": round(hit.score, 6),
                "match_type": "hybrid",
            }
        )
    pool = rerank.rerank(query, results, min(len(results), top_k * 2) if preferred else top_k)
    if preferred:
        for row in pool:
            if row.get("knowledge_id") in preferred:
                row["score"] = round(float(row.get("score") or 0) + 0.15, 6)
                row["match_type"] = "memory"
        pool.sort(key=lambda row: row["score"], reverse=True)
        pool = pool[:top_k]
    with db.connect() as conn:
        return _expand_parents(conn, tenant_id, pool)


def _expand_parents(conn, tenant_id: int, results: list[dict]) -> list[dict]:
    """同一父块的多个子块合并成一条，正文换成父块，避免回答时上下文被切碎。"""
    parents = db.parent_contents(conn, tenant_id, [row["id"] for row in results])
    if not parents:
        return results
    seen: set[str] = set()
    expanded: list[dict] = []
    for row in results:
        parent = parents.get(row["id"])
        if not parent:
            expanded.append(row)
            continue
        parent_id = parent["parent_id"]
        if parent_id in seen:
            continue
        seen.add(parent_id)
        merged = dict(row)
        merged["content"] = parent["parent_content"]
        expanded.append(merged)
    return expanded
