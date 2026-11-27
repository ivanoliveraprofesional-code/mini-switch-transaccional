package dev.miniswitch.simulator;

import dev.miniswitch.common.pan.Pan;
import dev.miniswitch.crypto.KeyAlias;
import dev.miniswitch.hsm.HsmMock;
import dev.miniswitch.iso8583.FinancialRequest;
import dev.miniswitch.iso8583.Fields;
import dev.miniswitch.iso8583.FrameCodec;
import dev.miniswitch.iso8583.IsoCodec;
import dev.miniswitch.iso8583.IsoFormatException;
import dev.miniswitch.iso8583.MessageAuthentication;
import org.jpos.iso.ISOException;
import org.jpos.iso.ISOMsg;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.time.Clock;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Una terminal ATM simulada con conexion persistente. Genera STAN ciclico (000001..999999), RRN
 * (YDDDhh + STAN, formato habitual), PIN block ISO 9564 formato 0 cifrado con su TPK y MAC con su TAK.
 * El timeout de la terminal (30 s) es el mayor de la cadena (ADR 0007).
 *
 * <p>Ademas del camino normal permite simular lo que hace una terminal real ante fallas: retransmitir el ultimo
 * mensaje identico ({@link #retransmitLast()}) y, para pruebas de seguridad, enviar un MAC adulterado.
 */
public final class Terminal implements AutoCloseable {

    private static final DateTimeFormatter TRANSMISSION = DateTimeFormatter.ofPattern("MMddHHmmss");
    private static final DateTimeFormatter LOCAL_TIME = DateTimeFormatter.ofPattern("HHmmss");
    private static final DateTimeFormatter LOCAL_DATE = DateTimeFormatter.ofPattern("MMdd");

    static final String WITHDRAWAL = "011000";
    static final String BALANCE_INQUIRY = "311000";
    static final String PURCHASE = "000000";

    private final String terminalId;
    private final HsmMock epp = HsmMock.withAllDevKeys();
    private final MessageAuthentication macs = new MessageAuthentication(epp);
    private final FrameCodec frames = new FrameCodec();
    private final AtomicInteger stan;
    private final Clock clock;
    private final Socket socket;
    private final InputStream in;
    private final OutputStream out;
    private byte[] lastFrame;
    private ISOMsg lastRequest;
    private String lastStan;
    private String lastRrn;

    public record Result(String stan, String rrn, String responseCode, String authId, boolean macValid, long millis) {
    }

    /** Sin TLS: solo contra un gateway de desarrollo sin material mTLS. */
    public Terminal(String terminalId, String host, int port, int timeoutMillis, int firstStan, Clock clock)
            throws IOException {
        this(terminalId, host, port, timeoutMillis, firstStan, clock, null);
    }

    /**
     * {@code tls}: contexto con el certificado de esta terminal (CA de terminales) y la CA de servicios para verificar
     * al gateway (ADR 0018). {@code null} = texto plano.
     */
    public Terminal(String terminalId, String host, int port, int timeoutMillis, int firstStan, Clock clock,
                    SSLContext tls) throws IOException {
        this.terminalId = terminalId;
        this.stan = new AtomicInteger(firstStan - 1);
        this.clock = clock;
        this.socket = tls == null
                ? new Socket(host, port) // nosemgrep -- solo contra un gateway de desarrollo sin TLS (ADR 0018)
                : tlsSocket(tls, host, port, timeoutMillis);
        socket.setSoTimeout(timeoutMillis);
        socket.setTcpNoDelay(true);
        this.in = socket.getInputStream();
        this.out = socket.getOutputStream();
    }

    private static Socket tlsSocket(SSLContext tls, String host, int port, int timeoutMillis) throws IOException {
        SSLSocket s = (SSLSocket) tls.getSocketFactory().createSocket(host, port);
        try {
            s.setSoTimeout(timeoutMillis);
            SSLParameters params = s.getSSLParameters();
            params.setProtocols(new String[] {"TLSv1.3"});
            params.setEndpointIdentificationAlgorithm("HTTPS"); // la terminal verifica que habla con el gateway
            s.setSSLParameters(params);
            s.startHandshake();
            return s;
        } catch (IOException | RuntimeException e) {
            s.close(); // configuracion o handshake fallido: no dejar el socket abierto
            throw e;
        }
    }

    static String nextStan(AtomicInteger counter) {
        int n = counter.updateAndGet(v -> v >= 999_999 ? 1 : v + 1);
        return String.format("%06d", n);
    }

    static String rrn(ZonedDateTime now, String stan) {
        return String.format("%d%03d%02d", now.getYear() % 10, now.getDayOfYear(), now.getHour()) + stan;
    }

    public Result withdraw(Pan pan, char[] pin, long amountMinor, String currency) throws IOException {
        return financial(WITHDRAWAL, pan, pin, amountMinor, currency, false);
    }

    public Result balanceInquiry(Pan pan, char[] pin, String currency) throws IOException {
        return financial(BALANCE_INQUIRY, pan, pin, 0, currency, false);
    }

    /** Retiro con el MAC adulterado (un bit invertido): el gateway debe responder 63 sin efecto. */
    public Result withdrawWithTamperedMac(Pan pan, char[] pin, long amountMinor, String currency) throws IOException {
        return financial(WITHDRAWAL, pan, pin, amountMinor, currency, true);
    }

    /** Reenvia byte a byte el ultimo mensaje (reintento de la terminal tras no recibir respuesta). */
    public Result retransmitLast() throws IOException {
        if (lastFrame == null) {
            throw new IllegalStateException("no hay mensaje previo");
        }
        return exchange(lastFrame, lastStan, lastRrn);
    }

    /**
     * Reverso 0420 del ultimo 0200 (spec M2): copia sus campos (mismo STAN, RRN, fecha y hora local), agrega el
     * campo 90 y el motivo en el 39 ({@code 68} sin respuesta, {@code 22} no dispenso) y lo firma.
     */
    public Result reverseLast(String reason) throws IOException {
        return sendReversal("0420", reason);
    }

    /** Repeticion 0421 del ultimo reverso (SAF de la terminal: no recibio el 0430). */
    public Result repeatLastReversal(String reason) throws IOException {
        return sendReversal("0421", reason);
    }

    /** Reverso parcial: dispenso solo {@code dispensedMinor} del ultimo retiro (campo 95, motivo 22). */
    public Result partialReversal(long dispensedMinor) throws IOException {
        return sendReversal("0420", "22", dispensedMinor);
    }

    /** Compra sin PIN (POS, p. ej. contactless de bajo monto): lo unico que STIP puede aprobar sin el emisor. */
    public Result purchaseWithoutPin(Pan pan, long amountMinor, String currency) throws IOException {
        return financial(PURCHASE, pan, null, amountMinor, currency, false);
    }

    private Result sendReversal(String mti, String reason) throws IOException {
        return sendReversal(mti, reason, -1);
    }

    private Result sendReversal(String mti, String reason, long dispensedMinor) throws IOException {
        if (lastRequest == null) {
            throw new IllegalStateException("no hay 0200 previo para reversar");
        }
        try {
            ISOMsg r = (ISOMsg) lastRequest.clone();
            r.setMTI(mti);
            r.unset(Fields.PIN_BLOCK);
            r.unset(Fields.MAC);
            String stanOriginal = r.getString(Fields.STAN);
            r.set(Fields.TRANSMISSION_DATE_TIME, TRANSMISSION.format(ZonedDateTime.now(clock).withZoneSameInstant(ZoneOffset.UTC)));
            r.set(Fields.RESPONSE_CODE, reason);
            r.set(Fields.ORIGINAL_DATA_ELEMENTS, FinancialRequest.originalDataElements(stanOriginal,
                    lastRequest.getString(Fields.TRANSMISSION_DATE_TIME)));
            if (dispensedMinor >= 0) {
                r.set(Fields.REPLACEMENT_AMOUNTS, FinancialRequest.replacementAmounts(dispensedMinor));
            }
            return exchange(macs.signAndPack(r, KeyAlias.terminalMacKey(terminalId)), stanOriginal,
                    r.getString(Fields.RRN));
        } catch (IsoFormatException | ISOException e) {
            throw new IOException("reverso invalido: " + e.getMessage());
        }
    }

    private Result financial(String processingCode, Pan pan, char[] pin, long amountMinor, String currency,
                             boolean tamperMac) throws IOException {
        ZonedDateTime local = ZonedDateTime.now(clock);
        ZonedDateTime utc = local.withZoneSameInstant(ZoneOffset.UTC);
        String s = nextStan(stan);
        String rrn = rrn(local, s);
        try {
            ISOMsg m = new ISOMsg();
            m.setMTI("0200");
            m.set(Fields.PAN, pan.reveal());
            m.set(Fields.PROCESSING_CODE, processingCode);
            m.set(Fields.AMOUNT, String.format("%012d", amountMinor));
            m.set(Fields.TRANSMISSION_DATE_TIME, TRANSMISSION.format(utc));
            m.set(Fields.STAN, s);
            m.set(Fields.LOCAL_TIME, LOCAL_TIME.format(local));
            m.set(Fields.LOCAL_DATE, LOCAL_DATE.format(local));
            m.set(Fields.RRN, rrn);
            m.set(Fields.TERMINAL_ID, terminalId);
            m.set(Fields.CARD_ACCEPTOR_ID, String.format("%-15s", "SIM-" + terminalId));
            m.set(Fields.CURRENCY, currency);
            if (pin != null) {
                m.set(Fields.PIN_BLOCK, epp.encryptPinAtTerminal(pin, pan, KeyAlias.terminalPinKey(terminalId)).bytes());
            }
            byte[] frame = macs.signAndPack(m, KeyAlias.terminalMacKey(terminalId));
            if (tamperMac) {
                frame[frame.length - 1] ^= 0x01;
            }
            lastFrame = frame;
            lastRequest = (ISOMsg) m.clone();
            lastStan = s;
            lastRrn = rrn;
            return exchange(frame, s, rrn);
        } catch (IsoFormatException | ISOException e) {
            throw new IOException("mensaje invalido: " + e.getMessage());
        }
    }

    private Result exchange(byte[] frame, String s, String rrn) throws IOException {
        KeyAlias tak = KeyAlias.terminalMacKey(terminalId);
        try {
            long t0 = System.nanoTime();
            frames.write(out, frame);
            byte[] raw = frames.read(in);
            long millis = (System.nanoTime() - t0) / 1_000_000;
            if (raw == null) {
                throw new IOException("el gateway cerro la conexion");
            }
            ISOMsg resp = IsoCodec.unpack(raw);
            String code = resp.getString(Fields.RESPONSE_CODE);
            boolean macOk = macs.verify(raw, resp, tak);
            return new Result(s, rrn, code, resp.hasField(Fields.AUTH_ID) ? resp.getString(Fields.AUTH_ID) : null,
                    macOk, millis);
        } catch (SocketTimeoutException e) {
            // M2: la terminal envia el reverso por timeout del lado terminal (0420 con campo 90).
            return new Result(s, rrn, "TIMEOUT", null, false, -1);
        } catch (IsoFormatException | FrameCodec.FrameTooLargeException e) {
            throw new IOException("respuesta invalida: " + e.getMessage());
        }
    }

    @Override
    public void close() throws IOException {
        socket.close();
    }
}
