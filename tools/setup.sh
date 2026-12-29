#!/bin/bash
# Ставит Java и Python внутрь проекта (.tools, .venv), если их ещё нет.
set -uo pipefail
cd "$(dirname "$0")/.." && . tools/env.sh || exit 1
T="$ROOT/.tools"; mkdir -p "$T"
say() { printf '\033[1;36m⚡ %s\033[0m\n' "$*"; }
die() { printf '\033[1;31m✗ %s\033[0m\n' "$*"; exit 1; }

if [ ! -x "$JAVA_HOME/bin/java" ]; then
  say "Скачиваю Java 25 в .tools (один раз)"
  curl -fL# -o "$T/jdk.tgz" "https://api.adoptium.net/v3/binary/version/$JDK/mac/aarch64/jdk/hotspot/normal/eclipse" && tar xzf "$T/jdk.tgz" -C "$T" || die "Java не скачалась"
  rm -f "$T/jdk.tgz"
fi
if ! .venv/bin/python -c 'import aiortc, websockets, numpy, pytest' 2>/dev/null; then
  say "Готовлю Python для моста (один раз)"
  UV="$(command -v uv || true)"
  if [ -z "$UV" ]; then
    curl -fsSL https://github.com/astral-sh/uv/releases/latest/download/uv-aarch64-apple-darwin.tar.gz | tar xz -C "$T" || die "uv не скачался"
    UV="$T/uv-aarch64-apple-darwin/uv"
  fi
  "$UV" venv -q --clear --managed-python --python 3.12 .venv && "$UV" pip install -q --python .venv/bin/python -r bridge/requirements.txt || die "Python не подготовился"
fi
