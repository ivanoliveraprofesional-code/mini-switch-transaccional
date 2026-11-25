package dev.miniswitch.crypto;

/** Error de una operacion criptografica. El mensaje nunca incluye claves, PIN ni PAN. */
public class CryptoException extends RuntimeException {

    public CryptoException(String message) {
        super(message);
    }
}
