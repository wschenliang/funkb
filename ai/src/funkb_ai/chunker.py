"""按结构边界切块：标题 > 段落 > 行 > 句子（含中文标点）> 子句 > 空格 > 字符。"""

import re

DEFAULT_CHUNK_SIZE = 512
DEFAULT_CHUNK_OVERLAP = 50

_SEPARATORS = [
    re.compile(r"\n(?=#{1,6}\s)"),
    re.compile(r"\n[ \t]*\n+"),
    re.compile(r"\n"),
    re.compile(r"[。！？!?；;…]+[”’」』）)]*|\.(?=\s)"),
    re.compile(r"[，,、：:]"),
    re.compile(r"\s+"),
]
_HEADING = re.compile(r"\s*#{1,6}\s")


class PlannedChunk:
    """一次入库要写入的分块。parent 只作回扩上下文，不写入向量库。"""

    def __init__(self, content: str, chunk_type: str = "text", parent_index: int | None = None):
        self.content = content
        self.chunk_type = chunk_type
        self.parent_index = parent_index


def plan_chunks(text: str, chunking_config: dict | None) -> list[PlannedChunk]:
    """按知识库配置切块。开启父子时先切父块再切子块；strategy=heading 时按标题成段。"""
    config = chunking_config or {}
    if _enabled(config.get("enable_parent_child")):
        return _parent_child(text, config)
    size, overlap = chunk_params(config)
    if str(config.get("strategy") or "").lower() == "heading":
        parts = _heading_chunks(text, size, overlap)
    else:
        parts = split_text(text, size, overlap)
    return [PlannedChunk(part) for part in parts]


def _enabled(value) -> bool:
    if isinstance(value, str):
        return value.strip().lower() in {"1", "true", "yes", "on"}
    return bool(value)


def _heading_chunks(text: str, size: int, overlap: int) -> list[str]:
    sections = _split_headings(text)
    chunks: list[str] = []
    for section in sections:
        if len(section) <= size:
            chunks.append(section)
        else:
            chunks.extend(split_text(section, size, overlap))
    return chunks


def _split_headings(text: str) -> list[str]:
    cleaned = _normalize(text)
    parts = re.split(r"(?m)(?=^#{1,6} )", cleaned)
    return [part.strip() for part in parts if part and part.strip()]


def _parent_child(text: str, config: dict) -> list[PlannedChunk]:
    parent_size = max(int(config.get("parent_chunk_size") or 4096), 200)
    child_size = max(int(config.get("child_chunk_size") or config.get("chunk_size") or 384), 50)
    if child_size > parent_size:
        child_size = parent_size
    overlap = config.get("chunk_overlap")
    overlap = DEFAULT_CHUNK_OVERLAP if overlap is None else int(overlap)
    overlap = max(0, min(overlap, child_size // 2))
    if str(config.get("strategy") or "").lower() == "heading":
        parents = _heading_chunks(text, parent_size, 0)
    else:
        parents = split_text(text, parent_size, 0)
    planned: list[PlannedChunk] = []
    for parent in parents:
        parent_index = len(planned)
        planned.append(PlannedChunk(parent, "parent", None))
        children = split_text(parent, child_size, overlap) or [parent]
        for child in children:
            planned.append(PlannedChunk(child, "text", parent_index))
    return planned


def chunk_params(chunking_config: dict | None) -> tuple[int, int]:
    config = chunking_config or {}
    size = int(config.get("chunk_size") or DEFAULT_CHUNK_SIZE)
    overlap = config.get("chunk_overlap")
    overlap = DEFAULT_CHUNK_OVERLAP if overlap is None else int(overlap)
    size = max(size, 50)
    overlap = max(0, min(overlap, size // 2))
    return size, overlap


def split_text(text: str, size: int = DEFAULT_CHUNK_SIZE, overlap: int = DEFAULT_CHUNK_OVERLAP) -> list[str]:
    cleaned = _normalize(text)
    if not cleaned:
        return []
    if len(cleaned) <= size:
        return [cleaned]
    if overlap >= size:
        overlap = 0
    return _merge(_split(cleaned, 0, size), size, overlap)


def _normalize(text: str) -> str:
    text = text.replace("\r\n", "\n").replace("\r", "\n").replace("\x00", "")
    text = re.sub(r"[ \t]+\n", "\n", text)
    text = re.sub(r"\n{3,}", "\n\n", text)
    return text.strip()


def _split(text: str, level: int, size: int) -> list[str]:
    if len(text) <= size:
        return [text]
    if level >= len(_SEPARATORS):
        return [text[i : i + size] for i in range(0, len(text), size)]
    parts = _cut_after(text, _SEPARATORS[level])
    if len(parts) == 1:
        return _split(text, level + 1, size)
    pieces: list[str] = []
    for part in parts:
        pieces.extend(_split(part, level + 1, size) if len(part) > size else [part])
    return pieces


def _cut_after(text: str, pattern: re.Pattern) -> list[str]:
    """在每个分隔符之后切开，分隔符留在前一段，拼回去与原文一致。"""
    parts: list[str] = []
    start = 0
    for match in pattern.finditer(text):
        end = match.end()
        if end <= start or end >= len(text):
            continue
        parts.append(text[start:end])
        start = end
    parts.append(text[start:])
    return [p for p in parts if p]


def _merge(pieces: list[str], size: int, overlap: int) -> list[str]:
    chunks: list[str] = []
    current: list[str] = []
    current_len = 0

    def flush() -> None:
        content = "".join(current).strip()
        if content:
            chunks.append(content)

    for piece in pieces:
        starts_section = bool(_HEADING.match(piece)) and current_len >= size * 0.3
        if current and (current_len + len(piece) > size or starts_section):
            flush()
            tail = [] if starts_section else _overlap_tail(current, overlap)
            tail_len = sum(len(p) for p in tail)
            if tail_len + len(piece) > size:
                tail, tail_len = [], 0
            current, current_len = tail, tail_len
        current.append(piece)
        current_len += len(piece)
    flush()
    return chunks


def _overlap_tail(pieces: list[str], overlap: int) -> list[str]:
    if overlap <= 0:
        return []
    tail: list[str] = []
    total = 0
    for piece in reversed(pieces):
        if total + len(piece) > overlap:
            break
        tail.insert(0, piece)
        total += len(piece)
    if not tail:
        last = pieces[-1]
        tail = [last[-overlap:]]
    return tail
