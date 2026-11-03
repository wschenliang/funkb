#!/usr/bin/env python3
"""把 WeKnora 的 PostgreSQL 业务数据拷到已经跑完 Flyway 的 funKB 库。

默认只统计，不写入。确认数量后再加 --apply。
向量不迁移：WeKnora 的 embeddings 在 ParadeDB / pgvector，funKB 要在导入后按文档重新解析，写入 Qdrant。

用法（在 ai 目录，用已安装 psycopg 的虚拟环境）：

    PYTHONPATH=src .venv/bin/python ../deploy/scripts/migrate_weknora.py \\
        --source postgresql://weknora:weknora@127.0.0.1:5432/weknora \\
        --target postgresql://funkb:funkb@127.0.0.1:5432/funkb

    # 确认后再写入
    ... --apply
"""

from __future__ import annotations

import argparse
import hashlib
import sys
import uuid

import psycopg
from psycopg.rows import dict_row

ROLES = {"owner", "admin", "contributor", "viewer"}
MEMBER_STATUS = {"active", "invited", "suspended"}
KB_TYPES = {"document", "faq", "wiki"}
PARSE_STATUS = {
    "completed": "completed",
    "failed": "failed",
    "processing": "processing",
    "pending": "pending",
    "finalizing": "finalizing",
    "cancelled": "cancelled",
    "deleting": "deleting",
    "unprocessed": "pending",
}
MODEL_TYPES = {"KnowledgeQA", "Embedding", "Rerank", "VLLM", "ASR"}
MESSAGE_ROLES = {"user", "assistant", "system"}


def parse_uuid(value) -> str | None:
    if value is None:
        return None
    try:
        return str(uuid.UUID(str(value)))
    except (ValueError, TypeError):
        return None


def map_role(value: str | None) -> str:
    role = (value or "").strip().lower()
    if role == "editor":
        return "contributor"
    return role if role in ROLES else "contributor"


def map_member_status(value: str | None) -> str:
    status = (value or "active").strip().lower()
    return status if status in MEMBER_STATUS else "suspended"


def map_kb_type(value: str | None) -> str:
    kind = (value or "document").strip().lower()
    return kind if kind in KB_TYPES else "document"


def map_parse_status(value: str | None) -> str:
    return PARSE_STATUS.get((value or "").strip().lower(), "pending")


def map_enable_status(value: str | None) -> str:
    status = (value or "").strip().lower()
    return status if status in {"enabled", "disabled"} else "disabled"


def content_hash(text: str) -> str:
    return hashlib.sha256(text.encode("utf-8")).hexdigest()


def columns(conn, table: str) -> set[str]:
    rows = conn.execute(
        """
        SELECT column_name
        FROM information_schema.columns
        WHERE table_schema = 'public' AND table_name = %s
        """,
        (table,),
    ).fetchall()
    return {row["column_name"] for row in rows}


def table_exists(conn, table: str) -> bool:
    row = conn.execute("SELECT to_regclass(%s) AS name", (f"public.{table}",)).fetchone()
    return bool(row and row["name"])


def copy_tenants(source, target, apply: bool) -> int:
    rows = source.execute(
        """
        SELECT id, name, status
        FROM tenants
        WHERE deleted_at IS NULL
        ORDER BY id
        """
    ).fetchall()
    if apply:
        for row in rows:
            status = row["status"] if row["status"] in {"active", "suspended"} else "active"
            target.execute(
                """
                INSERT INTO tenants (id, name, status)
                OVERRIDING SYSTEM VALUE
                SELECT %s, %s, %s
                WHERE NOT EXISTS (SELECT 1 FROM tenants WHERE id = %s)
                """,
                (row["id"], row["name"], status, row["id"]),
            )
        target.execute(
            """
            SELECT setval(
                'tenants_id_seq',
                GREATEST((SELECT COALESCE(MAX(id), 10000) FROM tenants), 10000)
            )
            """
        )
    return len(rows)


def copy_users(source, target, apply: bool) -> tuple[int, int]:
    rows = source.execute(
        """
        SELECT id, username, email, password_hash, tenant_id, is_active
        FROM users
        WHERE deleted_at IS NULL
        ORDER BY created_at
        """
    ).fetchall()
    kept = 0
    skipped = 0
    for row in rows:
        user_id = parse_uuid(row["id"])
        if user_id is None or not row["password_hash"]:
            skipped += 1
            continue
        kept += 1
        if not apply:
            continue
        target.execute(
            """
            INSERT INTO users (id, username, email, password_hash, tenant_id, is_active)
            SELECT %s, %s, %s, %s, %s, %s
            WHERE NOT EXISTS (
                SELECT 1 FROM users
                WHERE id = %s OR ((email = %s OR username = %s) AND deleted_at IS NULL)
            )
            """,
            (
                user_id,
                row["username"],
                row["email"],
                row["password_hash"],
                row["tenant_id"],
                bool(row["is_active"]),
                user_id,
                row["email"],
                row["username"],
            ),
        )
    return kept, skipped


def copy_members(source, target, apply: bool) -> int:
    if table_exists(source, "tenant_members"):
        rows = source.execute(
            """
            SELECT user_id, tenant_id, role, status
            FROM tenant_members
            WHERE deleted_at IS NULL
            """
        ).fetchall()
    else:
        rows = source.execute(
            """
            SELECT id AS user_id, tenant_id, 'owner' AS role, 'active' AS status
            FROM users
            WHERE deleted_at IS NULL AND tenant_id IS NOT NULL
            """
        ).fetchall()
    count = 0
    for row in rows:
        user_id = parse_uuid(row["user_id"])
        if user_id is None or row["tenant_id"] is None:
            continue
        count += 1
        if not apply:
            continue
        target.execute(
            """
            INSERT INTO tenant_members (user_id, tenant_id, role, status)
            SELECT %s, %s, %s, %s
            WHERE EXISTS (SELECT 1 FROM users WHERE id = %s)
              AND EXISTS (SELECT 1 FROM tenants WHERE id = %s)
              AND NOT EXISTS (
                  SELECT 1 FROM tenant_members WHERE user_id = %s AND tenant_id = %s
              )
            """,
            (
                user_id,
                row["tenant_id"],
                map_role(row["role"]),
                map_member_status(row["status"]),
                user_id,
                row["tenant_id"],
                user_id,
                row["tenant_id"],
            ),
        )
    return count


def copy_models(source, target, apply: bool) -> tuple[int, int]:
    rows = source.execute(
        """
        SELECT id, tenant_id, name, type, source, description, parameters, is_default, status
        FROM models
        WHERE deleted_at IS NULL
        """
    ).fetchall()
    kept = 0
    skipped = 0
    for row in rows:
        model_id = parse_uuid(row["id"])
        model_type = row["type"] if row["type"] in MODEL_TYPES else None
        source_name = row["source"] if row["source"] in {"local", "remote"} else "remote"
        if model_id is None or model_type is None:
            skipped += 1
            continue
        kept += 1
        if not apply:
            continue
        target.execute(
            """
            INSERT INTO models (id, tenant_id, name, type, source, description, parameters, is_default, status)
            SELECT %s, %s, %s, %s, %s, %s, %s::jsonb, %s, %s
            WHERE EXISTS (SELECT 1 FROM tenants WHERE id = %s)
              AND NOT EXISTS (SELECT 1 FROM models WHERE id = %s)
            """,
            (
                model_id,
                row["tenant_id"],
                row["name"],
                model_type,
                source_name,
                row["description"],
                row["parameters"] if isinstance(row["parameters"], str) else psycopg.types.json.Json(row["parameters"] or {}),
                bool(row["is_default"]),
                row["status"] or "active",
                row["tenant_id"],
                model_id,
            ),
        )
    return kept, skipped


def copy_knowledge_bases(source, target, apply: bool) -> tuple[int, int]:
    present = columns(source, "knowledge_bases")
    type_sql = "type" if "type" in present else "'document' AS type"
    creator_sql = "creator_id" if "creator_id" in present else "NULL::text AS creator_id"
    summary_sql = "summary_model_id" if "summary_model_id" in present else "NULL::text AS summary_model_id"
    rows = source.execute(
        f"""
        SELECT id, tenant_id, name, description, {type_sql}, chunking_config,
               embedding_model_id, {summary_sql}, {creator_sql}
        FROM knowledge_bases
        WHERE deleted_at IS NULL
        """
    ).fetchall()
    kept = 0
    skipped = 0
    for row in rows:
        kb_id = parse_uuid(row["id"])
        creator_id = parse_uuid(row["creator_id"])
        if kb_id is None:
            skipped += 1
            continue
        kept += 1
        if not apply:
            continue
        target.execute(
            """
            INSERT INTO knowledge_bases (
                id, tenant_id, creator_id, name, description, type, chunking_config,
                embedding_model_id, summary_model_id
            )
            SELECT %s, %s, %s, %s, %s, %s, %s::jsonb, %s, %s
            WHERE EXISTS (SELECT 1 FROM tenants WHERE id = %s)
              AND NOT EXISTS (SELECT 1 FROM knowledge_bases WHERE id = %s)
            """,
            (
                kb_id,
                row["tenant_id"],
                creator_id,
                row["name"],
                row["description"],
                map_kb_type(row["type"]),
                row["chunking_config"] if isinstance(row["chunking_config"], str) else psycopg.types.json.Json(row["chunking_config"] or {}),
                row["embedding_model_id"],
                row["summary_model_id"],
                row["tenant_id"],
                kb_id,
            ),
        )
    return kept, skipped


def copy_knowledges(source, target, apply: bool) -> tuple[int, int]:
    present = columns(source, "knowledges")
    source_sql = "source" if "source" in present else "NULL::text AS source"
    rows = source.execute(
        f"""
        SELECT id, tenant_id, knowledge_base_id, type, title, description, parse_status, enable_status,
               file_name, file_type, file_size, file_path, file_hash, storage_size, metadata,
               error_message, {source_sql}
        FROM knowledges
        WHERE deleted_at IS NULL
        """
    ).fetchall()
    kept = 0
    skipped = 0
    for row in rows:
        knowledge_id = parse_uuid(row["id"])
        kb_id = parse_uuid(row["knowledge_base_id"])
        if knowledge_id is None or kb_id is None:
            skipped += 1
            continue
        metadata = row["metadata"] if isinstance(row["metadata"], dict) else {}
        if row.get("source"):
            metadata = {**metadata, "weknora_source": row["source"]}
        kept += 1
        if not apply:
            continue
        target.execute(
            """
            INSERT INTO knowledges (
                id, tenant_id, knowledge_base_id, type, title, description, parse_status, enable_status,
                file_name, file_type, file_size, file_path, file_hash, storage_size, metadata, error_message
            )
            SELECT %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s::jsonb, %s
            WHERE EXISTS (SELECT 1 FROM knowledge_bases WHERE id = %s)
              AND NOT EXISTS (SELECT 1 FROM knowledges WHERE id = %s)
            """,
            (
                knowledge_id,
                row["tenant_id"],
                kb_id,
                (row["type"] or "file")[:50],
                row["title"] or row["file_name"] or "untitled",
                row["description"],
                map_parse_status(row["parse_status"]),
                map_enable_status(row["enable_status"]),
                row["file_name"],
                row["file_type"],
                row["file_size"],
                row["file_path"],
                row["file_hash"],
                row["storage_size"] or 0,
                psycopg.types.json.Json(metadata),
                row["error_message"],
                kb_id,
                knowledge_id,
            ),
        )
    return kept, skipped


def copy_chunks(source, target, apply: bool) -> tuple[int, int]:
    rows = source.execute(
        """
        SELECT id, tenant_id, knowledge_base_id, knowledge_id, content, chunk_index, is_enabled, chunk_type
        FROM chunks
        WHERE deleted_at IS NULL
        ORDER BY knowledge_id, chunk_index
        """
    ).fetchall()
    kept = 0
    skipped = 0
    seen: set[tuple[str, int]] = set()
    for row in rows:
        chunk_id = parse_uuid(row["id"])
        kb_id = parse_uuid(row["knowledge_base_id"])
        knowledge_id = parse_uuid(row["knowledge_id"])
        key = (knowledge_id or "", int(row["chunk_index"]))
        if chunk_id is None or kb_id is None or knowledge_id is None or key in seen:
            skipped += 1
            continue
        seen.add(key)
        kept += 1
        if not apply:
            continue
        target.execute(
            """
            INSERT INTO chunks (
                id, tenant_id, knowledge_base_id, knowledge_id, chunk_type, chunk_index,
                content, content_hash, is_enabled
            )
            SELECT %s, %s, %s, %s, %s, %s, %s, %s, %s
            WHERE EXISTS (SELECT 1 FROM knowledges WHERE id = %s)
              AND NOT EXISTS (
                  SELECT 1 FROM chunks WHERE id = %s OR (knowledge_id = %s AND chunk_index = %s)
              )
            """,
            (
                chunk_id,
                row["tenant_id"],
                kb_id,
                knowledge_id,
                (row["chunk_type"] or "text")[:32],
                row["chunk_index"],
                row["content"] or "",
                content_hash(row["content"] or ""),
                bool(row["is_enabled"]),
                knowledge_id,
                chunk_id,
                knowledge_id,
                row["chunk_index"],
            ),
        )
    return kept, skipped


def copy_sessions(source, target, apply: bool) -> tuple[int, int]:
    present = columns(source, "sessions")
    user_sql = "user_id" if "user_id" in present else "NULL::text AS user_id"
    rows = source.execute(
        f"""
        SELECT id, tenant_id, title, description, {user_sql}
        FROM sessions
        WHERE deleted_at IS NULL
        """
    ).fetchall()
    kept = 0
    skipped = 0
    for row in rows:
        session_id = parse_uuid(row["id"])
        user_id = parse_uuid(row["user_id"])
        if session_id is None:
            skipped += 1
            continue
        kept += 1
        if not apply:
            continue
        target.execute(
            """
            INSERT INTO sessions (id, tenant_id, user_id, title, description)
            SELECT %s, %s, %s, %s, %s
            WHERE EXISTS (SELECT 1 FROM tenants WHERE id = %s)
              AND NOT EXISTS (SELECT 1 FROM sessions WHERE id = %s)
            """,
            (
                session_id,
                row["tenant_id"],
                user_id,
                row["title"] or "",
                row["description"],
                row["tenant_id"],
                session_id,
            ),
        )
    return kept, skipped


def copy_messages(source, target, apply: bool) -> tuple[int, int]:
    rows = source.execute(
        """
        SELECT m.id, s.tenant_id, m.session_id, m.request_id, m.role, m.content,
               m.knowledge_references, m.is_completed
        FROM messages m
        JOIN sessions s ON s.id = m.session_id
        WHERE m.deleted_at IS NULL
        """
    ).fetchall()
    kept = 0
    skipped = 0
    for row in rows:
        message_id = parse_uuid(row["id"])
        session_id = parse_uuid(row["session_id"])
        role = (row["role"] or "").strip().lower()
        if message_id is None or session_id is None or role not in MESSAGE_ROLES:
            skipped += 1
            continue
        kept += 1
        if not apply:
            continue
        refs = row["knowledge_references"]
        target.execute(
            """
            INSERT INTO messages (
                id, tenant_id, session_id, request_id, role, content, knowledge_references, is_completed
            )
            SELECT %s, %s, %s, %s, %s, %s, %s::jsonb, %s
            WHERE EXISTS (SELECT 1 FROM sessions WHERE id = %s)
              AND NOT EXISTS (SELECT 1 FROM messages WHERE id = %s)
            """,
            (
                message_id,
                row["tenant_id"],
                session_id,
                row["request_id"] or message_id,
                role,
                row["content"] or "",
                refs if isinstance(refs, str) else psycopg.types.json.Json(refs or []),
                bool(row["is_completed"]),
                session_id,
                message_id,
            ),
        )
    return kept, skipped


def self_check() -> None:
    assert parse_uuid("e79c0ab9-080c-484b-bf1b-e8413637b927")
    assert parse_uuid("not-a-uuid") is None
    assert map_role("editor") == "contributor"
    assert map_role("owner") == "owner"
    assert map_parse_status("unprocessed") == "pending"
    assert map_parse_status("completed") == "completed"
    assert map_kb_type("graph") == "document"
    assert len(content_hash("funKB")) == 64
    print("self-check ok")


def main() -> int:
    parser = argparse.ArgumentParser(description="把 WeKnora 业务库拷到 funKB，默认只统计")
    parser.add_argument("--source", help="WeKnora 的 PostgreSQL URL")
    parser.add_argument("--target", help="funKB 的 PostgreSQL URL")
    parser.add_argument("--apply", action="store_true", help="写入目标库。不加这一项只统计")
    parser.add_argument("--self-check", action="store_true", help="只检查字段映射，不连接数据库")
    args = parser.parse_args()
    if args.self_check:
        self_check()
        return 0
    if not args.source or not args.target:
        parser.error("需要 --source 和 --target，或改用 --self-check")

    with psycopg.connect(args.source, row_factory=dict_row) as source, psycopg.connect(args.target, row_factory=dict_row) as target:
        source.execute("SET default_transaction_read_only = on")
        steps = [
            ("tenants", lambda: copy_tenants(source, target, args.apply)),
            ("users", lambda: copy_users(source, target, args.apply)),
            ("tenant_members", lambda: copy_members(source, target, args.apply)),
            ("models", lambda: copy_models(source, target, args.apply)),
            ("knowledge_bases", lambda: copy_knowledge_bases(source, target, args.apply)),
            ("knowledges", lambda: copy_knowledges(source, target, args.apply)),
            ("chunks", lambda: copy_chunks(source, target, args.apply)),
            ("sessions", lambda: copy_sessions(source, target, args.apply)),
            ("messages", lambda: copy_messages(source, target, args.apply)),
        ]
        print("mode", "apply" if args.apply else "dry-run")
        for name, step in steps:
            result = step()
            print(name, result)
        if args.apply:
            target.commit()
        else:
            target.rollback()
    print("embeddings 未迁移。导入后在界面里对文档重新解析，向量会写入 Qdrant。")
    return 0


if __name__ == "__main__":
    sys.exit(main())
