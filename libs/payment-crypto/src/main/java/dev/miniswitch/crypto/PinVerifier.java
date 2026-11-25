package dev.miniswitch.crypto;

import dev.miniswitch.common.pan.Pan;

/**
 * Verificacion de PIN por PVV (Visa PIN Verification Value, metodo publico de Visa / ISO 9564 anexo).
 * El PIN en claro existe solo dentro del HSM: entra cifrado (ISO 9564 formato 0 bajo {@code pinKey}) y sale un
 * booleano. Lo usa el token-vault en el CDE (propuesta A, docs/specs/pin-verificacion-propuestas.md).
 */
public interface PinVerifier {

    /**
     * @param pinBlock PIN block cifrado bajo {@code pinKey} (formato 0, ligado al PAN)
     * @param pan      PAN real (solo dentro del CDE)
     * @param pinKey   clave del PIN block (zpk/...)
     * @param pvk      clave de verificacion de PIN del emisor (pvk/...)
     * @param pvki     indice de la PVK (0-9)
     * @param pvv      valor de referencia de 4 digitos guardado por el emisor
     * @return true si el PIN corresponde al PVV. Un PIN block invalido es {@code false}, nunca una excepcion con datos.
     */
    boolean verifyPvv(EncryptedPinBlock pinBlock, Pan pan, KeyAlias pinKey, KeyAlias pvk, int pvki, String pvv);

    /** Emision: calcula el PVV de un PIN que llega cifrado (el PIN nunca sale del HSM). */
    String generatePvv(EncryptedPinBlock pinBlock, Pan pan, KeyAlias pinKey, KeyAlias pvk, int pvki);
}
