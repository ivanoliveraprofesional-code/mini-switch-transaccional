package dev.miniswitch.common.logging;

import ch.qos.logback.classic.pattern.MessageConverter;
import ch.qos.logback.classic.spi.ILoggingEvent;
import dev.miniswitch.common.pan.PanMasker;

/**
 * Converter de logback que enmascara posibles PAN en el mensaje formateado.
 * Se registra en {@code dev/miniswitch/logging/pan-safe-logback.xml}.
 */
public class PanMaskingConverter extends MessageConverter {

    @Override
    public String convert(ILoggingEvent event) {
        return PanMasker.mask(super.convert(event));
    }
}
