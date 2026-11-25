package dev.miniswitch.gateway.adapter;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Journal local append-only del SAF de reversos (spec M2): hace durable un reverso desde que el gateway lo acepta
 * hasta que Kafka lo confirma, aunque el gateway se reinicie con Kafka caido.
 *
 * <p>Formato: una linea por evento, {@code P <id> <json>} (pendiente) y {@code A <id>} (almacenado en Kafka). Cada
 * escritura hace {@code fsync} antes de volver. Al arrancar se reconstruyen los pendientes; cuando no queda ninguno
 * el archivo se compacta (se trunca). Una linea final incompleta (corte de energia a mitad de escritura) se ignora:
 * ese reverso nunca fue acusado a la terminal, que lo reintenta.
 *
 * <p>El JSON no contiene PAN ni PIN: solo el token (el reverso ya esta tokenizado).
 */
public final class FileReversalJournal implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(FileReversalJournal.class);

    private final Path file;
    private final FileChannel channel;
    private final Map<String, String> pending = new LinkedHashMap<>();

    public FileReversalJournal(Path dir) {
        try {
            Files.createDirectories(dir);
            this.file = dir.resolve("reversals.saf");
            if (Files.exists(file)) {
                replay();
            }
            this.channel = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                    StandardOpenOption.APPEND);
        } catch (IOException e) {
            throw new UncheckedIOException("no se pudo abrir el journal del SAF", e);
        }
        if (!pending.isEmpty()) {
            log.warn("SAF: {} reversos pendientes recuperados del journal", pending.size());
        }
    }

    private void replay() throws IOException {
        byte[] bytes = Files.readAllBytes(file);
        int end = bytes.length;
        while (end > 0 && bytes[end - 1] != '\n') {
            end--;
        }
        if (end < bytes.length) {
            // Cola sin salto de linea = escritura cortada: se descarta y se trunca, asi la proxima escritura no se
            // pega a una linea rota (ese reverso nunca se acuso a la terminal, que lo reintenta).
            log.warn("SAF: se descarta una escritura incompleta al final del journal ({} bytes)", bytes.length - end);
            try (FileChannel ch = FileChannel.open(file, StandardOpenOption.WRITE)) {
                ch.truncate(end);
                ch.force(true);
            }
        }
        String content = new String(bytes, 0, end, StandardCharsets.UTF_8);
        for (String line : content.split("\n")) {
            if (line.startsWith("P ") && line.indexOf(' ', 2) > 0) {
                int sp = line.indexOf(' ', 2);
                pending.put(line.substring(2, sp), line.substring(sp + 1));
            } else if (line.startsWith("A ")) {
                pending.remove(line.substring(2).trim());
            }
        }
    }

    /** Pendientes recuperados al arrancar, en orden de llegada (id → json). */
    public synchronized List<Map.Entry<String, String>> recovered() {
        return new ArrayList<>(pending.entrySet());
    }

    public synchronized void append(String id, String json) {
        if (json.indexOf('\n') >= 0) {
            throw new IllegalArgumentException("el json del journal no puede tener saltos de linea");
        }
        write("P " + id + " " + json + "\n");
        pending.put(id, json);
    }

    public synchronized void ack(String id) {
        if (pending.remove(id) == null) {
            return;
        }
        write("A " + id + "\n");
        if (pending.isEmpty()) {
            compact();
        }
    }

    public synchronized int size() {
        return pending.size();
    }

    private void write(String line) {
        try {
            ByteBuffer buf = ByteBuffer.wrap(line.getBytes(StandardCharsets.UTF_8));
            while (buf.hasRemaining()) {
                channel.write(buf);
            }
            channel.force(false);
        } catch (IOException e) {
            throw new UncheckedIOException("no se pudo escribir el journal del SAF", e);
        }
    }

    private void compact() {
        try {
            channel.truncate(0);
            channel.force(true);
        } catch (IOException e) {
            log.warn("no se pudo compactar el journal del SAF: {}", e.getMessage());
        }
    }

    @Override
    public synchronized void close() {
        try {
            channel.close();
        } catch (IOException e) {
            log.warn("error cerrando el journal del SAF: {}", e.getMessage());
        }
    }
}
