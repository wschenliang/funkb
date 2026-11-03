from contextlib import contextmanager
from typing import Iterator

import psycopg
from psycopg.rows import dict_row

from funkb_ai.config import settings


@contextmanager
def connect() -> Iterator[psycopg.Connection]:
    with psycopg.connect(settings.database_url, row_factory=dict_row) as conn:
        yield conn


def get_model(conn: psycopg.Connection, tenant_id: int, model_id: str) -> dict | None:
    with conn.cursor() as cur:
        cur.execute(
            """
            SELECT id::text, tenant_id, name, type, source, parameters, status
            FROM models
            WHERE id::text = %s AND tenant_id = %s AND deleted_at IS NULL
            """,
            (model_id, tenant_id),
        )
        return cur.fetchone()


def first_model_of_type(conn: psycopg.Connection, tenant_id: int, model_type: str) -> dict | None:
    with conn.cursor() as cur:
        cur.execute(
            """
            SELECT id::text, tenant_id, name, type, source, parameters, status
            FROM models
            WHERE tenant_id = %s AND type = %s AND deleted_at IS NULL AND status = 'active'
            ORDER BY is_default DESC, created_at
            LIMIT 1
            """,
            (tenant_id, model_type),
        )
        return cur.fetchone()


def get_knowledge_bases(conn: psycopg.Connection, tenant_id: int, kb_ids: list[str]) -> list[dict]:
    if not kb_ids:
        return []
    with conn.cursor() as cur:
        cur.execute(
            """
            SELECT id::text, tenant_id, name, chunking_config, embedding_model_id, summary_model_id
            FROM knowledge_bases
            WHERE tenant_id = %s AND id::text = ANY(%s) AND deleted_at IS NULL
            """,
            (tenant_id, kb_ids),
        )
        rows = cur.fetchall()
    order = {kb_id: i for i, kb_id in enumerate(kb_ids)}
    return sorted(rows, key=lambda row: order.get(row["id"], len(order)))


def get_chunk_for_index(conn: psycopg.Connection, tenant_id: int, chunk_id: str) -> dict | None:
    with conn.cursor() as cur:
        cur.execute(
            """
            SELECT c.id::text AS id, c.content, c.chunk_index, c.chunk_type, c.is_enabled,
                   c.knowledge_id::text AS knowledge_id,
                   c.knowledge_base_id::text AS knowledge_base_id,
                   kb.embedding_model_id
            FROM chunks c
            JOIN knowledge_bases kb ON kb.id = c.knowledge_base_id
            WHERE c.tenant_id = %s AND c.id::text = %s AND kb.deleted_at IS NULL
            """,
            (tenant_id, chunk_id),
        )
        return cur.fetchone()


def fetch_chunks(conn: psycopg.Connection, tenant_id: int, chunk_ids: list[str]) -> dict[str, dict]:
    """按 id 回表取正文与文档信息；已删除、已停用的分块不返回。"""
    if not chunk_ids:
        return {}
    with conn.cursor() as cur:
        cur.execute(
            """
            SELECT c.id::text AS id, c.content, c.chunk_index, c.chunk_type,
                   c.parent_chunk_id::text AS parent_chunk_id,
                   c.knowledge_id::text AS knowledge_id,
                   c.knowledge_base_id::text AS knowledge_base_id,
                   k.title AS knowledge_title, k.file_name AS knowledge_filename
            FROM chunks c
            JOIN knowledges k ON k.id = c.knowledge_id
            WHERE c.tenant_id = %s AND c.id::text = ANY(%s)
              AND c.is_enabled AND k.deleted_at IS NULL
            """,
            (tenant_id, chunk_ids),
        )
        return {row["id"]: row for row in cur.fetchall()}


def parent_contents(conn: psycopg.Connection, tenant_id: int, chunk_ids: list[str]) -> dict[str, dict]:
    """子块 id → 父块正文。没有父块的不返回。"""
    if not chunk_ids:
        return {}
    with conn.cursor() as cur:
        cur.execute(
            """
            SELECT child.id::text AS id, parent.id::text AS parent_id, parent.content AS parent_content
            FROM chunks child
            JOIN chunks parent ON parent.id = child.parent_chunk_id
            WHERE child.tenant_id = %s AND child.id::text = ANY(%s) AND parent.is_enabled
            """,
            (tenant_id, chunk_ids),
        )
        return {row["id"]: row for row in cur.fetchall()}
