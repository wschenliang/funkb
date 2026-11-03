"""单条分块的向量更新：正文变化时重写点，只改启停时只改 payload。"""

from funkb_ai import db, vectorstore
from funkb_ai.models_gateway import ModelConfig, ModelError, embed


class IndexError(RuntimeError):
    pass


def reindex_chunk(tenant_id: int, chunk_id: str) -> str:
    with db.connect() as conn:
        row = db.get_chunk_for_index(conn, tenant_id, chunk_id)
        model_row = None
        if row and row.get("embedding_model_id"):
            model_row = db.get_model(conn, tenant_id, row["embedding_model_id"])
    if row is None:
        raise IndexError("chunk not found")
    if not row["is_enabled"]:
        vectorstore.set_enabled(chunk_id, False)
        return "indexed"
    if model_row is None:
        raise IndexError("EMBEDDING_MODEL_NOT_CONFIGURED")
    model = ModelConfig.from_row(model_row)
    chunk_type = row["chunk_type"] or "text"
    # FAQ 只把问题和相似问送进向量和 BM25，答案留在 PostgreSQL 给回答使用。
    indexed = faq_index_text(row["content"]) if chunk_type == "faq" else row["content"]
    try:
        vector = embed(model, [indexed])[0]
    except ModelError as exc:
        raise IndexError(str(exc)) from exc
    vectorstore.upsert_chunks(
        [
            vectorstore.ChunkPoint(
                chunk_id=row["id"],
                tenant_id=tenant_id,
                knowledge_base_id=row["knowledge_base_id"],
                knowledge_id=row["knowledge_id"],
                chunk_index=row["chunk_index"],
                chunk_type=chunk_type,
                text=indexed,
                vector=vector,
                enabled=True,
            )
        ]
    )
    return "indexed"


def faq_index_text(content: str) -> str:
    head, sep, _answer = (content or "").partition("\n答案：")
    return head.strip() if sep and head.strip() else (content or "")
