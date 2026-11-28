package dev.miniswitch.tls.jdbc;

import dev.miniswitch.tls.TlsMaterial;

import javax.net.ssl.SSLSocketFactory;
import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.file.Path;
import java.util.Properties;

/**
 * Fabrica de sockets TLS para el driver JDBC de Postgres (ADR 0018, etapa 3): el servicio presenta su certificado PEM
 * (el mismo material que usa para el resto del mTLS) y verifica al servidor contra la CA de servicios. Postgres exige
 * certificado de cliente ({@code clientcert=verify-full}) ademas de la contrasena.
 *
 * <p>Uso en la URL: {@code sslmode=verify-full&sslfactory=dev.miniswitch.tls.jdbc.PemSslSocketFactory&
 * sslcert=<cert.pem>&sslkey=<key.pem>&sslrootcert=<ca.pem>}. El driver sigue verificando el nombre del servidor
 * ({@code verify-full}) despues del handshake; esta clase solo aporta las claves y la confianza. El driver le pasa las
 * propiedades de la conexion al constructor.
 */
public final class PemSslSocketFactory extends SSLSocketFactory {

    private final SSLSocketFactory delegate;

    public PemSslSocketFactory(Properties info) {
        String cert = info.getProperty("sslcert");
        String key = info.getProperty("sslkey");
        String ca = info.getProperty("sslrootcert");
        if (cert == null || key == null || ca == null) {
            throw new IllegalArgumentException("Postgres con certificado de cliente: faltan sslcert, sslkey o sslrootcert");
        }
        TlsMaterial m = TlsMaterial.load(Path.of(cert), Path.of(key), Path.of(ca), null);
        this.delegate = m.sslContext(TlsMaterial.Trust.SERVICES).getSocketFactory();
    }

    @Override
    public String[] getDefaultCipherSuites() {
        return delegate.getDefaultCipherSuites();
    }

    @Override
    public String[] getSupportedCipherSuites() {
        return delegate.getSupportedCipherSuites();
    }

    @Override
    public Socket createSocket(Socket s, String host, int port, boolean autoClose) throws IOException {
        return delegate.createSocket(s, host, port, autoClose);
    }

    @Override
    public Socket createSocket(String host, int port) throws IOException {
        return delegate.createSocket(host, port);
    }

    @Override
    public Socket createSocket(String host, int port, InetAddress localHost, int localPort) throws IOException {
        return delegate.createSocket(host, port, localHost, localPort);
    }

    @Override
    public Socket createSocket(InetAddress host, int port) throws IOException {
        return delegate.createSocket(host, port);
    }

    @Override
    public Socket createSocket(InetAddress address, int port, InetAddress localAddress, int localPort) throws IOException {
        return delegate.createSocket(address, port, localAddress, localPort);
    }
}
