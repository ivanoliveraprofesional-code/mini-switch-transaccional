package dev.miniswitch.qr.adapter.ratelimit;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** ADR 0034: token bucket local, jti local y el respaldo cuando Valkey no responde. */
class RateLimiterTest {

    static final class MutableClock extends Clock {
        long ms = 1_000_000;

        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochMilli(ms);
        }
    }

    final MutableClock clock = new MutableClock();
    final RateLimiter.Limit tresPorMinuto = new RateLimiter.Limit(3, Duration.ofMinutes(1));

    @Test
    void elBucketPermiteLaRafagaYDespuesDiceCuantoEsperar() {
        LocalRateLimiter l = new LocalRateLimiter(clock);
        for (int i = 0; i < 3; i++) {
            assertThat(l.acquire("u", tresPorMinuto).allowed()).isTrue();
        }
        RateLimiter.Decision d = l.acquire("u", tresPorMinuto);
        assertThat(d.allowed()).isFalse();
        assertThat(d.retryAfter()).isEqualTo(Duration.ofSeconds(20));   // 1 ficha cada 20 s
        assertThat(l.acquire("otro", tresPorMinuto).allowed()).as("cada clave tiene su bucket").isTrue();
        clock.ms += 20_000;
        assertThat(l.acquire("u", tresPorMinuto).allowed()).isTrue();
        assertThat(l.acquire("u", tresPorMinuto).allowed()).isFalse();
        clock.ms += 10 * 60_000;   // mucho tiempo: se recarga hasta la capacidad, no mas
        for (int i = 0; i < 3; i++) {
            assertThat(l.acquire("u", tresPorMinuto).allowed()).isTrue();
        }
        assertThat(l.acquire("u", tresPorMinuto).allowed()).isFalse();
    }

    @Test
    void conElTopeDeClavesSeDescartanLasLlenasYSiNoAlcanzaLaMasVieja() {
        LocalRateLimiter l = new LocalRateLimiter(clock, 2);
        l.acquire("a", tresPorMinuto);
        l.acquire("b", tresPorMinuto);
        l.acquire("c", tresPorMinuto);   // sin buckets llenos todavia: se descarta uno
        assertThat(l.size()).isEqualTo(2);
        clock.ms += 60_000;               // a esta altura todos se recargaron
        l.acquire("d", tresPorMinuto);
        assertThat(l.size()).isEqualTo(1);
    }

    @Test
    void unLimiteInvalidoNoSeAcepta() {
        assertThatThrownBy(() -> new RateLimiter.Limit(0, Duration.ofMinutes(1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RateLimiter.Limit(1, Duration.ZERO)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RateLimiter.Limit(1, null)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void unJtiLocalSeUsaUnaVezHastaQueVence() {
        ProofReplayGuard.Local g = new ProofReplayGuard.Local(clock);
        assertThat(g.firstUse("j1", Duration.ofMinutes(2))).isTrue();
        assertThat(g.firstUse("j1", Duration.ofMinutes(2))).isFalse();
        clock.ms += 120_001;
        assertThat(g.firstUse("j1", Duration.ofMinutes(2))).isTrue();
    }

    @Test
    void sinValkeySeUsaElRespaldoYSeVuelveAProbarPasadosUnosSegundos() {
        AtomicInteger calls = new AtomicInteger();
        boolean[] down = {true};
        RateLimiter valkey = (k, lim) -> {
            calls.incrementAndGet();
            if (down[0]) {
                throw new IllegalStateException("caido");
            }
            return RateLimiter.Decision.allow();
        };
        ProofReplayGuard valkeyReplay = (j, ttl) -> {
            if (down[0]) {
                throw new IllegalStateException("caido");
            }
            return true;
        };
        var meters = new SimpleMeterRegistry();
        ResilientStores s = new ResilientStores(valkey, new LocalRateLimiter(clock), valkeyReplay,
                new ProofReplayGuard.Local(clock), clock, meters);
        for (int i = 0; i < 3; i++) {
            assertThat(s.limiter().acquire("u", tresPorMinuto).allowed()).isTrue();
        }
        assertThat(s.limiter().acquire("u", tresPorMinuto).allowed()).as("el local sigue limitando").isFalse();
        assertThat(calls).as("Valkey se probo una vez y despues no").hasValue(1);
        assertThat(meters.get("switch.qr.rate_limit.backend").gauge().value()).isZero();
        assertThat(s.replay().firstUse("j", Duration.ofMinutes(2))).isTrue();
        assertThat(s.replay().firstUse("j", Duration.ofMinutes(2))).isFalse();

        down[0] = false;
        clock.ms += ResilientStores.RETRY_AFTER.toMillis();
        assertThat(s.limiter().acquire("u", tresPorMinuto).allowed()).as("Valkey otra vez").isTrue();
        assertThat(calls).hasValue(2);
        assertThat(meters.get("switch.qr.rate_limit.backend").gauge().value()).isEqualTo(1);
        assertThat(s.replay().firstUse("j", Duration.ofMinutes(2))).isTrue();
    }
}
