#!/bin/bash
# Проверка настоящего OpenAI API классами «Общей Искорки». Тратит деньги, поэтому:
#   tools/paid_check.sh          только показывает оценку, ничего не отправляет
#   tools/paid_check.sh --yes    запускает; предел $0.6328 за всё время, общий для всех платных проверок (счёт — run/paid-check/spend.json)
#   … --yes --only-voice         только озвучивание готовых итогов, без постройки дома
#   … --yes --memory             долгая память чатом и голосом, приветствие и слова перед делом, около $0.06
#   … --memory --only-voice      то же только голосом, около $0.05; --left=0.05 уменьшает предел этого запуска;
#                                --starts — без длинного разговора, только новые с готовыми итогами
#   … --yes --weak               13 коротких разговоров о том, что голос пересказывал неверно (итоги готовые), около $0.055
# Ключ — в переменной окружения ISKORKA_OPENAI_API_KEY; на диск и на экран он не попадает.
# Фразы для проверки создаёт tools/make_phrases.sh.
set -euo pipefail
cd "$(dirname "$0")/.."
tools/setup.sh
. tools/env.sh
# Gradle ключ не видит: он нужен только самой проверке.
(cd mod && env -u ISKORKA_OPENAI_API_KEY ./gradlew -q --console=plain :shared:checkClasspath)
exec "$JAVA_HOME/bin/java" ${ISKORKA_FAKE_API:+-Diskorka.api=$ISKORKA_FAKE_API} -cp "$(cat run/paid-check/classpath)" dev.iskorka.shared.server.PaidCheck "$PWD" "$@"
