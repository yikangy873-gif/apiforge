# Build context: repository root. No business server/frontend is copied.
FROM maven:3.10.0-eclipse-temurin-21 AS build
WORKDIR /build
COPY agent-service/pom.xml ./pom.xml
COPY agent-service/src ./src
RUN mvn --batch-mode --no-transfer-progress -DskipTests package

FROM eclipse-temurin:21-jre-alpine
RUN addgroup -S agent && adduser -S -G agent agent
WORKDIR /app
COPY --from=build --chown=agent:agent /build/target/agent-service-0.1.0-SNAPSHOT.jar /app/service.jar
USER agent
EXPOSE 18180
HEALTHCHECK --interval=10s --timeout=3s --start-period=40s --retries=5 \
  CMD wget -q -O /dev/null http://127.0.0.1:18180/health/ready || exit 1
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=70", "-jar", "/app/service.jar"]
