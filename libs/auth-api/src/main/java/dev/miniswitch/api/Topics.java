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

    /** issuer outbox -> event store. Clave: account id (orden por cuenta). */
    public static final String LEDGER_EVENTS = "ledger.events";

    private Topics() {
    }
}
