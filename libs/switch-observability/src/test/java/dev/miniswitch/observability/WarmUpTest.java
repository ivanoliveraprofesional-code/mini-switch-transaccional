package dev.miniswitch.observability;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerInitializedEvent;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class WarmUpTest {

    /** W2 (spec preparacion-m4): una tarea que falla o agota el presupuesto no impide arrancar y queda medida. */
    @Test
    void unaTareaQueFallaOSePasaDelPresupuestoNoFrenaYQuedaEnLaMetrica() {
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        AtomicInteger corrio = new AtomicInteger();
        WarmUpRunner runner = new WarmUpRunner(List.of(
                WarmUp.of("ok", () -> corrio.incrementAndGet()),
                WarmUp.of("rota", () -> {
                    throw new IllegalStateException("el vault no responde");
                }),
                WarmUp.of("lenta", () -> {
                    Thread.sleep(10_000);
                    return null;
                }),
                WarmUp.of("ultima", () -> corrio.incrementAndGet())), Duration.ofMillis(600), meters);

        long t0 = System.nanoTime();
        assertThat(runner.runAll()).isEqualTo(1);
        assertThat(Duration.ofNanos(System.nanoTime() - t0)).as("respeta el presupuesto").isLessThan(Duration.ofSeconds(5));
        assertThat(corrio).hasValue(1);
        assertThat(meters.find("switch.warmup").tag("task", "ok").tag("outcome", "ok").timer()).isNotNull();
        assertThat(meters.find("switch.warmup").tag("task", "rota").tag("outcome", "failed").timer()).isNotNull();
        assertThat(meters.find("switch.warmup").tag("task", "lenta").tag("outcome", "failed").timer()).isNotNull();
        assertThat(meters.find("switch.warmup").tag("task", "ultima").tag("outcome", "skipped").timer()).isNotNull();
    }

    @Test
    void sinTareasNoHaceNada() {
        assertThat(new WarmUpRunner(List.of(), Duration.ofSeconds(1), null).runAll()).isZero();
    }

    static final CountDownLatch SOLTAR = new CountDownLatch(1);

    @SpringBootConfiguration
    @EnableAutoConfiguration
    static class App {
        @Bean
        WarmUp lento() {
            return WarmUp.of("lento", () -> SOLTAR.await(30, TimeUnit.SECONDS));
        }
    }

    /** W1: mientras corre el warm-up la aplicacion no esta lista (readiness 503); al terminar, si. */
    @Test
    void laAplicacionNoEstaListaHastaTerminarElWarmUp() throws Exception {
        CompletableFuture<Integer> management = new CompletableFuture<>();
        CompletableFuture<ConfigurableApplicationContext> app = CompletableFuture.supplyAsync(() ->
                new SpringApplicationBuilder(App.class)
                        .properties("server.port=0", "management.server.port=0", "spring.main.banner-mode=off",
                                "management.otlp.metrics.export.enabled=false", "management.tracing.export.enabled=false")
                        .listeners((org.springframework.context.ApplicationListener<WebServerInitializedEvent>) e -> {
                            if ("management".equals(e.getApplicationContext().getServerNamespace())) {
                                management.complete(e.getWebServer().getPort());
                            }
                        })
                        .run());
        int port = management.get(60, TimeUnit.SECONDS);
        HttpClient http = HttpClient.newHttpClient();
        URI readiness = URI.create("http://127.0.0.1:" + port + "/actuator/health/readiness");
        URI liveness = URI.create("http://127.0.0.1:" + port + "/actuator/health/liveness");
        try {
            assertThat(status(http, readiness)).as("lista durante el warm-up").isEqualTo(503);
            assertThat(status(http, liveness)).as("viva durante el warm-up").isEqualTo(200);
            SOLTAR.countDown();
            try (ConfigurableApplicationContext ctx = app.get(60, TimeUnit.SECONDS)) {
                assertThat(status(http, readiness)).as("lista despues del warm-up").isEqualTo(200);
            }
        } finally {
            SOLTAR.countDown();
        }
    }

    private static int status(HttpClient http, URI uri) throws Exception {
        long hasta = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (true) {
            try {
                return http.send(HttpRequest.newBuilder(uri).GET().build(), HttpResponse.BodyHandlers.discarding())
                        .statusCode();
            } catch (java.io.IOException e) {
                if (System.nanoTime() > hasta) {
                    throw e;
                }
                Thread.sleep(100);
            }
        }
    }
}
