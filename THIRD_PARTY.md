# Чужие части

Код Искорки открыт по лицензии [MIT](LICENSE). Ниже то, что принадлежит другим.

## В готовых jar

Чужого кода, звуков, текстур и моделей в jar нет. Внутри только сама Искорка и её ядро. Игра, Fabric Loader и Fabric API ставятся отдельно.

## В этом репозитории

- `mod/gradlew`, `mod/gradlew.bat`, `mod/gradle/wrapper/gradle-wrapper.jar` — Gradle Wrapper, [Apache License 2.0](https://www.apache.org/licenses/LICENSE-2.0).
- Снимки в папках `gallery` сделаны в Minecraft. Графика игры принадлежит Mojang и Microsoft, снимки показаны по [Minecraft Usage Guidelines](https://www.minecraft.net/en-us/usage-guidelines). Лицензия MIT на графику игры не распространяется.

Записей голоса в репозитории нет. Фразы для проверок создаёт на своём Mac `tools/make_phrases.sh`; системные голоса macOS принадлежат Apple и подчиняются её условиям.

## Что личная Искорка скачивает при первом запуске

Эти программы приходят с сайтов их авторов в папку `iskorka` внутри папки игры. В jar их нет. Точные версии и контрольные суммы — в `bridge/requirements.lock`.

| Что | Лицензия |
|---|---|
| uv | MIT или Apache-2.0 |
| Python 3.12 (сборка python-build-standalone) | PSF-2.0 и лицензии её библиотек |
| aiortc, aioice, pylibsrtp, av, websockets, pycparser | BSD-3-Clause |
| FFmpeg и кодеки внутри пакета av | LGPL и GPL, часть под другими лицензиями |
| numpy | BSD-3-Clause и лицензии её частей |
| cryptography | Apache-2.0 или BSD-3-Clause |
| pyOpenSSL, google-crc32c | Apache-2.0 |
| cffi | MIT-0 |
| dnspython | ISC |
| ifaddr, pyee | MIT |
| typing_extensions | PSF-2.0 |

Codex CLI пользователь ставит сам. Это программа OpenAI, Apache-2.0.

Общая Искорка ничего не скачивает.

## Названия

Minecraft — товарный знак Microsoft. OpenAI, ChatGPT и Codex — товарные знаки OpenAI. Здесь они названы только затем, чтобы объяснить, с чем работает мод.
