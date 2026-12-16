# Зачёт по контейнерам: Jenkins, Grafana, compose

Шпаргалка по тому, как проект собирается и разворачивается. Препод будет тыкать в случайные места `docker-compose.yml` и `Jenkinsfile`, поэтому ниже разобран каждый блок: что делает, зачем нужен и что сломается без него.

## Запуск на чистом компьютере

Нужны только Docker Desktop и git. JDK и Maven не нужны: всё собирается внутри контейнеров.

```powershell
git clone https://github.com/virtboba4-afk/AnonimChatProject.git
cd AnonimChatProject
docker compose up -d --build
```

Что произойдёт:

1. Поднимется инфраструктура: Postgres ×2, RabbitMQ, Redis, Keycloak, Toxiproxy, Prometheus, Alertmanager, Grafana, Loki, Alloy, Tempo, OpenTelemetry Collector.
2. Соберётся и стартует Jenkins.
3. Jenkins **сам** запустит пайплайн: тесты → сборка образов → выкатка `chat-audit`, `chat-rest`, `chat-gateway` → проверка здоровья. Первый раз это занимает ~5–8 минут: качаются зависимости Maven.

| Что | Адрес | Логин |
| --- | --- | --- |
| Jenkins | http://localhost:8080 | admin / admin-dev-only |
| Grafana | http://localhost:3000 | admin / admin-dev-only |
| Prometheus | http://localhost:9090 | — |
| Приложение (через шлюз) | http://localhost:8088 | user / user |
| Keycloak | http://keycloak.localhost:8085 | admin / admin-dev-only |
| RabbitMQ | http://localhost:15672 | course_user / course_password |

Полезные команды:

```powershell
docker compose ps                          # что запущено
docker compose logs -f chat-rest           # логи сервиса
docker compose restart jenkins             # перезапуск Jenkins -> автоматическая пересборка
docker compose --profile app up -d --build # собрать и поднять сервисы вручную, без Jenkins
docker compose --profile app down          # остановить всё (данные в томах сохранятся)
docker compose --profile app down -v       # остановить и стереть тома (чистый старт)
```

## Что за проект

**AnonimChat** — микросервисный анонимный чат на Java 21 / Spring Boot 3.2.

- **chat-gateway** (8088) — API Gateway и BFF. Пользователь входит через Keycloak (OAuth2/OIDC). Браузер получает только сессионную куку, токен хранится на шлюзе (сессия в Redis). Запросы к `/api/profiles` и `/api/reports` шлюз пересылает в chat-rest вместе с токеном пользователя (Token Relay).
- **chat-rest** (8089) — основной REST API: профили, жалобы, блокировки. Своя БД Postgres, миграции Flyway, проверяет JWT пользователя.
- **chat-audit** (8081) — журнал аудита со своей отдельной БД. Получает события двумя путями:
  - по HTTP через Toxiproxy (лабы 8–9: тайм-ауты, повторы, circuit breaker, bulkhead, rate limiter);
  - через RabbitMQ (лаба 10: Outbox/Inbox).
- **Outbox/Inbox** (последняя лаба):
  - **Outbox.** chat-rest в одной транзакции сохраняет профиль и запись в таблицу `outbox_events`. Отдельный фоновый процесс (relay) раз в секунду публикует записи в RabbitMQ и отмечает их отправленными только после подтверждения брокера (publisher confirms). Если упасть между записью в БД и отправкой, событие не потеряется.
  - **Inbox.** chat-audit запоминает id обработанных сообщений, поэтому дубль при повторной доставке не обработается второй раз (идемпотентность). Сломанные сообщения после трёх попыток уходят в DLQ.
- **Наблюдаемость:**
  - метрики Micrometer → Prometheus → Grafana;
  - трассы OpenTelemetry → Collector → Tempo;
  - JSON-логи → Alloy → Loki;
  - алерты Prometheus → Alertmanager.

## Dockerfile сервисов (корень проекта)

Один Dockerfile на три сервиса. Какой собрать, решает `ARG MODULE`.

- **Многоэтапная сборка (multi-stage).**
  - Этап `build` — образ `maven:3.9-eclipse-temurin-21`: в нём `mvn package` собирает jar.
  - Итоговый образ — `eclipse-temurin:21-jre`, в него копируется только jar.

  Зачем: итоговый образ меньше, в нём нет Maven, JDK и исходников. Меньше размер — меньше и поверхность атаки.
- **`RUN --mount=type=cache,target=/root/.m2`** — кэш BuildKit для зависимостей Maven: при пересборке они не качаются заново.
- **Этап `build` одинаковый для всех трёх сервисов**, потому что `ARG MODULE` объявлен только в последнем этапе. Поэтому BuildKit выполняет Maven один раз, а остальные сервисы берут результат из кэша.
- **`useradd` + `USER app`** — сервис работает не от root.
- **`chown app /logs`** — каталог для логов принадлежит этому пользователю. Именованный том при первом подключении копирует права из образа, поэтому писать в него сервис сможет.
- **`-XX:MaxRAMPercentage=75`** — JVM берёт память от лимита контейнера, а не от памяти всего компьютера.
- **`.dockerignore`** — в контекст сборки не уходят `target`, `.git`, `.idea` и т. п. Сборка быстрее, кэш не сбивается.

## docker-compose.yml по блокам

- **`name: anonimchat`** — фиксированное имя проекта. Compose приписывает его к контейнерам, сетям и томам. Jenkins запускает `docker compose` из своей папки (workspace), и без фиксированного имени получился бы *второй* стенд рядом с первым, а не обновление того же.
- **`x-java-app: &java-app` и `<<: *java-app`** — YAML-якорь. Общие настройки Java-сервисов (профиль, restart, том логов) написаны один раз и подставляются в каждый сервис. Ключи `x-…` compose игнорирует, это просто место для якорей.
- **`profiles: ["app"]`** — сервисы приложения входят в профиль `app`. Обычный `docker compose up -d` поднимает только инфраструктуру и Jenkins, а сервисы собирает и выкатывает пайплайн. Вручную их можно поднять так: `--profile app`.
- **`build: { context: ., args: { MODULE: chat-rest } }`** — собрать образ из корневого Dockerfile с аргументом MODULE.
- **`image: anonimchat/chat-rest:latest`** — каким тегом пометить собранный образ.
- **`environment`** — переопределяем настройки Spring без правки кода. Spring сам сопоставляет `SPRING_DATASOURCE_URL` ↔ `spring.datasource.url` (relaxed binding). В `application.properties` прописан `localhost`: так удобно запускать из IDE. Но внутри контейнера `localhost` — это сам контейнер, поэтому адреса меняем на имена сервисов: `postgres`, `rabbitmq`, `redis`, `otel-collector`.
- **DNS по именам сервисов.** Все сервисы в одной сети `anonimchat_default`. Встроенный DNS Docker отдаёт IP по имени сервиса, поэтому `jdbc:postgresql://postgres:5432/...` работает.
- **`ports: "8089:8089"`** — проброс порта: слева порт на хосте, справа в контейнере. Порты actuator (`9089` и др.) проброшены, чтобы Prometheus забирал метрики одинаково и у сервисов в Docker, и у запущенных из IDE (через `host.docker.internal`).
- **`healthcheck`** у Postgres и RabbitMQ — команда, по которой Docker понимает, что сервис *готов*, а не просто запущен: `pg_isready`, `rabbitmq-diagnostics ping`.
- **`depends_on: { postgres: { condition: service_healthy } }`** — стартовать сервис только когда БД здорова. Обычный `depends_on` ждёт лишь *запуска* контейнера, а Postgres принимает подключения позже.
- **`restart: unless-stopped`** — если сервис упал (например, Keycloak ещё не поднялся), Docker перезапустит его сам. Не перезапускает только то, что остановили руками.
- **`volumes`, три вида:**
  - **bind mount** (`./infra/prometheus:/etc/prometheus:ro`) — папка с хоста, используется для конфигов, `:ro` = только чтение;
  - **именованный том** (`jenkins-home:`, `app-logs:`) — данные живут отдельно от контейнера и переживают его пересоздание;
  - **сокет** (`/var/run/docker.sock`) — см. Jenkins.
- **`app-logs`** — общий том. Сервисы пишут в него логи, Alloy читает (`:ro`) и отправляет в Loki.
- **Keycloak: `KC_HTTP_PORT=8085` и `aliases: [keycloak.localhost]`.** Проблема: в токене есть поле `iss` (издатель), и сервис сверяет его со своей настройкой. Браузер ходит в Keycloak на `localhost:8085`, а контейнер так не может. Решение — одно имя, которое работает в обоих местах:
  - браузер любое `*.localhost` сам открывает на свой компьютер;
  - внутри Docker-сети это имя — псевдоним контейнера Keycloak;
  - порт 8085 и снаружи, и внутри.

  Поэтому `iss` везде `http://keycloak.localhost:8085/realms/course`.
- **`extra_hosts: "host.docker.internal:host-gateway"`** — имя, по которому контейнер достучится до самого компьютера-хоста. Его используют Prometheus (метрики сервисов из IDE), Toxiproxy и Testcontainers в Jenkins.

## Jenkins

### Образ (`infra/jenkins/Dockerfile`)

- **База `jenkins/jenkins:lts-jdk21`.** Поверх неё ставим Maven (для тестов), curl и **Docker CLI + compose plugin**. Самого Docker-демона внутри нет.
- **Docker outside of Docker.** В контейнер смонтирован `/var/run/docker.sock` хоста. Команды `docker build` и `docker compose up` из Jenkins выполняет Docker хоста. Поэтому собранные образы и запущенные контейнеры видны на хосте как обычные. Отсюда и `user: root`: так проще получить доступ к сокету. Для учебного стенда это нормально, в проде так не делают — доступ к docker.sock фактически равен root на хосте.
- **`plugins.txt` + `jenkins-plugin-cli`** — плагины ставятся при сборке образа, а не мышкой: workflow-aggregator (Pipeline), git, configuration-as-code, job-dsl, pipeline-stage-view, timestamper, junit.
- **`runSetupWizard=false`** — без мастера первого запуска и ввода initialAdminPassword.
- **`ALLOW_LOCAL_CHECKOUT=true`** — git-плагин по умолчанию запрещает брать код из локальной папки (`file:///project`), этот флаг разрешает.
- **`git config --system safe.directory '*'`** — у смонтированного репозитория другой владелец, и без этой строки git откажется с ним работать.

### Configuration as Code (`infra/jenkins/casc.yaml`)

Вся настройка Jenkins — в одном YAML, применяется при каждом старте.

- `securityRealm` — пользователь admin (пароль можно задать переменной `JENKINS_ADMIN_PASSWORD`).
- `authorizationStrategy` — анонимам ничего, вошедшим всё.
- `jobs` — скрипт **Job DSL** создаёт задачу-пайплайн `anonimchat`. Она берёт `Jenkinsfile` из git: адрес `GIT_REPO_URL`, по умолчанию `file:///project`; ветка `GIT_BRANCH`, по умолчанию `main`.

### Как выполнено «пересобирать при перезапуске» и «без веб-хуков»

1. **При старте Jenkins.** Скрипт `startup-build.groovy` лежит в `init.groovy.d`, а скрипты оттуда Jenkins выполняет при загрузке. Скрипт ждёт полного старта (`InitMilestone.COMPLETED`) и ставит сборку в очередь. В Jenkins это видно как «Автозапуск при старте Jenkins». Значит, `docker compose up` или `docker compose restart jenkins` после перезагрузки компа запускает пересборку проекта.
   - Почему не `queue()` прямо в JCasC: Jenkins при загрузке очереди выбрасывает поставленные туда раньше сборки (проверено, в логе было `Loading queue will discard previously scheduled items`).
   - Почему `ACL.as2(ACL.SYSTEM2)`: фоновый поток работает без пользователя, а анонимам задачи не видны.
2. **При новом коммите.** В `Jenkinsfile` стоит `triggers { pollSCM('H/2 * * * *') }`: Jenkins сам примерно раз в 2 минуты спрашивает git, не появилось ли новых коммитов. Если появились — запускает сборку («Started by an SCM change»).
   - **Веб-хук** — это когда GitHub сам *стучится* в Jenkins по HTTP. Для этого Jenkins должен быть доступен из интернета, а локальный компьютер в аудитории за NAT недоступен. Поэтому делаем наоборот: Jenkins сам опрашивает репозиторий (pull вместо push).
   - `H` в cron — «хэш»: Jenkins выбирает минуту по имени задачи, чтобы все задачи не опрашивали одновременно.

Источник кода — локальный репозиторий, смонтированный в контейнер (`.:/project:ro`). Сделал `git commit`, и Jenkins за ~2 минуты сам пересобрал и выкатил. Можно брать код и прямо с GitHub: `GIT_REPO_URL=https://github.com/virtboba4-afk/AnonimChatProject.git docker compose up -d`.

### Jenkinsfile (Declarative Pipeline)

- **`agent any`** — выполнять на любом исполнителе (у нас это сам контейнер Jenkins).
- **`options`:**
  - `timestamps()` — время у каждой строки лога;
  - `disableConcurrentBuilds()` — две сборки одновременно не выкатывают;
  - `buildDiscarder` — хранить последние 15 сборок;
  - `timeout(40 мин)` — зависшую сборку убить.
- **`triggers { pollSCM(...) }`** — опрос git, см. выше.
- **`parameters { booleanParam RUN_TESTS }`** — при ручном запуске («Build with Parameters») можно пропустить тесты.
- **`environment`:**
  - `COMPOSE_PROJECT_NAME=anonimchat` — тот же стенд, что на хосте;
  - `COMPOSE_PROFILES=app`;
  - `APP_SERVICES` — список сервисов.

Стадии:

1. **Checkout** — код уже забран из git. Печатаем, какой коммит собираем.
2. **Test** — `mvn -B test -pl chat-rest,chat-audit -am`: 59 тестов, в том числе интеграционные на **Testcontainers** (поднимают настоящие Postgres и RabbitMQ). Testcontainers через docker.sock запускает их на Docker хоста. Чтобы тест достучался до их портов, задано `TESTCONTAINERS_HOST_OVERRIDE=host.docker.internal`. Блок `post { always { junit ... } }` публикует отчёты Surefire, в Jenkins видно, сколько тестов прошло.
3. **Build images** — `docker compose build chat-audit chat-rest chat-gateway` (многоэтапный Dockerfile).
4. **Deploy** — `docker compose up -d --no-deps <сервисы>`:
   - `--no-deps` — не трогать зависимости (БД, Keycloak, Grafana), пересоздать только сервисы;
   - compose пересоздаёт контейнер, только если поменялся образ или настройки.
5. **Smoke test** — ждём до 3 минут, пока `/actuator/health` каждого сервиса вернёт `"status":"UP"`. Jenkins в той же сети compose, поэтому обращается по именам: `http://chat-rest:9089`. Если сервис не поднялся — `exit 1`, сборка красная.

**`post`:**
- `always` — показать `docker compose ps`;
- `failure` — хвост логов сервисов, чтобы сразу видеть причину.

## Prometheus и Grafana

- **Prometheus** (`infra/prometheus/prometheus.yml`) каждые 5 с забирает (scrape, модель pull) `/actuator/prometheus` у chat-gateway, chat-rest и chat-audit. Метрики отдаёт Micrometer (`micrometer-registry-prometheus`).
  - Статус целей: http://localhost:9090/targets.
  - Правила алертов (`alerts.yml`): высокая доля ошибок; цель не отвечает (`up == 0`). Сработавшие алерты уходят в Alertmanager.
- **Grafana** настроена через **provisioning**, руками ничего не настраивается:
  - `provisioning/datasources/datasources.yaml` — источники Prometheus, Loki и Tempo со связями: из метрики (exemplar) можно перейти в трассу, из трассы — в логи по traceId;
  - `provisioning/dashboards/dashboards.yaml` — загружать дашборды из папки `infra/grafana/dashboards`.
- **Дашборд «Chat Golden Signals»** — четыре золотых сигнала:
  - трафик — запросов в секунду;
  - ошибки — доля 5xx;
  - задержка — p95;
  - насыщение — куча JVM и активные запросы.

  Плюс SLI и скорость расхода бюджета ошибок (SLO 99,5 %), прикладной счётчик аудита и логи с ошибками из Loki.
- **Дашборд «Chat Resilience»** — метрики лаб 8–9: состояние и переходы выключателя (circuit breaker), свободные слоты bulkhead, попытки и повторы, усиление нагрузки (попыток на операцию).
- Чтобы на графиках что-то было, нужен трафик: `scripts/generate-traffic.ps1`.

## Вопросы, которые могут задать

- **Чем образ отличается от контейнера?** Образ — неизменяемый шаблон из слоёв. Контейнер — запущенный экземпляр образа со своим верхним слоем для записи.
- **Зачем multi-stage?** Инструменты сборки не попадают в итоговый образ: он меньше и безопаснее.
- **Почему слои и кэш важны?** Каждая инструкция Dockerfile — слой. Если слой не изменился, Docker берёт его из кэша, поэтому редко меняющееся (зависимости) ставят выше часто меняющегося (код).
- **`depends_on` гарантирует, что БД готова?** Нет, только порядок старта. Готовность — через `healthcheck` + `condition: service_healthy`.
- **Как контейнеры находят друг друга?** Через встроенный DNS Docker в общей сети: имя сервиса = имя хоста.
- **Чем `volume` отличается от bind mount?**
  - Volume — хранилище, которым управляет Docker (`docker volume ls`).
  - Bind mount — конкретная папка хоста.
- **Что будет с данными при `docker compose down`?** Контейнеры удалятся, именованные тома останутся. При `down -v` удалятся и тома.
- **Почему Jenkins не использует веб-хук?** Локальный Jenkins недоступен из интернета, GitHub не может до него достучаться. Поэтому опрос (pollSCM).
- **Что такое pipeline as code?** Пайплайн описан в `Jenkinsfile` в репозитории: версионируется вместе с кодом, проходит ревью, его видно в истории git.
- **CI или CD?**
  - CI (непрерывная интеграция) — на каждый коммит собрать и прогнать тесты.
  - CD (непрерывная поставка/развёртывание) — автоматически выкатить собранное. У нас есть оба: стадии Test и Build — CI, Deploy и Smoke — CD.
- **Что будет, если тесты упадут?** Стадия Test упадёт, следующие (Build, Deploy) не выполнятся. На стенде останется старая рабочая версия.
- **Pull или push у Prometheus?** Pull: Prometheus сам ходит за метриками к сервисам.
- **Чем метрики, логи и трассы отличаются?**
  - Метрики — числа во времени (сколько и как быстро).
  - Логи — отдельные события с подробностями.
  - Трассы — путь одного запроса через все сервисы.
