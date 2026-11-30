package dev.miniswitch.pkisync;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Sidecar de cada tarea de ECS (M6b, ADR 0036). ECS inyecta los secretos como variables de entorno y
 * {@code switch-tls} lee archivos: este proceso escribe el certificado de la tarea (de su secreto de Secrets Manager,
 * que solo el rol de esa tarea puede leer) y mantiene al dia el CRL de las CA privadas (de S3). El servicio relee el
 * CRL sin reiniciar (ADR 0018); el contenedor del servicio arranca cuando este esta listo (readiness).
 *
 * <p>Nunca loguea el material: solo que lo escribio y cuantos bytes tiene el CRL.
 */
public final class PkiSync {

    private static final Logger log = LoggerFactory.getLogger(PkiSync.class);
    /** Archivos del secreto TLS (JSON) y donde quedan: los mismos nombres que scripts/dev-pki.sh. */
    static final Map<String, String> TLS_FILES = Map.of("cert", "cert.pem", "key", "key.pem", "ca", "ca.pem",
            "terminalCa", "terminal-ca.pem", "rdsCa", "rds-ca.pem");
    static final java.util.List<String> FIELDS = java.util.List.of("cert", "key", "ca", "terminalCa", "rdsCa");
    /** Opcionales: la CA de terminales (solo quien las atiende) y la de RDS (solo quien tiene base en AWS). */
    static final java.util.Set<String> OPTIONAL = java.util.Set.of("terminalCa", "rdsCa");

    private final Path tlsDir;
    private final Path crlFile;
    private final Supplier<String> crl;
    private final Duration every;
    private final Clock clock;
    private volatile boolean tlsReady;
    private volatile Instant lastCrl;

    public PkiSync(Path tlsDir, Path crlFile, Supplier<String> crl, Duration every, Clock clock) {
        this.tlsDir = tlsDir;
        this.crlFile = crlFile;
        this.crl = crl;
        this.every = every;
        this.clock = clock;
    }

    /** El secreto TLS de la tarea: {@code {"cert","key","ca","terminalCa","rdsCa"}} en PEM (los dos ultimos opcionales). */
    public void writeTls(String json) {
        if (json == null || json.isBlank()) {
            throw new IllegalStateException("falta el secreto TLS de la tarea (PKI_SYNC_TLS_JSON)");
        }
        JsonNode node;
        try {
            node = JsonMapper.builder().build().readTree(json);
        } catch (RuntimeException e) {
            throw new IllegalStateException("el secreto TLS no es JSON valido"); // sin el contenido
        }
        // primero se valida todo, despues se escribe: nunca queda un material a medias
        Map<String, String> pems = new java.util.LinkedHashMap<>();
        for (String field : FIELDS) {
            JsonNode v = node.get(field);
            if (v == null || !v.isString()) {
                if (OPTIONAL.contains(field)) {
                    continue;
                }
                throw new IllegalStateException("al secreto TLS le falta " + field);
            }
            pems.put(field, v.asString());
        }
        for (var e : pems.entrySet()) {
            String expected = e.getKey().equals("key") ? "-----BEGIN PRIVATE KEY-----" : "-----BEGIN CERTIFICATE-----";
            if (!e.getValue().contains(expected)) {
                throw new IllegalStateException("el campo " + e.getKey() + " del secreto TLS no es PEM");
            }
        }
        pems.forEach((field, pem) -> write(tlsDir.resolve(TLS_FILES.get(field)), pem, field.equals("key")));
        tlsReady = true;
        log.info("certificado de la tarea escrito en {}", tlsDir);
    }

    /** Baja el CRL de las CA y lo publica de forma atomica (los servicios nunca leen uno a medias). */
    public void refreshCrl() {
        String pem = crl.get();
        if (!pem.contains("-----BEGIN X509 CRL-----")) {
            throw new IllegalStateException("el CRL bajado no es PEM");
        }
        write(crlFile, pem, false);
        lastCrl = clock.instant();
        log.info("CRL actualizado ({} bytes)", pem.length());
    }

    /** Listo: certificado escrito y un CRL de hace menos de tres intervalos (un par de fallas seguidas se toleran). */
    public boolean ready() {
        Instant last = lastCrl;
        return tlsReady && last != null && Duration.between(last, clock.instant()).compareTo(every.multipliedBy(3)) < 0;
    }

    static void write(Path target, String content, boolean secret) {
        try {
            Files.createDirectories(target.getParent());
            Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
            Files.writeString(tmp, content, StandardCharsets.US_ASCII);
            if (FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
                // el servicio corre con el mismo usuario (65532): la clave solo para el
                Files.setPosixFilePermissions(tmp, PosixFilePermissions.fromString(secret ? "rw-------" : "rw-r--r--"));
            }
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            throw new UncheckedIOException("no se pudo escribir " + target.getFileName(), e);
        }
    }
}
