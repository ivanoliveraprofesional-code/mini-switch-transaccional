package dev.miniswitch.qr.adapter.ratelimit;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * Valkey primero; si no responde, los respaldos locales de esta instancia (ADR 0034). Despues de una falla no se
 * vuelve a probar Valkey por {@code RETRY_AFTER}: un Valkey caido no suma su timeout a cada pedido.
 * Metrica {@code switch_qr_rate_limit_backend} (1 = Valkey, 0 = local).
 */
public final class ResilientStores {

    private static final Logger log = LoggerFactory.getLogger(ResilientStores.class);
    static final Duration RETRY_AFTER = Duration.ofSeconds(5);

    private final Clock clock;
    private final AtomicLong degradedUntil = new AtomicLong();
    private final RateLimiter limiter;
    private final ProofReplayGuard replay;

    public ResilientStores(RateLimiter primary, RateLimiter local, ProofReplayGuard primaryReplay,
                           ProofReplayGuard localReplay, Clock clock, MeterRegistry meters) {
        this.clock = clock;
        this.limiter = (key, limit) -> call(() -> primary.acquire(key, limit), () -> local.acquire(key, limit));
        this.replay = (jti, ttl) -> call(() -> primaryReplay.firstUse(jti, ttl), () -> localReplay.firstUse(jti, ttl));
        Gauge.builder("switch.qr.rate_limit.backend", this, s -> s.degraded() ? 0 : 1)
                .description("1 = limites compartidos en Valkey, 0 = respaldo local por instancia (ADR 0034)")
                .register(meters);
    }

    public RateLimiter limiter() {
        return limiter;
    }

    public ProofReplayGuard replay() {
        return replay;
    }

    boolean degraded() {
        return clock.millis() < degradedUntil.get();
    }

    private <T> T call(Supplier<T> primary, Supplier<T> fallback) {
        if (degraded()) {
            return fallback.get();
        }
        try {
            return primary.get();
        } catch (RuntimeException e) {
            if (degradedUntil.getAndSet(clock.millis() + RETRY_AFTER.toMillis()) <= clock.millis()) {
                log.warn("Valkey no responde ({}): limites y jti de DPoP por instancia hasta que vuelva",
                        e.getClass().getSimpleName());
            }
            return fallback.get();
        }
    }
}
