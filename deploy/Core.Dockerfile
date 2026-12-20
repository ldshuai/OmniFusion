FROM maven:3.9-eclipse-temurin-17 AS builder
WORKDIR /src/backend-core
COPY backend-core/pom.xml backend-core/docker-maven-settings.xml ./
COPY shared-spatial/src /src/shared-spatial/src
COPY backend-core/src ./src
RUN --mount=type=cache,id=omni-m2,target=/root/.m2/repository mvn -B -ntp -s docker-maven-settings.xml -Dmaven.test.skip=true package
FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=builder /src/backend-core/target/backend-core-1.0.0.jar app.jar
ENTRYPOINT ["java","-jar","/app/app.jar"]
