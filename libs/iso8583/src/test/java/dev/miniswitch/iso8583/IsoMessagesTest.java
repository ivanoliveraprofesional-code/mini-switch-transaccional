package dev.miniswitch.iso8583;

import dev.miniswitch.common.auth.AuthorizationResponse;
import dev.miniswitch.common.iso.ResponseCode;
import dev.miniswitch.crypto.KeyAlias;
import dev.miniswitch.hsm.HsmMock;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.constraints.IntRange;
import net.jqwik.api.constraints.Size;
import org.jpos.iso.ISOMsg;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class IsoMessagesTest {

    private final HsmMock hsm = HsmMock.withAllDevKeys();
    private final MessageAuthentication auth = new MessageAuthentication(hsm);
    private final KeyAlias tak = KeyAlias.terminalMacKey("ATM00001");

    static ISOMsg sample0200() throws Exception {
        ISOMsg m = new ISOMsg();
        m.setMTI("0200");
        m.set(Fields.PAN, "4111111111111111");
        m.set(Fields.PROCESSING_CODE, "011000");
        m.set(Fields.AMOUNT, "000000010000");
        m.set(Fields.TRANSMISSION_DATE_TIME, "1125134900");
        m.set(Fields.STAN, "000123");
        m.set(Fields.LOCAL_TIME, "104900");
        m.set(Fields.LOCAL_DATE, "1125");
        m.set(Fields.RRN, "533010000123");
        m.set(Fields.TERMINAL_ID, "ATM00001");
        m.set(Fields.CARD_ACCEPTOR_ID, "CAJERO-CENTRO  ");
        m.set(Fields.CURRENCY, "032");
        return m;
    }

    @Test
    void roundTripDe0200ConMac() throws Exception {
        byte[] raw = auth.signAndPack(sample0200(), tak);
        ISOMsg parsed = IsoCodec.unpack(raw);
        assertThat(auth.verify(raw, parsed, tak)).isTrue();

        FinancialRequest fr = FinancialRequest.parse(parsed);
        assertThat(fr.pan().reveal()).isEqualTo("4111111111111111");
        assertThat(fr.amount().minorUnits()).isEqualTo(10_000);
        assertThat(fr.terminalId()).isEqualTo("ATM00001");
        assertThat(fr.toString()).doesNotContain("4111111111111111");
    }

    /** Regresion del fuzzing (ADR 0028): el mismo MAC escrito en minusculas es otro mensaje y no verifica. */
    @Test
    void unMacConOtraCodificacionHexNoVerifica() throws Exception {
        byte[] raw = auth.signAndPack(sample0200(), tak);
        String s = new String(raw, StandardCharsets.ISO_8859_1);
        String mac = s.substring(s.length() - 16);
        assertThat(mac).matches("[0-9A-F]{16}");
        String alterado = s.substring(0, s.length() - 16) + mac.toLowerCase(java.util.Locale.ROOT);
        org.junit.jupiter.api.Assumptions.assumeTrue(!alterado.equals(s), "MAC sin letras: nada que probar");
        byte[] tampered = alterado.getBytes(StandardCharsets.ISO_8859_1);
        assertThat(auth.verify(tampered, IsoCodec.unpack(tampered), tak)).isFalse();
        assertThat(auth.verify(raw, IsoCodec.unpack(raw), tak)).isTrue();
    }

    @Test
    void cambiarElMontoEnTransitoInvalidaElMac() throws Exception {
        byte[] raw = auth.signAndPack(sample0200(), tak);
        String s = new String(raw, StandardCharsets.ISO_8859_1);
        byte[] tampered = s.replace("000000010000", "000000990000").getBytes(StandardCharsets.ISO_8859_1);
        ISOMsg parsed = IsoCodec.unpack(tampered);
        assertThat(parsed.getString(Fields.AMOUNT)).isEqualTo("000000990000");
        assertThat(auth.verify(tampered, parsed, tak)).isFalse();
    }

    @Test
    void mensajeSinMacNoVerifica() throws Exception {
        byte[] raw = IsoCodec.pack(sample0200());
        assertThat(auth.verify(raw, IsoCodec.unpack(raw), tak)).isFalse();
    }

    @Test
    void macDeOtraTerminalNoVerifica() throws Exception {
        byte[] raw = auth.signAndPack(sample0200(), KeyAlias.terminalMacKey("ATM00002"));
        assertThat(auth.verify(raw, IsoCodec.unpack(raw), tak)).isFalse();
    }

    @Test
    void mensajeConCampoSecundarioUsaMac128() throws Exception {
        ISOMsg m = new ISOMsg();
        m.setMTI("0800");
        m.set(Fields.TRANSMISSION_DATE_TIME, "1125134900");
        m.set(Fields.STAN, "000001");
        m.set(Fields.NETWORK_MGMT_CODE, "301");
        byte[] raw = auth.signAndPack(m, tak);
        ISOMsg parsed = IsoCodec.unpack(raw);
        assertThat(parsed.hasField(Fields.MAC_SECONDARY)).isTrue();
        assertThat(auth.verify(raw, parsed, tak)).isTrue();
    }

    @Test
    void respuestaNoDevuelveElPan() throws Exception {
        ISOMsg req = IsoCodec.unpack(IsoCodec.pack(sample0200()));
        ISOMsg resp = Responses.financialResponse(req,
                new AuthorizationResponse(ResponseCode.APPROVED, "A1B2C3", "533010000123", "000123", 90_000L, false));
        assertThat(resp.getMTI()).isEqualTo("0210");
        assertThat(resp.hasField(Fields.PAN)).isFalse();
        assertThat(resp.getString(Fields.RESPONSE_CODE)).isEqualTo("00");
        assertThat(resp.getString(Fields.ADDITIONAL_AMOUNTS)).isEqualTo("0002032C000000090000");
        byte[] packed = IsoCodec.pack(resp);
        assertThat(new String(packed, StandardCharsets.ISO_8859_1)).doesNotContain("4111111111111111");
    }

    @Test
    void parseRechazaPanInvalidoSinFiltrarlo() throws Exception {
        ISOMsg m = sample0200();
        m.set(Fields.PAN, "4111111111111112");
        ISOMsg recibido = IsoCodec.unpack(IsoCodec.pack(m));
        assertThatThrownBy(() -> FinancialRequest.parse(recibido))
                .isInstanceOf(IsoFormatException.class)
                .hasMessageNotContaining("4111111111111112");
    }

    /** Regresion: el RRN (campo 37) llega a logs y al ledger; con un byte de control es un 30, antes de tokenizar. */
    @Test
    void parseRechazaUnRrnConBytesDeControl() throws Exception {
        ISOMsg m = sample0200();
        m.set(Fields.RRN, "53301\u000100012");
        ISOMsg recibido = IsoCodec.unpack(IsoCodec.pack(m));
        assertThatThrownBy(() -> FinancialRequest.parse(recibido))
                .isInstanceOf(IsoFormatException.class).hasMessageContaining("RRN invalido");
    }

    @Test
    void parseRechazaCampoObligatorioFaltante() throws Exception {
        ISOMsg m = sample0200();
        m.unset(Fields.STAN);
        ISOMsg recibido = IsoCodec.unpack(IsoCodec.pack(m));
        assertThatThrownBy(() -> FinancialRequest.parse(recibido))
                .isInstanceOf(IsoFormatException.class).hasMessageContaining("11");
    }

    @Test
    void framingRoundTripYLimite() throws Exception {
        FrameCodec codec = new FrameCodec(64);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        codec.write(out, "hola".getBytes(StandardCharsets.US_ASCII));
        codec.write(out, "chau".getBytes(StandardCharsets.US_ASCII));
        ByteArrayInputStream in = new ByteArrayInputStream(out.toByteArray());
        assertThat(new String(codec.read(in), StandardCharsets.US_ASCII)).isEqualTo("hola");
        assertThat(new String(codec.read(in), StandardCharsets.US_ASCII)).isEqualTo("chau");
        assertThat(codec.read(in)).isNull();

        ByteArrayInputStream huge = new ByteArrayInputStream(new byte[] {(byte) 0xFF, (byte) 0xFF});
        assertThatThrownBy(() -> codec.read(huge)).isInstanceOf(FrameCodec.FrameTooLargeException.class);
    }

    /**
     * Fuzzing liviano del parser (el largo con Jazzer va en el pipeline nightly, ver ADR 0020):
     * cualquier entrada produce un mensaje valido o IsoFormatException, nunca otra excepcion.
     */
    @Property(tries = 2000)
    void unpackNuncaExplotaConEntradaArbitraria(@ForAll @Size(max = 300) byte[] input) {
        try {
            IsoCodec.unpack(input);
        } catch (IsoFormatException expected) {
            assertThat(expected.getMessage()).isNotNull();
        }
    }

    @Property(tries = 500)
    void unpackConMutacionesDeUnMensajeValido(@ForAll @IntRange(min = 0, max = 200) int pos,
                                              @ForAll byte value) throws Exception {
        byte[] raw = auth.signAndPack(sample0200(), tak);
        raw[pos % raw.length] = value;
        try {
            ISOMsg parsed = IsoCodec.unpack(raw);
            FinancialRequest.parse(parsed);
        } catch (IsoFormatException expected) {
            // rechazo controlado
        }
    }
}
