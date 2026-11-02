# syntax=docker/dockerfile:1
# 从仓库根目录构建；同目录的 Dockerfile.dockerignore 只放行源码和公共资源。
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /build

COPY kb-java/pom.xml ./pom.xml
COPY kb-java/src ./src
RUN mvn --batch-mode --no-transfer-progress -Dmaven.test.skip=true package \
    && cp target/kb-java-*.jar /tmp/app.jar

FROM eclipse-temurin:21-jre-jammy
RUN apt-get update \
    && apt-get install --yes --no-install-recommends curl ca-certificates \
    && rm -rf /var/lib/apt/lists/* \
    && groupadd --gid 10001 kb \
    && useradd --uid 10001 --gid 10001 --no-create-home --shell /usr/sbin/nologin kb \
    && mkdir -p /app/config /var/lib/kb/storage /var/lib/kb/uploads \
    && chown 10001:10001 /var/lib/kb/storage /var/lib/kb/uploads

WORKDIR /app
COPY --from=build /tmp/app.jar ./app.jar
USER 10001:10001
EXPOSE 8081
# Compose 注入 SPRING_PROFILES_ACTIVE=prod，并挂载 /app/config/application-prod.yml。
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
