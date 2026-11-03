"""解密 Java 平台写入数据库的 enc:v1 密钥。明文原样返回。"""

import base64
import hashlib

from cryptography.hazmat.primitives.ciphers.aead import AESGCM

from funkb_ai.config import settings

_PREFIX = "enc:v1:"


def reveal(value: str | None) -> str:
    text = value or ""
    if not text.startswith(_PREFIX):
        return text
    try:
        packed = base64.urlsafe_b64decode(text[len(_PREFIX) :] + "==")
        key = hashlib.sha256(settings.jwt_secret.encode()).digest()
        return AESGCM(key).decrypt(packed[:12], packed[12:], None).decode()
    except Exception:
        return ""
