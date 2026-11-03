"""Qdrant：dense（cosine）+ 服务端 BM25 稀疏向量（IDF），按维度分 collection。"""

import logging
import threading
from dataclasses import dataclass

from qdrant_client import QdrantClient, models

from funkb_ai.config import settings

log = logging.getLogger("funkb.vectorstore")

COLLECTION_PREFIX = "funkb_chunks_d"
DENSE = "dense"
SPARSE = "bm25"
BM25_MODEL = "Qdrant/bm25"
# multilingual 分词器（charabia）能切中文；默认 word 分词会把整段汉字当一个词。
BM25_OPTIONS = {"tokenizer": "multilingual"}
UPSERT_BATCH = 64

_client: QdrantClient | None = None
_client_lock = threading.Lock()
_ready: set[str] = set()


def client() -> QdrantClient:
    global _client
    if _client is None:
        with _client_lock:
            if _client is None:
                _client = QdrantClient(url=settings.qdrant_url, timeout=60, check_compatibility=False)
    return _client


def collection_name(dim: int) -> str:
    return f"{COLLECTION_PREFIX}{dim}"


def bm25_document(text: str) -> models.Document:
    return models.Document(text=text, model=BM25_MODEL, options=BM25_OPTIONS)


def ensure_collection(dim: int) -> str:
    name = collection_name(dim)
    if name in _ready:
        return name
    qc = client()
    if not qc.collection_exists(name):
        try:
            qc.create_collection(
                name,
                vectors_config={DENSE: models.VectorParams(size=dim, distance=models.Distance.COSINE)},
                sparse_vectors_config={SPARSE: models.SparseVectorParams(modifier=models.Modifier.IDF)},
            )
            log.info("created collection %s", name)
        except Exception:
            if not qc.collection_exists(name):
                raise
    for field, schema in (
        ("tenant_id", models.PayloadSchemaType.INTEGER),
        ("knowledge_base_id", models.PayloadSchemaType.KEYWORD),
        ("knowledge_id", models.PayloadSchemaType.KEYWORD),
        ("enabled", models.PayloadSchemaType.BOOL),
    ):
        qc.create_payload_index(name, field_name=field, field_schema=schema, wait=True)
    _ready.add(name)
    return name


@dataclass
class ChunkPoint:
    chunk_id: str
    tenant_id: int
    knowledge_base_id: str
    knowledge_id: str
    chunk_index: int
    chunk_type: str
    text: str
    vector: list[float]
    enabled: bool = True


def upsert_chunks(points: list[ChunkPoint]) -> None:
    if not points:
        return
    name = ensure_collection(len(points[0].vector))
    qc = client()
    for start in range(0, len(points), UPSERT_BATCH):
        batch = points[start : start + UPSERT_BATCH]
        qc.upsert(
            name,
            wait=True,
            points=[
                models.PointStruct(
                    id=p.chunk_id,
                    vector={DENSE: p.vector, SPARSE: bm25_document(p.text)},
                    payload={
                        "tenant_id": p.tenant_id,
                        "knowledge_base_id": p.knowledge_base_id,
                        "knowledge_id": p.knowledge_id,
                        "chunk_id": p.chunk_id,
                        "chunk_index": p.chunk_index,
                        "chunk_type": p.chunk_type,
                        "enabled": p.enabled,
                        "text": p.text,
                    },
                )
                for p in batch
            ],
        )


def _chunk_collections() -> list[str]:
    return [c.name for c in client().get_collections().collections if c.name.startswith(COLLECTION_PREFIX)]


def _delete_where(condition: models.FieldCondition) -> None:
    qc = client()
    for name in _chunk_collections():
        qc.delete(
            name,
            points_selector=models.FilterSelector(filter=models.Filter(must=[condition])),
            wait=True,
        )


def set_enabled(chunk_id: str, enabled: bool) -> bool:
    """只改 payload，不重新向量化。点不存在时返回 False。"""
    found = False
    qc = client()
    for name in _chunk_collections():
        existing = qc.retrieve(name, ids=[chunk_id], with_payload=False)
        if not existing:
            continue
        qc.set_payload(name, payload={"enabled": enabled}, points=[chunk_id], wait=True)
        found = True
    return found


def delete_by_knowledge_ids(knowledge_ids: list[str]) -> None:
    if knowledge_ids:
        _delete_where(models.FieldCondition(key="knowledge_id", match=models.MatchAny(any=knowledge_ids)))


def delete_by_knowledge_base_id(knowledge_base_id: str) -> None:
    _delete_where(models.FieldCondition(key="knowledge_base_id", match=models.MatchValue(value=knowledge_base_id)))


@dataclass
class Hit:
    chunk_id: str
    score: float
    payload: dict


def hybrid_search(
    dim: int,
    vector: list[float],
    query: str,
    tenant_id: int,
    kb_ids: list[str],
    limit: int,
    sparse_text: str | None = None,
) -> list[Hit]:
    name = collection_name(dim)
    qc = client()
    if not qc.collection_exists(name):
        return []
    scope = models.Filter(
        must=[
            models.FieldCondition(key="tenant_id", match=models.MatchValue(value=tenant_id)),
            models.FieldCondition(key="knowledge_base_id", match=models.MatchAny(any=kb_ids)),
            models.FieldCondition(key="enabled", match=models.MatchValue(value=True)),
        ]
    )
    candidates = max(limit * 4, 20)
    result = qc.query_points(
        name,
        prefetch=[
            models.Prefetch(query=vector, using=DENSE, filter=scope, limit=candidates),
            models.Prefetch(query=bm25_document(sparse_text or query), using=SPARSE, filter=scope, limit=candidates),
        ],
        query=models.FusionQuery(fusion=models.Fusion.RRF),
        query_filter=scope,
        limit=limit,
        with_payload=True,
    )
    return [Hit(chunk_id=str(p.id), score=float(p.score), payload=p.payload or {}) for p in result.points]
