package dev.miniswitch.recon.domain;

import dev.miniswitch.recon.domain.Model.Anchor;
import dev.miniswitch.recon.domain.Model.HoldEvent;
import dev.miniswitch.recon.domain.Model.LedgerHold;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ClearingFileTest {

    static final LocalDate D = LocalDate.of(2026, 11, 25);
    static final Anchor ANCHOR = new Anchor(42, "ab".repeat(32));

    static LedgerHold captured(long seq, String stan, long amount) {
        return new LedgerHold(UUID.nameUUIDFromBytes(stan.getBytes()), "ACC-1", amount, D, "RRN" + stan, "ATM00001",
                stan, "CAPTURED", false, seq);
    }

    @Test
    void elArchivoEstaOrdenadoPorSeqLlevaTrailerConAnclaYEsDeterminista() {
        var a = captured(10, "000002", 2_000);
        var b = captured(7, "000001", 1_000);
        var events = Map.of(a.holdId(), new HoldEvent(a.holdId(), "4111110000001112", "AAA111", D));
        var file = ClearingFile.render(D, List.of(a, b), events, ANCHOR);
        String[] lines = file.content().split("\n");
        assertThat(lines[0]).isEqualTo(ClearingFile.HEADER);
        assertThat(lines[1]).startsWith("7,").endsWith(",SIN_EVENTO,,1000");
        assertThat(lines[2]).startsWith("10,").contains(",4111110000001112,AAA111,2000");
        assertThat(lines[3]).startsWith("TRAILER,count=2,total_minor=3000,anchor_seq=42,anchor_hash=" + ANCHOR.entryHash());
        assertThat(file.name()).isEqualTo("clearing-20261125.csv");
        assertThat(file.lines()).isEqualTo(2);
        assertThat(ClearingFile.render(D, List.of(b, a), events, ANCHOR).sha256()).isEqualTo(file.sha256());
        assertThat(ClearingFile.render(D, List.of(), Map.of(), ANCHOR).content()).contains("count=0,total_minor=0");
    }

    @Test
    void unValorConSeparadoresNuncaEntraAlCsv() {
        var bad = new LedgerHold(UUID.randomUUID(), "ACC-1", 1, D, "RRN,1\nX", "ATM00001", "000001", "CAPTURED", false, 1L);
        assertThatThrownBy(() -> ClearingFile.render(D, List.of(bad), Map.of(), ANCHOR))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(ClearingFile.csv(null)).isEmpty();
    }
}
