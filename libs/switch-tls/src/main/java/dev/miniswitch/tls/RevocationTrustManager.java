package dev.miniswitch.tls;

import javax.net.ssl.SSLEngine;
import javax.net.ssl.X509ExtendedTrustManager;
import java.net.Socket;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;

/**
 * Trust manager que, despues de la validacion normal de la cadena, rechaza el handshake si el certificado del par esta
 * en el CRL (ADR 0018, etapa 3). Extiende {@link X509ExtendedTrustManager} para no perder la verificacion del nombre
 * del servidor que hace el JDK del lado cliente.
 */
final class RevocationTrustManager extends X509ExtendedTrustManager {

    private final X509ExtendedTrustManager delegate;
    private final RevocationList revocation;

    RevocationTrustManager(X509ExtendedTrustManager delegate, RevocationList revocation) {
        this.delegate = delegate;
        this.revocation = revocation;
    }

    private void checkNotRevoked(X509Certificate[] chain) throws CertificateException {
        if (chain != null && chain.length > 0 && revocation.isRevoked(chain[0])) {
            throw new CertificateException("certificado revocado");
        }
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType, Socket socket) throws CertificateException {
        delegate.checkClientTrusted(chain, authType, socket);
        checkNotRevoked(chain);
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket) throws CertificateException {
        delegate.checkServerTrusted(chain, authType, socket);
        checkNotRevoked(chain);
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine) throws CertificateException {
        delegate.checkClientTrusted(chain, authType, engine);
        checkNotRevoked(chain);
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine) throws CertificateException {
        delegate.checkServerTrusted(chain, authType, engine);
        checkNotRevoked(chain);
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
        delegate.checkClientTrusted(chain, authType);
        checkNotRevoked(chain);
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
        delegate.checkServerTrusted(chain, authType);
        checkNotRevoked(chain);
    }

    @Override
    public X509Certificate[] getAcceptedIssuers() {
        return delegate.getAcceptedIssuers();
    }
}
