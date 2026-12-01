# Обновления через GitHub — план реализации

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** IDE сама проверяет новые версии CC GUI Tweaks в GitHub Releases и ставит их.

**Architecture:** `build.py release` публикует релиз с `cc-gui-tweaks.jar` и `updatePlugins.xml` (свой репозиторий
плагинов IntelliJ). IDE читает `releases/latest/download/updatePlugins.xml`. Плагин при старте один раз прописывает
этот адрес в `UpdateSettings.getStoredPluginHosts()`.

**Tech Stack:** Python 3 stdlib (urllib, unittest), Java 21 + IntelliJ Platform API, GitHub REST API.

**Spec:** `docs/superpowers/specs/2026-12-01-github-updates-design.md`

## Global Constraints

- Репозиторий: `Uximy/cc-gui-tweaks`; адрес для IDE: `https://github.com/Uximy/cc-gui-tweaks/releases/latest/download/updatePlugins.xml`.
- Тег релиза: `v<версия>`, версия — как сейчас в `build.py`: `1.0.` + `%y%m%d%H%M%S`.
- Ссылка на jar в xml — на конкретный тег: `https://github.com/Uximy/cc-gui-tweaks/releases/download/v<версия>/cc-gui-tweaks.jar`.
- `since-build` в xml берётся из `resources/META-INF/plugin.xml` (сейчас `243`), не дублируется.
- Id плагина: `local.cc-gui-tweaks`.
- Токен никогда не печатается и не пишется в файлы/лог.
- Без новых зависимостей: ни `gh`, ни pip-пакетов.
- `build.py install` (горячее обновление для разработки) не меняется.
- Сборка компилируется на `C:\Program Files\JetBrains\WebStorm 2024.3.2.1` (фактически сборка 263).

## Review Focus

- Релиз публикуется наполовину (jar загрузился, xml — нет): `latest` не должен указывать на такой релиз → создаём черновик, грузим оба файла, только потом снимаем `draft`. Тест: `test_release_steps_order`.
- Незакоммиченные или незапушенные изменения: релиз не создаётся, понятное сообщение. Тест: `test_preflight_refuses_dirty` / `test_preflight_refuses_unpushed`.
- Нет токена (ни `GITHUB_TOKEN`, ни git credential): понятная ошибка до сборки, без трассировки. Тест: `test_token_missing`.
- Пользователь удалил адрес репозитория в IDE: плагин его не возвращает (флаг `ccGuiTweaks.repoAdded`). Проверка вручную в Task 3.
- Описание в xml с `<`, `&` из plugin.xml: xml остаётся валидным. Тест: `test_update_xml_is_valid_and_escaped`.

---

### Task 1: `updatePlugins.xml` и команда `release` в build.py

**Files:**
- Modify: `build.py` (новые функции + ветка `release` в `__main__`, обновить docstring)
- Create: `tests/test_build.py` (unittest, импортирует `build` из корня; запуск `python -I -m unittest discover -s tests -t .` из корня — `-I` убирает cwd из sys.path, поэтому тест сам добавляет корень репо в `sys.path`)

**Interfaces:**
- Produces (в `build.py`):
  - `REPO = 'Uximy/cc-gui-tweaks'`, `UPDATES_URL = 'https://github.com/' + REPO + '/releases/latest/download/updatePlugins.xml'`
  - `since_build(plugin_xml: str) -> str` — значение атрибута `since-build`.
  - `jar_url(version: str) -> str`
  - `update_xml(version: str, since: str, name: str, description: str) -> str` — `<plugins><plugin id=… url=… version=…><idea-version since-build=…/><name/><description/></plugin></plugins>`, значения экранированы (`xml.sax.saxutils.escape`/`quoteattr`).
  - `preflight(run=subprocess.run) -> None` — `SystemExit` с текстом, если `git status --porcelain` не пуст или `git branch -r --contains HEAD` пуст (перед этим `git fetch --quiet`).
  - `github_token(env=os.environ, run=subprocess.run) -> str` — `GITHUB_TOKEN`, иначе `git credential fill` с `protocol=https\nhost=github.com\n\n` и поле `password=`; если пусто — `SystemExit('нет токена GitHub: …')`. Для `git credential fill` выставить `GIT_TERMINAL_PROMPT=0`, чтобы не повиснуть на вопросе.
  - `publish(version: str, files: list[tuple[str, str, str]], token: str, api=_api) -> str` — `files` = `(путь, имя, content-type)`; порядок вызовов `api`: `POST /repos/{REPO}/releases` с `draft: true`, `tag_name: v<версия>`, `target_commitish: <sha HEAD>` → загрузка каждого файла на `upload_url` → `PATCH /releases/{id}` с `draft: false`. Возвращает `html_url`. При ошибке загрузки черновик удаляется (`DELETE /releases/{id}`).
  - `_api(method: str, url: str, token: str, body: bytes | None, content_type: str) -> dict` — urllib, заголовки `Authorization: Bearer`, `Accept: application/vnd.github+json`, `User-Agent: cc-gui-tweaks-build`.
  - CLI: `python -I build.py release` → preflight → token → build → пишет `build/updatePlugins.xml` → копирует jar в `dist/` → publish → печатает ссылку на релиз.

- [ ] **Step 1: Тесты** в `tests/test_build.py`:
  - `test_since_build`: `since_build('<idea-version since-build="243"/>') == '243'`.
  - `test_update_xml_is_valid_and_escaped`: `ElementTree.fromstring(update_xml('1.0.1', '243', 'A&B', 'x < y'))`; у `plugin` `id == 'local.cc-gui-tweaks'`, `version == '1.0.1'`, `url == 'https://github.com/Uximy/cc-gui-tweaks/releases/download/v1.0.1/cc-gui-tweaks.jar'`; `idea-version@since-build == '243'`; `name.text == 'A&B'`, `description.text == 'x < y'`.
  - `test_preflight_refuses_dirty` / `test_preflight_refuses_unpushed`: фейковый `run`, возвращающий `CompletedProcess` с нужным stdout → `assertRaises(SystemExit)`; `test_preflight_ok` — не бросает.
  - `test_token_from_env`, `test_token_from_credential` (stdout `protocol=https\nhost=github.com\nusername=u\npassword=tok\n` → `'tok'`), `test_token_missing` → `SystemExit`.
  - `test_release_steps_order`: фейковый `api` пишет `(method, url)` в список; ожидаем `POST …/releases` (тело содержит `"draft": true`), два `POST` на uploads с `?name=cc-gui-tweaks.jar` и `?name=updatePlugins.xml`, затем `PATCH` с `"draft": false`. Вариант с исключением на второй загрузке → последний вызов `DELETE`, исключение пробрасывается.
- [ ] **Step 2:** `python -I -m unittest discover -s tests -t . -v` → FAIL (`AttributeError`/`ImportError`).
- [ ] **Step 3:** Реализовать функции из Interfaces в `build.py`. `name`/`description` для xml брать из `resources/META-INF/plugin.xml` (`<name>`, содержимое CDATA описания).
- [ ] **Step 4:** Тесты → все PASS. Плюс `python -I build.py` по-прежнему собирает jar.
- [ ] **Step 5: Commit** `build.py tests/test_build.py` — «build.py: команда release — релиз на GitHub с updatePlugins.xml».

### Task 2: Первый релиз и проверка, что IDE его видит (спайк-проверка подхода A)

**Interfaces:** Consumes `python -I build.py release` из Task 1.

- [ ] **Step 1:** `git push` (нужно для preflight; **спросить пользователя перед пушем**).
- [ ] **Step 2:** `python -I build.py release` → печатает ссылку на релиз `v1.0.<…>`.
- [ ] **Step 3:** `curl -sL https://github.com/Uximy/cc-gui-tweaks/releases/latest/download/updatePlugins.xml` → тот самый xml с новой версией; `curl -sLI <jar_url>` → 200.
- [ ] **Step 4:** Пользователь в IDE: Настройки → Плагины → ⚙ → Управление репозиториями → добавить `UPDATES_URL`; затем ⚙ → «Проверить обновления». Ожидаем: CC GUI Tweaks предлагает обновление до версии релиза (установлена `1.0.261201204356`, релиз новее). Поставить, в `idea.log` — `cc-gui-tweaks: запущен, версия <релиз>`.
- [ ] **Step 5:** Если IDE не видит обновление из-за перенаправления — остановиться и вернуться к пользователю с вариантом B (xml в ветке main); остальные задачи не начинать.

### Task 3: Плагин сам прописывает репозиторий

**Files:**
- Create: `src/local/ccguitweaks/UpdateSource.java`
- Modify: `src/local/ccguitweaks/Tweaks.java:98` (после `Updater.start();` — `UpdateSource.ensure();`)

**Interfaces:**
- Produces: `final class UpdateSource { static final String URL = "https://github.com/Uximy/cc-gui-tweaks/releases/latest/download/updatePlugins.xml"; static void ensure(); }`

- [ ] **Step 1:** Реализовать `ensure()`: если `PropertiesComponent.getInstance().getBoolean("ccGuiTweaks.repoAdded")` — выход. Иначе в EDT (`ApplicationManager.getApplication().invokeLater`) взять `UpdateSettings.getInstance().getStoredPluginHosts()`; если адреса нет — `add(URL)` и `LOG.info(P + "добавлен источник обновлений " + URL)`; в любом случае выставить флаг `true`. Исключения ловить и писать в лог `info`, старт плагина не ломать.
- [ ] **Step 2:** Удалить адрес, добавленный руками в Task 2, и флаг ещё не выставлен → `python -I build.py install "$APPDATA/JetBrains/WebStorm2026.3"` → в `idea.log` «добавлен источник обновлений», адрес снова в списке репозиториев IDE.
- [ ] **Step 3:** Удалить адрес руками ещё раз, снова `install` → строки в логе нет, адрес не вернулся.
- [ ] **Step 4: Commit** `UpdateSource.java Tweaks.java` — «Плагин сам добавляет GitHub как источник обновлений».

### Task 4: Документация и финальный релиз

**Files:**
- Modify: `README.md` (раздел «Установка» — про автообновления; «Сборка» — команда `release`; «Структура проекта» — `UpdateSource.java`, `tests/`)
- Modify: `dist/Как установить CC GUI Tweaks.txt:85-88` (ОБНОВЛЕНИЕ: «После первой установки IDE сама находит новые версии на GitHub: Settings → Plugins покажет «Update». Вручную — как раньше, Install Plugin from Disk.»)
- Modify: `docs/ARCHITECTURE.md` (подраздел «Обновления через GitHub» рядом с `Updater`)

- [ ] **Step 1:** Обновить три файла.
- [ ] **Step 2: Commit** — «Документация: обновления через GitHub».
- [ ] **Step 3:** `git push` (спросить), `python -I build.py release` → IDE предлагает и ставит обновление сама (адрес уже прописан плагином из Task 3), в `idea.log` новая версия.
