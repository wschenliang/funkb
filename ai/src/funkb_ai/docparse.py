"""把上传的源文件转成 Markdown 文本（markitdown，进程内）。"""

import logging
import os
import re
import shutil
import subprocess
import tempfile
import unicodedata
from pathlib import Path

from funkb_ai.config import settings

log = logging.getLogger("funkb.docparse")

PLAIN_TYPES = {"txt", "md", "markdown"}
MARKITDOWN_TYPES = {"pdf", "docx", "xlsx", "xls", "pptx", "html", "htm", "epub", "csv", "json"}
IMAGE_TYPES = {"png", "jpg", "jpeg", "gif", "bmp", "webp", "tif", "tiff", "svg"}
SUPPORTED_TYPES = PLAIN_TYPES | MARKITDOWN_TYPES | {"doc"}

_markitdown = None


class ParseError(Exception):
    """解析失败；`str(e)` 直接写入 knowledges.error_message。"""


def resolve_local_path(stored_path: str) -> Path:
    prefix = "local://"
    if not stored_path or not stored_path.startswith(prefix):
        raise ParseError(f"UNSUPPORTED_STORAGE_PATH: {stored_path}")
    base = settings.storage_dir.resolve()
    path = (base / stored_path[len(prefix) :]).resolve()
    if not path.is_relative_to(base):
        raise ParseError("INVALID_FILE_PATH: path escapes storage directory")
    if not path.is_file():
        raise ParseError(f"FILE_NOT_FOUND: {stored_path}")
    return path


def file_type_of(file_type: str | None, file_name: str | None, path: Path) -> str:
    for candidate in (file_type, Path(file_name or "").suffix, path.suffix):
        value = (candidate or "").lower().lstrip(".")
        if value:
            return value
    return ""


def ocr_binary() -> Path | None:
    configured = os.getenv("FUNKB_OCR_BIN", "").strip()
    candidates = []
    if configured:
        candidates.append(Path(configured))
    candidates.append(Path.home() / ".funkb" / "macos_ocr")
    candidates.append(Path(__file__).resolve().parents[2] / "tools" / "macos_ocr")
    for candidate in candidates:
        if candidate.is_file() and os.access(candidate, os.X_OK):
            return candidate
    return None


def recognize_image_text(path: Path) -> str:
    """用本机 Vision OCR 读图片里的文字。没有识别程序时返回空字符串。"""
    binary = ocr_binary()
    if binary is None:
        log.warning("ocr binary missing, image text left empty")
        return ""
    try:
        result = subprocess.run(
            [str(binary), str(path)],
            capture_output=True,
            text=True,
            timeout=30,
            check=False,
        )
    except (OSError, subprocess.TimeoutExpired) as exc:
        log.warning("ocr failed for %s: %s", path.name, exc)
        return ""
    if result.returncode != 0:
        log.warning("ocr failed for %s: %s", path.name, (result.stderr or "")[:200])
        return ""
    return result.stdout.strip()


def parse_to_markdown(path: Path, file_type: str) -> str:
    if file_type in IMAGE_TYPES:
        raise ParseError("IMAGE_NOT_SUPPORTED_YET")
    if file_type not in SUPPORTED_TYPES:
        raise ParseError(f"UNSUPPORTED_FILE_TYPE: {file_type or 'unknown'}")
    if file_type in PLAIN_TYPES:
        text = _read_text(path)
    elif file_type == "doc":
        text = _parse_doc(path)
    else:
        text = _markitdown_convert(path, file_type)
    return normalize_cjk(text)


# PDF 字体映射常把汉字解成康熙部首/兼容汉字（如 U+2F00「⼀」），不归一化会让 BM25 对不上。
# 只处理这几个区段，整体 NFKC 会把中文全角标点也改成半角。
_CJK_COMPAT = re.compile("[\u2e80-\u2eff\u2f00-\u2fdf\uf900-\ufaff]")


def normalize_cjk(text: str) -> str:
    return _CJK_COMPAT.sub(lambda m: unicodedata.normalize("NFKC", m.group()), text)


def _read_text(path: Path) -> str:
    raw = path.read_bytes()
    for encoding in ("utf-8-sig", "gb18030"):
        try:
            return raw.decode(encoding)
        except UnicodeDecodeError:
            continue
    return raw.decode("utf-8", errors="replace")


def _get_markitdown():
    global _markitdown
    if _markitdown is None:
        from markitdown import MarkItDown

        _markitdown = MarkItDown(enable_plugins=False)
    return _markitdown


def _markitdown_convert(path: Path, file_type: str) -> str:
    from markitdown import StreamInfo

    try:
        with path.open("rb") as stream:
            result = _get_markitdown().convert_stream(
                stream, stream_info=StreamInfo(extension=f".{file_type}", filename=path.name)
            )
    except Exception as exc:
        log.exception("markitdown failed on %s", path)
        raise ParseError(f"PARSE_FAILED ({file_type}): {type(exc).__name__}: {str(exc)[:300]}") from exc
    return result.text_content or ""


def _parse_doc(path: Path) -> str:
    """旧版 .doc：先用 LibreOffice 或 macOS textutil 转成 docx，再走 markitdown。"""
    with tempfile.TemporaryDirectory(prefix="funkb-doc-") as tmp:
        target = Path(tmp) / (path.stem + ".docx")
        soffice = shutil.which("soffice") or shutil.which("libreoffice")
        textutil = shutil.which("textutil")
        if soffice:
            cmd = [soffice, "--headless", "--convert-to", "docx", "--outdir", tmp, str(path)]
        elif textutil:
            cmd = [textutil, "-convert", "docx", "-output", str(target), str(path)]
        else:
            raise ParseError("DOC_CONVERTER_UNAVAILABLE: install LibreOffice to parse .doc files")
        try:
            subprocess.run(cmd, check=True, capture_output=True, timeout=120)
        except (subprocess.CalledProcessError, subprocess.TimeoutExpired) as exc:
            raise ParseError(f"PARSE_FAILED (doc): conversion failed: {exc}") from exc
        if not target.is_file():
            raise ParseError("PARSE_FAILED (doc): converter produced no output")
        return _markitdown_convert(target, "docx")
