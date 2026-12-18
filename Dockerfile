# Build stage
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /build
COPY pom.xml .
RUN mvn -B -q dependency:go-offline
COPY src ./src
RUN mvn -B -q clean package -DskipTests

# Runtime stage
FROM eclipse-temurin:21-jre-alpine
WORKDIR /app
RUN addgroup -S app && adduser -S app -G app
COPY --from=build /build/target/weather-service-*.jar app.jar
USER app
EXPOSE 8080
# Management port. Documentation only -- EXPOSE publishes nothing by itself; docker-compose.yml
# decides, and in production it does not map this one.
EXPOSE 9090
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
