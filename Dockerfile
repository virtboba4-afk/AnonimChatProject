# syntax=docker/dockerfile:1
# Один Dockerfile на все Java-сервисы. Какой сервис собрать, решает аргумент MODULE:
#   docker build --build-arg MODULE=chat-rest -t anonimchat/chat-rest .
# В compose это делается в секции build: args: MODULE.

# ---------- Этап 1: сборка ----------
# Образ с Maven и JDK нужен только чтобы собрать jar, в итоговый образ он не попадает.
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /src
COPY . .
# Кэш ~/.m2 переживает пересборки: зависимости не качаются заново каждый раз.
# Этот этап одинаковый для всех сервисов, поэтому BuildKit выполняет его один раз,
# а остальные сервисы берут готовый результат из кэша.
RUN --mount=type=cache,target=/root/.m2 \
    mvn -B -q -DskipTests package -pl chat-rest,chat-audit,chat-gateway -am

# ---------- Этап 2: запуск ----------
# Только JRE и один jar: образ меньше, в нём нет Maven и исходников.
FROM eclipse-temurin:21-jre
ARG MODULE
# Сервис работает не от root. Каталог /logs заранее отдаём этому пользователю:
# том, подключённый в /logs, при первом запуске получит те же права.
RUN useradd --system --uid 10001 app && mkdir /logs && chown app /logs
WORKDIR /app
COPY --from=build /src/${MODULE}/target/${MODULE}-*.jar /app/app.jar
USER app
ENV LOG_DIR=/logs
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-jar", "/app/app.jar"]
