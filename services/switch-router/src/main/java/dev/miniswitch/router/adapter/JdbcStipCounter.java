package dev.miniswitch.router.adapter;

import dev.miniswitch.router.routing.StipCounter;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.time.LocalDate;

/**
 * Acumulado de STIP compartido entre instancias del router (ADR 0027). La reserva es un unico upsert condicionado:
 * el lock de fila de {@code ON CONFLICT} serializa las reservas de la misma tarjeta en cualquier instancia, y la
 * condicion {@code WHERE} hace que una reserva que no entra en el limite no cambie nada. Sin transaccion explicita:
 * cada statement es atomico por si solo.
 */
public final class JdbcStipCounter implements StipCounter {

    private final JdbcClient jdbc;

    public JdbcStipCounter(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public boolean tryReserve(String panToken, LocalDate day, long amount, long dailyLimit) {
        if (amount <= 0 || amount > dailyLimit) {
            return false;
        }
        return jdbc.sql("""
                        INSERT INTO stip_daily_usage AS u (pan_token, business_date, used_minor)
                        VALUES (:t, :d, :a)
                        ON CONFLICT (pan_token, business_date) DO UPDATE
                           SET used_minor = u.used_minor + EXCLUDED.used_minor, updated_at = now()
                         WHERE u.used_minor + EXCLUDED.used_minor <= :limit
                        RETURNING used_minor""")
                .param("t", panToken).param("d", day).param("a", amount).param("limit", dailyLimit)
                .query(Long.class).optional().isPresent();
    }

    @Override
    public void release(String panToken, LocalDate day, long amount) {
        jdbc.sql("""
                        UPDATE stip_daily_usage SET used_minor = GREATEST(0, used_minor - :a), updated_at = now()
                         WHERE pan_token = :t AND business_date = :d""")
                .param("t", panToken).param("d", day).param("a", amount).update();
    }

    /** Purga de acumulados viejos: solo importan el dia en curso (y el anterior, por el cambio de dia). */
    public int purgeBefore(LocalDate day) {
        return jdbc.sql("DELETE FROM stip_daily_usage WHERE business_date < :d").param("d", day).update();
    }

    /** Para tests y diagnostico. */
    public long used(String panToken, LocalDate day) {
        return java.util.Objects.requireNonNull(jdbc.sql("SELECT coalesce(max(used_minor), 0) FROM stip_daily_usage WHERE pan_token = :t "
                        + "AND business_date = :d")
                .param("t", panToken).param("d", day).query(Long.class).single(), "consulta escalar sin valor");
    }
}
