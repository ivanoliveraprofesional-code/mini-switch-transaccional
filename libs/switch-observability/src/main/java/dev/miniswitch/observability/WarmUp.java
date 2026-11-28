package dev.miniswitch.observability;

import java.util.concurrent.Callable;

/**
 * Una tarea de calentamiento del servicio (spec preparacion-m4): corre antes de que la aplicacion quede lista
 * (readiness {@code ACCEPTING_TRAFFIC}) para que el primer pedido real no pague la JVM fria ni los primeros handshakes.
 *
 * <p><b>Sin efectos</b>: solo lecturas, handshakes y metadatos. Una tarea que falla no impide arrancar
 * ({@link WarmUpRunner}): el warm-up mejora la latencia, no es una precondicion de seguridad.
 */
public interface WarmUp {

    /** Nombre corto para la metrica {@code switch_warmup_seconds{task}} (baja cardinalidad). */
    String name();

    void run() throws Exception;

    static WarmUp of(String name, Callable<?> work) {
        return new WarmUp() {
            @Override
            public String name() {
                return name;
            }

            @Override
            public void run() throws Exception {
                work.call();
            }
        };
    }
}
