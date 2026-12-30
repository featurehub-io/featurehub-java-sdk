# A todo server (featurehub-sdk-docs specs/todo-server-tests.yaml) built from this repository, for the end-to-end
# tests (.github/workflows/e2e-tests.yaml).
#
#   docker build -t todo-server:e2e .                                       the Jersey 3 todo server
#   docker build --build-arg example=todo-java-jersey2 -t todo-server:e2e .  the Jersey 2 one
#   docker build --target build -t java-sdk-build:e2e .                     the build, with the Java todo-server tests
#                                                                           (examples/todo-server-tests) ready to run
#
# The todo server listens on 8099. It reads FEATUREHUB_EDGE_URL and FEATUREHUB_CLIENT_API_KEY, and connects as
# FEATUREHUB_CONNECT_TYPE and FEATUREHUB_CONNECT_INTERVAL say (streaming without them); FEATUREHUB_CLIENT=okhttp uses
# the OKHttp client rather than Jersey's.
FROM maven:3.9-eclipse-temurin-21 AS build

# Maven Central now and then refuses or drops a download, so try again rather than fail the build
ENV MAVEN_ARGS="-Daether.connector.http.retryHandler.count=5 -Daether.connector.http.retryHandler.interval=2000"

WORKDIR /src
COPY . /src/

RUN cd support && mvn -B -q -DskipTests -f pom-tiles.xml install \
  && cd .. && mvn -B -q -DskipTests install

# the Java todo-server tests: without FEATUREHUB_EDGE_URL they skip, but running them fetches everything they need
RUN cd examples/todo-server-tests && mvn -B -q test

# last, so building the other todo server only repeats this
ARG example=todo-java-jersey3
RUN cd examples/$example \
  && mvn -B -q dependency:copy-dependencies -DincludeScope=runtime -DoutputDirectory=/app/lib \
  && cp $(ls target/$example-*.jar | grep -v -e '-sources.jar' -e '-javadoc.jar' -e '-tests.jar') /app/app.jar

FROM eclipse-temurin:21-jre

COPY --from=build /app /app

EXPOSE 8099
ENTRYPOINT ["java", "-cp", "/app/app.jar:/app/lib/*", "todo.backend.Application"]
