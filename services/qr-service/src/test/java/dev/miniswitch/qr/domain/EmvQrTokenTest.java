package dev.miniswitch.qr.domain;

import dev.miniswitch.qr.domain.QrStateMachine.Kind;
import dev.miniswitch.qr.domain.QrStateMachine.State;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class EmvQrTokenTest {

    static QrSession session(long amount) {
        return new QrSession(UUID.fromString("0f6c1f36-1111-4222-8333-944455556666"), Kind.WITHDRAWAL, "W-1",
                "4111110000001112", amount, "032", State.CREATED, Instant.parse("2026-11-25T13:00:00Z"),
                Instant.parse("2026-11-25T13:02:00Z"), null, null, null, null, null, null, null, null, null, null, null);
    }

    @Test
    void elCrcEsElCrc16CcittFalseDelEstandar() {
        // vector de prueba conocido de CRC-16/CCITT-FALSE
        assertThat(EmvQr.crcHex("123456789")).isEqualTo("29B1");
    }

    @Test
    void elQrEsTlvEmvcoConPlantillaDelSwitchYCrcValido() {
        String qr = EmvQr.encode(new EmvQr.Payload("TOKEN123", 10_050, "032", "AR", "MINI SWITCH ATM", "CABA"));
        assertThat(qr).startsWith("000201010212");
        assertThat(qr).contains("52046011", "5303032", "5406100.50", "5802AR");
        assertThat(qr.substring(qr.length() - 8, qr.length() - 4)).isEqualTo("6304");
        assertThat(EmvQr.extractToken(qr)).isEqualTo("TOKEN123");
    }

    @Test
    void cualquierCambioEnElQrOUnaEstructuraInvalidaSeRechaza() {
        String qr = EmvQr.encode(new EmvQr.Payload("TOKEN123", 10_050, "032", "AR", "N", "C"));
        assertThatThrownBy(() -> EmvQr.extractToken(qr.replace("TOKEN123", "TOKEN999")))
                .isInstanceOf(QrToken.InvalidTokenException.class);
        assertThatThrownBy(() -> EmvQr.extractToken("00020101021263041234")).isInstanceOf(QrToken.InvalidTokenException.class);
        assertThatThrownBy(() -> EmvQr.extractToken(null)).isInstanceOf(QrToken.InvalidTokenException.class);
        assertThatThrownBy(() -> EmvQr.extractToken("x".repeat(600))).isInstanceOf(QrToken.InvalidTokenException.class);
        String noTemplate = "000201" + "6304";
        assertThatThrownBy(() -> EmvQr.extractToken(noTemplate + EmvQr.crcHex(noTemplate)))
                .isInstanceOf(QrToken.InvalidTokenException.class);
        String badLen = "00ZZ01" + "6304";
        assertThatThrownBy(() -> EmvQr.extractToken(badLen + EmvQr.crcHex(badLen)))
                .isInstanceOf(QrToken.InvalidTokenException.class);
        assertThatThrownBy(() -> EmvQr.tlv("26", "x".repeat(100))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void elTokenAtaSesionVencimientoImporteYWalletConHmac() {
        QrToken tokens = new QrToken(new byte[32]);
        QrSession s = session(10_000);
        String token = tokens.issue(s);
        assertThat(token).hasSize(54).doesNotContain("=", "+", "/");
        QrToken.Parsed p = QrToken.parse(token);
        assertThat(p.sessionId()).isEqualTo(s.id());
        assertThat(tokens.verify(p, s)).isTrue();
        assertThat(tokens.verify(p, session(99_999))).as("importe cambiado en la base").isFalse();
        assertThat(new QrToken(new byte[] {
                9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9})
                .verify(p, s)).as("otra clave").isFalse();
        assertThatThrownBy(() -> QrToken.parse("no-es-base64!!")).isInstanceOf(QrToken.InvalidTokenException.class);
        assertThatThrownBy(() -> QrToken.parse("QUJD")).isInstanceOf(QrToken.InvalidTokenException.class);
        assertThatThrownBy(() -> new QrToken(new byte[16])).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void elTokenParseadoSeComparaPorContenidoYNoImprimeElTag() {
        java.util.UUID id = java.util.UUID.randomUUID();
        Instant exp = Instant.parse("2026-11-25T13:02:00Z");
        var a = new QrToken.Parsed(id, exp, new byte[] {1, 2, 3});
        var b = new QrToken.Parsed(id, exp, new byte[] {1, 2, 3});
        assertThat(a).isEqualTo(b).hasSameHashCodeAs(b);
        assertThat(a).isNotEqualTo(new QrToken.Parsed(id, exp, new byte[] {9}));
        assertThat(a).isNotEqualTo(new QrToken.Parsed(java.util.UUID.randomUUID(), exp, new byte[] {1, 2, 3}));
        assertThat(a.toString()).contains(id.toString()).doesNotContain("[1, 2, 3]");
    }
}
