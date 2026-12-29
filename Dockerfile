# The images of the three programs, built from the source, so that Docker is all a clone needs
# (docs/design.md section 41). compose.yaml picks one with `target`. No tests run here: CI runs them.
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
