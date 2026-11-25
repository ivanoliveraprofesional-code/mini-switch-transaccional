package dev.miniswitch.common.logging;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.joran.JoranConfigurator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/** Verifica la configuracion XML real que incluyen los servicios. */
class PanMaskingConverterTest {

    @Test
    void elPatronCompartidoEnmascaraMensajeYExcepcion(@TempDir Path dir) throws Exception {
        Path logFile = dir.resolve("out.log");
        LoggerContext ctx = new LoggerContext();
        ctx.setMDCAdapter(new ch.qos.logback.classic.util.LogbackMDCAdapter());
        ctx.putProperty("LOG_FILE_UNDER_TEST", logFile.toString());
        JoranConfigurator configurator = new JoranConfigurator();
        configurator.setContext(ctx);
        configurator.doConfigure(getClass().getResource("/logback-under-test.xml"));

        Logger logger = ctx.getLogger("test");
        logger.info("autorizando pan={}", "4111111111111111");
        logger.error("fallo", new IllegalStateException("pan 5500000000000004 rechazado"));
        ctx.stop();

        String out = Files.exists(logFile) ? Files.readString(logFile, StandardCharsets.UTF_8) : "";
        assertThat(out).contains("411111******1111").doesNotContain("4111111111111111");
        assertThat(out).contains("550000******0004").doesNotContain("5500000000000004");
    }
}
