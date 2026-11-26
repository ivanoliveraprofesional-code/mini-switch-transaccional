package dev.miniswitch.recon.domain;

import dev.miniswitch.recon.domain.Model.Anchor;
import dev.miniswitch.recon.domain.Model.HoldEvent;
import dev.miniswitch.recon.domain.Model.LedgerHold;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Archivo de clearing del dia (spec M5): un renglon por hold capturado, ordenado por seq del journal CAPTURE.
 * Importes y claves del ledger; token y autorizacion del evento. Solo tokens. Trailer con cantidad, total, ancla de la
 * cadena y SHA-256 del contenido. Determinista: mismos hechos, mismo archivo.
 */
public final class ClearingFile {

    public static final String HEADER = "capture_seq,hold_id,terminal_id,stan,rrn,pan_token,authorization_id,amount_minor";

    public record Rendered(String name, String content, String sha256, int lines, long totalMinor) {
    }

    private ClearingFile() {
    }

    public static Rendered render(LocalDate day, List<LedgerHold> captured, Map<UUID, HoldEvent> events,
                                  Anchor anchor) {
        StringBuilder sb = new StringBuilder(HEADER).append('\n');
        long total = 0;
        List<LedgerHold> ordered = captured.stream().sorted(Comparator.comparing(LedgerHold::captureSeq)).toList();
        for (LedgerHold h : ordered) {
            HoldEvent e = events.get(h.holdId());
            sb.append(h.captureSeq()).append(',').append(h.holdId()).append(',').append(csv(h.terminalId().trim()))
                    .append(',').append(h.stan()).append(',').append(csv(h.rrn())).append(',')
                    .append(e == null ? "SIN_EVENTO" : csv(e.panToken())).append(',')
                    .append(e == null || e.authorizationId() == null ? "" : csv(e.authorizationId())).append(',')
                    .append(h.amountMinor()).append('\n');
            total = Math.addExact(total, h.amountMinor());
        }
        String body = sb.toString();
        String trailer = "TRAILER,count=" + ordered.size() + ",total_minor=" + total + ",anchor_seq=" + anchor.seq()
                + ",anchor_hash=" + anchor.entryHash() + ",sha256=" + sha256(body) + "\n";
        String content = body + trailer;
        return new Rendered("clearing-" + day.toString().replace("-", "") + ".csv", content, sha256(content),
                ordered.size(), total);
    }

    /** Los campos vienen del ledger o de eventos validados, pero un CSV nunca confia: sin comas ni saltos de linea. */
    static String csv(String v) {
        if (v == null) {
            return "";
        }
        if (!v.matches("[A-Za-z0-9 ._-]*")) {
            throw new IllegalArgumentException("valor no apto para el archivo de clearing");
        }
        return v;
    }

    static String sha256(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
