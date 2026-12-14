# Build stage. The Gradle wrapper is copied from scooter-service, so the same
# Gradle version is used here.
FROM eclipse-temurin:21-jdk AS build
WORKDIR /src
COPY . .
RUN sed -i 's/\r$//' gradlew && chmod +x gradlew && ./gradlew --no-daemon installDist

# Runtime stage.
FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=build /src/build/install/ola-relay/ ./
ENV OLA_RELAY_DATA_DIR=/data
VOLUME ["/data"]
EXPOSE 50051
ENTRYPOINT ["bin/ola-relay"]
