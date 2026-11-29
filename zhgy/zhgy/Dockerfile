FROM maven:3.9.9-eclipse-temurin-17 AS build
WORKDIR /build
COPY pom.xml .
COPY src ./src
RUN --mount=type=cache,target=/root/.m2 mvn -B -DskipTests clean package

FROM node:22-bookworm-slim AS pi-build
WORKDIR /app/pi-runtime
COPY pi-runtime/package.json pi-runtime/package-lock.json ./
RUN npm ci --omit=dev --ignore-scripts
COPY pi-runtime/worker.mjs pi-runtime/capture-preview.mjs ./

FROM eclipse-temurin:17-jre-jammy
WORKDIR /app
RUN mkdir -p /app/logs /app/uploads
COPY --from=build /build/target/zhgy-0.0.1-SNAPSHOT.jar /app/app.jar
COPY --from=pi-build /usr/local/bin/node /usr/local/bin/node
COPY --from=pi-build /app/pi-runtime /app/pi-runtime
ENV PLAYWRIGHT_BROWSERS_PATH=/ms-playwright \
    FARMAP_PI_WORKER=/app/pi-runtime/worker.mjs \
    FARMAP_CAMERA_PREVIEW_NODE=/usr/local/bin/node \
    FARMAP_CAMERA_PREVIEW_WORKER=/app/pi-runtime/capture-preview.mjs
# npm is intentionally not copied into the slim JRE image; use the pinned
# Playwright CLI directly. This installs Chromium plus every required runtime
# library and supports the npm script "install-browser" in a full Node image.
RUN node /app/pi-runtime/node_modules/playwright/cli.js install --with-deps chromium \
    && rm -rf /var/lib/apt/lists/*
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
