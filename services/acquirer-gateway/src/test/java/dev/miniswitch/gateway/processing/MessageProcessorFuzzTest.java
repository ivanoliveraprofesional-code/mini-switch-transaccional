package dev.miniswitch.gateway.processing;

import com.code_intelligence.jazzer.api.FuzzedDataProvider;
import com.code_intelligence.jazzer.junit.FuzzTest;
import dev.miniswitch.common.auth.AuthorizationResponse;
import dev.miniswitch.common.iso.ResponseCode;
import dev.miniswitch.common.pan.PanToken;
import dev.miniswitch.crypto.KeyAlias;
import dev.miniswitch.hsm.HsmMock;
import dev.miniswitch.iso8583.Fields;
import dev.miniswitch.iso8583.IsoCodec;
import dev.miniswitch.iso8583.IsoFormatException;
import dev.miniswitch.iso8583.MessageAuthentication;
import dev.miniswitch.tls.PeerIdentity;
import org.jpos.iso.ISOMsg;

import java.time.Duration;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Fuzzing guiado por cobertura del procesador del gateway (ADR 0028): lo que hace el switch con CUALQUIER secuencia de
 * bytes que llega por una conexion autenticada de ATM00001. Corpus de regresion en
 * {@code src/test/resources/dev/miniswitch/gateway/processing/MessageProcessorFuzzTestInputs}.
 *
 * <p>Invariantes:
 * <ul>
 *   <li>{@code process} nunca lanza: un mensaje roto se descarta o se responde, la conexion no se cae;</li>
 *   <li>nada se tokeniza ni se rutea si el MAC no es el de la terminal del campo 41 (teorema 7) o si el campo 41 no es
 *   la terminal de la conexion (ADR 0018);</li>
 *   <li>ninguna respuesta lleva el PAN (campo 2).</li>
 * </ul>
 */
class MessageProcessorFuzzTest {

    private static final HsmMock HSM = HsmMock.withAllDevKeys();
    private static final MessageAuthentication MACS = new MessageAuthentication(HSM);
    private static final PeerIdentity CONNECTION = PeerIdentity.terminal("ATM00001");

    /** El ultimo mensaje que entro al procesador (para verificar en el vault y el router que tenia MAC valido). */
    private static byte[] current;

    private static void assertAuthenticated(String where) {
        try {
            ISOMsg m = IsoCodec.unpack(current);
            String terminal = m.getString(Fields.TERMINAL_ID).trim();
            assertThat(terminal).as("%s: campo 41 de la conexion", where).isEqualTo("ATM00001");
            assertThat(MACS.verify(current, m, KeyAlias.terminalMacKey(terminal)))
                    .as("%s: solo con MAC valido (teorema 7)", where).isTrue();
        } catch (IsoFormatException e) {
            throw new AssertionError(where + " con un mensaje que no se puede leer", e);
        }
    }

    private static final MessageProcessor PROCESSOR = new MessageProcessor(MACS, HSM,
            pan -> {
                assertAuthenticated("tokenizacion");
                return new PanToken("4111110000001112");
            },
            (req, timeout) -> {
                assertAuthenticated("ruteo");
                return new AuthorizationResponse(ResponseCode.APPROVED, "ABC123", req.rrn(), req.stan(), 1L, false);
            },
            KeyAlias.zonePinKey("switch-issuer"), Duration.ofSeconds(1));

    @FuzzTest(maxDuration = "120s")
    void cualquierSecuenciaDeBytesSeProcesaSinCaerseYSinEfectoSinMacValido(FuzzedDataProvider data) {
        current = data.consumeRemainingAsBytes();
        Optional<byte[]> out = PROCESSOR.process(current, CONNECTION);
        if (out.isPresent()) {
            try {
                assertThat(IsoCodec.unpack(out.get()).hasField(Fields.PAN)).as("la respuesta no lleva el PAN").isFalse();
            } catch (IsoFormatException e) {
                throw new AssertionError("el gateway respondio algo que no es ISO 8583", e);
            }
        }
    }
}
