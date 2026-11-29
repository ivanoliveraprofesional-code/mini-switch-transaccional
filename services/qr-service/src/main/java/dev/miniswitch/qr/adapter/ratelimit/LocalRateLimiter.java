package dev.miniswitch.qr.adapter.ratelimit;

import java.time.Clock;
import java.time.Duration;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Buckets en memoria de esta instancia: el respaldo cuando Valkey no responde (ADR 0034). Acotado en entradas: al
 * llegar al tope se descartan los buckets llenos (equivalen a uno nuevo) y, si no alcanza, el mas viejo.
 */
public final class LocalRateLimiter implements RateLimiter {

    static final int MAX_KEYS = 100_000;

    private static final class Bucket {
        double tokens;
        long updatedMs;

        Bucket(double tokens, long updatedMs) {
            this.tokens = tokens;
            this.updatedMs = updatedMs;
        }
    }

    private final Clock clock;
    private final int maxKeys;
    private final Map<String, Bucket> buckets = new ConcurrentHashMap<>();

    public LocalRateLimiter(Clock clock) {
        this(clock, MAX_KEYS);
    }

    LocalRateLimiter(Clock clock, int maxKeys) {
        this.clock = clock;
        this.maxKeys = maxKeys;
    }

    @Override
    public Decision acquire(String key, Limit limit) {
        long now = clock.millis();
        if (!buckets.containsKey(key) && buckets.size() >= maxKeys) {
            evict(now, limit);
        }
        Bucket b = buckets.computeIfAbsent(key, k -> new Bucket(limit.capacity(), now));
        synchronized (b) {
            double rate = limit.ratePerMs();
            b.tokens = Math.min(limit.capacity(), b.tokens + Math.max(0, now - b.updatedMs) * rate);
            b.updatedMs = now;
            if (b.tokens >= 1) {
                b.tokens -= 1;
                return Decision.allow();
            }
            return new Decision(false, Duration.ofMillis((long) Math.ceil((1 - b.tokens) / rate)));
        }
    }

    private void evict(long now, Limit limit) {
        long full = limit.period().toMillis();
        buckets.values().removeIf(b -> now - b.updatedMs >= full);
        Iterator<String> it = buckets.keySet().iterator();
        while (buckets.size() >= maxKeys && it.hasNext()) {
            it.next();
            it.remove();
        }
    }

    int size() {
        return buckets.size();
    }
}
