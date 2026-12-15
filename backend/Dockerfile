FROM eclipse-temurin:25-jdk-noble AS build
WORKDIR /build
COPY .mvn/ .mvn/
COPY mvnw pom.xml checkstyle.xml ./
RUN chmod +x mvnw
COPY src/ src/
RUN ./mvnw --batch-mode -DskipTests package

FROM eclipse-temurin:25-jre-noble AS runtime
RUN apt-get update \
    && apt-get install -y --no-install-recommends curl \
    && rm -rf /var/lib/apt/lists/* \
    && groupadd --system seatwise \
    && useradd --system --gid seatwise --home-dir /app seatwise
WORKDIR /app
COPY --from=build --chown=seatwise:seatwise /build/target/seatwise-backend-*.jar app.jar
USER seatwise
EXPOSE 8080
HEALTHCHECK --interval=10s --timeout=5s --start-period=60s --retries=6 \
    CMD test "$(curl --silent --output /dev/null --write-out '%{http_code}' --max-time 4 http://127.0.0.1:8080/api/v1/zones)" = 401 || exit 1
ENTRYPOINT ["java", "-jar", "app.jar"]
