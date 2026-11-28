# syntax=docker/dockerfile:1.10
#
# Broker Kafka del switch: la imagen oficial + el principal builder SPIFFE (libs/kafka-spiffe-principal, ADR 0018
# etapa 3) en el classpath. La configuracion (server.properties, tls-start.sh, init.sh) y el material TLS se montan en
# runtime desde deploy/compose: la imagen no lleva secretos ni configuracion.
#
#   docker buildx bake kafka
ARG JDK_IMAGE=eclipse-temurin:21-jdk-noble@sha256:dc333cdac241f073941f043792f2a2f9b790bfe7cd98ef2843c08880986708de
ARG KAFKA_IMAGE=apache/kafka:3.9.1

FROM ${JDK_IMAGE} AS build
WORKDIR /src
COPY --link . .
# Compilado contra el kafka-clients de la imagen del broker (3.9.1, scope provided): sin dependencias propias.
RUN --mount=type=cache,target=/root/.m2,sharing=locked \
    sh ./mvnw -B -ntp -q -pl libs/kafka-spiffe-principal -am package -Dmaven.test.skip=true

FROM ${KAFKA_IMAGE}
COPY --link --chmod=0644 --from=build /src/libs/kafka-spiffe-principal/target/kafka-spiffe-principal.jar \
     /opt/kafka/libs/kafka-spiffe-principal.jar
