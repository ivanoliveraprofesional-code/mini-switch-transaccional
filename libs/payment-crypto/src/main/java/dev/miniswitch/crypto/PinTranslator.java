package dev.miniswitch.crypto;

import dev.miniswitch.common.pan.Pan;

/**
 * Traduccion de PIN block entre claves (terminal -> zona), sin exponer el PIN en claro fuera
 * del HSM. ISO 9564 formato 0 esta atado al PAN, por eso la traduccion ocurre en el CDE.
 */
public interface PinTranslator {

    EncryptedPinBlock translate(EncryptedPinBlock pinBlock, Pan pan, KeyAlias from, KeyAlias to);

    /** Excepcion de seguridad: PIN block mal formado o clave inexistente. Nunca incluye datos sensibles. */
    final class PinTranslationException extends CryptoException {
        public PinTranslationException(String message) {
            super(message);
        }
    }
}
