package dev.miniswitch.crypto;

/**
 * Generacion y verificacion de MAC de mensajes (ISO 9797-1). En el proyecto: AES-CMAC
 * (ISO 9797-1 algoritmo 5) truncado a 8 bytes para el campo 64/128 de ISO 8583.
 * Implementaciones: hsm-mock (local) y Payment Cryptography (emulador AWS, M6).
 */
public interface MacService {

    byte[] generateMac(KeyAlias key, byte[] data);

    /** Comparacion en tiempo constante. Una clave inexistente es simplemente "no verifica". */
    boolean verifyMac(KeyAlias key, byte[] data, byte[] mac);
}
