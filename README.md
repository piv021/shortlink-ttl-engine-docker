# ShortLink TTL Engine (Docker & CI/CD Edition)

Сервис сокращения ссылок на **Java 25 (LTS)** с контролем времени жизни (TTL) и лимита переходов, упакованный в Docker-образ с многоэтапной сборкой и автоматической публикацией в **GitHub Container Registry (GHCR)** через GitHub Actions.

Исходный проект: `piv021/shortlink-ttl-engine`.

## Архитектура проекта
- `core` — доменная модель, сервисная логика, исключения и порты.
- `infra` — хранилище на `ConcurrentHashMap`, генератор коротких кодов (SHA-256 + Base62), адаптер уведомлений и браузера.
- `ui` — интерактивный CLI-контроллер (`ConsoleController`) и очистка просроченных ссылок на виртуальных потоках.

## Docker (Multistage Build)
`Dockerfile` состоит из двух этапов:
1. **Build-stage** (`maven:3.9-eclipse-temurin-25`): кэширует Maven-зависимости, проверяет форматирование Spotless, прогоняет JUnit-тесты с контролем покрытия JaCoCo и собирает исполняемый JAR.
2. **Runtime-stage** (`eclipse-temurin:25-jre-alpine`): копирует только итоговый `app.jar`, создаёт непривилегированного пользователя `appuser` и запускает сервис. Исходный код, Maven и JDK-компилятор в финальный образ не попадают.

### Локальная сборка и запуск
```bash
docker build -t shortlink-ttl-engine:1.0.0 .
docker run --rm -it shortlink-ttl-engine:1.0.0
```

### Запуск опубликованного образа из GHCR
```bash
docker pull ghcr.io/piv021/shortlink-ttl-engine-docker:1.0.0
docker run --rm -it ghcr.io/piv021/shortlink-ttl-engine-docker:1.0.0
```

Неинтерактивная проверка командами через стандартный ввод:
```bash
printf "shorten https://example.com 3\nmy-links\nexit\n" | docker run --rm -i ghcr.io/piv021/shortlink-ttl-engine-docker:1.0.0
```

## CI/CD Pipeline (`.github/workflows/ci-cd.yml`)
Pipeline запускается при `push` в ветки `main`/`master`, пуше тегов `v*`, `pull_request` и вручную (`workflow_dispatch`):
1. **`build-and-test`** — проверка форматирования (`mvn spotless:check`), сборка и тесты с JaCoCo (`mvn -B clean verify`).
2. **`build-and-push-docker`** — после успешной сборки запускается только для не-PR событий: настраивает Buildx, авторизуется в `ghcr.io` с помощью `GITHUB_TOKEN`, формирует теги (`1.0.0`, `sha-<commit>`, `latest`, а также semver-тег для релизов `v*`) через `docker/metadata-action@v5` и выполняет сборку и публикацию образа шагом `docker/build-push-action@v6`.
