package dev.miniswitch.observability;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.Ordered;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Corre las {@link WarmUp} del servicio en orden, con un presupuesto total (spec preparacion-m4).
 *
 * <p>Es un {@link ApplicationRunner}: Spring Boot los ejecuta despues de arrancar (liveness {@code CORRECT}) y antes de
 * publicar readiness {@code ACCEPTING_TRAFFIC}, asi que mientras corre el warm-up {@code /actuator/health/readiness}
 * responde 503 y el HEALTHCHECK de la imagen todavia no da sano al contenedor. Una tarea que falla o agota el
 * presupuesto queda en el log y en {@code switch_warmup_seconds{task, outcome}}; las siguientes se saltean si ya no hay
 * presupuesto. Nunca impide arrancar.
 */
public final class WarmUpRunner implements ApplicationRunner, Ordered {

    private static final Logger log = LoggerFactory.getLogger(WarmUpRunner.class);

    private final List<WarmUp> tasks;
    private final Duration budget;
    private final MeterRegistry meters;

    public WarmUpRunner(List<WarmUp> tasks, Duration budget, MeterRegistry meters) {
        this.tasks = List.copyOf(tasks);
        this.budget = budget;
        this.meters = meters;
    }

    @Override
    public void run(ApplicationArguments args) {
        runAll();
    }

    /** Corre todo; devuelve cuantas tareas terminaron bien. */
    public int runAll() {
        if (tasks.isEmpty()) {
            return 0;
        }
        long deadline = System.nanoTime() + budget.toNanos();
        int ok = 0;
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (WarmUp task : tasks) {
                long left = deadline - System.nanoTime();
                if (left <= 0) {
                    record(task, "skipped", 0);
                    log.warn("warm-up {}: sin presupuesto ({}), se saltea", task.name(), budget);
                    continue;
                }
                long t0 = System.nanoTime();
                Future<?> f = pool.submit(() -> {
                    task.run();
                    return null;
                });
                String outcome;
                try {
                    f.get(left, TimeUnit.NANOSECONDS);
                    outcome = "ok";
                    ok++;
                } catch (TimeoutException e) {
                    f.cancel(true);
                    outcome = "failed";
                    log.warn("warm-up {}: no termino dentro del presupuesto ({})", task.name(), budget);
                } catch (ExecutionException e) {
                    outcome = "failed";
                    log.warn("warm-up {}: fallo ({}); el servicio arranca igual", task.name(),
                            e.getCause() == null ? e : e.getCause().getClass().getSimpleName());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    f.cancel(true);
                    record(task, "failed", System.nanoTime() - t0);
                    return ok;
                }
                record(task, outcome, System.nanoTime() - t0);
            }
        }
        log.info("warm-up: {} de {} tareas bien", ok, tasks.size());
        return ok;
    }

    private void record(WarmUp task, String outcome, long nanos) {
        if (meters != null) {
            Timer.builder("switch.warmup").description("Calentamiento antes de aceptar trafico (spec preparacion-m4)")
                    .tag("task", task.name()).tag("outcome", outcome)
                    .register(meters).record(nanos, TimeUnit.NANOSECONDS);
        }
    }

    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE; // despues de los runners propios del servicio
    }
}
