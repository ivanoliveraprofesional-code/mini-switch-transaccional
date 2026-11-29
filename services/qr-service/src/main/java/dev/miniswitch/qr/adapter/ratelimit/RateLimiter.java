package dev.miniswitch.qr.adapter.ratelimit;

import java.time.Duration;

/**
 * Token bucket (ADR 0034): {@code capacity} pedidos de rafaga que se recargan a {@code capacity / period}. No es un
 * componente de consistencia: nunca decide dinero ni el consumo de un QR.
 */
public interface RateLimiter {

    record Limit(int capacity, Duration period) {
        public Limit {
            if (capacity <= 0 || period == null || period.isZero() || period.isNegative()) {
                throw new IllegalArgumentException("limite invalido");
            }
        }

        /** Fichas por milisegundo. */
        double ratePerMs() {
            return (double) capacity / period.toMillis();
        }
    }

    /** {@code retryAfter}: cuanto falta para la proxima ficha (cero si se permitio). */
    record Decision(boolean allowed, Duration retryAfter) {
        static Decision allow() {
            return new Decision(true, Duration.ZERO);
        }
    }

    Decision acquire(String key, Limit limit);
}
