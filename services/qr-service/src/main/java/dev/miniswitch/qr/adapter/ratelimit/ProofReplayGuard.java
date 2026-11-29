package dev.miniswitch.qr.adapter.ratelimit;

import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * {@code jti} de un solo uso de los proofs DPoP (RFC 9449 §11.1, ADR 0019). En Valkey con {@code SET NX PX}: un proof
 * repetido se rechaza aunque llegue a otra instancia. Sin Valkey, por instancia (lo decide {@link ResilientStores}).
 */
public interface ProofReplayGuard {

    /** true si es la primera vez que se ve {@code jti} dentro de {@code ttl}. */
    boolean firstUse(String jti, Duration ttl);

    final class Valkey implements ProofReplayGuard {
        static final String PREFIX = "dpop:";
        private final StringRedisTemplate redis;

        public Valkey(StringRedisTemplate redis) {
            this.redis = redis;
        }

        @Override
        public boolean firstUse(String jti, Duration ttl) {
            Boolean set = redis.opsForValue().setIfAbsent(PREFIX + jti, "1", ttl);
            if (set == null) {
                throw new IllegalStateException("respuesta inesperada de Valkey");
            }
            return set;
        }
    }

    final class Local implements ProofReplayGuard {
        static final int MAX = 200_000;
        private final Clock clock;
        private final Map<String, Long> seen = new ConcurrentHashMap<>();

        public Local(Clock clock) {
            this.clock = clock;
        }

        @Override
        public boolean firstUse(String jti, Duration ttl) {
            long now = clock.millis();
            if (seen.size() >= MAX) {
                seen.values().removeIf(exp -> exp <= now);
            }
            long[] fresh = {0};
            seen.compute(jti, (k, exp) -> {
                if (exp == null || exp <= now) {
                    fresh[0] = 1;
                    return now + ttl.toMillis();
                }
                return exp;
            });
            return fresh[0] == 1;
        }
    }
}
