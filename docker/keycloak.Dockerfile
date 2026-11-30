# syntax=docker/dockerfile:1.10
#
# Emisor de identidad de la wallet (ADR 0019): Keycloak con el build hecho en la imagen (kc.sh build), para arrancar
# con `start --optimized` sobre un filesystem de solo lectura (el Compose lo endurece como al resto). La configuracion
# (realm) y el material TLS se montan en runtime desde deploy/compose: la imagen no lleva secretos.
#
# Base de datos: Postgres (M6, ADR 0035) por TLS 1.3 verify-full y certificado de cliente, igual que los servicios: en
# el Compose postgres-keycloak, en AWS RDS. El vendor de la base es opcion de build (kc.sh build); la URL, el usuario
# y la clave son de runtime. El realm se importa al arrancar (--import-realm no pisa un realm que ya existe).
#
# Endurecimiento (Trivy de la etapa imagenes, ADR 0028), como en docker/kafka.Dockerfile: los JAR con CVE corregidos
# aguas arriba se reemplazan por la version corregida con el MISMO nombre de archivo (el indice de Quarkus apunta al
# archivo). Hoy: Guava.
#
#   docker buildx bake keycloak
ARG JDK_IMAGE=eclipse-temurin:21-jdk-noble@sha256:dc333cdac241f073941f043792f2a2f9b790bfe7cd98ef2843c08880986708de
ARG KEYCLOAK_IMAGE=quay.io/keycloak/keycloak:26.8.2

FROM ${JDK_IMAGE} AS parches
WORKDIR /src
COPY --link mvnw pom.xml ./
COPY --link .mvn/wrapper/maven-wrapper.properties .mvn/wrapper/
ARG GUAVA=33.7.2-jre
RUN --mount=type=cache,target=/root/.m2,sharing=locked \
    mkdir -p /out && sh ./mvnw -B -ntp -q -N dependency:copy -Dartifact=com.google.guava:guava:${GUAVA} \
      -DoutputDirectory=/out && mv /out/guava-${GUAVA}.jar /out/guava.jar

FROM ${KEYCLOAK_IMAGE} AS build
USER 1000
COPY --link --chmod=0644 --from=parches /out/guava.jar /opt/keycloak/lib/lib/main/com.google.guava.guava-33.6.0-jre.jar
ENV KC_DB=postgres \
    KC_CACHE=local \
    KC_HEALTH_ENABLED=true \
    KC_METRICS_ENABLED=false \
    KC_FEATURES_DISABLED=impersonation,device-flow,ciba,kerberos
RUN /opt/keycloak/bin/kc.sh build

FROM ${KEYCLOAK_IMAGE}
COPY --link --from=build /opt/keycloak/ /opt/keycloak/
COPY --link --chmod=0755 docker/keycloak-entrypoint.sh /opt/keycloak/bin/mini-switch-entrypoint.sh
# El usuario sin privilegios de la imagen oficial (uid 1000), explicito: nunca root.
USER 1000
# Opcion de runtime: el management (9000, red interna) en HTTP para el HEALTHCHECK; el de negocio sigue solo HTTPS.
ENV KC_HTTP_MANAGEMENT_SCHEME=http
# Readiness por el puerto de management: sin curl en la imagen, un GET con /dev/tcp de bash.
HEALTHCHECK --interval=5s --timeout=3s --start-period=180s --retries=30 \
  CMD ["bash", "-c", "exec 3<>/dev/tcp/127.0.0.1/9000 && printf 'GET /health/ready HTTP/1.1\\r\\nHost: localhost\\r\\nConnection: close\\r\\n\\r\\n' >&3 && grep -q '\"UP\"' <&3"]
ENTRYPOINT ["/opt/keycloak/bin/mini-switch-entrypoint.sh"]
CMD ["start", "--optimized", "--import-realm"]
