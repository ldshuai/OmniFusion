FROM maven:3.9-eclipse-temurin-17 AS builder
WORKDIR /src/flink-operators
COPY backend-core/docker-maven-settings.xml ./
COPY shared-spatial/src /src/shared-spatial/src
COPY flink-operators/pom.xml ./
COPY flink-operators/src ./src
RUN --mount=type=cache,id=omni-m2,target=/root/.m2/repository mvn -B -ntp -s docker-maven-settings.xml -Dmaven.test.skip=true package
FROM busybox:latest
COPY --from=builder /src/flink-operators/target/dc-flink-operators.jar /artifact/
