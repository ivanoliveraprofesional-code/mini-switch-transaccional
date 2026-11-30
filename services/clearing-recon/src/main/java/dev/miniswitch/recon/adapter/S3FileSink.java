package dev.miniswitch.recon.adapter;

import dev.miniswitch.recon.domain.Ports;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.BucketVersioningStatus;
import software.amazon.awssdk.services.s3.model.ChecksumAlgorithm;
import software.amazon.awssdk.services.s3.model.ObjectLockEnabled;
import software.amazon.awssdk.services.s3.model.ObjectLockRetentionMode;

import java.nio.charset.StandardCharsets;

/**
 * Archivo de clearing en S3 con Object Lock (M6, ADR 0035). La retencion la pone el default del bucket (COMPLIANCE:
 * nadie, ni la cuenta raiz, borra ni pisa una version antes de que venza). Re-correr un dia escribe una version nueva;
 * la anterior queda retenida. Checksum SHA-256 calculado por el SDK y verificado por S3 al recibir.
 *
 * <p>Falla cerrado: si el bucket no tiene versionado y Object Lock COMPLIANCE por defecto, el servicio no arranca
 * ({@link #verify()}): escribir el archivo en un bucket borrable seria perder la garantia sin enterarse.
 */
public final class S3FileSink implements Ports.FileSink {

    public static final String PREFIX = "clearing/";

    private final S3Client s3;
    private final String bucket;

    public S3FileSink(S3Client s3, String bucket) {
        if (bucket == null || bucket.isBlank()) {
            throw new IllegalArgumentException("falta el bucket del archivo de clearing");
        }
        this.s3 = s3;
        this.bucket = bucket;
    }

    /** Lanza si el bucket no garantiza la inmutabilidad; devuelve los dias de retencion por defecto. */
    public int verify() {
        var versioning = s3.getBucketVersioning(r -> r.bucket(bucket));
        if (versioning.status() != BucketVersioningStatus.ENABLED) {
            throw new IllegalStateException("el bucket " + bucket + " no tiene versionado");
        }
        var lock = s3.getObjectLockConfiguration(r -> r.bucket(bucket)).objectLockConfiguration();
        if (lock == null || lock.objectLockEnabled() != ObjectLockEnabled.ENABLED || lock.rule() == null
                || lock.rule().defaultRetention() == null
                || lock.rule().defaultRetention().mode() != ObjectLockRetentionMode.COMPLIANCE) {
            throw new IllegalStateException("el bucket " + bucket + " no tiene Object Lock COMPLIANCE por defecto");
        }
        var retention = lock.rule().defaultRetention();
        return retention.days() != null ? retention.days() : retention.years() * 365;
    }

    @Override
    public void write(String name, String content) {
        if (!name.matches("[A-Za-z0-9._-]+")) {
            throw new IllegalArgumentException("nombre de archivo invalido");
        }
        s3.putObject(r -> r.bucket(bucket).key(PREFIX + name).contentType("text/csv; charset=utf-8")
                        .checksumAlgorithm(ChecksumAlgorithm.SHA256),
                RequestBody.fromString(content, StandardCharsets.UTF_8));
    }
}
