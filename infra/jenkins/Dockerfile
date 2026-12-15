# Jenkins, который сразу готов к работе: без мастера первого запуска,
# с нужными плагинами, Maven и Docker CLI внутри.
FROM jenkins/jenkins:lts-jdk21

USER root

# Maven, чтобы гонять тесты; curl для проверки здоровья сервисов после выката.
RUN apt-get update \
 && apt-get install -y --no-install-recommends maven curl ca-certificates gnupg \
 && rm -rf /var/lib/apt/lists/*

# Docker CLI и плагин compose. Сам Docker-демон не ставим: Jenkins управляет
# демоном хоста через смонтированный /var/run/docker.sock (паттерн «Docker outside of Docker»).
RUN install -m 0755 -d /etc/apt/keyrings \
 && curl -fsSL https://download.docker.com/linux/debian/gpg -o /etc/apt/keyrings/docker.asc \
 && echo "deb [arch=$(dpkg --print-architecture) signed-by=/etc/apt/keyrings/docker.asc] https://download.docker.com/linux/debian $(. /etc/os-release && echo $VERSION_CODENAME) stable" \
    > /etc/apt/sources.list.d/docker.list \
 && apt-get update \
 && apt-get install -y --no-install-recommends docker-ce-cli docker-compose-plugin docker-buildx-plugin \
 && rm -rf /var/lib/apt/lists/*

# Репозиторий проекта смонтирован с хоста, у него другой владелец. Без этой строки git откажется с ним работать.
RUN git config --system --add safe.directory '*'

# Плагины ставятся при сборке образа, а не руками в браузере.
COPY plugins.txt /usr/share/jenkins/ref/plugins.txt
RUN jenkins-plugin-cli --plugin-file /usr/share/jenkins/ref/plugins.txt

# Скрипт автозапуска сборки при старте Jenkins. Суффикс .override: файл обновляется
# в jenkins_home при каждом старте, даже если том уже существует.
COPY startup-build.groovy /usr/share/jenkins/ref/init.groovy.d/startup-build.groovy.override

# Configuration as Code: пользователь, права и задача описаны в casc.yaml.
# ALLOW_LOCAL_CHECKOUT: разрешаем брать код из локального репозитория file:///project (иначе git-плагин запрещает).
COPY casc.yaml /var/jenkins_conf/casc.yaml
ENV CASC_JENKINS_CONFIG=/var/jenkins_conf/casc.yaml \
    JAVA_OPTS="-Djenkins.install.runSetupWizard=false -Dhudson.plugins.git.GitSCM.ALLOW_LOCAL_CHECKOUT=true"
