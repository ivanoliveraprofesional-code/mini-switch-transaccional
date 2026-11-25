package dev.miniswitch.crypto;

import java.util.Arrays;
import java.util.HexFormat;
import java.util.Objects;

/**
 * PIN block cifrado (ISO 9564). Nunca se guarda despues de autorizar (PCI DSS 3.3)
 * y su {@link #toString()} no lo muestra.
 */
public final class EncryptedPinBlock {

    private final byte[] bytes;

    private EncryptedPinBlock(byte[] bytes) {
        this.bytes = bytes;
    }

    public static EncryptedPinBlock of(byte[] bytes) {
        Objects.requireNonNull(bytes, "pinBlock");
        if (bytes.length != 8) {
            throw new IllegalArgumentException("un PIN block ISO 9564 formato 0 tiene 8 bytes");
        }
        return new EncryptedPinBlock(bytes.clone());
    }

    public static EncryptedPinBlock ofHex(String hex) {
        return of(HexFormat.of().parseHex(hex));
    }

    public byte[] bytes() {
        return bytes.clone();
    }

    public String toHex() {
        return HexFormat.of().withUpperCase().formatHex(bytes);
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof EncryptedPinBlock p && Arrays.equals(p.bytes, bytes);
    }

    @Override
    public int hashCode() {
        return Arrays.hashCode(bytes);
    }

    @Override
    public String toString() {
        return "EncryptedPinBlock[****]";
    }
}
