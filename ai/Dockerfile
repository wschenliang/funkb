# AI 接口与入库 worker 共用这一镜像。
# 构建：docker build -t funkb-ai:0.1.0 ai
# worker 覆盖命令：python -m funkb_ai.worker
FROM python:3.11-slim-bookworm
WORKDIR /app
RUN apt-get update \
    && apt-get install -y --no-install-recommends curl \
    && rm -rf /var/lib/apt/lists/*
COPY pyproject.toml .
COPY src src
RUN pip install --no-cache-dir \
    "fastapi>=0.115" \
    "uvicorn>=0.32" \
    "redis>=5.2" \
    "qdrant-client>=1.13" \
    "psycopg[binary]>=3.2" \
    "markitdown[docx,pdf,pptx,xls,xlsx]>=0.1.9" \
    "httpx>=0.28.1" \
    "agentscope==2.0.11" \
    "cryptography>=42" \
    "python-docx>=1.2.0"
ENV PYTHONPATH=/app/src
EXPOSE 8090
HEALTHCHECK --interval=15s --timeout=5s --start-period=20s --retries=5 \
    CMD curl -fsS http://127.0.0.1:8090/internal/health || exit 1
CMD ["python", "-m", "uvicorn", "funkb_ai.main:app", "--host", "0.0.0.0", "--port", "8090"]
