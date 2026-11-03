# 平台 API。构建：docker build -t funkb-platform:0.1.0 platform
FROM maven:3.9-eclipse-temurin-17 AS build
WORKDIR /src
COPY pom.xml .
COPY src src
RUN mvn -q -DskipTests package

FROM eclipse-temurin:17-jre-jammy
RUN apt-get update \
    && apt-get install -y --no-install-recommends curl \
    && rm -rf /var/lib/apt/lists/*
WORKDIR /app
COPY --from=build /src/target/funkb-platform-0.1.0-SNAPSHOT.jar app.jar
ENV SERVER_PORT=8080
EXPOSE 8080
HEALTHCHECK --interval=15s --timeout=5s --start-period=40s --retries=5 \
    CMD sh -c 'code=$(curl -s -o /dev/null -w "%{http_code}" http://127.0.0.1:8080/api/v1/health); test "$code" = "200" -o "$code" = "401"'
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
