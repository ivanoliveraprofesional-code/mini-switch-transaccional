package dev.miniswitch.gateway.processing;

import dev.miniswitch.common.auth.AuthorizationRequest;
import dev.miniswitch.common.auth.AuthorizationResponse;
import dev.miniswitch.common.iso.ResponseCode;
import dev.miniswitch.common.pan.PanToken;
import dev.miniswitch.crypto.CryptoException;
import dev.miniswitch.crypto.EncryptedPinBlock;
import dev.miniswitch.crypto.KeyAlias;
import dev.miniswitch.crypto.PinTranslator;
import dev.miniswitch.iso8583.FinancialRequest;
import dev.miniswitch.iso8583.Fields;
import dev.miniswitch.iso8583.IsoCodec;
import dev.miniswitch.iso8583.IsoFormatException;
import dev.miniswitch.iso8583.MessageAuthentication;
import dev.miniswitch.iso8583.Responses;
import dev.miniswitch.observability.SwitchTelemetry;
import dev.miniswitch.tls.PeerIdentity;
import org.jpos.iso.ISOException;
import org.jpos.iso.ISOMsg;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

import java.time.Duration;
import java.util.Optional;

/**
 * Procesa un mensaje ISO 8583 recibido de una terminal y devuelve la respuesta a enviar (o vacio si
 * el mensaje se descarta). Orden (spec M1, seccion gateway):
 * <ol>
 *   <li>unpack — si falla, se descarta (no hay MTI para responder).</li>
 *   <li>con mTLS: el campo 41 tiene que ser la terminal del certificado de la conexion; si no, se descarta sin
 *       responder (ADR 0018). Va antes del MAC porque el campo 41 elige la TAK.</li>
 *   <li>0800 → 0810 (echo / sign-on).</li>
 *   <li>verificar MAC con la clave de la terminal (campo 41) — si falla, 63 SIN efecto (teorema 7).</li>
 *   <li>parse del 0200 / 0400 / 0420 — si falla, 30.</li>
 *   <li>tokenizar PAN — si token-vault no responde, 96.</li>
 *   <li>0400/0420 de la terminal: al SAF de reversos y 0410/0430 con 00 (96 si el SAF esta lleno).</li>
 *   <li>traducir PIN terminal → zona — si falla, 55.</li>
 *   <li>router con timeout — si vence o responde 91, se responde 91 y se origina el reverso 0420 (ADR 0007).</li>
 * </ol>
 * Las respuestas financieras van firmadas con MAC; los rechazos de seguridad no (no se confia en la terminal).
 *
 * <p>Telemetria: un span raiz {@code switch.gateway.message} por mensaje (timer con tags {@code mti},
 * {@code response_code}, {@code outcome}); el RRN viaja como baggage a router, issuer y token-vault.
 */
public final class MessageProcessor {

    private static final Logger log = LoggerFactory.getLogger(MessageProcessor.class);

    private final MessageAuthentication macs;
    private final PinTranslator pins;
    private final TokenizationClient vault;
    private final RouterClient router;
    private final KeyAlias zonePinKey;
    private final Duration routerTimeout;
    private final SwitchTelemetry telemetry;
    private final ReversalSink reversals;
    private final TerminalPolicy terminals;

    public MessageProcessor(MessageAuthentication macs, PinTranslator pins, TokenizationClient vault,
                            RouterClient router, KeyAlias zonePinKey, Duration routerTimeout) {
        this(macs, pins, vault, router, zonePinKey, routerTimeout, SwitchTelemetry.noop());
    }

    public MessageProcessor(MessageAuthentication macs, PinTranslator pins, TokenizationClient vault,
                            RouterClient router, KeyAlias zonePinKey, Duration routerTimeout,
                            SwitchTelemetry telemetry) {
        this(macs, pins, vault, router, zonePinKey, routerTimeout, telemetry, (rev, origin) -> true);
    }

    public MessageProcessor(MessageAuthentication macs, PinTranslator pins, TokenizationClient vault,
                            RouterClient router, KeyAlias zonePinKey, Duration routerTimeout,
                            SwitchTelemetry telemetry, ReversalSink reversals) {
        this(macs, pins, vault, router, zonePinKey, routerTimeout, telemetry, reversals, TerminalPolicy.allowAll());
    }

    /** {@code terminals}: estado y senales de cada terminal (ADR 0030). */
    public MessageProcessor(MessageAuthentication macs, PinTranslator pins, TokenizationClient vault,
                            RouterClient router, KeyAlias zonePinKey, Duration routerTimeout,
                            SwitchTelemetry telemetry, ReversalSink reversals, TerminalPolicy terminals) {
        this.terminals = terminals;
        this.macs = macs;
        this.pins = pins;
        this.vault = vault;
        this.router = router;
        this.zonePinKey = zonePinKey;
        this.routerTimeout = routerTimeout;
        this.telemetry = telemetry;
        this.reversals = reversals;
    }

    /** Respuesta empaquetada y su codigo (para telemetria). */
    /** Clase y no record: nunca se compara, y un record con un array compararia por referencia (Sonar S6218). */
    private static final class Reply {
        private final byte[] bytes;
        private final String responseCode;

        Reply(byte[] bytes, String responseCode) {
            this.bytes = bytes;
            this.responseCode = responseCode;
        }

        byte[] bytes() {
            return bytes;
        }

        String responseCode() {
            return responseCode;
        }
    }

    /** Sin mTLS (desarrollo y tests): no hay identidad de conexion contra la cual chequear el campo 41. */
    public Optional<byte[]> process(byte[] raw) {
        return process(raw, null);
    }

    /** {@code connection}: terminal autenticada por mTLS ({@code null} sin TLS). */
    public Optional<byte[]> process(byte[] raw, PeerIdentity connection) {
        ISOMsg msg;
        try {
            msg = IsoCodec.unpack(raw);
        } catch (IsoFormatException e) {
            log.warn("mensaje descartado: {}", e.getMessage());
            try (var u = telemetry.start("gateway.message", null)) {
                u.low("mti", "unparseable").low("outcome", "discarded");
            }
            return Optional.empty();
        }
        String rrn = field(msg, Fields.RRN);
        // El baggage lleva el rrn a los servicios siguientes; en el que lo origina hay que ponerlo en el MDC a mano.
        try (var u = telemetry.start("gateway.message", rrn);
             var mdc = MDC.putCloseable("rrn", rrn == null ? "" : rrn)) {
            String mti = safeMti(msg);
            String terminal = field(msg, Fields.TERMINAL_ID);
            u.low("mti", mti).high("rrn", rrn).high("terminal_id", terminal == null ? null : terminal.trim())
                    .high("stan", field(msg, Fields.STAN));
            if (connection != null && (terminal == null || !connection.isTerminal(terminal.trim()))) {
                // Una terminal autenticada mandando en nombre de otra: no se responde ni se procesa (ADR 0018).
                log.warn("campo 41 {} por la conexion de {}: mensaje descartado", terminal == null ? "-" : terminal.trim(),
                        connection);
                u.low("outcome", "identity_mismatch");
                terminals.identityMismatch(connection.name());
                return Optional.empty();
            }
            if (terminal != null && !terminals.admits(terminal.trim())) {
                // En cuarentena o revocada (ADR 0030): nada llega al router ni al vault (teorema 9b). Sin respuesta.
                log.warn("terminal {} sin permiso para operar (cuarentena): mensaje descartado", terminal.trim());
                u.low("outcome", "quarantined");
                return Optional.empty();
            }
            try {
                Reply reply;
                if (mti.equals("0800")) {
                    reply = unsigned(msg, ResponseCode.APPROVED);
                } else if (!mti.startsWith("020") && !isReversalMti(mti)) {
                    reply = unsigned(msg, ResponseCode.INVALID_TRANSACTION);
                } else {
                    reply = processFinancial(raw, msg);
                    log.atInfo().addKeyValue("mti", mti).addKeyValue("response_code", reply.responseCode())
                            .addKeyValue("terminal_id", terminal == null ? "" : terminal.trim())
                            .log("respuesta financiera enviada a la terminal");
                }
                u.outcome(reply.responseCode());
                return Optional.of(reply.bytes());
            } catch (IsoFormatException | RuntimeException e) {
                log.error("error procesando mensaje: {}", e.getClass().getSimpleName());
                u.error(e);
                return Optional.empty();
            }
        }
    }

    private static boolean isReversalMti(String mti) {
        return mti.startsWith("040") || mti.startsWith("042");
    }

    private static String field(ISOMsg msg, int field) {
        return msg.hasField(field) ? msg.getString(field) : null;
    }

    private static String safeMti(ISOMsg msg) {
        try {
            return msg.getMTI();
        } catch (ISOException e) {
            return "none";
        }
    }

    private Reply processFinancial(byte[] raw, ISOMsg msg) throws IsoFormatException {
        String terminalId = msg.hasField(Fields.TERMINAL_ID) ? msg.getString(Fields.TERMINAL_ID).trim() : "";
        KeyAlias tak;
        try {
            tak = KeyAlias.terminalMacKey(terminalId);
        } catch (IllegalArgumentException e) {
            return unsigned(msg, ResponseCode.FORMAT_ERROR);
        }
        if (!macs.verify(raw, msg, tak)) {
            log.warn("MAC invalido de la terminal {}: rechazo sin efecto", terminalId);
            terminals.macFailure(terminalId);
            return unsigned(msg, ResponseCode.SECURITY_VIOLATION);
        }

        FinancialRequest fr;
        try {
            fr = FinancialRequest.parse(msg);
        } catch (IsoFormatException e) {
            log.warn("mensaje financiero con formato invalido: {}", e.getMessage());
            return signed(Responses.responseTo(msg, ResponseCode.FORMAT_ERROR), ResponseCode.FORMAT_ERROR, tak);
        }

        PanToken token;
        try {
            token = vault.tokenize(fr.pan());
        } catch (TokenizationClient.TokenizationUnavailableException e) {
            log.error("token-vault no disponible: {}", e.getMessage());
            return signed(Responses.responseTo(msg, ResponseCode.SYSTEM_MALFUNCTION),
                    ResponseCode.SYSTEM_MALFUNCTION, tak);
        }

        if (fr.isReversal()) {
            return processTerminalReversal(msg, fr, token, tak);
        }

        String pinUnderZpk = null;
        Optional<EncryptedPinBlock> pinBlock = fr.pinBlock();
        if (pinBlock.isPresent()) {
            try {
                EncryptedPinBlock translated = pins.translate(pinBlock.get(), fr.pan(),
                        KeyAlias.terminalPinKey(terminalId), zonePinKey);
                pinUnderZpk = translated.toHex();
            } catch (CryptoException e) {
                log.warn("PIN block no traducible: {}", e.getMessage());
                return signed(Responses.responseTo(msg, ResponseCode.INCORRECT_PIN), ResponseCode.INCORRECT_PIN,
                        tak);
            }
        }

        AuthorizationRequest req = new AuthorizationRequest(fr.mti().value(), fr.processingCode(), token,
                fr.amount(), fr.transmissionDateTime(), fr.stan(), fr.localTime(), fr.localDate(), fr.rrn(),
                fr.terminalId(), fr.cardAcceptorId(), pinUnderZpk);
        AuthorizationResponse resp;
        try {
            resp = router.authorize(req, routerTimeout);
            if (resp.responseCode() == ResponseCode.ISSUER_UNAVAILABLE) {
                // 91 = el emisor no contesto dentro del deadline: pudo haber aplicado el hold igual (ADR 0007).
                autoReverse(req, ReversalSink.Origin.ISSUER_UNAVAILABLE);
            }
        } catch (RouterClient.RouterTimeoutException e) {
            log.error("timeout del router para {}: se responde 91 y se origina el reverso", req.idempotencyKey());
            resp = AuthorizationResponse.declined(ResponseCode.ISSUER_UNAVAILABLE, req);
            autoReverse(req, ReversalSink.Origin.ROUTER_TIMEOUT);
        }
        terminals.authorized(terminalId, token.value(), resp.responseCode());
        return signed(Responses.financialResponse(msg, resp), resp.responseCode(), tak);
    }

    /** Reverso 0420 automatico ante un resultado incierto (spec M2). La terminal recibe 91 igual. */
    private void autoReverse(AuthorizationRequest original, ReversalSink.Origin origin) {
        if (!reversals.submit(original.asReversal(), origin)) {
            log.error("no se pudo encolar el reverso automatico de {}: queda para conciliacion",
                    original.idempotencyKey());
        }
    }

    /**
     * 0400/0420/0421 de la terminal: se acusa (0410/0430 con 00, firmado) cuando el reverso quedo en el SAF. Si el
     * SAF esta lleno se responde 96 sin acuse, para que la terminal lo reintente.
     */
    private Reply processTerminalReversal(ISOMsg msg, FinancialRequest fr, PanToken token, KeyAlias tak)
            throws IsoFormatException {
        // Campo 95 (reverso parcial): lo dispensado; el emisor libera solo la diferencia.
        AuthorizationRequest rev = new AuthorizationRequest(fr.mti().value(), fr.processingCode(), token,
                fr.amount(), fr.transmissionDateTime(), fr.stan(), fr.localTime(), fr.localDate(), fr.rrn(),
                fr.terminalId(), fr.cardAcceptorId(), null, fr.replacementAmount().orElse(null));
        ResponseCode rc = reversals.submit(rev, ReversalSink.Origin.TERMINAL)
                ? ResponseCode.APPROVED : ResponseCode.SYSTEM_MALFUNCTION;
        log.info("reverso de la terminal {} rrn={} -> {}", fr.terminalId(), fr.rrn(), rc.code());
        return signed(Responses.responseTo(msg, rc), rc, tak);
    }

    private static Reply unsigned(ISOMsg msg, ResponseCode rc) throws IsoFormatException {
        return new Reply(IsoCodec.pack(Responses.responseTo(msg, rc)), rc.code());
    }

    private Reply signed(ISOMsg response, ResponseCode rc, KeyAlias tak) throws IsoFormatException {
        return new Reply(macs.signAndPack(response, tak), rc.code());
    }
}
