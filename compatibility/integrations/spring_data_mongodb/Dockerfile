# Copyright (c) Microsoft Corporation.
# SPDX-License-Identifier: MIT

FROM eclipse-temurin:21.0.13.1_2-jdk-noble@sha256:43151467884a80872f6b3683c08969a8d07188ce3d0c357da52bb7e931c350c1 AS build

COPY jars /app/jars
COPY compatibility /src/compatibility
RUN javac --release 21 -encoding UTF-8 -proc:none -parameters -Xlint:-options \
    -cp '/app/jars/*' -d /app/classes \
    /src/compatibility/client.java /src/compatibility/integrations/spring_data_mongodb/*.java

FROM eclipse-temurin:21.0.13.1_2-jre-noble@sha256:d8c4be3c3bfbb003cf84ce7ad32dd73533cee8f21bd8a0a1f9a38eaddcdfd443

COPY jars /app/jars
COPY --from=build /app/classes /app/classes
COPY compatibility/integrations/spring_data_mongodb/dependencies.lock.json /app/dependencies.lock.json
WORKDIR /app
USER 1000:1000
ENV COMPATIBILITY_ACTIVE=1
ENTRYPOINT ["java", "-XX:-UsePerfData", "-XX:+ExitOnOutOfMemoryError", "-cp", "/app/classes:/app/jars/*", "CompatibilityClient"]
