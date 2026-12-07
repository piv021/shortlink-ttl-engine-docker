# Build stage: JDK 25 + Maven для компиляции, тестирования и сборки JAR
FROM maven:3.9-eclipse-temurin-25 AS builder

WORKDIR /build

# Кэширование зависимостей отдельным слоем
COPY pom.xml .
RUN mvn -B dependency:go-offline

# Копирование исходников и полная сборка с проверками Spotless и JaCoCo
COPY src ./src
RUN mvn -B clean verify

# Runtime stage: минимальный образ JRE 25 без исходного кода и Maven
FROM eclipse-temurin:25-jre-alpine

WORKDIR /app

ENV LANG=C.UTF-8 \
    LC_ALL=C.UTF-8 \
    PORT=8080

RUN addgroup -S -g 10001 appgroup && adduser -S -u 10001 -G appgroup appuser

COPY --from=builder /build/target/url-shortener-*.jar /app/app.jar
RUN chown 10001:10001 /app/app.jar

USER 10001:10001

EXPOSE 8080

HEALTHCHECK --interval=30s --timeout=3s --start-period=10s --retries=3 \
    CMD ["wget", "-q", "--spider", "http://127.0.0.1:8080/health"]

ENTRYPOINT ["java", "-Dfile.encoding=UTF-8", "-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8", "-jar", "/app/app.jar"]
