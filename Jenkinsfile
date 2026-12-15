// Пайплайн AnonimChat: тесты -> сборка образов -> выкатка -> проверка здоровья.
// Запускается сам: при старте Jenkins (queue в casc.yaml) и при новом коммите (pollSCM ниже).
pipeline {
    agent any

    options {
        timestamps()                                   // время у каждой строки лога
        disableConcurrentBuilds()                      // две сборки одновременно не выкатывают
        buildDiscarder(logRotator(numToKeepStr: '15')) // храним только последние 15 сборок
        timeout(time: 40, unit: 'MINUTES')
    }

    // Веб-хуки не используем: Jenkins сам раз в ~2 минуты спрашивает git, нет ли новых коммитов.
    triggers {
        pollSCM('H/2 * * * *')
    }

    parameters {
        booleanParam(name: 'RUN_TESTS', defaultValue: true,
                description: 'Гонять тесты (интеграционные поднимают Postgres и RabbitMQ через Testcontainers)')
    }

    environment {
        // То же имя проекта, что в docker-compose.yml: Jenkins обновляет контейнеры того же стенда.
        COMPOSE_PROJECT_NAME = 'anonimchat'
        COMPOSE_PROFILES     = 'app'
        APP_SERVICES         = 'chat-audit chat-rest chat-gateway'
    }

    stages {
        stage('Checkout') {
            steps {
                // Код уже забран из git для этой сборки, просто показываем, какой коммит собираем.
                sh 'git log -1 --format="Собираем %h: %s (%an)"'
            }
        }

        stage('Test') {
            when { expression { params.RUN_TESTS } }
            steps {
                sh 'mvn -B test -pl chat-rest,chat-audit -am'
            }
            post {
                always {
                    junit allowEmptyResults: true, testResults: '**/target/surefire-reports/*.xml'
                }
            }
        }

        stage('Build images') {
            steps {
                // Многоэтапный Dockerfile: Maven собирает jar, в итоговый образ идёт только JRE и jar.
                sh 'docker compose build $APP_SERVICES'
            }
        }

        stage('Deploy') {
            steps {
                // --no-deps: пересоздаём только сервисы приложения, инфраструктуру (БД, Keycloak, Grafana) не трогаем.
                // Пересоздаются только контейнеры, у которых поменялся образ или настройки.
                sh 'docker compose up -d --no-deps $APP_SERVICES'
            }
        }

        stage('Smoke test') {
            steps {
                // Jenkins в той же сети compose, поэтому обращаемся к сервисам по имени.
                // Ждём до 3 минут: Spring поднимается, ходит в Keycloak и БД.
                sh '''
                    for target in chat-audit:9081 chat-rest:9089 chat-gateway:9088; do
                        echo "Проверяем $target"
                        ok=false
                        for i in $(seq 1 36); do
                            if curl -fsS "http://$target/actuator/health" | grep -q '"status":"UP"'; then
                                ok=true; break
                            fi
                            sleep 5
                        done
                        if [ "$ok" != true ]; then
                            echo "$target не поднялся"; exit 1
                        fi
                        echo "$target UP"
                    done
                '''
            }
        }
    }

    post {
        always {
            sh 'docker compose ps'
        }
        failure {
            // При падении показываем хвост логов сервисов, чтобы сразу было видно причину.
            sh 'docker compose logs --tail=80 $APP_SERVICES || true'
        }
    }
}
