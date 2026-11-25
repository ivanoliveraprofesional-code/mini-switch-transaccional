package dev.miniswitch.gateway.tcp;

import dev.miniswitch.gateway.processing.MessageProcessor;
import dev.miniswitch.iso8583.FrameCodec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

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
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;

/**
 * Servidor TCP ISO 8583: un virtual thread por conexion persistente, framing de 2 bytes.
 * Backpressure: limite global de conexiones (las que exceden se cierran de inmediato) y timeout de
 * inactividad. Los mensajes de una conexion se procesan en orden (la terminal espera la respuesta).
 * PENDIENTE (ADR 0018): mTLS con certificado por terminal y chequeo CN == campo 41.
 */
public final class IsoTcpServer implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(IsoTcpServer.class);

    private final MessageProcessor processor;
    private final FrameCodec frames;
    private final Semaphore connections;
    private final int idleTimeoutMillis;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private ServerSocket server;

    public IsoTcpServer(MessageProcessor processor, FrameCodec frames, int maxConnections, int idleTimeoutMillis) {
        this.processor = processor;
        this.frames = frames;
        this.connections = new Semaphore(maxConnections);
        this.idleTimeoutMillis = idleTimeoutMillis;
    }

    public int start(String host, int port) throws IOException {
        server = new ServerSocket();
        server.setReuseAddress(true);
        server.bind(new InetSocketAddress(host, port), 128);
        executor.submit(this::acceptLoop);
        log.info("gateway ISO 8583 escuchando en {}:{}", host, server.getLocalPort());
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
            InputStream in = new BufferedInputStream(socket.getInputStream());
            OutputStream out = new BufferedOutputStream(socket.getOutputStream());
            while (true) {
                byte[] frame = frames.read(in);
                if (frame == null) {
                    return;
                }
                Optional<byte[]> response = processor.process(frame);
                if (response.isPresent()) {
                    frames.write(out, response.get());
                }
            }
        } catch (SocketTimeoutException e) {
            log.info("conexion inactiva cerrada: {}", socket.getRemoteSocketAddress());
        } catch (FrameCodec.FrameTooLargeException e) {
            log.warn("frame invalido de {}: se cierra la conexion", socket.getRemoteSocketAddress());
        } catch (SocketException e) {
            log.debug("conexion cerrada por el peer");
        } catch (IOException e) {
            log.warn("error de E/S en conexion: {}", e.getMessage());
        }
    }

    @Override
    public void close() throws IOException {
        if (server != null) {
            server.close();
        }
        executor.shutdownNow();
    }
}
