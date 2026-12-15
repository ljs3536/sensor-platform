# 빌드 컨텍스트: 저장소 루트(deploy/docker-compose.yml의 spring-api.build.context: ..)
# 1) React 화면(frontend-react) 빌드 → 2) dist/를 classpath:/static/에 넣어 Spring jar 빌드 → 3) 실행 이미지

FROM node:22-alpine AS web

WORKDIR /web

COPY frontend-react/package.json frontend-react/package-lock.json /web/
RUN npm ci --no-audit --no-fund

COPY frontend-react/index.html frontend-react/tsconfig.json frontend-react/vite.config.ts /web/
COPY frontend-react/public /web/public
COPY frontend-react/src /web/src
RUN npm run build

FROM maven:3.9-eclipse-temurin-17 AS builder

WORKDIR /build

COPY backend-spring/pom.xml /build/pom.xml
RUN mvn -B -q dependency:go-offline

COPY backend-spring/src /build/src
COPY --from=web /web/dist /build/src/main/resources/static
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
