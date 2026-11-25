package dev.miniswitch.common.logging;

import ch.qos.logback.classic.pattern.ExtendedThrowableProxyConverter;
import ch.qos.logback.classic.spi.ILoggingEvent;
import dev.miniswitch.common.pan.PanMasker;

/** Igual que {@link PanMaskingConverter} pero para stack traces: los mensajes de excepcion tambien se filtran. */
public class PanMaskingThrowableConverter extends ExtendedThrowableProxyConverter {

    @Override
    public String convert(ILoggingEvent event) {
        return PanMasker.mask(super.convert(event));
    }
}
