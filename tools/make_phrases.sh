#!/bin/bash
# Создаёт фразы для проверок «Общей Искорки» голосом macOS: tests/audio/shared/phrases.json → .wav рядом. Вслух ничего не звучит.
# Записей в репозитории нет: системный голос принадлежит Apple. Нужен русский голос Milena, стоит в macOS или скачивается в её настройках.
set -euo pipefail
cd "$(dirname "$0")/../tests/audio/shared"
/usr/bin/python3 -c 'import json; [print(k + "\t" + v) for k, v in json.load(open("phrases.json", encoding="utf-8")).items()]' | while IFS=$'\t' read -r name text; do
  [ -s "$name.wav" ] || say -v Milena -r 165 -o "$name.wav" --file-format=WAVE --data-format=LEI16@24000 "$text"
done
