# Spring Authorization Server: JVM + AOT + tuned flags, on a jlink-minimized Java runtime (see README for the measurements).
# Base images are pinned by digest (the tag is the human-readable part; Dependabot, ecosystem docker, proposes updates).
# alpine gets `apk upgrade` at build time, so security fixes of the packages still arrive.
# The jlink and runtime stages are the same in the four Java services (service-idp, -rwx, -skills, -pinmap): change one, change all.

FROM eclipse-temurin:25-jdk@sha256:eb239215d8ac266fa3bee3a79b24274dcfb53ce7e762d24d2147685435b1aaec AS build
WORKDIR /src
COPY .mvn .mvn
COPY mvnw pom.xml ./
RUN ./mvnw -q -B dependency:go-offline
COPY src src
# the version is the git tag (pom.xml keeps a placeholder); local builds get the SNAPSHOT default
ARG APP_VERSION=0.0.0-SNAPSHOT
RUN ./mvnw -q -B -DskipTests -Drevision=$APP_VERSION -Pjvm-aot package

# jlink must run on a musl JDK to match the alpine runtime stage.
FROM eclipse-temurin:25-jdk-alpine@sha256:22edbb1021420ae6e248519d1af07577742314d67d4c60fcbb2e285b7e47fa78 AS jlink
COPY --from=build /src/target/auth-server-*.jar /app.jar
# module list: what jdeps finds in the app and its libraries, plus the modules that are loaded reflectively;
# a gap shows as NoClassDefFoundError at a feature's first use, not at startup
RUN java -Djarmode=tools -jar /app.jar extract --destination /x >/dev/null && \
    MODS=$(jdeps --ignore-missing-deps --multi-release 25 --print-module-deps --class-path '/x/lib/*' /x/app.jar) && \
    echo "jdeps modules: $MODS" && \
    jlink --add-modules "$MODS,jdk.crypto.ec,jdk.unsupported,java.management,java.naming,java.sql,java.xml,java.logging,java.security.jgss,java.instrument,jdk.zipfs" \
          --strip-debug --no-man-pages --no-header-files --compress=zip-6 --output /jre

FROM alpine:3@sha256:69447917796609cfd4bc55d0e4989e311549510ca3c5ee4eb768e25dce5f78bc
ARG APP_VERSION=0.0.0-SNAPSHOT
ARG GIT_SHA=unknown
# "created" is added by docker/metadata-action in CI
LABEL org.opencontainers.image.source="https://github.com/javanix-portal/service-idp" \
      org.opencontainers.image.version=$APP_VERSION \
      org.opencontainers.image.revision=$GIT_SHA
# numeric uid: the chart sets runAsNonRoot, which the kubelet can only verify for a number
RUN addgroup -S app && adduser -S -u 10001 app -G app && apk upgrade --no-cache && apk add --no-cache zlib
COPY --from=jlink /jre /opt/jre
COPY --from=jlink /app.jar /app.jar
# -Xmx96m was validated only under light load; revisit with real traffic.
ENV JAVA_TOOL_OPTIONS="-Dspring.aot.enabled=true -XX:+UseSerialGC -Xmx96m -Xss512k -XX:MaxMetaspaceSize=96m -XX:ReservedCodeCacheSize=32m -XX:TieredStopAtLevel=1 -XX:MaxDirectMemorySize=16m"
USER 10001
EXPOSE 9000
ENTRYPOINT ["/opt/jre/bin/java", "-jar", "/app.jar"]
