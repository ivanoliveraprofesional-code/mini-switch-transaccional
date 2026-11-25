package dev.miniswitch.common.logging;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.joran.JoranConfigurator;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.LoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxy;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.event.KeyValuePair;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class PanSafeJsonEncoderTest {

    static final String PAN = "4111111111111111";
    final ObjectMapper json = new ObjectMapper();
    LoggerContext ctx;
    PanSafeJsonEncoder encoder;

    @BeforeEach
    void setUp() {
        ctx = new LoggerContext();
        ctx.setMDCAdapter(new ch.qos.logback.classic.util.LogbackMDCAdapter());
        ctx.putProperty("serviceName", "servicio-de-prueba");
        encoder = new PanSafeJsonEncoder();
        encoder.setContext(ctx);
        encoder.start();
    }

    private JsonNode encode(ILoggingEvent e) throws Exception {
        String line = new String(encoder.encode(e), StandardCharsets.UTF_8);
        assertThat(line).endsWith("\n").doesNotContain(PAN);
        assertThat(line.trim()).doesNotContain("\n");
        return json.readTree(line);
    }

    private LoggingEvent event(String msg, Object... args) {
        Logger logger = ctx.getLogger("dev.miniswitch.Prueba");
        LoggingEvent e = new LoggingEvent("fqcn", logger, Level.INFO, msg, null, args);
        e.setThreadName("hilo-1");
        return e;
    }

    @Test
    void generaUnaLineaJsonConCamposEcs() throws Exception {
        LoggingEvent e = event("autorizacion rrn={} -> {}", "RRN1", "00");
        e.setMDCPropertyMap(Map.of("traceId", "4bf92f3577b34da6a3ce929d0e0e4736", "spanId", "00f067aa0ba902b7",
                "rrn", "RRN1"));
        JsonNode n = encode(e);

        assertThat(n.get("@timestamp").asText()).endsWith("Z");
        assertThat(n.get("log.level").asText()).isEqualTo("INFO");
        assertThat(n.get("service.name").asText()).isEqualTo("servicio-de-prueba");
        assertThat(n.get("trace.id").asText()).isEqualTo("4bf92f3577b34da6a3ce929d0e0e4736");
        assertThat(n.get("span.id").asText()).isEqualTo("00f067aa0ba902b7");
        assertThat(n.get("rrn").asText()).isEqualTo("RRN1");
        assertThat(n.get("log.logger").asText()).isEqualTo("dev.miniswitch.Prueba");
        assertThat(n.get("process.thread.name").asText()).isEqualTo("hilo-1");
        assertThat(n.get("message").asText()).isEqualTo("autorizacion rrn=RRN1 -> 00");
        assertThat(n.has("traceId")).isFalse();
        assertThat(n.has("error.type")).isFalse();
    }

    @Test
    void enmascaraElPanEnMensajeMdcKeyValuesYExcepcion() throws Exception {
        LoggingEvent e = event("pan={}", PAN);
        e.setMDCPropertyMap(Map.of("dato", "tarjeta " + PAN));
        List<KeyValuePair> kvs = new ArrayList<>();
        kvs.add(new KeyValuePair("tarjeta", PAN));
        e.setKeyValuePairs(kvs);
        e.setThrowableProxy(new ThrowableProxy(new IllegalStateException("rechazo " + PAN,
                new RuntimeException("causa " + PAN))));
        JsonNode n = encode(e);

        assertThat(n.get("message").asText()).isEqualTo("pan=411111******1111");
        assertThat(n.get("dato").asText()).contains("411111******1111");
        assertThat(n.get("tarjeta").asText()).isEqualTo("411111******1111");
        assertThat(n.get("error.type").asText()).isEqualTo("java.lang.IllegalStateException");
        assertThat(n.get("error.message").asText()).contains("411111******1111");
        assertThat(n.get("error.stack_trace").asText()).contains("causa 411111******1111");
    }

    @Test
    void keyValuesNumericosYBooleanosSalenSinComillas() throws Exception {
        LoggingEvent e = event("ok");
        List<KeyValuePair> kvs = new ArrayList<>();
        kvs.add(new KeyValuePair("importe", 10_000L));
        kvs.add(new KeyValuePair("aprobada", true));
        kvs.add(new KeyValuePair("message", "no pisa el mensaje"));
        e.setKeyValuePairs(kvs);
        JsonNode n = encode(e);

        assertThat(n.get("importe").isNumber()).isTrue();
        assertThat(n.get("importe").asLong()).isEqualTo(10_000L);
        assertThat(n.get("aprobada").isBoolean()).isTrue();
        assertThat(n.get("message").asText()).isEqualTo("ok");
    }

    @Test
    void escapaComillasBarrasYCaracteresDeControl() throws Exception {
        JsonNode n = encode(event("a \"b\" \\ c\nd\te\r\u0001\b\f"));
        assertThat(n.get("message").asText()).isEqualTo("a \"b\" \\ c\nd\te\r\u0001\b\f");
    }

    @Test
    void usaNombreDeServicioExplicitoOUnknown() throws Exception {
        encoder.setServiceName("explicito");
        encoder.setServiceVersion("1.2.3");
        encoder.setEnvironment("dev");
        JsonNode n = encode(event("x"));
        assertThat(n.get("service.name").asText()).isEqualTo("explicito");
        assertThat(n.get("service.version").asText()).isEqualTo("1.2.3");
        assertThat(n.get("service.environment").asText()).isEqualTo("dev");

        PanSafeJsonEncoder sinContexto = new PanSafeJsonEncoder();
        sinContexto.start();
        String line = new String(sinContexto.encode(event("y")), StandardCharsets.UTF_8);
        assertThat(json.readTree(line).get("service.name").asText()).isEqualTo("unknown");
        assertThat(sinContexto.headerBytes()).isEmpty();
        assertThat(sinContexto.footerBytes()).isEmpty();
    }

    @Test
    void laConfiguracionCompartidaEscribeJsonEnmascaradoPorConsola() throws Exception {
        PrintStream original = System.out;
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        LoggerContext real = new LoggerContext();
        real.setMDCAdapter(new ch.qos.logback.classic.util.LogbackMDCAdapter());

        try {
            System.setOut(new PrintStream(captured, true, StandardCharsets.UTF_8));
            JoranConfigurator configurator = new JoranConfigurator();
            configurator.setContext(real);
            configurator.doConfigure(wrap());
            real.getLogger("x").info("pan {}", PAN);
            real.stop(); // drena el AsyncAppender
        } finally {
            System.setOut(original);
        }
        String out = captured.toString(StandardCharsets.UTF_8);
        assertThat(out).doesNotContain(PAN).contains("411111******1111");
        JsonNode n = json.readTree(out.lines().filter(l -> l.startsWith("{")).findFirst().orElseThrow());
        assertThat(n.get("service.name").asText()).isEqualTo("gw");
    }

    /** El archivo compartido es un {@code <included>}: se envuelve en una configuracion minima. */
    private java.io.InputStream wrap() {
        String xml = "<configuration><property scope=\"context\" name=\"serviceName\" value=\"gw\"/><include resource=\"dev/miniswitch/logging/pan-safe-logback.xml\"/></configuration>";
        return new java.io.ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8));
    }
}
