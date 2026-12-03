# Spring Authorization Server: JVM + AOT + tuned flags, on a jlink-minimized Java runtime (see README for the measurements).
FROM eclipse-temurin:25-jdk AS build
WORKDIR /src
COPY .mvn .mvn
COPY mvnw pom.xml ./
RUN ./mvnw -q -B dependency:go-offline
COPY src src
# the version is the git tag (pom.xml keeps a placeholder); local builds get the SNAPSHOT default
ARG APP_VERSION=0.0.0-SNAPSHOT
RUN ./mvnw -q -B -DskipTests -Drevision=$APP_VERSION -Pjvm-aot package

# jlink must run on a musl JDK to match the alpine runtime stage.
FROM eclipse-temurin:25-jdk-alpine AS jlink
COPY --from=build /src/target/auth-server-*.jar /app.jar
RUN java -Djarmode=tools -jar /app.jar extract --destination /x >/dev/null && \
    MODS=$(jdeps --ignore-missing-deps --multi-release 25 --print-module-deps --class-path '/x/lib/*' /x/app.jar) && \
    jlink --add-modules "$MODS,jdk.crypto.ec,jdk.unsupported,java.management,java.naming,java.sql,java.xml,java.logging,java.security.jgss,java.instrument,jdk.zipfs" \
          --strip-debug --no-man-pages --no-header-files --compress=zip-6 --output /jre

FROM alpine:3
ARG APP_VERSION=0.0.0-SNAPSHOT
ARG GIT_SHA=unknown
LABEL org.opencontainers.image.source="https://github.com/davydov-vyacheslav/javanix-infrastructure" \
      org.opencontainers.image.version=$APP_VERSION \
      org.opencontainers.image.revision=$GIT_SHA
RUN addgroup -S app && adduser -S -u 10001 app -G app && apk upgrade --no-cache && apk add --no-cache zlib
COPY --from=jlink /jre /opt/jre
COPY --from=jlink /app.jar /app.jar
# -Xmx96m was validated only under light load; revisit with real traffic.
ENV JAVA_TOOL_OPTIONS="-Dspring.aot.enabled=true -XX:+UseSerialGC -Xmx96m -Xss512k -XX:MaxMetaspaceSize=96m -XX:ReservedCodeCacheSize=32m -XX:TieredStopAtLevel=1 -XX:MaxDirectMemorySize=16m"
USER 10001
EXPOSE 9000
ENTRYPOINT ["/opt/jre/bin/java", "-jar", "/app.jar"]
