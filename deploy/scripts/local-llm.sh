#!/usr/bin/env bash
# 本机模型服务：用 llama.cpp 加载 Ollama 已下载的 GGUF，提供 OpenAI 兼容接口。
# 本机 Homebrew Ollama 0.30.6 缺少 llama-server，Metal 后端在 macOS 14 初始化失败，因此走 CPU。
#   向量 bge-m3      -> http://127.0.0.1:8091/v1
#   对话 qwen2.5:3b  -> http://127.0.0.1:8092/v1
# 用法：deploy/scripts/local-llm.sh start|stop|status
set -euo pipefail

LLAMA_DIR="${FUNKB_LLAMA_DIR:-$HOME/.funkb/llamacpp}"
BLOBS="${OLLAMA_MODELS:-$HOME/.ollama/models}/blobs"
LOG_DIR="${FUNKB_LOG_DIR:-/tmp}"
EMBED_GGUF="$BLOBS/sha256-daec91ffb5dd0c27411bd71f29932917c49cf529a641d0168496c3a501e3062c"
CHAT_GGUF="$BLOBS/sha256-5ee4f07cdb9beadbbb293e85803c569b01bd37ed059d2715faa7bb405f31caa6"

start() {
  if ! pgrep -f "llama-server.*--port 8091" >/dev/null; then
    nohup "$LLAMA_DIR/llama-server" --device none -ngl 0 -m "$EMBED_GGUF" --embedding \
      --alias bge-m3:latest --host 127.0.0.1 --port 8091 -c 8192 -b 4096 -ub 4096 --parallel 2 \
      >"$LOG_DIR/llama-embed.log" 2>&1 &
  fi
  if ! pgrep -f "llama-server.*--port 8092" >/dev/null; then
    nohup "$LLAMA_DIR/llama-server" --device none -ngl 0 -m "$CHAT_GGUF" \
      --alias qwen2.5:3b --host 127.0.0.1 --port 8092 -c 8192 --parallel 2 --jinja \
      >"$LOG_DIR/llama-chat.log" 2>&1 &
  fi
  status
}

stop() {
  pkill -f "llama-server.*--port 809[12]" || true
}

status() {
  for port in 8091 8092; do
    for _ in $(seq 1 30); do
      curl -sf "http://127.0.0.1:$port/health" >/dev/null && break
      sleep 1
    done
    echo "$port: $(curl -s -m 2 "http://127.0.0.1:$port/health" || echo down)"
  done
}

"${1:-start}"
