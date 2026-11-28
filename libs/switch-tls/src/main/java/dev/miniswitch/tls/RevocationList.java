package dev.miniswitch.tls;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.cert.CRL;
import java.security.cert.CertificateFactory;
import java.security.cert.X509CRL;
import java.security.cert.X509Certificate;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Revocacion de certificados por CRL (ADR 0018, etapa 3). Un archivo PEM con uno o mas CRL (uno por CA). Cada CRL se
 * acepta solo si lo firmo una de las CA del switch; un CRL de otro emisor o con la firma rota hace fallar la carga.
 *
 * <ul>
 *   <li><b>Falla cerrada al arrancar:</b> si se configuro un CRL y no se puede leer o no verifica, no hay servicio.</li>
 *   <li><b>Recarga sin reiniciar</b> ({@link #startReloading}): si el archivo cambia y el nuevo verifica, se reemplaza de
 *   forma atomica y se avisa a los oyentes (p. ej. el gateway corta las conexiones de los revocados). Si el nuevo no
 *   verifica, se sigue aplicando el anterior y se registra el error: nunca se "pierde" una revocacion.</li>
 *   <li><b>Vencido</b> ({@code nextUpdate} en el pasado): se sigue aplicando y {@link #stale()} lo marca para alertar.</li>
 * </ul>
 */
public final class RevocationList implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(RevocationList.class);

    private record Snapshot(List<X509CRL> crls, String digest) {
    }

    private final Path path;
    private final List<X509Certificate> issuers;
    private final Clock clock;
    private final List<Consumer<RevocationList>> listeners = new CopyOnWriteArrayList<>();
    private volatile Snapshot current;
    private final java.util.concurrent.atomic.AtomicInteger failedReloads = new java.util.concurrent.atomic.AtomicInteger();
    private ScheduledExecutorService reloader;

    private RevocationList(Path path, List<X509Certificate> issuers, Clock clock) {
        this.path = path;
        this.issuers = List.copyOf(issuers);
        this.clock = clock;
        this.current = read();
    }

    /** Carga el CRL ({@code issuers}: las CA del switch). Falla si no se puede leer o algun CRL no verifica. */
    public static RevocationList load(Path path, Collection<X509Certificate> issuers, Clock clock) {
        if (path == null) {
            throw new IllegalArgumentException("falta el archivo de CRL");
        }
        return new RevocationList(path, new ArrayList<>(issuers), clock);
    }

    /** El certificado fue revocado por la CA que lo emitio. */
    public boolean isRevoked(X509Certificate cert) {
        for (X509CRL crl : current.crls()) {
            if (crl.getIssuerX500Principal().equals(cert.getIssuerX500Principal()) && crl.isRevoked(cert)) {
                return true;
            }
        }
        return false;
    }

    /** Algun CRL vencio ({@code nextUpdate} en el pasado): se sigue aplicando, pero hay que regenerarlo. */
    public boolean stale() {
        Instant now = clock.instant();
        return current.crls().stream().anyMatch(c -> c.getNextUpdate() != null && c.getNextUpdate().toInstant().isBefore(now));
    }

    public int revokedCount() {
        return current.crls().stream().mapToInt(c -> c.getRevokedCertificates() == null ? 0 : c.getRevokedCertificates().size()).sum();
    }

    /** Recargas fallidas desde la ultima exitosa (para metricas y alertas). */
    public int failedReloads() {
        return failedReloads.get();
    }

    /** Se llama despues de cada recarga que cambio el CRL. */
    public void onChange(Consumer<RevocationList> listener) {
        listeners.add(listener);
    }

    /** Relee el archivo; si cambio y verifica, lo aplica. Devuelve {@code true} si se aplico un CRL nuevo. */
    public boolean reload() {
        Snapshot next;
        try {
            next = read();
        } catch (RuntimeException e) {
            failedReloads.incrementAndGet();
            log.error("CRL: el archivo nuevo no se pudo cargar ({}); se sigue aplicando el anterior", e.getMessage());
            return false;
        }
        failedReloads.set(0);
        if (next.digest().equals(current.digest())) {
            return false;
        }
        current = next;
        log.warn("CRL recargado: {} certificados revocados", revokedCount());
        for (Consumer<RevocationList> l : listeners) {
            try {
                l.accept(this);
            } catch (RuntimeException e) {
                log.error("CRL: un oyente fallo al aplicar la recarga", e);
            }
        }
        return true;
    }

    /** Recarga periodica en un hilo daemon. */
    public synchronized void startReloading(Duration every) {
        if (reloader != null) {
            return;
        }
        reloader = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "crl-reload");
            t.setDaemon(true);
            return t;
        });
        reloader.scheduleWithFixedDelay(this::reload, every.toMillis(), every.toMillis(), TimeUnit.MILLISECONDS);
    }

    @Override
    public synchronized void close() {
        if (reloader != null) {
            reloader.shutdownNow();
            reloader = null;
        }
    }

    private Snapshot read() {
        byte[] bytes;
        try {
            bytes = Files.readAllBytes(path);
        } catch (IOException e) {
            throw new UncheckedIOException("no se pudo leer el archivo de CRL", e);
        }
        try {
            Collection<? extends CRL> parsed = CertificateFactory.getInstance("X.509")
                    .generateCRLs(new ByteArrayInputStream(bytes));
            if (parsed.isEmpty()) {
                throw new IllegalStateException("el archivo de CRL no tiene ningun CRL");
            }
            List<X509CRL> crls = new ArrayList<>();
            for (CRL c : parsed) {
                X509CRL crl = (X509CRL) c;
                verify(crl);
                crls.add(crl);
            }
            return new Snapshot(List.copyOf(crls), java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("el archivo de CRL no es un PEM X.509 valido", e);
        }
    }

    private void verify(X509CRL crl) {
        for (X509Certificate ca : issuers) {
            if (ca.getSubjectX500Principal().equals(crl.getIssuerX500Principal())) {
                try {
                    crl.verify(ca.getPublicKey());
                    return;
                } catch (GeneralSecurityException e) {
                    throw new IllegalStateException("la firma del CRL no verifica contra su CA", e);
                }
            }
        }
        throw new IllegalStateException("CRL de un emisor que no es una CA del switch");
    }
}
