# The images of the four programs, built from the source, so that Docker is all a clone needs
# (docs/design.md section 41). compose.yaml picks one with `target`. No tests run here: CI runs them.
FROM node:26.15.1-alpine3.24 AS console
WORKDIR /src/console
# The packages first, so that a change of the code alone does not fetch them again.
COPY console/package.json console/package-lock.json console/.npmrc ./
RUN --mount=type=cache,target=/root/.npm npm ci
COPY console ./
RUN npm run build

FROM eclipse-temurin:25.0.5.1_2-jdk-alpine-3.24 AS build
WORKDIR /src
# .dockerignore lets in the sources of the build and nothing else.
COPY . .
RUN --mount=type=cache,target=/root/.gradle sh gradlew installDist --no-daemon

FROM eclipse-temurin:25.0.5.1_2-jre-alpine-3.24 AS runtime
RUN adduser -D -H -u 10001 app
USER 10001

FROM runtime AS switch
COPY --from=build /src/switch/build/install/switch /opt/switch
# A switch that has run out of memory may go on without accepting anyone (section 15).
ENV JAVA_OPTS=-XX:+ExitOnOutOfMemoryError
ENTRYPOINT ["/opt/switch/bin/switch"]

FROM runtime AS issuer-sim
COPY --from=build /src/issuer-sim/build/install/issuer-sim /opt/issuer-sim
ENTRYPOINT ["/opt/issuer-sim/bin/issuer-sim"]

FROM runtime AS acquirer-sim
COPY --from=build /src/acquirer-sim/build/install/acquirer-sim /opt/acquirer-sim
ENTRYPOINT ["/opt/acquirer-sim/bin/acquirer-sim"]

# The console's API, which serves the console too.
FROM runtime AS admin
COPY --from=build /src/admin/build/install/admin /opt/admin
COPY --from=console /src/console/dist /opt/console
# A heap of its own size, as the JVM would take a quarter of the machine. Out of memory it ends, and
# Compose starts it again (section 41).
ENV JAVA_OPTS="-Xmx256m -XX:+ExitOnOutOfMemoryError"
ENTRYPOINT ["/opt/admin/bin/admin", "--console", "/opt/console"]
