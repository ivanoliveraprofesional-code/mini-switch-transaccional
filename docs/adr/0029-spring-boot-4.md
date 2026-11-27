# ADR 0029 — Migración a Spring Boot 4.1 (Spring Framework 7)

**Estado:** Aceptado por el humano (2026-11-27: "migra tambien a spring boot 4"). Reemplaza la línea de versiones del
ADR 0002 (Spring Boot 3.5.16).

## Contexto
La etapa `imagenes` del pipeline (ADR 0028) encontró en todas las imágenes dos RCE CRITICAL en `spring-webmvc` 6.2.19
(CVE-2026-47884 y CVE-2026-47890). Se corrigen solo en Spring Framework 7.0.9 o posterior. Spring Boot 3.5.16 y
Framework 6.2.19 son las últimas versiones libres de su línea, así que no iba a llegar un parche. La misma corrida
encontró CVE en Tomcat 10.1, Jackson 2.21, pgjdbc, snappy-java y lz4-java, todas fijadas por el BOM de Boot 3.5.

## Decisión
- **Spring Boot 4.1.3** (Framework 7.0.11, Tomcat 11, Jackson 3.1, Kafka clients 4.2, Testcontainers 2.0, Flyway 12).
  Se toma la última versión de parche de 4.1 y no la 4.2.0, que salió la misma semana.
- **Starters modulares de Boot 4.** La autoconfiguración que antes venía con la librería ahora necesita su starter:
  `spring-boot-starter-kafka`, `spring-boot-starter-flyway`, `spring-boot-starter-restclient`,
  `spring-boot-starter-webmvc` y `spring-boot-starter-opentelemetry`. Sin ellos la librería queda en el classpath
  pero no se configura nada, sin error visible.
- **Jackson 3** (`tools.jackson.*`), sin la capa de compatibilidad con Jackson 2. `JacksonException` es unchecked, así
  que las firmas `throws JsonProcessingException` desaparecen. El router sigue tratando un JSON inválido como no
  reintentable: va directo a la DLT.
- **`switch-tls`** registra el customizer del `RestClient` solo si está `spring-boot-restclient`, de modo que los
  servicios sin cliente HTTP no lo arrastran. El customizer del servidor HTTPS usa los paquetes nuevos
  (`org.springframework.boot.web.server.servlet`).
- **Propiedades OTLP renombradas**: `management.opentelemetry.tracing.export.otlp.endpoint` y
  `management.tracing.export.otlp.enabled`.
- **Runtime `distroless/java-base-debian13`**. El último digest de debian12 seguía con brotli (CRITICAL), expat,
  lcms2 y pcre2 sin corregir; debian13 da 0 HIGH/CRITICAL en Trivy.
- La etapa `dependencias` del pipeline también escanea los JAR ejecutables con `trivy rootfs`. Las versiones que fija
  un BOM no aparecen en los POM, y por eso la etapa no había detectado estas CVE.

## Consecuencias
- El diseño (`proyecto-mini-switch-transaccional.md`) dice "Spring Boot 3.x": este ADR lo actualiza.
- Las APIs de prueba se movieron de módulo (por ejemplo, `TomcatServletWebServerFactory` está ahora en
  `org.springframework.boot.tomcat.servlet`). Si un test nuevo no compila, lo primero es buscar el paquete nuevo.
- Boot 4.1 tiene soporte libre hasta mediados de 2027. Habrá que pasar a 4.2 o a la siguiente antes de esa fecha.
