package dev.miniswitch.aws;

import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.ResponseBytes;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;

import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** CRL de ACM Private CA desde S3 (M6b, pki-sync): sin red, con un S3 en memoria. */
class CrlFetcherTest {

    private static final String CA_SERVICIOS = "arn:aws:acm-pca:us-east-1:000000000000:certificate-authority/aaaa-1111";
    private static final String CA_TERMINALES = "arn:aws:acm-pca:us-east-1:000000000000:certificate-authority/bbbb-2222";

    /** S3 en memoria: devuelve el objeto de cada clave y anota que se pidio. */
    private static final class S3EnMemoria implements S3Client {
        final Map<String, byte[]> objetos;
        final List<String> pedidos = new ArrayList<>();

        S3EnMemoria(Map<String, byte[]> objetos) {
            this.objetos = objetos;
        }

        @Override
        public ResponseBytes<GetObjectResponse> getObjectAsBytes(GetObjectRequest request) {
            pedidos.add(request.bucket() + "/" + request.key());
            return ResponseBytes.fromByteArray(GetObjectResponse.builder().build(), objetos.get(request.key()));
        }

        @Override
        public String serviceName() {
            return "s3";
        }

        @Override
        public void close() {
            // nada que cerrar
        }
    }

    @Test
    void laClaveEsElIdDeLaCaBajoCrl() {
        assertThat(CrlFetcher.key(CA_SERVICIOS)).isEqualTo("crl/aaaa-1111.crl");
    }

    @Test
    void unArnSinIdValidoSeRechaza() {
        assertThatThrownBy(() -> CrlFetcher.key("arn:aws:acm-pca:us-east-1:0:certificate-authority/"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CrlFetcher.key("arn:aws:acm-pca:us-east-1:0:certificate-authority/a.crl?x"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void sinBucketOSinCaNoSeConstruye() {
        var s3 = new S3EnMemoria(Map.of());
        assertThatThrownBy(() -> new CrlFetcher(s3, " ", List.of(CA_SERVICIOS)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new CrlFetcher(s3, null, List.of(CA_SERVICIOS)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new CrlFetcher(s3, "crl-bucket", List.of()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new CrlFetcher(s3, "crl-bucket", null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void devuelveElCrlDeCadaCaEnPemConcatenado() {
        byte[] servicios = new byte[100];
        byte[] terminales = new byte[3];
        for (int i = 0; i < servicios.length; i++) {
            servicios[i] = (byte) i;
        }
        terminales[0] = 7;
        var s3 = new S3EnMemoria(Map.of("crl/aaaa-1111.crl", servicios, "crl/bbbb-2222.crl", terminales));

        String pem = new CrlFetcher(s3, "crl-bucket", List.of(CA_SERVICIOS, CA_TERMINALES)).pem();

        assertThat(s3.pedidos).containsExactly("crl-bucket/crl/aaaa-1111.crl", "crl-bucket/crl/bbbb-2222.crl");
        var bloques = pem.split("-----END X509 CRL-----\n");
        assertThat(bloques).hasSize(2);
        assertThat(decodificar(bloques[0])).isEqualTo(servicios);
        assertThat(decodificar(bloques[1])).isEqualTo(terminales);
        assertThat(pem.lines().filter(l -> !l.startsWith("-----"))).allMatch(l -> l.length() <= 64);
    }

    private static byte[] decodificar(String bloque) {
        assertThat(bloque).startsWith("-----BEGIN X509 CRL-----\n");
        return Base64.getMimeDecoder().decode(bloque.substring("-----BEGIN X509 CRL-----\n".length()));
    }
}
