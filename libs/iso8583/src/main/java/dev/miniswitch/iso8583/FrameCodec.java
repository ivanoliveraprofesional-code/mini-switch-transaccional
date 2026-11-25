package dev.miniswitch.iso8583;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * Framing TCP: prefijo de longitud de 2 bytes big-endian (binario) seguido del mensaje.
 * Un frame mayor que {@code maxLength} se rechaza sin leerlo (proteccion contra agotamiento de memoria).
 */
public final class FrameCodec {

    public static final int DEFAULT_MAX_LENGTH = 4096;

    private final int maxLength;

    public FrameCodec(int maxLength) {
        if (maxLength < 1 || maxLength > 0xFFFF) {
            throw new IllegalArgumentException("maxLength fuera de rango");
        }
        this.maxLength = maxLength;
    }

    public FrameCodec() {
        this(DEFAULT_MAX_LENGTH);
    }

    /** Lee un frame. Devuelve {@code null} si el peer cerro la conexion limpiamente entre frames. */
    public byte[] read(InputStream in) throws IOException, FrameTooLargeException {
        int hi = in.read();
        if (hi < 0) {
            return null;
        }
        int lo = in.read();
        if (lo < 0) {
            throw new EOFException("conexion cerrada en medio del header");
        }
        int len = (hi << 8) | lo;
        if (len == 0 || len > maxLength) {
            throw new FrameTooLargeException(len);
        }
        byte[] payload = in.readNBytes(len);
        if (payload.length != len) {
            throw new EOFException("conexion cerrada en medio del frame");
        }
        return payload;
    }

    public void write(OutputStream out, byte[] payload) throws IOException {
        if (payload.length == 0 || payload.length > maxLength) {
            throw new IllegalArgumentException("largo de frame invalido: " + payload.length);
        }
        byte[] frame = new byte[payload.length + 2];
        frame[0] = (byte) (payload.length >>> 8);
        frame[1] = (byte) payload.length;
        System.arraycopy(payload, 0, frame, 2, payload.length);
        out.write(frame);
        out.flush();
    }

    public static final class FrameTooLargeException extends Exception {
        public FrameTooLargeException(int len) {
            super("largo de frame invalido: " + len);
        }
    }
}
