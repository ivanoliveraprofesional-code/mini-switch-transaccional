package dev.miniswitch.tls.spring;

import dev.miniswitch.tls.IdentityVerifier;
import dev.miniswitch.tls.TlsMaterial;
import org.springframework.http.client.ClientHttpRequestFactory;
import org.springframework.http.client.JdkClientHttpRequestFactory;

import javax.net.ssl.SSLParameters;
import java.net.http.HttpClient;
import java.time.Duration;

/**
 * Estado de mTLS del servicio (ADR 0018). Con TLS habilitado expone el material ya cargado; deshabilitado es el modo
 * inseguro de desarrollo (identidad por header), que solo se activa configurandolo explicitamente.
 */
public final class SwitchTls {

    private final TlsMaterial material;
    private final String identity;

    SwitchTls(TlsMaterial material, String identity) {
        this.material = material;
        this.identity = identity;
    }

    public static SwitchTls enabled(TlsMaterial material, String identity) {
        return new SwitchTls(material, identity);
    }

    public static SwitchTls insecure(String identity) {
        return new SwitchTls(null, identity);
    }

    public boolean enabled() {
        return material != null;
    }

    public TlsMaterial material() {
        if (material == null) {
            throw new IllegalStateException("TLS deshabilitado: no hay material");
        }
        return material;
    }

    /** El material, o {@code null} en modo inseguro (para {@code GrpcTls.channel}). */
    public TlsMaterial materialOrNull() {
        return material;
    }

    public IdentityVerifier verifier() {
        return material().verifier();
    }

    /**
     * Request factory HTTP con el certificado del servicio (TLS 1.3, verificacion de nombre del servidor). Usarla
     * siempre que se reemplace la factory de un {@code RestClient}: si no, se pierde el mTLS del customizer.
     *
     * @param readTimeout {@code null} = sin limite (el default de Spring)
     */
    public ClientHttpRequestFactory httpRequestFactory(Duration connectTimeout, Duration readTimeout) {
        HttpClient.Builder b = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(connectTimeout);
        if (enabled()) {
            SSLParameters params = new SSLParameters();
            params.setProtocols(new String[] {TlsMaterial.PROTOCOL});
            b.sslContext(material.sslContext(TlsMaterial.Trust.SERVICES)).sslParameters(params);
        }
        JdkClientHttpRequestFactory f = new JdkClientHttpRequestFactory(b.build());
        if (readTimeout != null) {
            f.setReadTimeout(readTimeout);
        }
        return f;
    }

    /** Nombre de este servicio ({@code svc/<identity>}). */
    public String identity() {
        return identity;
    }
}
