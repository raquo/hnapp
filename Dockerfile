# Build: docker build -t hnapp .
# Run:   docker run --rm -p 8080:8080 -v hnapp-data:/data -e HNAPP_HOST_NAME=http://localhost:8080 hnapp

# --- 1. Fat jar ---
FROM eclipse-temurin:21-jdk AS jar
ARG SBT_VERSION=2.0.12
RUN curl -fsSL "https://github.com/sbt/sbt/releases/download/v${SBT_VERSION}/sbt-${SBT_VERSION}.tgz" \
    | tar -xz -C /opt
ENV PATH="/opt/sbt/bin:${PATH}"
WORKDIR /build
# Resolve dependencies first, so that this layer is cached across source changes
COPY build.sbt ./
COPY project/build.properties project/plugins.sbt project/
# --server: sbt 2 defaults to the thin client, which is pointless (and flaky) in a one-shot build
RUN sbt --server -batch update
COPY src src
# A failing test fails the build, so a deploy stops before it touches the running machine
RUN sbt --server -batch testFull assembly

# --- 2. Native binary ---
# Flags come from src/main/resources/META-INF/native-image/
FROM ghcr.io/graalvm/native-image-community:21 AS native
WORKDIR /build
COPY --from=jar /build/target/out/jvm/scala-*/hnapp/hnapp.jar hnapp.jar
RUN native-image -jar hnapp.jar -o hnapp

# --- 3. Runtime ---
FROM debian:bookworm-slim
COPY --from=native /build/hnapp /app/hnapp
ENV PORT=8080
# Mount a persistent volume here
ENV HNAPP_DB_PATH=/data/hnapp.db
RUN mkdir /data && chown nobody /data
EXPOSE 8080
USER nobody
ENTRYPOINT ["/app/hnapp", "-Xmx128m", "-XX:+ExitOnOutOfMemoryError"]
