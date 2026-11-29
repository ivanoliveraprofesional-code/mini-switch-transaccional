# syntax=docker/dockerfile:1.10
#
# Imagen de cualquier servicio Spring Boot del switch. Un solo Dockerfile, un build por servicio:
#
#   ./mvnw -DskipTests package && scripts/jars.sh       # los JAR en target/jars (el contexto `jars`)
#   docker buildx bake                                   # todos (docker-bake.hcl)
#   docker build --build-context jars=target/jars --build-arg SERVICE=acquirer-gateway --build-arg PORTS="8583 8081" #     -t mini-switch/acquirer-gateway .
#
# Seguridad (CIS Docker 4.x, PCI DSS 2.2 / 6.3, NIST SP 800-190):
#   * Runtime distroless: sin shell, sin gestor de paquetes, sin curl. Superficie de ataque minima.
#   * Usuario no root (65532 "nonroot"); archivos de la app propiedad de root y de solo lectura.
#   * Compatible con --read-only + tmpfs en /tmp, --cap-drop=ALL y no-new-privileges.
#   * Imagenes base fijadas por digest (reproducible, inmune a re-tags). Renovar con Renovate/Dependabot.
#   * Sin secretos en la imagen: todo por variables de entorno o secretos montados en runtime.
#   * Las claves dummy del entrenamiento de CDS solo existen en el RUN del build, no en ninguna capa final.
#
# Optimizacion:
#   * JRE minima con jlink (solo los modulos que usa el servicio, calculados con jdeps).
#   * Capas de Spring Boot (dependencias / snapshots / aplicacion): un cambio de codigo solo invalida la ultima.
#   * Sin Maven en el build: se empaqueta el JAR que ya probo el pipeline (el mismo binario que paso los tests).
#   * AppCDS: archivo de clases pre-parseadas generado con una corrida de entrenamiento => arranque mas rapido.
#   * Flags de JVM para contenedores: limites de memoria por cgroup, ZGC generacional, salir ante OOM.
#     Sin heap dumps: un volcado de memoria del gateway o del vault contendria PAN en claro (PCI DSS 3.3).

ARG JDK_IMAGE=eclipse-temurin:21-jdk-noble@sha256:dc333cdac241f073941f043792f2a2f9b790bfe7cd98ef2843c08880986708de
ARG RUNTIME_IMAGE=gcr.io/distroless/java-base-debian13:nonroot@sha256:4b56aef44dee352ec8321ac447db1592909c029183a41be1c41375ca8b936549

# ---------------------------------------------------------------------------------------------------------------
FROM ${JDK_IMAGE} AS build
ARG SERVICE
RUN test -n "${SERVICE}" || (echo "falta --build-arg SERVICE=<modulo en services/>" && exit 1)
# 1-2) El JAR ejecutable que construyo y probo Maven (contexto `jars` = target/jars, scripts/jars.sh). La imagen no
# compila: siete builds de Maven en paralelo dentro de Docker eran la mitad del tiempo de la etapa (ADR 0028).
COPY --link --from=jars ${SERVICE}.jar /tmp/app.jar

# 3) Extraccion en capas (formato apto para CDS: app.jar + lib/).
WORKDIR /layers
RUN java -Djarmode=tools -jar /tmp/app.jar extract --layers --destination /layers

# 4) JRE minima: modulos que realmente usa la app + los que se cargan por reflexion/ServiceLoader/nombre.
#    jdk.charsets: jPOS (ISOUtil) pide el charset EBCDIC IBM1047 por nombre en su inicializador estatico; jdeps no
#    lo detecta y sin el el gateway no puede desempaquetar ningun mensaje ISO 8583.
RUN jdeps --ignore-missing-deps -q --recursive --multi-release 21 --print-module-deps \
          --class-path "/layers/dependencies/lib/*:/layers/snapshot-dependencies/lib/*" \
          /layers/application/app.jar > /tmp/modules \
 && echo "modulos jdeps: $(cat /tmp/modules)" \
 && jlink --add-modules "$(cat /tmp/modules),jdk.charsets,jdk.crypto.ec,jdk.management,jdk.management.agent,jdk.jfr,jdk.zipfs,jdk.naming.dns,jdk.localedata" \
          --include-locales=en,es \
          --strip-debug --no-man-pages --no-header-files --compress=zip-6 --generate-cds-archive \
          --output /jre

# 5) Health check (solo java.base).
COPY --link docker/HealthCheck.java /tmp/health/
RUN javac --release 21 -d /health /tmp/health/HealthCheck.java \
 && mkdir -p /data/saf /data/clearing
# Falla el build si la JRE recortada no tiene lo que se carga por nombre (y que jdeps no ve).
RUN mkdir -p /tmp/jrecheck \
 && printf '%s\n' 'public class JreCheck { public static void main(String[] a) {' \
      '  java.nio.charset.Charset.forName("IBM1047");' \
      '  System.out.println("JRE ok: charset EBCDIC IBM1047 disponible (jPOS)"); } }' > /tmp/jrecheck/JreCheck.java \
 && javac --release 21 -d /tmp/jrecheck /tmp/jrecheck/JreCheck.java \
 && /jre/bin/java -cp /tmp/jrecheck JreCheck

# 6) Layout final + entrenamiento de AppCDS con la misma JRE y las mismas rutas que en runtime.
#    spring.context.exit=onRefresh: levanta el contexto y sale sin abrir puertos ni conectar a Kafka/Postgres.
#    Las claves de VAULT_* y QR_TOKEN_KEY son aleatorias y solo viven en este RUN (no quedan en la imagen); WALLET_*
#    (ADR 0019) apunta a un dominio .invalid: el JWKS se baja recien con el primer token, nunca en el entrenamiento.
#    switch.tls.enabled=false SOLO en este RUN: el entrenamiento no abre puertos ni tiene certificados (ADR 0018). En
#    runtime el valor por defecto es true y sin material el servicio no arranca (falla cerrada).
RUN mkdir -p /app \
 && cp -a /layers/dependencies/. /layers/spring-boot-loader/. /layers/snapshot-dependencies/. /layers/application/. /app/
WORKDIR /app
RUN VAULT_KEK="$(head -c 32 /dev/urandom | base64)" VAULT_INDEX_KEY="$(head -c 32 /dev/urandom | base64)" \
    QR_TOKEN_KEY="$(head -c 32 /dev/urandom | base64)" \
    WALLET_ISSUER=https://entrenamiento.invalid/realms/x WALLET_JWKS_URI=https://entrenamiento.invalid/jwks \
    /jre/bin/java -XX:ArchiveClassesAtExit=/app/app.jsa -XX:+UseZGC -XX:+ZGenerational \
                  -Dspring.context.exit=onRefresh -Dswitch.tls.enabled=false \
                  -Dspring.main.banner-mode=off -Dlogging.level.root=WARN -jar /app/app.jar \
 && test -s /app/app.jsa

# ---------------------------------------------------------------------------------------------------------------
FROM ${RUNTIME_IMAGE} AS runtime
ARG SERVICE
ARG PORTS=8081
ARG VERSION=0.1.0-SNAPSHOT
ARG REVISION=unknown

LABEL org.opencontainers.image.title="mini-switch-${SERVICE}" \
      org.opencontainers.image.description="Mini Switch Transaccional - ${SERVICE}" \
      org.opencontainers.image.version="${VERSION}" \
      org.opencontainers.image.revision="${REVISION}" \
      org.opencontainers.image.licenses="NOASSERTION" \
      org.opencontainers.image.base.name="gcr.io/distroless/java-base-debian13:nonroot"

# MALLOC_ARENA_MAX=2: glibc crea hasta 8 arenas de malloc por nucleo y la JVM tiene decenas de hilos (el router, con 24
# consumidores de Kafka, ~180): eran ~100 MiB de memoria fuera del heap que empujaban el contenedor a su limite.
ENV JAVA_HOME=/opt/java \
    MALLOC_ARENA_MAX=2 \
    LANG=C.UTF-8 \
    TZ=UTC \
    SERVICE_VERSION=${VERSION} \
    MANAGEMENT_PORT=8081

# Todo propiedad de root, solo lectura para el usuario de la app (no puede modificar su propio codigo).
COPY --link --from=build --chown=0:0 --chmod=0755 /jre /opt/java
COPY --link --from=build --chown=0:0 --chmod=0755 /health /opt/health
# Orden de capas de menos a mas cambiante: un cambio de codigo solo re-descarga las dos ultimas.
COPY --link --from=build --chown=0:0 /layers/dependencies/ /app/
COPY --link --from=build --chown=0:0 /layers/spring-boot-loader/ /app/
COPY --link --from=build --chown=0:0 /layers/snapshot-dependencies/ /app/
COPY --link --from=build --chown=0:0 /layers/application/ /app/
COPY --link --from=build --chown=0:0 /app/app.jsa /app/app.jsa
# Unico directorio escribible por la app (p. ej. el journal del SAF del gateway). Con dueno nonroot: un volumen
# nombrado montado aca hereda ese dueno, asi que funciona con --read-only y sin correr nada como root.
COPY --link --from=build --chown=65532:65532 --chmod=0700 /data /var/lib/mini-switch

USER 65532:65532
WORKDIR /app
EXPOSE ${PORTS}

# start-period 180 s: en el disco mecanico y con el pipeline en paralelo el emisor tardo 128 s en arrancar;
# start-interval sondea cada 3 s mientras arranca, asi un servicio sano se detecta enseguida (Compose --wait).
HEALTHCHECK --interval=15s --timeout=5s --start-period=180s --start-interval=3s --retries=3 \
    CMD ["/opt/java/bin/java", "-Xshare:off", "-XX:TieredStopAtLevel=1", "-XX:+UseSerialGC", "-Xmx16m", \
         "-cp", "/opt/health", "HealthCheck"]

# Flags extra por JDK_JAVA_OPTIONS (p. ej. -XX:MaxRAMPercentage=50). Sin JAVA_TOOL_OPTIONS para no ensuciar los
# logs JSON con "Picked up ...".
# Heap: 45 % del limite del contenedor (512 MiB -> ~230 MiB; el vivo medido es ~100 MiB). Con 75 %, ZGC comprometia
# el heap entero y, sumado lo que esta fuera del heap (~130 MiB: metaspace, code cache, CDS, buffers de Kafka), el
# contenedor quedaba pegado a su limite: el kernel desalojaba su cache de archivos y cada camino de codigo nuevo se
# leia del disco (el primer retiro despues de un arranque esperaba los 12 s del gateway y daba 91).
ENTRYPOINT ["/opt/java/bin/java", \
    "-XX:SharedArchiveFile=/app/app.jsa", "-Xshare:auto", \
    "-XX:MaxRAMPercentage=45", "-XX:InitialRAMPercentage=25", \
    "-XX:+UseZGC", "-XX:+ZGenerational", \
    "-XX:+ExitOnOutOfMemoryError", \
    "-Djava.io.tmpdir=/tmp", "-Dfile.encoding=UTF-8", "-Djava.security.egd=file:/dev/urandom", \
    "-Dnetworkaddress.cache.ttl=30", \
    "-jar", "/app/app.jar"]
