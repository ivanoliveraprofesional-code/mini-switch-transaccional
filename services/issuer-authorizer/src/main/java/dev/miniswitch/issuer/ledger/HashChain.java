package dev.miniswitch.issuer.ledger;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;

/**
 * Cadena de hash del ledger (ADR 0004, teorema 6 en formal/Switch/HashChain.lean).
 *
 * <pre>entry_hash = SHA-256( bytes(prev_hash) || UTF-8(canonical(seq, journal)) )</pre>
 *
 * La serializacion canonica es versionada ("v1") y no depende de Jackson ni del orden de mapas.
 */
public final class HashChain {

    public static final String GENESIS = "0".repeat(64);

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

    private static String escape(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("\\", "\\\\").replace("|", "\\|").replace(";", "\\;").replace(":", "\\:");
    }
}
