import os
from dataclasses import dataclass, field
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[3]


@dataclass(frozen=True)
class Settings:
    database_url: str = field(
        default_factory=lambda: os.getenv("DATABASE_URL", "postgresql://funkb:funkb@localhost:5432/funkb")
    )
    redis_host: str = field(default_factory=lambda: os.getenv("REDIS_HOST", "localhost"))
    redis_port: int = field(default_factory=lambda: int(os.getenv("REDIS_PORT", "6380")))
    redis_password: str = field(default_factory=lambda: os.getenv("REDIS_PASSWORD", "funkb"))
    qdrant_url: str = field(default_factory=lambda: os.getenv("QDRANT_URL", "http://localhost:6333"))
    ollama_base_url: str = field(
        default_factory=lambda: os.getenv("FUNKB_OLLAMA_BASE_URL", "http://127.0.0.1:11434")
    )
    storage_dir: Path = field(
        default_factory=lambda: Path(
            os.getenv("FUNKB_STORAGE_LOCAL_DIR", str(REPO_ROOT / "platform" / "data" / "files"))
        )
    )
    embed_batch_size: int = field(default_factory=lambda: int(os.getenv("FUNKB_EMBED_BATCH_SIZE", "16")))
    http_timeout: float = field(default_factory=lambda: float(os.getenv("FUNKB_HTTP_TIMEOUT", "120")))
    jwt_secret: str = field(
        default_factory=lambda: os.getenv("FUNKB_AUTH_JWT_SECRET", "funkb-dev-jwt-secret-change-me-32bytes")
    )


settings = Settings()
