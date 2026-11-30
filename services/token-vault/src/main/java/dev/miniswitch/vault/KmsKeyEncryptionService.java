package dev.miniswitch.vault;

import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.kms.KmsClient;

import java.util.Map;

/**
 * KEK en KMS (M6, ADR 0035; ADR 0009): cada DEK se envuelve con {@code Encrypt} sobre el alias de la CMK y se
 * desenvuelve con {@code Decrypt}. La KEK nunca sale de KMS. El contexto de cifrado ata el ciphertext a este uso: un
 * DEK envuelto para otra cosa (u otro contexto) no se desenvuelve aca. {@code kek_id} = {@code kms:<alias>}; como el
 * ciphertext de KMS lleva la clave, cualquier {@code kms:} se desenvuelve aunque el alias haya cambiado (rotacion).
 *
 * <p>Sin KMS no hay fallback a una clave local: la operacion falla y no se guarda nada.
 */
public final class KmsKeyEncryptionService implements KeyEncryptionService {

    static final String PREFIX = "kms:";
    static final Map<String, String> CONTEXT = Map.of("purpose", "token-vault-dek");

    private final KmsClient kms;
    private final String alias;

    public KmsKeyEncryptionService(KmsClient kms, String alias) {
        if (alias == null || !alias.startsWith("alias/")) {
            throw new IllegalArgumentException("la KEK de KMS se configura por alias (alias/...)");
        }
        this.kms = kms;
        this.alias = alias;
    }

    @Override
    public String keyId() {
        return PREFIX + alias;
    }

    @Override
    public boolean handles(String keyId) {
        return keyId != null && keyId.startsWith(PREFIX);
    }

    @Override
    public byte[] wrap(byte[] dek) {
        try {
            return kms.encrypt(r -> r.keyId(alias).plaintext(SdkBytes.fromByteArray(dek)).encryptionContext(CONTEXT))
                    .ciphertextBlob().asByteArray();
        } catch (SdkException e) {
            throw new IllegalStateException("KMS no envolvio la clave de datos: " + e.getClass().getSimpleName(), e);
        }
    }

    @Override
    public byte[] unwrap(String keyId, byte[] wrapped) {
        if (!handles(keyId)) {
            throw new IllegalStateException("KEK desconocida: " + keyId);
        }
        try {
            return kms.decrypt(r -> r.ciphertextBlob(SdkBytes.fromByteArray(wrapped)).encryptionContext(CONTEXT))
                    .plaintext().asByteArray();
        } catch (SdkException e) {
            throw new IllegalStateException("KMS no desenvolvio la clave de datos: " + e.getClass().getSimpleName(), e);
        }
    }

    /** Sin efectos: confirma que el alias existe y la CMK esta habilitada (WarmUp del vault). */
    public void check() {
        var meta = kms.describeKey(r -> r.keyId(alias)).keyMetadata();
        if (!Boolean.TRUE.equals(meta.enabled())) {
            throw new IllegalStateException("la CMK de " + alias + " no esta habilitada");
        }
    }
}
