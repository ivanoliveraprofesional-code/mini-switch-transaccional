package dev.miniswitch.iso8583;

import com.code_intelligence.jazzer.api.FuzzedDataProvider;
import com.code_intelligence.jazzer.junit.FuzzTest;
import dev.miniswitch.crypto.KeyAlias;
import dev.miniswitch.hsm.HsmMock;
import org.jpos.iso.ISOMsg;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Fuzzing guiado por cobertura del 8583 (ADR 0028): lo que ZAP no ve. En la etapa tests corre como regresion sobre el
 * corpus de {@code src/test/resources/dev/miniswitch/iso8583/Iso8583FuzzTestInputs}; con {@code JAZZER_FUZZ=1}
 * (etapa fuzz) busca entradas nuevas durante {@code maxDuration}.
 *
 * <p>Invariantes, para cualquier secuencia de bytes:
 * <ul>
 *   <li>el framing de 2 bytes solo falla con {@link IOException} o {@link FrameCodec.FrameTooLargeException}, y nunca
 *   devuelve mas que el maximo configurado;</li>
 *   <li>el parser y {@link FinancialRequest#parse} solo fallan con {@link IsoFormatException} (nada de NPE, indices
 *   fuera de rango ni errores de jPOS que tumben la conexion);</li>
 *   <li>ningun mensaje de error repite una secuencia de 13 a 19 digitos del mensaje (posible PAN, PCI DSS 3.3);</li>
 *   <li>el MAC solo verifica si el mensaje esta firmado con la clave de la terminal (teorema 7).</li>
 * </ul>
 */
class Iso8583FuzzTest {

    private static final Pattern PAN_LIKE = Pattern.compile("[0-9]{13,19}");
    private static final HsmMock HSM = HsmMock.withAllDevKeys();
    private static final MessageAuthentication MACS = new MessageAuthentication(HSM);
    private static final KeyAlias TAK = KeyAlias.terminalMacKey("ATM00001");
    private static final FrameCodec FRAMES = new FrameCodec(2048);

    @FuzzTest(maxDuration = "120s")
    void elParserYElFramingNuncaFallanDeFormaNoControladaNiFiltranUnPan(FuzzedDataProvider data) {
        boolean framed = data.consumeBoolean();
        byte[] bytes = data.consumeRemainingAsBytes();
        if (framed) {
            frame(bytes);
        }
        ISOMsg msg;
        try {
            msg = IsoCodec.unpack(bytes);
        } catch (IsoFormatException e) {
            assertNoPan(e, bytes);
            return;
        }
        try {
            FinancialRequest fr = FinancialRequest.parse(msg);
            assertThat(fr.toString()).doesNotContainPattern(PAN_LIKE);
        } catch (IsoFormatException e) {
            assertNoPan(e, bytes);
        }
        // Un mensaje que no firmo la TAK de ATM00001 no verifica (salvo que el fuzzer haya calculado un CMAC: no).
        if (MACS.verify(bytes, msg, TAK)) {
            assertThat(isSignedCopy(bytes, msg)).as("MAC valido solo para un mensaje firmado de verdad").isTrue();
        }
    }

    private static void frame(byte[] bytes) {
        try {
            byte[] payload = FRAMES.read(new ByteArrayInputStream(bytes));
            if (payload != null) {
                assertThat(payload.length).isLessThanOrEqualTo(2048);
            }
        } catch (IOException | FrameCodec.FrameTooLargeException e) {
            assertNoPan(e, bytes);
        }
    }

    /** Volver a firmar el mismo contenido da exactamente los mismos bytes: el MAC era el de la TAK. */
    private static boolean isSignedCopy(byte[] bytes, ISOMsg msg) {
        try {
            return java.util.Arrays.equals(MACS.signAndPack(msg, TAK), bytes);
        } catch (IsoFormatException e) {
            return false;
        }
    }

    private static void assertNoPan(Throwable e, byte[] input) {
        String text = new String(input, StandardCharsets.ISO_8859_1);
        for (Throwable t = e; t != null; t = t.getCause()) {
            String m = String.valueOf(t.getMessage());
            Matcher candidates = PAN_LIKE.matcher(m);
            while (candidates.find()) {
                assertThat(text).as("el mensaje de error repite digitos del mensaje: %s", t.getClass().getSimpleName())
                        .doesNotContain(candidates.group());
            }
        }
    }
}
