#!/bin/bash
# Проверка настоящего OpenAI API классами «Общей Искорки». Тратит деньги, поэтому:
#   tools/paid_check.sh          только показывает оценку, ничего не отправляет
#   tools/paid_check.sh --yes    запускает; предел $0.50 за всё время, общий для всех платных проверок (счёт — run/paid-check/spend.json)
#   … --yes --only-voice         только озвучивание готовых итогов, без постройки дома
# Ключ — в переменной окружения ISKORKA_OPENAI_API_KEY; на диск и на экран он не попадает.
# Фразы для проверки создаёт tools/make_phrases.sh.
set -euo pipefail
cd "$(dirname "$0")/.."
tools/setup.sh
. tools/env.sh
# Gradle ключ не видит: он нужен только самой проверке.
(cd mod && env -u ISKORKA_OPENAI_API_KEY ./gradlew -q --console=plain :shared:checkClasspath)
exec "$JAVA_HOME/bin/java" ${ISKORKA_FAKE_API:+-Diskorka.api=$ISKORKA_FAKE_API} -cp "$(cat run/paid-check/classpath)" dev.iskorka.shared.server.PaidCheck "$PWD" "$@"
