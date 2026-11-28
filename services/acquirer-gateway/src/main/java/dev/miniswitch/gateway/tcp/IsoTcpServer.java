package dev.miniswitch.gateway.tcp;

import dev.miniswitch.gateway.processing.MessageProcessor;
import dev.miniswitch.gateway.terminal.TerminalGuard;
import dev.miniswitch.iso8583.FrameCodec;
import dev.miniswitch.tls.IdentityVerifier;
import dev.miniswitch.tls.PeerIdentity;
import dev.miniswitch.tls.TlsMaterial;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.net.ssl.SSLException;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.security.cert.X509Certificate;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;

/**
 * Servidor TCP ISO 8583: un virtual thread por conexion persistente, framing de 2 bytes.
 * Backpressure: limite global de conexiones (las que exceden se cierran de inmediato) y timeout de
 * inactividad. Los mensajes de una conexion se procesan en orden (la terminal espera la respuesta).
 *
 * <p>mTLS (ADR 0018): TLS 1.3 con certificado de cliente obligatorio de la CA de <b>terminales</b> (un certificado de
 * servicio no sirve). La identidad {@code terminal/<id>} de la conexion viaja con cada frame y el procesador descarta
 * los mensajes cuyo campo 41 no es esa terminal. Sin material TLS escucha en texto plano (solo desarrollo).
 */
public final class IsoTcpServer implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(IsoTcpServer.class);

    /**
     * Lo que el servidor hace con cada frame recibido (en produccion, {@link MessageProcessor#process}).
     * {@code connection} es la terminal autenticada por mTLS, o {@code null} sin TLS.
     */
    @FunctionalInterface
    public interface FrameHandler {
        Optional<byte[]> process(byte[] frame, PeerIdentity connection);
    }

    private final FrameHandler processor;
    private final FrameCodec frames;
    private final Semaphore connections;
    private final int idleTimeoutMillis;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final TlsMaterial tls;
    private final IdentityVerifier verifier;
    private final TerminalGuard guard;
    /** Conexiones abiertas por terminal (ADR 0030): para D1 y para cortarlas al entrar en cuarentena o revocarse. */
    private final Map<String, Set<Connection>> open = new ConcurrentHashMap<>();
    private ServerSocket server;

    /** Una conexion autenticada: su socket, la IP de origen y la hoja del certificado (para el CRL). */
    private record Connection(Socket socket, String ip, X509Certificate leaf) {
    }

    public IsoTcpServer(MessageProcessor processor, FrameCodec frames, int maxConnections, int idleTimeoutMillis,
                        TlsMaterial tls) {
        this((FrameHandler) processor::process, frames, maxConnections, idleTimeoutMillis, tls, null);
    }

    /** Produccion: con la guardia de terminales (cuarentena y D1, ADR 0030). */
    public IsoTcpServer(MessageProcessor processor, FrameCodec frames, int maxConnections, int idleTimeoutMillis,
                        TlsMaterial tls, TerminalGuard guard) {
        this((FrameHandler) processor::process, frames, maxConnections, idleTimeoutMillis, tls, guard);
    }

    /** Sin TLS: solo tests y desarrollo. */
    public IsoTcpServer(FrameHandler processor, FrameCodec frames, int maxConnections, int idleTimeoutMillis) {
        this(processor, frames, maxConnections, idleTimeoutMillis, null);
    }

    public IsoTcpServer(FrameHandler processor, FrameCodec frames, int maxConnections, int idleTimeoutMillis,
                        TlsMaterial tls) {
        this(processor, frames, maxConnections, idleTimeoutMillis, tls, null);
    }

    public IsoTcpServer(FrameHandler processor, FrameCodec frames, int maxConnections, int idleTimeoutMillis,
                        TlsMaterial tls, TerminalGuard guard) {
        this.guard = guard;
        if (guard != null) {
            // Cuarentena (de esta instancia o de otra, via terminal.status): se cortan sus conexiones en el acto.
            guard.board().onChange(e -> {
                if (!e.status().admits()) {
                    closeAll(e.terminalId(), "estado " + e.status());
                }
            });
        }
        if (tls != null) {
            // CRL recargado: se cortan las conexiones abiertas de los certificados recien revocados.
            tls.revocation().ifPresent(crl -> crl.onChange(c -> open.forEach((id, conns) -> conns.forEach(conn -> {
                if (conn.leaf() != null && c.isRevoked(conn.leaf())) {
                    log.warn("certificado de {} revocado: se corta su conexion", id);
                    closeQuietly(conn.socket());
                }
            }))));
        }
        this.tls = tls;
        this.verifier = tls == null ? null : tls.verifier();
        this.processor = processor;
        this.frames = frames;
        this.connections = new Semaphore(maxConnections);
        this.idleTimeoutMillis = idleTimeoutMillis;
    }

    public int start(String host, int port) throws IOException {
        if (tls != null) {
            SSLServerSocket ssl = (SSLServerSocket) tls.sslContext(TlsMaterial.Trust.TERMINALS)
                    .getServerSocketFactory().createServerSocket();
            ssl.setNeedClientAuth(true);
            ssl.setEnabledProtocols(new String[] {TlsMaterial.PROTOCOL});
            server = ssl;
        } else {
            server = new ServerSocket(); // nosemgrep: java.lang.security.audit.crypto.unencrypted-socket.unencrypted-socket -- solo sin material TLS (desarrollo, ADR 0018)
        }
        server.setReuseAddress(true);
        server.bind(new InetSocketAddress(host, port), 128);
        executor.submit(this::acceptLoop);
        log.info("gateway ISO 8583 escuchando en {}:{} ({})", host, server.getLocalPort(),
                tls != null ? "mTLS de terminales" : "TEXTO PLANO");
        return server.getLocalPort();
    }

    private void acceptLoop() {
        while (!server.isClosed()) {
            try {
                Socket socket = server.accept();
                if (!connections.tryAcquire()) {
                    log.warn("limite de conexiones alcanzado: se rechaza {}", socket.getRemoteSocketAddress());
                    socket.close();
                    continue;
                }
                executor.submit(() -> {
                    try {
                        handle(socket);
                    } finally {
                        connections.release();
                    }
                });
            } catch (IOException e) {
                if (!server.isClosed()) {
                    log.error("error aceptando conexion", e);
                }
            }
        }
    }

    private void handle(Socket socket) {
        try (socket) {
            socket.setSoTimeout(idleTimeoutMillis);
            socket.setTcpNoDelay(true);
            PeerIdentity connection = null;
            Connection registered = null;
            if (socket instanceof SSLSocket ssl) {
                ssl.startHandshake(); // con el timeout de inactividad ya puesto: un handshake colgado no retiene el hilo
                java.security.cert.Certificate[] chain = ssl.getSession().getPeerCertificates();
                connection = verifier.identify(chain)
                        .filter(p -> p.kind() == PeerIdentity.Kind.TERMINAL).orElse(null);
                if (connection == null) {
                    log.warn("conexion TLS sin identidad de terminal valida desde {}: se cierra",
                            socket.getRemoteSocketAddress());
                    return;
                }
                registered = register(connection.name(), socket, (X509Certificate) chain[0]);
                if (registered == null) {
                    return;
                }
            }
            try {
                serve(socket, connection, registered);
            } finally {
                if (registered != null) {
                    unregister(connection.name(), registered);
                }
            }
        } catch (SocketTimeoutException e) {
            log.info("conexion inactiva cerrada: {}", socket.getRemoteSocketAddress());
        } catch (FrameCodec.FrameTooLargeException e) {
            log.warn("frame invalido de {}: se cierra la conexion", socket.getRemoteSocketAddress());
        } catch (SSLException e) {
            log.warn("handshake TLS rechazado desde {} ({})", socket.getRemoteSocketAddress(), e.getClass().getSimpleName());
        } catch (SocketException e) {
            log.debug("conexion cerrada por el peer");
        } catch (IOException e) {
            log.warn("error de E/S en conexion: {}", e.getMessage());
        } catch (RuntimeException | Error e) {
            // executor.submit guarda la excepcion en un Future que nadie lee: sin este catch el error desaparece sin
            // dejar rastro. Los mensajes de excepcion del switch nunca llevan PAN/PIN/claves (convencion del proyecto)
            // y el encoder de logs enmascara igual. La terminal ve el corte como timeout y reversa.
            // Tambien Error (p. ej. NoClassDefFoundError en un JRE recortado): si no, la conexion muere en silencio.
            log.error("error inesperado procesando un mensaje de {}: se cierra la conexion",
                    socket.getRemoteSocketAddress(), e);
            if (e instanceof VirtualMachineError vme) {
                throw vme;
            }
        }
    }

    /** El bucle de mensajes de una conexion ya autenticada (y admitida). */
    private void serve(Socket socket, PeerIdentity connection, Connection registered)
            throws IOException, FrameCodec.FrameTooLargeException {
        InputStream in = new BufferedInputStream(socket.getInputStream());
        OutputStream out = new BufferedOutputStream(socket.getOutputStream());
        while (true) {
            byte[] frame = frames.read(in);
            if (frame == null) {
                return;
            }
            if (connection != null && !stillAdmitted(connection, registered)) {
                return; // cuarentena o revocacion con la conexion abierta: se corta sin procesar
            }
            Optional<byte[]> response = processor.process(frame, connection);
            if (response.isPresent()) {
                frames.write(out, response.get());
            }
        }
    }

    private boolean stillAdmitted(PeerIdentity connection, Connection registered) {
        if (guard != null && !guard.admits(connection.name())) {
            log.warn("terminal {} en cuarentena: se corta la conexion sin procesar el mensaje", connection.name());
            return false;
        }
        if (tls != null && registered.leaf() != null
                && tls.revocation().map(c -> c.isRevoked(registered.leaf())).orElse(false)) {
            log.warn("certificado de {} revocado: se corta la conexion", connection.name());
            return false;
        }
        return true;
    }

    /**
     * Registra la conexion de una terminal ya autenticada. {@code null} si no puede operar (cuarentena) o si el
     * detector la puso en cuarentena por D1 al abrirla. Una conexion anterior desde la MISMA IP se reemplaza (caida de
     * red, socket medio abierto): no es D1.
     */
    private Connection register(String terminalId, Socket socket, X509Certificate leaf) {
        if (guard != null && !guard.admits(terminalId)) {
            log.warn("terminal {} en cuarentena: conexion cerrada antes de leer mensajes", terminalId);
            return null;
        }
        String ip = socket.getInetAddress() == null ? "?" : socket.getInetAddress().getHostAddress();
        Connection conn = new Connection(socket, ip, leaf);
        Set<Connection> conns = open.computeIfAbsent(terminalId, k -> ConcurrentHashMap.newKeySet());
        Set<String> otherIps = new java.util.HashSet<>();
        for (Connection c : conns) {
            if (c.ip().equals(ip)) {
                log.info("terminal {} reconecta desde la misma IP: se reemplaza la conexion anterior", terminalId);
                closeQuietly(c.socket());
                conns.remove(c);
            } else {
                otherIps.add(c.ip());
            }
        }
        conns.add(conn);
        if (guard != null) {
            guard.connection(terminalId, ip, otherIps);
            if (!guard.admits(terminalId)) {
                return null; // D1: el tablero ya corto todas las conexiones de la terminal
            }
        }
        return conn;
    }

    private void unregister(String terminalId, Connection conn) {
        open.computeIfPresent(terminalId, (k, conns) -> {
            conns.remove(conn);
            return conns.isEmpty() ? null : conns;
        });
    }

    private void closeAll(String terminalId, String why) {
        Set<Connection> conns = open.getOrDefault(terminalId, Set.of());
        if (!conns.isEmpty()) {
            log.warn("terminal {} ({}): se cortan {} conexiones abiertas", terminalId, why, conns.size());
        }
        conns.forEach(c -> closeQuietly(c.socket()));
    }

    private static void closeQuietly(Socket s) {
        try {
            s.close();
        } catch (IOException e) {
            log.debug("cierre de conexion: {}", e.getClass().getSimpleName());
        }
    }

    /** Conexiones abiertas de una terminal (tests y diagnostico). */
    public int openConnections(String terminalId) {
        return open.getOrDefault(terminalId, Set.of()).size();
    }

    @Override
    public void close() throws IOException {
        if (server != null) {
            server.close();
        }
        executor.shutdownNow();
    }
}
