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
    LC_ALL=C.UTF-8

RUN addgroup -S appgroup && adduser -S appuser -G appgroup

COPY --from=builder /build/target/url-shortener-*.jar /app/app.jar
RUN chown appuser:appgroup /app/app.jar

USER appuser

ENTRYPOINT ["java", "-Dfile.encoding=UTF-8", "-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8", "-jar", "/app/app.jar"]
