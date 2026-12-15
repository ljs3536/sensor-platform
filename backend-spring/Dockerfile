FROM maven:3.9-eclipse-temurin-17 AS builder

WORKDIR /build

COPY pom.xml /build/pom.xml
RUN mvn -B -q dependency:go-offline

COPY src /build/src
RUN mvn -B package -DskipTests

FROM eclipse-temurin:17-jre-alpine

ENV TZ=Asia/Seoul \
    JAVA_OPTS="-XX:+UseContainerSupport -XX:MaxRAMPercentage=75.0"

RUN apk add --no-cache tzdata curl \
    && cp /usr/share/zoneinfo/Asia/Seoul /etc/localtime \
    && echo "Asia/Seoul" > /etc/timezone \
    && mkdir -p /data/site_files

WORKDIR /app

COPY --from=builder /build/target/spring-api-*.jar /app/app.jar

EXPOSE 8083

HEALTHCHECK --interval=15s --timeout=3s --start-period=30s --retries=5 \
    CMD curl -fsS http://127.0.0.1:8083/api/health/live || exit 1

ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -Duser.timezone=Asia/Seoul -jar /app/app.jar"]
