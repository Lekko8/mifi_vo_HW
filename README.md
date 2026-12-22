# Task Tracker — итоговый CI/CD-проект

Учебный REST-сервис на Java 21 / Spring Boot 3.3 с полным конвейером CI/CD в GitHub Actions:
проверки безопасности → unit- и E2E-тесты → сборка multistage Docker-образа → публикация в
GitHub Container Registry → деплой опубликованного образа на удалённый Linux-сервер через Ansible.

[![CI/CD](https://github.com/Lekko8/mifi_vo_HW/actions/workflows/ci-cd.yml/badge.svg)](https://github.com/Lekko8/mifi_vo_HW/actions/workflows/ci-cd.yml)

## Стек

| Компонент | Версия / назначение |
|---|---|
| Java | 21 (Eclipse Temurin), Spring Boot 3.3.5 |
| Сборка | Maven, Surefire (unit), Failsafe (E2E) |
| Тесты | JUnit 5, MockMvc — 13 unit-тестов; HTTP E2E через API — 7 тестов |
| SAST | CodeQL (`security-extended`, Java) |
| SCA | Trivy (`fs`, сканирование зависимостей Maven) |
| Поиск секретов | Gitleaks (репозиторий и история коммитов) |
| Сканирование образа | Trivy (`image`, опционально) |
| Контейнеризация | Docker, multistage build |
| Registry | GitHub Container Registry — `ghcr.io/lekko8/mifi_vo_hw` |
| CI/CD | GitHub Actions |
| CD | Ansible (ansible-core, только `ansible.builtin`) |

## REST API

| Метод | Путь | Описание |
|---|---|---|
| `GET` | `/` | Веб-страница со списком задач |
| `GET` | `/api/tasks` | Список задач |
| `GET` | `/api/tasks/{id}` | Задача по идентификатору |
| `POST` | `/api/tasks` | Создать задачу `{"title": "..."}` |
| `PATCH` | `/api/tasks/{id}` | Изменить статус `{"done": true}` |
| `DELETE` | `/api/tasks/{id}` | Удалить задачу |
| `GET` | `/api/info` | Версия приложения, версия JVM, количество задач |
| `GET` | `/actuator/health` | Проверка живости: `{"status":"UP"}` |

Данные хранятся в памяти — при перезапуске контейнера список задач пустой (внешних зависимостей
нет, поэтому интеграционные тесты с БД не требуются; роль интеграционных выполняют MockMvc-тесты
веб-слоя, а сквозной сценарий — E2E-тесты против контейнера).

## Пайплайн

Файл: [`.github/workflows/ci-cd.yml`](.github/workflows/ci-cd.yml)

### Триггеры

| Событие | Фильтр | Что выполняется |
|---|---|---|
| `push` | ветка `main` | полный пайплайн: security → unit → docker+E2E → push в GHCR → deploy (Ansible) |
| `push` | тег `v*.*.*` | то же + semver-теги образа (`1.2.3`, `1.2`) |
| `pull_request` | в `main` | security → unit → docker+E2E; **без** push в registry и без деплоя |
| `workflow_dispatch` | — | ручной запуск полного пайплайна (удобно для передеплоя и демонстрации) |

### Jobs и порядок

```
secrets-scan ─┐
sast-codeql ──┼─► docker (build → Trivy image → E2E) ─► deploy (Ansible)
sca-trivy ────┤        │                                    │
build-and-test┘        └─ push в GHCR (не для PR)           └─ нужен DEPLOY_ENABLED=true
```

| Job | `needs` | Назначение |
|---|---|---|
| `secrets-scan` | — | Gitleaks ищет секреты в коде и истории; SARIF загружается в code scanning |
| `sast-codeql` | — | CodeQL анализирует Java-код (`security-extended`), результаты — в code scanning |
| `sca-trivy` | — | Trivy проверяет зависимости из `pom.xml` на уязвимости (HIGH/CRITICAL, fixable) |
| `build-and-test` | — | `mvn verify`: компиляция, 13 unit-тестов (Surefire), fat jar → artifact |
| `docker` | все четыре выше | сборка образа по `Dockerfile`, Trivy image, 7 E2E-тестов против контейнера, затем push тегов в GHCR |
| `deploy` | `docker` | Ansible разворачивает образ с тегом `sha-<commit>` на удалённом сервере и проверяет приложение |

Логика и порядок:

- **Проверки безопасности идут первыми** и параллельно: если любая из них или unit-тесты упали,
  job `docker` не запускается (`needs`), значит образ не будет собран и опубликован, а деплой не состоится.
- **Образ тестируется до публикации**: контейнер запускается из только что собранного образа,
  прогоняются E2E-тесты; только после их успеха выполняется `docker push` тех же самых тегов.
  Поэтому в registry попадает именно проверенный образ.
- **Pull request** проходит те же проверки и E2E, но не публикует образ и не деплоит.
- **Деплой** идёт только для `main`/тегов и только после успешного `docker`; дополнительно его можно
  выключить/включить переменной репозитория `DEPLOY_ENABLED` (см. ниже).
- Параллельные запуски в одной ветке отменяют друг друга только для PR (`concurrency`),
  на `main` публикация и деплой не прерываются.

### Проверки безопасности

| Тип | Инструмент | Результат |
|---|---|---|
| Секреты | Gitleaks (`gitleaks git . --redact`) | `gitleaks.sarif` → Security → Code scanning; artifact `security-secrets-gitleaks`; падает при находках |
| SAST | CodeQL (`java-kotlin`, `security-extended`) | Security → Code scanning (алерты с привязкой к коду) |
| SCA | Trivy `fs` по `pom.xml` (`HIGH,CRITICAL`, `ignore-unfixed`) | `trivy-sca.sarif` → Code scanning; artifact `security-sca-trivy` |
| Образ (опция) | Trivy `image` по локально собранному образу | `trivy-image.sarif` → Code scanning; artifact `security-trivy-image` |

Каждый security-job пишет число находок в **Job summary**. Политика: поиск секретов — блокирующая
проверка; SCA и сканирование образа — отчётные (`exit-code: 0`), потому что у транзитивных
зависимостей и базового JRE-образа встречаются неустранимые на текущий момент CVE — находки видны
в Security-вкладке и артефактах, но не блокируют сборку.

### Тесты

```bash
# unit-тесты (Surefire)
mvn -B -ntp verify

# E2E-тесты (Failsafe, профиль e2e) против уже запущенного приложения
E2E_BASE_URL=http://localhost:8080 mvn -B -ntp -Pe2e verify -De2e.baseUrl=http://localhost:8080
```

E2E-сценарий (`TaskTrackerE2eIT`, 7 проверок) проходит публичный API: health → info → создание
задачи → чтение по id и в списке → `PATCH done=true` → удаление (204, затем 404) → 400 на пустой
заголовок. В CI он выполняется против контейнера из собранного образа; отчёты Failsafe и логи
контейнера публикуются артефактом `e2e-test-reports-<sha>`.

### Docker-образ и теги

`Dockerfile` — multistage: `maven:3.9-eclipse-temurin-21` собирает jar, финальный
`eclipse-temurin:21-jre-alpine` содержит только JRE и `/app/app.jar`, запуск от пользователя `app`,
`ENTRYPOINT` — `java -jar /app/app.jar`, порт 8080.

| Событие | Теги образа |
|---|---|
| push в `main` | `latest`, `main`, `sha-<короткий коммит>` |
| push тега `v1.2.3` | `1.2.3`, `1.2`, `sha-<короткий коммит>` |
| pull request | `pr-<номер>`, `sha-<короткий коммит>` (только локально, без push) |

Деплой всегда использует неизменяемый тег `sha-<commit>`.

```bash
docker pull ghcr.io/lekko8/mifi_vo_hw:latest
docker run -d --rm --name task-tracker -p 8080:8080 ghcr.io/lekko8/mifi_vo_hw:latest
curl http://localhost:8080/actuator/health     # {"status":"UP"}
curl http://localhost:8080/api/info
```

## Деплой через Ansible

Playbook: [`ansible/deploy.yml`](ansible/deploy.yml), пример inventory:
[`ansible/inventory.example.ini`](ansible/inventory.example.ini).

Что нужно от удалённого сервера (не runner!):

- Linux с установленным Docker Engine и Python 3 (SSH-доступ по ключу, пользователь с правами на `docker`);
- открытый входящий порт приложения (по умолчанию 8080) для контрольной HTTP-проверки из CI;
- коллекции Ansible не нужны — playbook использует только `ansible.builtin`, поэтому на сервере
  не требуется Python Docker SDK.

Что делает playbook:

1. проверяет доступность Docker Engine (`docker ps`);
2. смотрит, есть ли контейнер `task-tracker` и образ локально;
3. скачивает образ из registry, только если его нет локально (тег `sha-<commit>` неизменяемый);
4. разбирает `docker inspect` и пересоздаёт контейнер только если он отсутствует, остановлен,
   отличается образ или проброшенный порт (`-p <app_port>:8080`, `--restart unless-stopped`);
5. ждёт `200 OK` от `http://127.0.0.1:<app_port>/actuator/health` (до 60 секунд).

Идемпотентность: повторный запуск с теми же параметрами не выполняет изменяющих задач. CI запускает
playbook **дважды** и проверяет, что в recap второго запуска `changed=0`, иначе job падает.
После этого CI с runner'а проверяет приложение по внешнему адресу (`health`, создание/изменение/удаление
задачи) и выводит `docker ps` с удалённого хоста.

### Настройка GitHub (один раз)

Secrets (`Settings → Secrets and variables → Actions → Secrets`):

| Secret | Значение |
|---|---|
| `DEPLOY_HOST` | IP или домен сервера |
| `DEPLOY_USER` | SSH-пользователь (например `deploy` или `root`) |
| `DEPLOY_PORT` | SSH-порт (можно не задавать — будет 22) |
| `DEPLOY_SSH_KEY` | приватный SSH-ключ (PEM/OpenSSH), соответствующий публичный ключ — в `~/.ssh/authorized_keys` на сервере |

Variables (`Settings → Secrets and variables → Actions → Variables`):

| Variable | Значение |
|---|---|
| `DEPLOY_ENABLED` | `true` — включает job `deploy` (пока не задана, пайплайн проходит без деплоя) |
| `APP_PORT` | необязательно, порт на сервере (по умолчанию `8080`) |

Пакет GHCR публичный, поэтому сервер скачивает образ без registry-логина; `GITHUB_TOKEN`
используется только внутри Actions для push. Секреты в репозиторий не коммитятся, в Ansible
передаются через `-e` во время выполнения, SSH-ключ на runner'е получает права `600`.

### Локальный запуск playbook

```bash
ansible-playbook -i ansible/inventory.ini ansible/deploy.yml \
  -e image=ghcr.io/lekko8/mifi_vo_hw:sha-<commit> \
  -e app_port=8080
```

Для проверки логики без SSH на машине с Docker:

```bash
ansible-playbook -i localhost, -c local ansible/deploy.yml \
  -e app_name=task-tracker-check \
  -e image=ghcr.io/lekko8/mifi_vo_hw:latest -e app_port=18080
```

## Запуск приложения локально

```bash
mvn spring-boot:run          # http://localhost:8080
# или
mvn -B verify && java -jar target/task-tracker-1.0.0.jar
```

Сборка образа вручную:

```bash
docker build -t task-tracker:local .
docker run --rm -p 8080:8080 task-tracker:local
```

## Структура

```
├── .github/workflows/ci-cd.yml     # пайплайн: security, unit, docker+E2E, publish, deploy
├── Dockerfile                      # multistage: build -> runtime
├── ansible/
│   ├── deploy.yml                  # идемпотентный playbook деплоя
│   └── inventory.example.ini       # шаблон inventory (без секретов)
├── pom.xml                         # Java 21, Spring Boot 3.3.5, профиль e2e (Failsafe)
├── src/main/java/com/example/tasktracker/
│   ├── api/                        # контроллеры и обработчик ошибок
│   ├── model/                      # Task, TaskRequest, TaskNotFoundException
│   └── service/                    # TaskService (in-memory хранилище)
├── src/main/resources/
│   ├── application.properties
│   └── static/index.html           # простой UI
├── src/test/java/
│   ├── api/TaskControllerTest.java # 7 MockMvc-тестов
│   ├── service/TaskServiceTest.java# 6 unit-тестов
│   └── e2e/TaskTrackerE2eIT.java   # 7 E2E-тестов через HTTP API
└── docs/report/                    # PDF-отчёты и скрипты их генерации
```
