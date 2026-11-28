package dev.miniswitch.gateway.processing;

import dev.miniswitch.common.pan.Pan;
import dev.miniswitch.common.pan.PanToken;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Cache de tokens recientes para operar con el vault caido (ADR 0032). <b>No guarda el PAN</b>: la clave es
 * HMAC-SHA256 del PAN con 256 bits aleatorios generados al crear la cache, que no salen de la memoria; el valor es el
 * token. Sin esa clave la cache no sirve ni para confirmar si un PAN esta. TTL corto y tope de entradas (LRU).
 */
public final class TokenCache {

    public enum Outcome { HIT, MISS, EXPIRED }

    public record Lookup(Outcome outcome, Optional<PanToken> token) {
    }

    private record Entry(PanToken token, Instant expires) {
    }

    private final Duration ttl;
    private final Clock clock;
    private final SecretKeySpec key;
    private final Map<String, Entry> entries;

    public TokenCache(Duration ttl, int maxEntries, Clock clock) {
        if (ttl.isNegative() || ttl.isZero() || maxEntries < 1) {
            throw new IllegalArgumentException("TTL y tope de la cache de tokens deben ser positivos");
        }
        this.ttl = ttl;
        this.clock = clock;
        byte[] k = new byte[32];
        new SecureRandom().nextBytes(k);
        this.key = new SecretKeySpec(k, "HmacSHA256");
        this.entries = new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, Entry> eldest) {
                return size() > maxEntries;
            }
        };
    }

    /** Despues de cada tokenizacion exitosa: guarda o refresca el vencimiento. */
    public synchronized void put(Pan pan, PanToken token) {
        entries.put(index(pan), new Entry(token, clock.instant().plus(ttl)));
    }

    /** Solo con el vault caido. Una entrada vencida se borra. */
    public synchronized Lookup get(Pan pan) {
        String k = index(pan);
        Entry e = entries.get(k);
        if (e == null) {
            return new Lookup(Outcome.MISS, Optional.empty());
        }
        if (!clock.instant().isBefore(e.expires())) {
            entries.remove(k);
            return new Lookup(Outcome.EXPIRED, Optional.empty());
        }
        return new Lookup(Outcome.HIT, Optional.of(e.token()));
    }

    public synchronized int size() {
        return entries.size();
    }

    /** Las claves del mapa, para los tests: deben ser HMAC (64 hex), nunca el PAN. */
    synchronized java.util.Set<String> indexes() {
        return java.util.Set.copyOf(entries.keySet());
    }

    private String index(Pan pan) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(key);
            return HexFormat.of().formatHex(mac.doFinal(pan.reveal().getBytes(StandardCharsets.US_ASCII)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HMAC-SHA256 no disponible", e);
        }
    }
}
