package dev.miniswitch.crypto;

import java.util.Objects;

/**
 * Referencia a una clave. Las aplicaciones nunca ven una clave en claro: operan por alias
 * (en AWS seria el ARN/alias de Payment Cryptography o KMS). ADR 0014 / 0017.
 *
 * <p>Convencion de alias: {@code <tipo>/<duenio>}, ej. {@code tak/ATM00001}, {@code tpk/ATM00001},
 * {@code zpk/switch-issuer}.
 */
public record KeyAlias(String value) {

    public KeyAlias {
        Objects.requireNonNull(value, "alias");
        if (!value.matches("[a-z]{3,5}/[A-Za-z0-9._-]{1,64}")) {
            throw new IllegalArgumentException("alias de clave invalido: " + value);
        }
    }

    public static KeyAlias terminalMacKey(String terminalId) {
        return new KeyAlias("tak/" + terminalId);
    }

    public static KeyAlias terminalPinKey(String terminalId) {
        return new KeyAlias("tpk/" + terminalId);
    }

    public static KeyAlias zonePinKey(String zone) {
        return new KeyAlias("zpk/" + zone);
    }
}
