FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /app
COPY pom.xml .
COPY src ./src
RUN mvn -q clean package -DskipTests

FROM eclipse-temurin:21-jre-alpine
WORKDIR /app
COPY --from=build /app/target/*.jar app.jar
HEALTHCHECK --interval=10s --timeout=5s --start-period=40s --retries=6 CMD wget -q -O /dev/null "http://localhost:${PORT:-${SERVER_PORT:-8080}}/health" || exit 1
ENTRYPOINT ["java", "-jar", "app.jar"]