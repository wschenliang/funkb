"""Redis 队列消费者：文档入库与删除。"""

import hashlib
import json
import logging
import os
import signal
import time
import uuid

from psycopg.types.json import Json

import httpx
import redis

from funkb_ai import db, vectorstore
from funkb_ai.chunker import plan_chunks
from funkb_ai.config import settings
from funkb_ai.docparse import IMAGE_TYPES, ParseError, file_type_of, parse_to_markdown, recognize_image_text, resolve_local_path
from funkb_ai.models_gateway import ModelConfig, ModelError, embed

QUEUE_PREFIX = "funkb:q:"
QUEUES = [q.strip() for q in os.getenv("FUNKB_WORKER_QUEUES", "default,low").split(",") if q.strip()]

log = logging.getLogger("funkb.worker")
_running = True


class PermanentError(Exception):
    """不可重试的失败；消息写入 knowledges.error_message。"""


def main() -> None:
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(name)s %(message)s")
    signal.signal(signal.SIGTERM, _stop)
    signal.signal(signal.SIGINT, _stop)
    keys = []
    for queue in QUEUES:
        keys.append(QUEUE_PREFIX + queue)
        keys.append(QUEUE_PREFIX + queue + ":retry")
    log.info("worker listening on %s, storage=%s", keys, settings.storage_dir)
    client = _redis()
    while _running:
        try:
            client.set("funkb:worker:heartbeat", "1", ex=20)
            item = client.blpop(keys, timeout=5)
        except redis.RedisError:
            log.exception("redis error, reconnecting in 3s")
            time.sleep(3)
            client = _redis()
            continue
        if item is None:
            continue
        key, raw = item
        try:
            task = json.loads(raw)
            if not isinstance(task, dict):
                raise ValueError("task is not an object")
        except Exception:
            log.exception("discarding invalid task payload from %s: %r", key, raw[:200])
            continue
        handle(client, task)
    log.info("worker stopped")


def _stop(signum, frame) -> None:
    global _running
    _running = False


def _redis() -> redis.Redis:
    return redis.Redis(
        host=settings.redis_host,
        port=settings.redis_port,
        password=settings.redis_password,
        socket_timeout=30,
        socket_connect_timeout=5,
        health_check_interval=30,
    )


def handle(client: redis.Redis, task: dict) -> None:
    task_type = task.get("type")
    task_id = str(task.get("task_id") or "")
    queue = str(task.get("queue") or "default")
    started = time.monotonic()
    if task_id:
        client.hset(f"{QUEUE_PREFIX}{queue}:active", task_id, json.dumps(_active_record(task), ensure_ascii=False, default=str))
    try:
        if task_type == "document:process":
            process_document(task)
        elif task_type == "knowledge:delete":
            ids = [str(i) for i in (task.get("payload") or {}).get("knowledge_ids") or []]
            vectorstore.delete_by_knowledge_ids(ids)
            log.info("deleted qdrant points for knowledges %s", ids)
        elif task_type == "kb:delete":
            kb_id = str((task.get("payload") or {}).get("knowledge_base_id") or "")
            if not kb_id:
                raise PermanentError("kb:delete without knowledge_base_id")
            vectorstore.delete_by_knowledge_base_id(kb_id)
            log.info("deleted qdrant points for kb %s", kb_id)
        else:
            archive(client, task, f"未知任务类型 {task_type}")
            return
        elapsed_ms = int((time.monotonic() - started) * 1000)
        client.incr(f"{QUEUE_PREFIX}{queue}:completed")
        client.set(f"{QUEUE_PREFIX}{queue}:latency_ms", str(elapsed_ms))
        log.info("task done type=%s task_id=%s in %.1fs", task_type, task_id, elapsed_ms / 1000)
    except PermanentError as exc:
        log.warning("task failed permanently type=%s task_id=%s: %s", task_type, task_id, exc)
        archive(client, task, str(exc))
    except Exception as exc:
        if isinstance(exc, (ModelError, httpx.HTTPError)):
            log.warning("task failed type=%s task_id=%s: %s", task_type, task_id, exc)
        else:
            log.exception("task failed type=%s task_id=%s", task_type, task_id)
        try:
            requeue_or_fail(client, task, exc)
        except Exception:
            log.exception("requeue failed task_id=%s", task_id)
            archive(client, task, str(exc))
    finally:
        if task_id:
            client.hdel(f"{QUEUE_PREFIX}{queue}:active", task_id)


def process_document(task: dict) -> None:
    payload = task.get("payload") or {}
    tenant_id = int(task["tenant_id"])
    knowledge_id = str(payload.get("knowledge_id") or "")
    if not knowledge_id:
        raise PermanentError("任务缺少文档标识，已进入死信")

    with db.connect() as conn:
        with conn.cursor() as cur:
            cur.execute(
                """
                UPDATE knowledges
                SET parse_status = 'processing', error_message = NULL, updated_at = CURRENT_TIMESTAMP
                WHERE id = %s AND tenant_id = %s AND deleted_at IS NULL AND parse_status = 'pending'
                RETURNING knowledge_base_id::text AS knowledge_base_id, file_path, file_name, file_type
                """,
                (knowledge_id, tenant_id),
            )
            knowledge = cur.fetchone()
        conn.commit()
    if knowledge is None:
        log.info("skip knowledge %s, not pending", knowledge_id)
        return

    kb_id = knowledge["knowledge_base_id"]
    with db.connect() as conn:
        kbs = db.get_knowledge_bases(conn, tenant_id, [kb_id])
        if not kbs:
            raise PermanentError("KNOWLEDGE_BASE_NOT_FOUND")
        kb = kbs[0]
        if not kb.get("embedding_model_id"):
            raise PermanentError("EMBEDDING_MODEL_NOT_CONFIGURED")
        model_row = db.get_model(conn, tenant_id, kb["embedding_model_id"])
    if model_row is None:
        raise PermanentError("EMBEDDING_MODEL_NOT_FOUND")
    model = ModelConfig.from_row(model_row)

    file_path = knowledge["file_path"] or payload.get("file_path")
    try:
        path = resolve_local_path(file_path)
        file_type = file_type_of(
            knowledge["file_type"] or payload.get("file_type"),
            knowledge["file_name"] or payload.get("file_name"),
            path,
        )
        if file_type in IMAGE_TYPES:
            ocr_text = recognize_image_text(path)
            caption = image_caption(knowledge.get("file_name") or path.name, ocr_text)
            markdown = "\n\n".join(part for part in (caption, ocr_text) if part.strip()) or caption
            image_info = [{"url": file_path, "original_url": file_path, "caption": caption, "ocr_text": ocr_text}]
        else:
            image_info = None
            markdown = parse_to_markdown(path, file_type)
    except ParseError as exc:
        raise PermanentError(str(exc)) from exc

    planned = plan_chunks(markdown, kb.get("chunking_config"))
    if not planned:
        raise PermanentError("EMPTY_DOCUMENT")
    embeddable = [piece for piece in planned if piece.chunk_type != "parent"]
    log.info(
        "knowledge %s: %s chars -> %s chunks (%s embedded)",
        knowledge_id,
        len(markdown),
        len(planned),
        len(embeddable),
    )

    vectors = embed(model, [piece.content for piece in embeddable]) if embeddable else []
    vector_by_piece = {}
    embed_cursor = 0
    chunk_ids: list[str] = []
    parent_ids: dict[int, str] = {}
    for index, piece in enumerate(planned):
        chunk_id = str(uuid.uuid4())
        chunk_ids.append(chunk_id)
        if piece.parent_index is None:
            parent_ids[index] = chunk_id
        if piece.chunk_type != "parent":
            vector_by_piece[index] = vectors[embed_cursor]
            embed_cursor += 1

    with db.connect() as conn:
        with conn.cursor() as cur:
            cur.execute(
                "DELETE FROM chunks WHERE knowledge_id = %s AND parent_chunk_id IS NOT NULL",
                (knowledge_id,),
            )
            cur.execute("DELETE FROM chunks WHERE knowledge_id = %s", (knowledge_id,))
            cur.executemany(
                """
                INSERT INTO chunks (
                    id, tenant_id, knowledge_base_id, knowledge_id, chunk_type,
                    chunk_index, parent_chunk_id, content, content_hash, image_info
                ) VALUES (%s, %s, %s, %s, %s, %s, %s, %s, %s, %s)
                """,
                [
                    (
                        chunk_ids[index],
                        tenant_id,
                        kb_id,
                        knowledge_id,
                        piece.chunk_type,
                        index,
                        None if piece.parent_index is None else parent_ids[piece.parent_index],
                        piece.content,
                        hashlib.sha256(piece.content.encode("utf-8")).hexdigest(),
                        Json(image_info) if index == 0 and image_info else None,
                    )
                    for index, piece in enumerate(planned)
                ],
            )
            vectorstore.delete_by_knowledge_ids([knowledge_id])
            vectorstore.upsert_chunks(
                [
                    vectorstore.ChunkPoint(
                        chunk_id=chunk_ids[index],
                        tenant_id=tenant_id,
                        knowledge_base_id=kb_id,
                        knowledge_id=knowledge_id,
                        chunk_index=index,
                        chunk_type=piece.chunk_type,
                        text=piece.content,
                        vector=vector_by_piece[index],
                    )
                    for index, piece in enumerate(planned)
                    if index in vector_by_piece
                ]
            )
            cur.execute(
                """
                UPDATE knowledges
                SET parse_status = 'completed', enable_status = 'enabled',
                    error_message = NULL, updated_at = CURRENT_TIMESTAMP
                WHERE id = %s AND deleted_at IS NULL AND parse_status = 'processing'
                RETURNING id
                """,
                (knowledge_id,),
            )
            finished = cur.fetchone()
        if finished is None:
            conn.rollback()
            vectorstore.delete_by_knowledge_ids([knowledge_id])
            log.info("knowledge %s was deleted or reset during processing, discarded", knowledge_id)
            return
        conn.commit()
    log.info(
        "indexed knowledge %s: %s chunks, dim=%s",
        knowledge_id,
        len(planned),
        len(vectors[0]) if vectors else 0,
    )


def image_caption(file_name: str, ocr_text: str) -> str:
    lines = [line.strip() for line in (ocr_text or "").splitlines() if line.strip()]
    if not lines:
        return f"图片 {file_name}"
    if len(lines) == 1:
        return f"图片中的文字是：{lines[0]}"[:80]
    return f"图片中写着「{lines[0]}」，还有「{lines[1]}」。"[:80]


def requeue_or_fail(client: redis.Redis, task: dict, exc: Exception) -> None:
    attempt = int(task.get("attempt") or 1)
    max_retry = int(task.get("max_retry") or 3)
    if attempt < max_retry:
        task["attempt"] = attempt + 1
        if task.get("type") == "document:process":
            _reset_pending(task)
        client.rpush(
            QUEUE_PREFIX + (task.get("queue") or "default") + ":retry",
            json.dumps(task, ensure_ascii=False, default=str),
        )
        log.info("requeued task_id=%s attempt=%s/%s", task.get("task_id"), task["attempt"], max_retry)
        return
    archive(client, task, f"TASK_FAILED: {type(exc).__name__}: {str(exc)[:300]}")


def _active_record(task: dict) -> dict:
    payload = task.get("payload") or {}
    return {
        "id": str(task.get("task_id") or ""),
        "task_id": str(task.get("task_id") or ""),
        "queue": task.get("queue") or "default",
        "type": task.get("type"),
        "tenant_id": task.get("tenant_id"),
        "knowledge_id": payload.get("knowledge_id"),
        "knowledge_base_id": payload.get("knowledge_base_id"),
        "retried": int(task.get("attempt") or 1),
        "max_retry": int(task.get("max_retry") or 3),
        "started_at": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
        "task": task,
    }


def archive(client: redis.Redis, task: dict, message: str) -> None:
    queue = str(task.get("queue") or "default")
    task_id = str(task.get("task_id") or uuid.uuid4())
    payload = task.get("payload") or {}
    record = {
        "id": task_id,
        "task_id": task_id,
        "queue": queue,
        "type": task.get("type") or "unknown",
        "last_error": str(message)[:500],
        "last_failed_at": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
        "retried": int(task.get("attempt") or 1),
        "max_retry": int(task.get("max_retry") or 3),
        "tenant_id": task.get("tenant_id"),
        "knowledge_id": payload.get("knowledge_id"),
        "knowledge_base_id": payload.get("knowledge_base_id"),
        "task": task,
    }
    client.rpush(f"funkb:dlq:{queue}", json.dumps(record, ensure_ascii=False, default=str))
    _mark_failed(task, str(message)[:500])


def _reset_pending(task: dict) -> None:
    knowledge_id = (task.get("payload") or {}).get("knowledge_id")
    if not knowledge_id:
        return
    with db.connect() as conn:
        conn.execute(
            """
            UPDATE knowledges SET parse_status = 'pending', updated_at = CURRENT_TIMESTAMP
            WHERE id = %s AND parse_status = 'processing'
            """,
            (knowledge_id,),
        )
        conn.commit()


def _mark_failed(task: dict, message: str) -> None:
    if task.get("type") != "document:process":
        return
    knowledge_id = (task.get("payload") or {}).get("knowledge_id")
    if not knowledge_id:
        return
    try:
        with db.connect() as conn:
            conn.execute(
                """
                UPDATE knowledges
                SET parse_status = 'failed', error_message = %s, updated_at = CURRENT_TIMESTAMP
                WHERE id = %s AND parse_status IN ('pending', 'processing')
                """,
                (message, knowledge_id),
            )
            conn.commit()
    except Exception:
        log.exception("failed to mark knowledge %s failed", knowledge_id)


if __name__ == "__main__":
    main()
