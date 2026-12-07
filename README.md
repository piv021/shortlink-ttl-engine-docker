# ShortLink TTL Engine — Full CI/CD (Security, Tests, Docker, GHCR, Ansible)

Сервис сокращения ссылок на **Java 25 (LTS)** с контролем времени жизни (TTL) и лимита переходов, встроенным HTTP-интерфейсом (порт `8080`) и консольным режимом (`--cli`), упакованный в многоэтапный Docker-образ с полным циклом CI/CD в **GitHub Actions** и идемпотентным деплоем через **Ansible**.

## Архитектура проекта
- `core` — доменная модель (`ShortLink`), сервис (`UrlShortenerService`), исключения и порты.
- `infra` — потокобезопасное хранилище (`ConcurrentHashMap`), SHA-256 + Base62 генератор, адаптер уведомлений и браузера.
- `ui` — встроенный HTTP-сервер (`HttpServerController`, `com.sun.net.httpserver.HttpServer`, порт `8080`, веб-UI + REST API `/api/links`, редирект `/r/{code}`, `/health`) и интерактивный CLI (`ConsoleController`, запускается флагом `--cli`).
- `ansible` — идемпотентный playbook `ansible/deploy.yml`, конфигурация `ansible/ansible.cfg` и шаблон `ansible/inventory.ini.example`.
- `tests/e2e` — сквозной E2E-сценарий (`e2e_docker_test.py`) для проверки запущенного контейнера.

## Локальный запуск и сборка
Требования: **JDK 25** и **Maven 3.9+**.

```bash
# Проверка форматирования, unit- и HTTP-тесты, контроль покрытия JaCoCo
mvn -B clean verify

# Сборка и проверка многоэтапного Docker-образа
docker build -t shortlink-ttl-engine:1.0.0 .
docker run --rm -p 8080:8080 shortlink-ttl-engine:1.0.0

# Сквозная проверка запущенного контейнера
python3 tests/e2e/e2e_docker_test.py http://127.0.0.1:8080

# Запуск в прежнем интерактивном CLI-режиме
docker run --rm -it shortlink-ttl-engine:1.0.0 --cli
```

## Запуск опубликованного образа из GHCR
```bash
docker pull ghcr.io/piv021/shortlink-ttl-engine-docker:1.0.0
docker run -d --name shortlink-ttl-engine --restart unless-stopped -p 8080:8080 \
  ghcr.io/piv021/shortlink-ttl-engine-docker:1.0.0
curl -fsS http://127.0.0.1:8080/health
```

## Логика CI/CD Pipeline (`.github/workflows/ci-cd.yml`)
Pipeline срабатывает при `push` в `main`/`master` и теги `v*`, на `pull_request` и вручную (`workflow_dispatch`):
1. **`security-checks`** — параллельные проверки безопасности:
   - **SAST**: `Semgrep` (`p/java`, `p/owasp-top-ten`) с SARIF и текстовым отчётом;
   - **SCA**: `Trivy` (сканирование зависимостей Maven);
   - **Поиск секретов**: `Gitleaks` по всей истории git;
   - **IaC Lint**: `Hadolint` для `Dockerfile` и `ansible-lint` для `ansible/deploy.yml`.
2. **`build-and-test`** — проверка форматирования `Spotless`, прогон JUnit 5 unit- и HTTP-тестов (`mvn -B clean verify`) и публикация отчётов Surefire/JaCoCo в артефакты.
3. **`docker-build-and-e2e`** (`needs: [security-checks, build-and-test]`) — сборка multistage Docker-образа, сканирование runtime-образа через `Trivy` и выполнение E2E-сценария против запущенного контейнера.
4. **`publish-image`** (`needs: [docker-build-and-e2e]`, только не-PR) — публикация в GHCR с понятным версионным тегом вида `1.0.0-<short_sha>` (а также `sha-<short_sha>`, `1.0.0`, `latest`).
5. **`deploy-ansible`** (`needs: [publish-image]`, только не-PR) — идемпотентное развёртывание на удалённом Linux-сервере по SSH (авторизация только по ключу, `StrictHostKeyChecking=yes` + `known_hosts` из GitHub Secrets) и контрольная HTTP-проверка `/health` + E2E.

## Секреты GitHub Actions для деплоя
Для работы job `deploy-ansible` используются только GitHub Actions Secrets:
- `SSH_HOST` — IP или домен удалённого сервера;
- `SSH_PORT` — SSH-порт сервера;
- `SSH_USER` — имя пользователя для SSH-подключения;
- `SSH_PRIVATE_KEY` — приватный ключ `ed25519` для деплоя;
- `SSH_KNOWN_HOSTS` — отпечаток хост-ключей сервера (защита от MITM/подмены);
- `APP_URL` — внешний HTTPS-адрес развёрнутого приложения (через Nginx + Let's Encrypt) для контрольной проверки.
