package dev.miniswitch.aws;

import software.amazon.awssdk.services.s3.S3Client;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;

/**
 * CRL de las CA privadas de ACM Private CA (M6, ADR 0035): la CA los publica en DER en {@code crl/<id de la CA>.crl}
 * del bucket de su configuracion de revocacion. Devuelve los de todas las CA en PEM, concatenados: el archivo que
 * {@code switch-tls} relee sin reiniciar ({@code SWITCH_TLS_CRL}).
 */
public final class CrlFetcher {

    private final S3Client s3;
    private final String bucket;
    private final List<String> caArns;

    public CrlFetcher(S3Client s3, String bucket, List<String> caArns) {
        if (bucket == null || bucket.isBlank() || caArns == null || caArns.isEmpty()) {
            throw new IllegalArgumentException("faltan el bucket del CRL o las CA");
        }
        this.s3 = s3;
        this.bucket = bucket;
        this.caArns = List.copyOf(caArns);
    }

    /** {@code crl/<id>.crl}: el id es la ultima parte del ARN de la CA. */
    static String key(String caArn) {
        String id = caArn.substring(caArn.lastIndexOf('/') + 1);
        if (id.isBlank() || !id.matches("[A-Za-z0-9-]+")) {
            throw new IllegalArgumentException("ARN de CA invalido: " + caArn);
        }
        return "crl/" + id + ".crl";
    }

    public String pem() {
        StringBuilder out = new StringBuilder();
        for (String arn : caArns) {
            byte[] der = s3.getObjectAsBytes(r -> r.bucket(bucket).key(key(arn))).asByteArray();
            out.append("-----BEGIN X509 CRL-----\n")
                    .append(Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII)).encodeToString(der))
                    .append("\n-----END X509 CRL-----\n");
        }
        return out.toString();
    }
}
