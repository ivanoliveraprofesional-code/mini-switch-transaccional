package dev.miniswitch.aws;

import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import software.amazon.awssdk.core.client.config.ClientOverrideConfiguration;
import software.amazon.awssdk.core.client.config.SdkAdvancedClientOption;
import software.amazon.awssdk.http.SdkHttpClient;
import software.amazon.awssdk.http.TlsTrustManagersProvider;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.s3.S3Client;

import javax.net.ssl.TrustManagerFactory;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.time.Duration;
import java.util.Collection;

/**
 * Clientes AWS del switch (M6, ADR 0035). En AWS alcanza con la region y la cadena de credenciales por defecto (rol
 * de la tarea); contra aws-emulator ademas se fija el endpoint, la CA que firma su certificado (se genera en cada
 * arranque) y se apaga la inyeccion de prefijos de host. Sin Apache ni Netty: el cliente HTTP del JDK.
 *
 * @param region      region (el emulador es una sola: us-east-1)
 * @param endpoint    endpoint explicito, o null para el de AWS
 * @param caBundle    PEM con las CA de confianza para el endpoint, o null para el trust store de la JVM
 * @param credentials credenciales, o null para la cadena por defecto
 */
public record AwsClients(String region, URI endpoint, Path caBundle, AwsCredentialsProvider credentials) {

    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    public AwsClients {
        if (region == null || region.isBlank()) {
            throw new IllegalArgumentException("falta la region AWS");
        }
    }

    /** Desde texto de configuracion: endpoint y CA vacios = los de AWS. */
    public static AwsClients of(String region, String endpoint, String caBundle) {
        return new AwsClients(region, blank(endpoint) ? null : URI.create(endpoint),
                blank(caBundle) ? null : Path.of(caBundle), null);
    }

    public KmsClient kms() {
        var b = KmsClient.builder().region(Region.of(region)).httpClient(http())
                .credentialsProvider(credentialsOrDefault()).overrideConfiguration(override());
        if (endpoint != null) {
            b.endpointOverride(endpoint);
        }
        return b.build();
    }

    /** Path-style con endpoint propio: el emulador no acepta el bucket en el host. */
    public S3Client s3() {
        var b = S3Client.builder().region(Region.of(region)).httpClient(http())
                .credentialsProvider(credentialsOrDefault()).overrideConfiguration(override());
        if (endpoint != null) {
            b.endpointOverride(endpoint).forcePathStyle(true);
        }
        return b.build();
    }

    /**
     * Cualquier otro cliente del SDK con la misma region, endpoint, CA y credenciales (p. ej. ACM Private CA en
     * {@code tools/aws-ops}): {@code clients.configure(AcmPcaClient.builder()).build()}.
     */
    public <B extends software.amazon.awssdk.awscore.client.builder.AwsClientBuilder<B, ?>
            & software.amazon.awssdk.awscore.client.builder.AwsSyncClientBuilder<B, ?>> B configure(B b) {
        b.region(Region.of(region)).httpClient(http()).credentialsProvider(credentialsOrDefault())
                .overrideConfiguration(override());
        if (endpoint != null) {
            b.endpointOverride(endpoint);
        }
        return b;
    }

    SdkHttpClient http() {
        var b = UrlConnectionHttpClient.builder().connectionTimeout(TIMEOUT).socketTimeout(TIMEOUT);
        if (caBundle != null) {
            var managers = trustManagers(caBundle);
            b.tlsTrustManagersProvider(managers);
        }
        return b.build();
    }

    private ClientOverrideConfiguration override() {
        var b = ClientOverrideConfiguration.builder().apiCallTimeout(TIMEOUT.multipliedBy(2));
        if (endpoint != null) {
            b.putAdvancedOption(SdkAdvancedClientOption.DISABLE_HOST_PREFIX_INJECTION, true);
        }
        return b.build();
    }

    private AwsCredentialsProvider credentialsOrDefault() {
        return credentials != null ? credentials : DefaultCredentialsProvider.builder().build();
    }

    static TlsTrustManagersProvider trustManagers(Path pem) {
        try (InputStream in = Files.newInputStream(pem)) {
            Collection<? extends Certificate> certs = CertificateFactory.getInstance("X.509").generateCertificates(in);
            if (certs.isEmpty()) {
                throw new IllegalStateException("el bundle de CA no tiene certificados");
            }
            KeyStore ks = KeyStore.getInstance(KeyStore.getDefaultType());
            ks.load(null, null);
            int i = 0;
            for (Certificate c : certs) {
                ks.setCertificateEntry("ca-" + i++, c);
            }
            TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            tmf.init(ks);
            var managers = tmf.getTrustManagers();
            return () -> managers;
        } catch (IOException | GeneralSecurityException e) {
            throw new IllegalStateException("no se pudo leer el bundle de CA de AWS", e);
        }
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }
}
