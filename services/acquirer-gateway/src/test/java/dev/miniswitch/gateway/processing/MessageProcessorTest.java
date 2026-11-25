package dev.miniswitch.gateway.processing;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.core.read.ListAppender;
import dev.miniswitch.common.auth.AuthorizationRequest;
import dev.miniswitch.common.auth.AuthorizationResponse;
import dev.miniswitch.common.iso.ResponseCode;
import dev.miniswitch.common.pan.Pan;
import dev.miniswitch.common.pan.PanToken;
import dev.miniswitch.crypto.KeyAlias;
import dev.miniswitch.hsm.HsmMock;
import dev.miniswitch.iso8583.Fields;
import dev.miniswitch.iso8583.IsoCodec;
import dev.miniswitch.iso8583.MessageAuthentication;
import org.jpos.iso.ISOMsg;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class MessageProcessorTest {

    static final String PAN = "4111111111111111";
    static final String TOKEN = "4111110000001112";

    final HsmMock hsm = HsmMock.withAllDevKeys();
    final MessageAuthentication macs = new MessageAuthentication(hsm);
    final KeyAlias tak = KeyAlias.terminalMacKey("ATM00001");
    final List<AuthorizationRequest> routed = new ArrayList<>();
    ResponseCode issuerAnswer = ResponseCode.APPROVED;
    boolean routerTimesOut;
    boolean vaultDown;

    final TokenizationClient vault = pan -> {
        if (vaultDown) {
            throw new TokenizationClient.TokenizationUnavailableException("caido");
        }
        assertThat(pan.reveal()).isEqualTo(PAN);
        return new PanToken(TOKEN);
    };
    final RouterClient router = (req, timeout) -> {
        routed.add(req);
        if (routerTimesOut) {
            throw new RouterClient.RouterTimeoutException("timeout");
        }
        return issuerAnswer.isApproved()
                ? new AuthorizationResponse(issuerAnswer, "ABC123", req.rrn(), req.stan(), 20_000L, false)
                : AuthorizationResponse.declined(issuerAnswer, req);
    };
    final MessageProcessor processor = new MessageProcessor(macs, hsm, vault, router,
            KeyAlias.zonePinKey("switch-issuer"), Duration.ofSeconds(1));

    ListAppender<ILoggingEvent> logs;

    @BeforeEach
    void captureLogs() {
        logs = new ListAppender<>();
        logs.start();
        ((Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME)).addAppender(logs);
    }

    @AfterEach
    void panNuncaApareceEnLosLogs() {
        ((Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME)).detachAppender(logs);
        for (ILoggingEvent e : logs.list) {
            assertThat(e.getFormattedMessage()).doesNotContain(PAN);
            for (IThrowableProxy t = e.getThrowableProxy(); t != null; t = t.getCause()) {
                assertThat(String.valueOf(t.getMessage())).doesNotContain(PAN);
            }
        }
    }

    public static ISOMsg request(String stan) throws Exception {
        ISOMsg m = new ISOMsg();
        m.setMTI("0200");
        m.set(Fields.PAN, PAN);
        m.set(Fields.PROCESSING_CODE, "011000");
        m.set(Fields.AMOUNT, "000000010000");
        m.set(Fields.TRANSMISSION_DATE_TIME, "1125134900");
        m.set(Fields.STAN, stan);
        m.set(Fields.LOCAL_TIME, "104900");
        m.set(Fields.LOCAL_DATE, "1125");
        m.set(Fields.RRN, "533010" + stan);
        m.set(Fields.TERMINAL_ID, "ATM00001");
        m.set(Fields.CURRENCY, "032");
        return m;
    }

    ISOMsg send(byte[] raw) throws Exception {
        byte[] out = processor.process(raw).orElseThrow();
        return IsoCodec.unpack(out);
    }

    @Test
    void retiroConPinSeTokenizaTraduceRuteaYFirma() throws Exception {
        ISOMsg req = request("000001");
        req.set(Fields.PIN_BLOCK, hsm.encryptPinAtTerminal("1234".toCharArray(), Pan.of(PAN),
                KeyAlias.terminalPinKey("ATM00001")).bytes());
        byte[] raw = macs.signAndPack(req, tak);

        byte[] out = processor.process(raw).orElseThrow();
        ISOMsg resp = IsoCodec.unpack(out);
        assertThat(resp.getMTI()).isEqualTo("0210");
        assertThat(resp.getString(Fields.RESPONSE_CODE)).isEqualTo("00");
        assertThat(resp.getString(Fields.AUTH_ID)).isEqualTo("ABC123");
        assertThat(macs.verify(out, resp, tak)).as("la respuesta va firmada").isTrue();
        assertThat(new String(out, StandardCharsets.ISO_8859_1)).doesNotContain(PAN);

        assertThat(routed).singleElement().satisfies(r -> {
            assertThat(r.panToken().value()).isEqualTo(TOKEN);
            assertThat(r.pinBlockUnderZpk()).hasSize(16);
            assertThat(r.toString()).doesNotContain(PAN);
        });
    }

    @Test
    void macInvalidoSeRechazaCon63YNoLlegaAlEmisor() throws Exception {
        byte[] raw = macs.signAndPack(request("000002"), tak);
        String s = new String(raw, StandardCharsets.ISO_8859_1).replace("000000010000", "000009990000");
        ISOMsg resp = send(s.getBytes(StandardCharsets.ISO_8859_1));
        assertThat(resp.getString(Fields.RESPONSE_CODE)).isEqualTo("63");
        assertThat(routed).isEmpty();
    }

    @Test
    void mensajeSinMacSeRechazaCon63() throws Exception {
        ISOMsg resp = send(IsoCodec.pack(request("000003")));
        assertThat(resp.getString(Fields.RESPONSE_CODE)).isEqualTo("63");
        assertThat(routed).isEmpty();
    }

    @Test
    void timeoutDelRouterResponde91() throws Exception {
        routerTimesOut = true;
        ISOMsg resp = send(macs.signAndPack(request("000004"), tak));
        assertThat(resp.getString(Fields.RESPONSE_CODE)).isEqualTo("91");
    }

    @Test
    void vaultCaidoResponde96SinRutear() throws Exception {
        vaultDown = true;
        ISOMsg resp = send(macs.signAndPack(request("000005"), tak));
        assertThat(resp.getString(Fields.RESPONSE_CODE)).isEqualTo("96");
        assertThat(routed).isEmpty();
    }

    @Test
    void rechazoDelEmisorSePropaga() throws Exception {
        issuerAnswer = ResponseCode.INSUFFICIENT_FUNDS;
        ISOMsg resp = send(macs.signAndPack(request("000006"), tak));
        assertThat(resp.getString(Fields.RESPONSE_CODE)).isEqualTo("51");
        assertThat(resp.hasField(Fields.AUTH_ID)).isFalse();
    }

    @Test
    void pinBlockConClaveEquivocadaResponde55() throws Exception {
        ISOMsg req = request("000007");
        req.set(Fields.PIN_BLOCK, hsm.encryptPinAtTerminal("1234".toCharArray(), Pan.of(PAN),
                KeyAlias.terminalPinKey("OTRA0001")).bytes());
        ISOMsg resp = send(macs.signAndPack(req, tak));
        assertThat(resp.getString(Fields.RESPONSE_CODE)).isEqualTo("55");
        assertThat(routed).isEmpty();
    }

    @Test
    void echo0800() throws Exception {
        ISOMsg m = new ISOMsg();
        m.setMTI("0800");
        m.set(Fields.TRANSMISSION_DATE_TIME, "1125134900");
        m.set(Fields.STAN, "000001");
        m.set(Fields.NETWORK_MGMT_CODE, "301");
        ISOMsg resp = send(IsoCodec.pack(m));
        assertThat(resp.getMTI()).isEqualTo("0810");
        assertThat(resp.getString(Fields.RESPONSE_CODE)).isEqualTo("00");
    }

    @Test
    void basuraSeDescartaSinRespuesta() {
        assertThat(processor.process("no es iso".getBytes(StandardCharsets.US_ASCII))).isEmpty();
    }

    @Test
    void mtiNoSoportadoResponde12SinRutear() throws Exception {
        ISOMsg m = request("000010");
        m.setMTI("0100");
        ISOMsg resp = send(IsoCodec.pack(m));
        assertThat(resp.getString(Fields.RESPONSE_CODE)).isEqualTo(ResponseCode.INVALID_TRANSACTION.code());
        assertThat(routed).isEmpty();
    }

    @Test
    void terminalConIdentificadorInvalidoResponde30SinFirmar() throws Exception {
        ISOMsg m = request("000011");
        m.set(Fields.TERMINAL_ID, "AT#00001");
        byte[] out = processor.process(IsoCodec.pack(m)).orElseThrow();
        ISOMsg resp = IsoCodec.unpack(out);
        assertThat(resp.getString(Fields.RESPONSE_CODE)).isEqualTo("30");
        assertThat(macs.verify(out, resp, tak)).isFalse();
        assertThat(routed).isEmpty();
    }

    @Test
    void cero200ConPanInvalidoResponde30FirmadoSinTokenizar() throws Exception {
        ISOMsg m = request("000012");
        m.set(Fields.PAN, "4111111111111112");
        byte[] out = processor.process(macs.signAndPack(m, tak)).orElseThrow();
        ISOMsg resp = IsoCodec.unpack(out);
        assertThat(resp.getString(Fields.RESPONSE_CODE)).isEqualTo("30");
        assertThat(macs.verify(out, resp, tak)).as("tras validar el MAC, el rechazo va firmado").isTrue();
        assertThat(routed).isEmpty();
    }

    @Test
    void errorInternoNoRespondeYQuedaRegistradoEnLaTelemetria() throws Exception {
        var meters = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        var observations = io.micrometer.observation.ObservationRegistry.create();
        observations.observationConfig().observationHandler(
                new io.micrometer.core.instrument.observation.DefaultMeterObservationHandler(meters));
        RouterClient roto = (req, timeout) -> {
            throw new IllegalStateException("bug");
        };
        MessageProcessor p = new MessageProcessor(macs, hsm, vault, roto, KeyAlias.zonePinKey("switch-issuer"),
                Duration.ofSeconds(1), new dev.miniswitch.observability.SwitchTelemetry(observations, null));

        assertThat(p.process(macs.signAndPack(request("000013"), tak))).isEmpty();
        assertThat(p.process(macs.signAndPack(request("000014"), tak))).isEmpty();
        assertThat(p.process("basura".getBytes(StandardCharsets.US_ASCII))).isEmpty();

        assertThat(meters.find("switch.gateway.message").tags("outcome", "error", "mti", "0200").timer().count())
                .isEqualTo(2);
        assertThat(meters.find("switch.gateway.message").tags("outcome", "discarded").timer()).isNotNull();
    }

    // ---------------------------------------------------------------- M2: reversos (spec M2, ADR 0007)

    record Submitted(AuthorizationRequest reversal, ReversalSink.Origin origin) {
    }

    final List<Submitted> saf = new ArrayList<>();
    boolean safFull;
    final ReversalSink recordingSink = (rev, origin) -> {
        if (safFull) {
            return false;
        }
        saf.add(new Submitted(rev, origin));
        return true;
    };

    MessageProcessor withSaf() {
        return new MessageProcessor(macs, hsm, vault, router, KeyAlias.zonePinKey("switch-issuer"),
                Duration.ofSeconds(1), dev.miniswitch.observability.SwitchTelemetry.noop(), recordingSink);
    }

    static ISOMsg reversalOf(String stan, String mti) throws Exception {
        ISOMsg m = request(stan);
        m.setMTI(mti);
        m.set(Fields.RESPONSE_CODE, "68");
        m.set(Fields.ORIGINAL_DATA_ELEMENTS,
                dev.miniswitch.iso8583.FinancialRequest.originalDataElements(stan, "1125134900"));
        return m;
    }

    @Test
    void g3_timeoutDelRouterResponde91YOriginaElReversoAutomatico() throws Exception {
        routerTimesOut = true;
        byte[] out = withSaf().process(macs.signAndPack(request("000020"), tak)).orElseThrow();
        assertThat(IsoCodec.unpack(out).getString(Fields.RESPONSE_CODE)).isEqualTo("91");
        assertThat(saf).singleElement().satisfies(s -> {
            assertThat(s.origin()).isEqualTo(ReversalSink.Origin.ROUTER_TIMEOUT);
            assertThat(s.reversal().mti()).isEqualTo("0420");
            assertThat(s.reversal().stan()).isEqualTo("000020");
            assertThat(s.reversal().panToken().value()).isEqualTo(TOKEN);
            assertThat(s.reversal().pinBlockUnderZpk()).as("el reverso no lleva PIN").isNull();
            assertThat(s.reversal().asOriginal().fingerprint()).isEqualTo(routed.get(0).fingerprint());
        });
    }

    @Test
    void g4_un91DelRouterTambienOriginaReversoPeroUn92No() throws Exception {
        issuerAnswer = ResponseCode.ISSUER_UNAVAILABLE;
        MessageProcessor p = withSaf();
        p.process(macs.signAndPack(request("000021"), tak));
        assertThat(saf).singleElement()
                .satisfies(s -> assertThat(s.origin()).isEqualTo(ReversalSink.Origin.ISSUER_UNAVAILABLE));
        issuerAnswer = ResponseCode.UNABLE_TO_ROUTE;
        p.process(macs.signAndPack(request("000022"), tak));
        issuerAnswer = ResponseCode.INSUFFICIENT_FUNDS;
        p.process(macs.signAndPack(request("000023"), tak));
        assertThat(saf).as("92 y 51 son resultados ciertos: no se reversan").hasSize(1);
    }

    @Test
    void g5_reversoDeLaTerminalSeAcusaFirmadoYVaAlSafSinRutearse() throws Exception {
        MessageProcessor p = withSaf();
        for (String mti : List.of("0420", "0421", "0400")) {
            byte[] out = p.process(macs.signAndPack(reversalOf("000024", mti), tak)).orElseThrow();
            ISOMsg resp = IsoCodec.unpack(out);
            assertThat(resp.getMTI()).isEqualTo(mti.startsWith("042") ? "0430" : "0410");
            assertThat(resp.getString(Fields.RESPONSE_CODE)).isEqualTo("00");
            assertThat(macs.verify(out, resp, tak)).isTrue();
            assertThat(new String(out, StandardCharsets.ISO_8859_1)).doesNotContain(PAN);
        }
        assertThat(saf).hasSize(3).allSatisfy(s -> {
            assertThat(s.origin()).isEqualTo(ReversalSink.Origin.TERMINAL);
            assertThat(s.reversal().isReversal()).isTrue();
            assertThat(s.reversal().panToken().value()).isEqualTo(TOKEN);
        });
        assertThat(routed).as("los reversos no pasan por el request/reply").isEmpty();
    }

    @Test
    void g6_reversoParcialDeLaTerminalLlevaElImporteDispensado() throws Exception {
        ISOMsg parcial = reversalOf("000029", "0420");
        parcial.set(Fields.REPLACEMENT_AMOUNTS, dev.miniswitch.iso8583.FinancialRequest.replacementAmounts(4_000));
        byte[] out = withSaf().process(macs.signAndPack(parcial, tak)).orElseThrow();
        assertThat(IsoCodec.unpack(out).getString(Fields.RESPONSE_CODE)).isEqualTo("00");
        assertThat(saf).singleElement().satisfies(s -> assertThat(s.reversal().replacementAmountMinor()).isEqualTo(4_000L));

        ISOMsg invalido = reversalOf("000030", "0420");
        invalido.set(Fields.REPLACEMENT_AMOUNTS, dev.miniswitch.iso8583.FinancialRequest.replacementAmounts(10_000));
        assertThat(IsoCodec.unpack(withSaf().process(macs.signAndPack(invalido, tak)).orElseThrow())
                .getString(Fields.RESPONSE_CODE)).as("dispensado >= autorizado").isEqualTo("30");

        ISOMsg en0200 = request("000031");
        en0200.set(Fields.REPLACEMENT_AMOUNTS, dev.miniswitch.iso8583.FinancialRequest.replacementAmounts(1));
        assertThat(IsoCodec.unpack(withSaf().process(macs.signAndPack(en0200, tak)).orElseThrow())
                .getString(Fields.RESPONSE_CODE)).as("campo 95 solo en reversos").isEqualTo("30");
    }

    @Test
    void reversoDeTerminalConSafLlenoResponde96ParaQueLaTerminalReintente() throws Exception {
        safFull = true;
        byte[] out = withSaf().process(macs.signAndPack(reversalOf("000025", "0420"), tak)).orElseThrow();
        assertThat(IsoCodec.unpack(out).getString(Fields.RESPONSE_CODE)).isEqualTo("96");
    }

    @Test
    void reversoConMacAdulteradoOSinCampo90NoEntraAlSaf() throws Exception {
        MessageProcessor p = withSaf();
        byte[] raw = macs.signAndPack(reversalOf("000026", "0420"), tak);
        raw[raw.length - 1] ^= 0x01;
        assertThat(IsoCodec.unpack(p.process(raw).orElseThrow()).getString(Fields.RESPONSE_CODE)).isEqualTo("63");

        ISOMsg sin90 = reversalOf("000027", "0420");
        sin90.unset(Fields.ORIGINAL_DATA_ELEMENTS);
        assertThat(IsoCodec.unpack(p.process(macs.signAndPack(sin90, tak)).orElseThrow())
                .getString(Fields.RESPONSE_CODE)).isEqualTo("30");

        ISOMsg otroStan = reversalOf("000028", "0420");
        otroStan.set(Fields.ORIGINAL_DATA_ELEMENTS,
                dev.miniswitch.iso8583.FinancialRequest.originalDataElements("999999", "1125134900"));
        assertThat(IsoCodec.unpack(p.process(macs.signAndPack(otroStan, tak)).orElseThrow())
                .getString(Fields.RESPONSE_CODE)).isEqualTo("30");
        assertThat(saf).isEmpty();
    }

    @Test
    void laTelemetriaEtiquetaElCodigoDeRespuesta() throws Exception {
        var meters = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        var observations = io.micrometer.observation.ObservationRegistry.create();
        observations.observationConfig().observationHandler(
                new io.micrometer.core.instrument.observation.DefaultMeterObservationHandler(meters));
        MessageProcessor p = new MessageProcessor(macs, hsm, vault, router, KeyAlias.zonePinKey("switch-issuer"),
                Duration.ofSeconds(1), new dev.miniswitch.observability.SwitchTelemetry(observations, null));
        p.process(macs.signAndPack(request("000015"), tak));
        p.process(IsoCodec.pack(request("000016")));

        assertThat(meters.find("switch.gateway.message").tags("response_code", "00", "outcome", "approved").timer())
                .isNotNull();
        assertThat(meters.find("switch.gateway.message").tags("response_code", "63", "outcome", "declined").timer())
                .isNotNull();
    }
}
