package dev.miniswitch.iso8583;

/**
 * Mensaje ISO 8583 mal formado (se responde 30 si se puede armar una respuesta, si no se descarta).
 * El mensaje de la excepcion nunca incluye el contenido del mensaje (podria tener PAN o PIN block).
 */
public class IsoFormatException extends Exception {

    public IsoFormatException(String message) {
        super(message);
    }

    public IsoFormatException(String message, Throwable cause) {
        super(message, cause);
    }
}
