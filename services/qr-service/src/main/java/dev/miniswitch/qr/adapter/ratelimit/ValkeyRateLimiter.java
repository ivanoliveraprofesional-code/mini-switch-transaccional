package dev.miniswitch.qr.adapter.ratelimit;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import java.time.Duration;
import java.util.List;

/**
 * Token bucket compartido entre instancias (ADR 0034): un script Lua lee, recarga por el tiempo transcurrido (reloj
 * del servidor, el mismo para todas las instancias), descuenta y fija el TTL en una sola operacion atomica.
 */
public final class ValkeyRateLimiter implements RateLimiter {

    static final String PREFIX = "rl:";

    @SuppressWarnings("rawtypes")
    private static final RedisScript<List> SCRIPT = RedisScript.of("""
            local cap = tonumber(ARGV[1])
            local rate = tonumber(ARGV[2])
            local t = redis.call('TIME')
            local now = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
            local b = redis.call('HMGET', KEYS[1], 'tokens', 'ts')
            local tokens = tonumber(b[1])
            local ts = tonumber(b[2])
            if tokens == nil or ts == nil then
              tokens = cap
              ts = now
            end
            tokens = math.min(cap, tokens + math.max(0, now - ts) * rate)
            local allowed = 0
            local wait = 0
            if tokens >= 1 then
              tokens = tokens - 1
              allowed = 1
            else
              wait = math.ceil((1 - tokens) / rate)
            end
            redis.call('HSET', KEYS[1], 'tokens', tostring(tokens), 'ts', tostring(now))
            redis.call('PEXPIRE', KEYS[1], math.ceil(cap / rate) + 1000)
            return {allowed, wait}
            """, List.class);

    private final StringRedisTemplate redis;

    public ValkeyRateLimiter(StringRedisTemplate redis) {
        this.redis = redis;
    }

    @Override
    public Decision acquire(String key, Limit limit) {
        List<?> r = redis.execute(SCRIPT, List.of(PREFIX + key),
                Integer.toString(limit.capacity()), Double.toString(limit.ratePerMs()));
        if (r == null || r.size() != 2) {
            throw new IllegalStateException("respuesta inesperada del rate limiter");
        }
        boolean allowed = ((Number) r.get(0)).longValue() == 1;
        return allowed ? Decision.allow() : new Decision(false, Duration.ofMillis(((Number) r.get(1)).longValue()));
    }
}
