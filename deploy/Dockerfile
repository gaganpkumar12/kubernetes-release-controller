# syntax=docker/dockerfile:1
FROM maven:3.9.16-eclipse-temurin-21@sha256:99e61abcff91a9b1333463bd8451fb18495d6eba9250ac66a338b518f8278320 AS build
WORKDIR /source
ARG MODULE
ARG SANDBOX_FAULT=false
COPY pom.xml ./
COPY services services
COPY control-plane control-plane
RUN --mount=type=cache,target=/root/.m2 case "$MODULE" in services/orders|services/fulfillment|control-plane) ;; *) exit 2;; esac \
    && case "$SANDBOX_FAULT:$MODULE" in true:services/orders) profile=-Psandbox-fault; output=target/sandbox-fault ;; false:*) profile=; output=target ;; *) exit 2 ;; esac \
    && mvn -B -ntp -pl "$MODULE" -am -DskipTests ${profile:+$profile} package \
    && cp "$MODULE/$output/"*.jar /application.jar \
    && test -s /application.jar

FROM eclipse-temurin:21-jre-alpine@sha256:5d7689f47d670aca766b9503a70bccc2d73b4eb9221ae8f714ae958313c4ce70
RUN apk add --no-cache curl
WORKDIR /app
COPY --from=build --chown=10001:10001 /application.jar /app/application.jar
USER 10001:10001
EXPOSE 8080
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=70", "-jar", "/app/application.jar"]
