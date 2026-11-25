package dev.miniswitch.common.logging;

import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import ch.qos.logback.core.encoder.EncoderBase;
import dev.miniswitch.common.pan.PanMasker;
import org.slf4j.event.KeyValuePair;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Encoder de logback que escribe una linea JSON por evento con nombres de campo ECS (Elastic Common Schema),
 * para que los logs de todos los servicios se puedan correlacionar entre si y con las trazas.
 *
 * <pre>{"@timestamp":"...","log.level":"INFO","service.name":"acquirer-gateway","trace.id":"...","span.id":"...",
 *  "rrn":"...","log.logger":"...","process.thread.name":"...","message":"...","error.type":"..."}</pre>
 *
 * <ul>
 *   <li>{@code traceId}/{@code spanId} del MDC (Micrometer Tracing) salen como {@code trace.id}/{@code span.id}.</li>
 *   <li>El resto del MDC y los key-values del API fluido de SLF4J ({@code log.atInfo().addKeyValue(...)}) salen
 *       como campos de primer nivel.</li>
 *   <li><b>Todo</b> valor de texto (mensaje, MDC, key-values, excepcion) pasa por {@link PanMasker}: es la ultima
 *       defensa, no la primera (CLAUDE.md, invariante 4).</li>
 * </ul>
 * Sin dependencias de Jackson: el escape JSON es propio para no agregar dependencias a esta libreria.
 */
public class PanSafeJsonEncoder extends EncoderBase<ILoggingEvent> {

    private static final byte[] EMPTY = new byte[0];
    private static final Set<String> RESERVED = Set.of("@timestamp", "log.level", "service.name",
            "service.version", "service.environment", "log.logger", "process.thread.name", "message",
            "trace.id", "span.id", "error.type", "error.message", "error.stack_trace");

    private String serviceName;
    private String serviceVersion;
    private String environment;

    /** Nombre del servicio; si no se configura se usa la propiedad de contexto {@code serviceName} o "unknown". */
    public void setServiceName(String serviceName) {
        this.serviceName = serviceName;
        this.resolvedName = null;
    }

    public void setServiceVersion(String serviceVersion) {
        this.serviceVersion = serviceVersion;
    }

    public void setEnvironment(String environment) {
        this.environment = environment;
    }

    @Override
    public byte[] headerBytes() {
        return EMPTY;
    }

    @Override
    public byte[] footerBytes() {
        return EMPTY;
    }

    @Override
    public byte[] encode(ILoggingEvent event) {
        StringBuilder sb = new StringBuilder(256);
        sb.append('{');
        field(sb, "@timestamp", DateTimeFormatter.ISO_INSTANT.format(Instant.ofEpochMilli(event.getTimeStamp())), true);
        field(sb, "log.level", event.getLevel().toString(), false);
        field(sb, "service.name", resolvedServiceName(), false);
        optionalField(sb, "service.version", serviceVersion);
        optionalField(sb, "service.environment", environment);

        Map<String, String> mdc = event.getMDCPropertyMap();
        if (mdc != null) {
            optionalField(sb, "trace.id", mdc.get("traceId"));
            optionalField(sb, "span.id", mdc.get("spanId"));
            for (Map.Entry<String, String> e : mdc.entrySet()) {
                String key = e.getKey();
                if (key.equals("traceId") || key.equals("spanId") || RESERVED.contains(key)) {
                    continue;
                }
                optionalField(sb, key, PanMasker.mask(e.getValue()));
            }
        }
        List<KeyValuePair> kvs = event.getKeyValuePairs();
        if (kvs != null) {
            for (KeyValuePair kv : kvs) {
                if (kv.key == null || RESERVED.contains(kv.key)) {
                    continue;
                }
                if (kv.value instanceof Number || kv.value instanceof Boolean) {
                    sb.append(',');
                    string(sb, kv.key);
                    sb.append(':').append(kv.value);
                } else if (kv.value != null) {
                    field(sb, kv.key, PanMasker.mask(String.valueOf(kv.value)), false);
                }
            }
        }
        field(sb, "log.logger", event.getLoggerName(), false);
        field(sb, "process.thread.name", event.getThreadName(), false);
        field(sb, "message", PanMasker.mask(event.getFormattedMessage()), false);

        IThrowableProxy tp = event.getThrowableProxy();
        if (tp != null) {
            field(sb, "error.type", tp.getClassName(), false);
            optionalField(sb, "error.message", PanMasker.mask(tp.getMessage()));
            field(sb, "error.stack_trace", PanMasker.mask(ThrowableProxyUtil.asString(tp)), false);
        }
        sb.append('}').append('\n');
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    private volatile String resolvedName;

    @Override
    public void start() {
        resolvedName = null;
        super.start();
    }

    private String resolvedServiceName() {
        String name = resolvedName;
        if (name == null) {
            if (serviceName != null && !serviceName.isBlank()) {
                name = serviceName;
            } else {
                String fromContext = getContext() == null ? null : getContext().getProperty("serviceName");
                name = fromContext == null || fromContext.isBlank() ? "unknown" : fromContext;
            }
            resolvedName = name;
        }
        return name;
    }

    private static void optionalField(StringBuilder sb, String key, String value) {
        if (value != null && !value.isEmpty()) {
            field(sb, key, value, false);
        }
    }

    private static void field(StringBuilder sb, String key, String value, boolean first) {
        if (!first) {
            sb.append(',');
        }
        string(sb, key);
        sb.append(':');
        if (value == null) {
            sb.append("null");
        } else {
            string(sb, value);
        }
    }

    /** Escape JSON segun RFC 8259: comillas, barra invertida y caracteres de control. */
    static void string(StringBuilder sb, String s) {
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        sb.append('"');
    }
}
