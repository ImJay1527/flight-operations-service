# ---- build stage ----
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /app
COPY pom.xml .
RUN mvn -q -B dependency:go-offline
COPY src ./src
RUN mvn -q -B package -DskipTests

# ---- run stage ----
FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=build /app/target/*.jar app.jar
# not root (Assignment 3, WP5); a number, so that Kubernetes can check it (runAsNonRoot)
RUN useradd --system --uid 10001 --no-create-home flightops
USER 10001
# docker build --build-arg VERSION=1.2.0 . (header X-Version; tells the canary from the stable version)
ARG VERSION=dev
ENV APP_VERSION=$VERSION
EXPOSE 8083
ENTRYPOINT ["java", "-jar", "app.jar"]
