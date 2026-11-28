package dev.miniswitch.api;

/**
 * Topics de Kafka (ADR 0005). Las ACLs por topic (ADR 0018) se definen sobre estos nombres:
 * el gateway solo produce en {@link #AUTH_REQUESTS} y {@link #AUTH_REVERSALS} y solo consume {@link #AUTH_RESPONSES}.
 */
public final class Topics {

    /** gateway -> router. Clave: token del PAN (orden por tarjeta). Valor: AuthorizationRequest JSON. */
    public static final String AUTH_REQUESTS = "auth.requests";

    /** router -> gateway. Respuesta correlacionada por header (request/reply). */
    public static final String AUTH_RESPONSES = "auth.responses";

    /**
     * Store-and-forward de reversos 0420 (ADR 0007): gateway -> router. Clave: token (los reversos de una tarjeta no
     * se adelantan). El router no confirma el offset hasta el acuse del emisor.
     */
    public static final String AUTH_REVERSALS = "auth.reversals";

    /** Reversos con error permanente (no reintentables): revision manual / conciliacion. */
    public static final String AUTH_REVERSALS_DLT = "auth.reversals.DLT";

    /**
     * Advices 0120 de STIP: router -> router (forward al emisor con reintento, igual que los reversos). Clave: token.
     * El router guarda el advice aca ANTES de responder 00: nunca aprueba en STIP sin dejar registro durable.
     */
    public static final String AUTH_ADVICES = "auth.advices";

    public static final String AUTH_ADVICES_DLT = "auth.advices.DLT";

    /** issuer outbox -> event store. Clave: account id (orden por cuenta). */
    public static final String LEDGER_EVENTS = "ledger.events";

    /**
     * Estado de las terminales (ADR 0030): compactado, clave = id de terminal, valor = TerminalStatusEvent JSON.
     * Producen el gateway (detector) y la conciliacion (detector diario y operaciones); leen el gateway, qr-service y
     * la conciliacion, siempre desde el principio (sin grupo de consumo).
     */
    public static final String TERMINAL_STATUS = "terminal.status";

    private Topics() {
    }
}
