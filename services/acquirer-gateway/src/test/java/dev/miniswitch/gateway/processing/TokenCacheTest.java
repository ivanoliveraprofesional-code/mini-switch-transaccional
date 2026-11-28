package dev.miniswitch.gateway.processing;

import dev.miniswitch.common.pan.Pan;
import dev.miniswitch.common.pan.PanToken;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** A3 (spec M4, ADR 0032). */
class TokenCacheTest {

    static final Pan PAN = Pan.of("4111111111111111");
    static final Pan OTRO = Pan.of("5500005555555559");
    static final PanToken TOKEN = new PanToken("4111110000001112");

    static final class Reloj extends Clock {
        final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-11-28T12:00:00Z"));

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
            return now.get();
        }

        void avanzar(Duration d) {
            now.updateAndGet(i -> i.plus(d));
        }
    }

    /** Vault que se puede "apagar". */
    static final class Vault implements TokenizationClient {
        final AtomicBoolean caido = new AtomicBoolean();
        int llamadas;

        @Override
        public PanToken tokenize(Pan pan) throws TokenizationUnavailableException {
            llamadas++;
            if (caido.get()) {
                throw new TokenizationUnavailableException("vault caido");
            }
            return TOKEN;
        }
    }

    @Test
    void conElVaultCaidoResuelveUnTokenRecienteYNoUnoNuncaVistoNiUnoVencido() throws Exception {
        Reloj reloj = new Reloj();
        Vault vault = new Vault();
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        var client = new CachingTokenizationClient(vault, new TokenCache(Duration.ofMinutes(10), 100, reloj), meters);

        assertThat(client.tokenize(PAN)).isEqualTo(TOKEN); // vault sano: va al vault y guarda
        vault.caido.set(true);
        assertThat(client.tokenize(PAN)).as("reciente, vault caido").isEqualTo(TOKEN);
        assertThatThrownBy(() -> client.tokenize(OTRO)).as("nunca visto: falla cerrada")
                .isInstanceOf(TokenizationClient.TokenizationUnavailableException.class);
        reloj.avanzar(Duration.ofMinutes(10));
        assertThatThrownBy(() -> client.tokenize(PAN)).as("vencido")
                .isInstanceOf(TokenizationClient.TokenizationUnavailableException.class);

        assertThat(meters.counter("switch.gateway.token.cache", "outcome", "hit").count()).isEqualTo(1);
        assertThat(meters.counter("switch.gateway.token.cache", "outcome", "miss").count()).isEqualTo(1);
        assertThat(meters.counter("switch.gateway.token.cache", "outcome", "expired").count()).isEqualTo(1);
        assertThat(vault.llamadas).as("siempre se intenta el vault primero").isEqualTo(4);
    }

    @Test
    void conElVaultSanoLaCacheNoCambiaNadaYRefrescaElVencimiento() throws Exception {
        Reloj reloj = new Reloj();
        Vault vault = new Vault();
        TokenCache cache = new TokenCache(Duration.ofMinutes(10), 100, reloj);
        var client = new CachingTokenizationClient(vault, cache, null);
        client.tokenize(PAN);
        reloj.avanzar(Duration.ofMinutes(9));
        client.tokenize(PAN); // refresca
        reloj.avanzar(Duration.ofMinutes(9));
        vault.caido.set(true);
        assertThat(client.tokenize(PAN)).isEqualTo(TOKEN);
    }

    @Test
    void laCacheNoGuardaElPanYRespetaElTope() {
        TokenCache cache = new TokenCache(Duration.ofMinutes(10), 2, Clock.systemUTC());
        cache.put(PAN, TOKEN);
        cache.put(OTRO, TOKEN);
        cache.put(Pan.of("4000000000000002"), TOKEN);
        assertThat(cache.size()).isEqualTo(2);
        assertThat(cache.get(PAN).outcome()).as("el mas viejo salio (LRU)").isEqualTo(TokenCache.Outcome.MISS);
        assertThat(cache.indexes()).allSatisfy(k -> {
            assertThat(k).matches("[0-9a-f]{64}");
            assertThat(k).doesNotContain(PAN.reveal()).doesNotContain(OTRO.reveal());
        });
    }

    @Test
    void dosCachesNoSeEntiendenEntreSi() {
        // La clave del HMAC es de cada instancia: el indice de una no sirve en otra (ni despues de reiniciar).
        TokenCache a = new TokenCache(Duration.ofMinutes(10), 10, Clock.systemUTC());
        TokenCache b = new TokenCache(Duration.ofMinutes(10), 10, Clock.systemUTC());
        a.put(PAN, TOKEN);
        b.put(PAN, TOKEN);
        assertThat(a.indexes()).doesNotContainAnyElementsOf(b.indexes());
    }
}
