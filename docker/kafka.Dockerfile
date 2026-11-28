# syntax=docker/dockerfile:1.10
#
# Broker Kafka del switch: la imagen oficial + el principal builder SPIFFE (libs/kafka-spiffe-principal, ADR 0018
# etapa 3) en el classpath. La configuracion (server.properties, tls-start.sh, init.sh) y el material TLS se montan en
# runtime desde deploy/compose: la imagen no lleva secretos ni configuracion.
#
# Endurecimiento (Trivy de la etapa imagenes, ADR 0028): la imagen oficial sale con paquetes de Alpine y JAR con CVE
# corregidos aguas arriba. Se actualizan los paquetes, se reemplazan los JAR del broker por la version corregida y se
# BORRAN los que el broker no usa (Jetty y Jackson JAX-RS son de Kafka Connect / MirrorMaker, jline del metadata shell):
# menos superficie, no solo menos CVE.
#
#   docker buildx bake kafka
ARG JDK_IMAGE=eclipse-temurin:21-jdk-noble@sha256:dc333cdac241f073941f043792f2a2f9b790bfe7cd98ef2843c08880986708de
ARG KAFKA_IMAGE=apache/kafka:4.3.0

FROM ${JDK_IMAGE} AS build
WORKDIR /src
COPY --link . .
# Compilado contra el kafka-clients del broker (scope provided): sin dependencias propias.
RUN --mount=type=cache,target=/root/.m2,sharing=locked \
    sh ./mvnw -B -ntp -q -pl libs/kafka-spiffe-principal -am package -Dmaven.test.skip=true
# JAR corregidos (mismas lineas que trae el broker, solo el parche)
ARG JACKSON=2.21.7
RUN --mount=type=cache,target=/root/.m2,sharing=locked \
    mkdir -p /out && for a in \
      com.fasterxml.jackson.core:jackson-core:${JACKSON} \
      com.fasterxml.jackson.core:jackson-databind:${JACKSON} \
      com.fasterxml.jackson.dataformat:jackson-dataformat-csv:${JACKSON} \
      com.fasterxml.jackson.dataformat:jackson-dataformat-yaml:${JACKSON} \
      com.fasterxml.jackson.datatype:jackson-datatype-jdk8:${JACKSON} \
      com.fasterxml.jackson.module:jackson-module-blackbird:${JACKSON} \
      at.yawk.lz4:lz4-java:1.11.4 \
      org.xerial.snappy:snappy-java:1.1.10.9 ; do \
      sh ./mvnw -B -ntp -q -N dependency:copy -Dartifact=$a -DoutputDirectory=/out || exit 1; \
    done

FROM ${KAFKA_IMAGE}
USER root
RUN apk upgrade --no-cache \
 && cd /opt/kafka/libs \
 && rm -f jetty-*.jar jline-*.jar jackson-jakarta-rs-*.jar jackson-module-jakarta-xmlbind-annotations-*.jar \
          jackson-core-*.jar jackson-databind-*.jar jackson-dataformat-*.jar jackson-datatype-jdk8-*.jar \
          jackson-module-blackbird-*.jar lz4-java-*.jar snappy-java-*.jar
COPY --link --chmod=0644 --from=build /out/ /opt/kafka/libs/
COPY --link --chmod=0644 --from=build /src/libs/kafka-spiffe-principal/target/kafka-spiffe-principal.jar \
     /opt/kafka/libs/kafka-spiffe-principal.jar
USER appuser
