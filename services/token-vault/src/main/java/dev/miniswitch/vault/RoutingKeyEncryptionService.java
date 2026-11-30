package dev.miniswitch.vault;

import java.util.List;

/**
 * Migracion de KEK (M6): lo nuevo se envuelve con la primaria; un registro viejo se desenvuelve con la KEK que lo
 * envolvio ({@code kek_id}). Sin la KEK de un registro, falla (no se adivina).
 */
public final class RoutingKeyEncryptionService implements KeyEncryptionService {

    private final KeyEncryptionService primary;
    private final List<KeyEncryptionService> all;

    public RoutingKeyEncryptionService(KeyEncryptionService primary, List<KeyEncryptionService> legacy) {
        this.primary = primary;
        this.all = java.util.stream.Stream.concat(java.util.stream.Stream.of(primary), legacy.stream()).toList();
    }

    @Override
    public String keyId() {
        return primary.keyId();
    }

    @Override
    public boolean handles(String keyId) {
        return all.stream().anyMatch(k -> k.handles(keyId));
    }

    @Override
    public byte[] wrap(byte[] dek) {
        return primary.wrap(dek);
    }

    @Override
    public byte[] unwrap(String keyId, byte[] wrapped) {
        return all.stream().filter(k -> k.handles(keyId)).findFirst()
                .orElseThrow(() -> new IllegalStateException("KEK desconocida: " + keyId))
                .unwrap(keyId, wrapped);
    }
}
