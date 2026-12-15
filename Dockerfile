# Stage 1: Build Spring Boot JAR with Maven
FROM maven:3.9.9-eclipse-temurin-17-alpine AS build
WORKDIR /app

COPY pom.xml .
RUN mvn dependency:go-offline -B

COPY src ./src
RUN mvn package -DskipTests -B

# Stage 2: Lightweight runtime for Render
FROM eclipse-temurin:17-jre-alpine

# Install ffmpeg, python3/pip, nodejs (required by yt-dlp JS challenge solver), and CA certs
RUN apk add --no-cache \
    ffmpeg \
    python3 \
    py3-pip \
    nodejs \
    ca-certificates \
    tzdata

# Install latest yt-dlp + yt-dlp-ejs (JS challenge solver) and verify binaries at build time
RUN pip3 install --no-cache-dir --break-system-packages -U yt-dlp yt-dlp-ejs \
    && yt-dlp --version \
    && ffmpeg -version | head -n 1 \
    && node --version

WORKDIR /app
RUN mkdir -p /app/cache

COPY --from=build /app/target/*.jar /app/app.jar

# Render injects PORT (typically 10000); default to 8080 for local docker run
ENV PORT=8080
EXPOSE 8080 10000

# Container-aware JVM memory limits so 512MB Render plans don't OOM during yt-dlp/ffmpeg runs
ENTRYPOINT ["sh", "-c", "exec java -XX:+UseContainerSupport -XX:MaxRAMPercentage=65.0 -Djava.net.preferIPv4Stack=true -Dserver.port=${PORT:-8080} -jar /app/app.jar"]
