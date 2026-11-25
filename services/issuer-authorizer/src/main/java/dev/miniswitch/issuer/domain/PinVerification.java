package dev.miniswitch.issuer.domain;

/**
 * Puerto hacia la verificacion de PIN en el CDE (token-vault + HSM). El emisor manda token, PIN block bajo la ZPK
 * y el PVV; recibe solo el resultado.
 */
public interface PinVerification {

    enum Result { MATCH, MISMATCH, UNAVAILABLE }

    Result verify(String panToken, String pinBlockUnderZpkHex, String pvv, int pvki);

    /** Default seguro: sin servicio configurado, nunca se aprueba una tarjeta con PIN. */
    PinVerification UNAVAILABLE = (token, pinBlock, pvv, pvki) -> Result.UNAVAILABLE;
}
