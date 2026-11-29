package dev.miniswitch.issuer.ledger;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;

/**
 * Cadena de hash del ledger (ADR 0004 y 0033, teorema 6 en formal/Switch/HashChain.lean).
 *
 * <pre>v1: entry_hash = SHA-256( bytes(prev_hash) || UTF-8(canonical(seq, journal)) )             cadena global
 * v2: entry_hash = SHA-256( bytes(prev_hash) || UTF-8(canonicalV2(cadena, chain_seq, journal)) ) 16 cadenas</pre>
 *
 * La serializacion canonica es versionada y no depende de Jackson ni del orden de mapas. v1 NO se cambia: los
 * journals existentes siguen verificando con ella; los nuevos van a v2 (ADR 0033).
 */
public final class HashChain {

    public static final String GENESIS = "0".repeat(64);

    /** Cantidad de cadenas v2 (ADR 0033). Cambiarla es un formato nuevo: la cadena de cada journal entra en su hash. */
    public static final int CHAINS = 16;

    private HashChain() {
    }

    public static String canonical(long seq, Journal j) {
        StringBuilder sb = new StringBuilder("v1|")
                .append(seq).append('|')
                .append(j.journalId()).append('|')
                .append(j.kind()).append('|')
                .append(escape(j.reference())).append('|')
                .append(j.businessDate()).append('|')
                .append(j.createdAt()).append('|');
        List<Posting> ps = j.postings();
        for (int i = 0; i < ps.size(); i++) {
            if (i > 0) {
                sb.append(';');
            }
            sb.append(escape(ps.get(i).accountId())).append(':').append(ps.get(i).amount());
        }
        return sb.toString();
    }

    public static String next(String prevHash, long seq, Journal j) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update(HexFormat.of().parseHex(prevHash));
            md.update(canonical(seq, j).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(md.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public static PostedJournal link(String prevHash, long prevSeq, Journal j) {
        long seq = prevSeq + 1;
        return new PostedJournal(j, seq, prevHash, next(prevHash, seq, j));
    }

    /** Serializacion canonica v2 (ADR 0033): la cadena y la posicion en ella, no el seq global. */
    public static String canonicalV2(int chain, long chainSeq, Journal j) {
        return "v2|" + chain + "|" + canonical(chainSeq, j).substring("v1|".length());
    }

    public static String nextV2(String prevHash, int chain, long chainSeq, Journal j) {
        return digest(prevHash, canonicalV2(chain, chainSeq, j));
    }

    /** Encadena {@code j} en la cadena {@code chain} despues de (prevChainSeq, prevHash), con el seq global dado. */
    public static PostedJournal linkV2(String prevHash, int chain, long prevChainSeq, long globalSeq, Journal j) {
        long chainSeq = prevChainSeq + 1;
        return new PostedJournal(j, globalSeq, prevHash, nextV2(prevHash, chain, chainSeq, j), chain, chainSeq);
    }

    /**
     * Cadena de un journal: SHA-256 de su primera cuenta de cliente (todos los journals de una cuenta en la misma
     * cadena) o, si solo tiene cuentas de sistema (captura), de su referencia; los dos primeros bytes modulo 16.
     */
    public static int chainOf(Journal j) {
        String key = j.postings().stream().map(Posting::accountId).filter(a -> !SystemAccounts.isSystem(a))
                .findFirst().orElse(j.reference() == null ? j.journalId().toString() : j.reference());
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8));
            return ((d[0] & 0xff) << 8 | (d[1] & 0xff)) % CHAINS;
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Raiz Merkle (SHA-256 binario) de las cabezas de las cadenas en orden (ADR 0033): va en el archivo de clearing.
     * Un nivel con cantidad impar repite el ultimo nodo.
     */
    public static String merkleRoot(List<String> heads) {
        if (heads.isEmpty()) {
            throw new IllegalArgumentException("sin cabezas");
        }
        List<String> level = heads;
        while (level.size() > 1) {
            List<String> up = new java.util.ArrayList<>();
            for (int i = 0; i < level.size(); i += 2) {
                String l = level.get(i);
                String r = i + 1 < level.size() ? level.get(i + 1) : l;
                up.add(node(l, r));
            }
            level = up;
        }
        return level.getFirst();
    }

    private static String digest(String prevHex, String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update(HexFormat.of().parseHex(prevHex));
            md.update(text.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(md.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String node(String leftHex, String rightHex) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update(HexFormat.of().parseHex(leftHex));
            md.update(HexFormat.of().parseHex(rightHex));
            return HexFormat.of().formatHex(md.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String escape(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("\\", "\\\\").replace("|", "\\|").replace(";", "\\;").replace(":", "\\:");
    }
}
