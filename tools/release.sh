#!/bin/bash
# Сборка для выпуска: тесты и готовые dist/iskorka-<версия>.jar (личная) и dist/iskorka-server-<версия>.jar (общая) с контрольными суммами. Ничего не публикует.
set -euo pipefail
cd "$(dirname "$0")/.."
tools/setup.sh
. tools/env.sh
.venv/bin/python -m pytest -q tests & PYTEST=$!
(cd mod && ./gradlew -q --console=plain clean test jar :shared:jar)
wait $PYTEST
mkdir -p dist
release() { # имя, свойство с версией, папка сборки
  local jar="$1-$(sed -n "s/^$2=//p" mod/gradle.properties).jar"
  cp "$3/build/libs/$jar" dist/
  (cd dist && shasum -a 256 "$jar" | tee "$jar.sha256")
  echo "Готово: $ROOT/dist/$jar"
}
release iskorka version mod
release iskorka-server shared_version mod/shared
