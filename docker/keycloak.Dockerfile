# syntax=docker/dockerfile:1.10
#
# Emisor de identidad de la wallet (ADR 0019): Keycloak con el build hecho en la imagen (kc.sh build), para arrancar
# con `start --optimized` sobre un filesystem de solo lectura (el Compose lo endurece como al resto). La configuracion
# (realm) y el material TLS se montan en runtime desde deploy/compose: la imagen no lleva secretos.
#
# Base de datos: dev-file (H2 en tmpfs), solo desarrollo: el realm se importa en cada arranque y no hay datos que
# conservar (los usuarios de prueba vienen del realm). En AWS (M6): Postgres administrado.
#
#   docker buildx bake keycloak
ARG KEYCLOAK_IMAGE=quay.io/keycloak/keycloak:26.8.2

FROM ${KEYCLOAK_IMAGE} AS build
ENV KC_DB=dev-file \
    KC_CACHE=local \
    KC_HEALTH_ENABLED=true \
    KC_METRICS_ENABLED=false \
    KC_FEATURES_DISABLED=impersonation,device-flow,ciba,kerberos
RUN /opt/keycloak/bin/kc.sh build

FROM ${KEYCLOAK_IMAGE}
COPY --link --from=build /opt/keycloak/ /opt/keycloak/
# Opcion de runtime: el management (9000, red interna) en HTTP para el HEALTHCHECK; el de negocio sigue solo HTTPS.
ENV KC_HTTP_MANAGEMENT_SCHEME=http
# Readiness por el puerto de management (HTTP solo en la red interna; el de negocio es HTTPS): sin curl en la imagen,
# un GET con /dev/tcp de bash.
HEALTHCHECK --interval=5s --timeout=3s --start-period=180s --retries=30 \
  CMD ["bash", "-c", "exec 3<>/dev/tcp/127.0.0.1/9000 && printf 'GET /health/ready HTTP/1.1\\r\\nHost: localhost\\r\\nConnection: close\\r\\n\\r\\n' >&3 && grep -q '\"UP\"' <&3"]
ENTRYPOINT ["/opt/keycloak/bin/kc.sh"]
CMD ["start", "--optimized", "--import-realm"]
