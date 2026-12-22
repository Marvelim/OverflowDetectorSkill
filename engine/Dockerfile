FROM eclipse-temurin:17-jdk-noble

RUN apt-get update \
    && apt-get install -y --no-install-recommends z3 curl \
    && rm -rf /var/lib/apt/lists/*

WORKDIR /app
COPY . .
RUN chmod +x gradlew \
    && ./gradlew fatJar --no-daemon

ENTRYPOINT ["java", "-jar", "/app/build/OverflowDetector.jar"]
