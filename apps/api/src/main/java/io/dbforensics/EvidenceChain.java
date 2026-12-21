package io.dbforensics;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Collection;
import java.util.Map;
import java.util.TreeSet;

/**
 * Canonical JSON plus the hash chain. A record's hash covers the previous hash, so changing, removing or reordering any
 * earlier record breaks every later hash. This detects accidental or naive tampering only: someone who can rewrite the
 * whole table can recompute the chain. Signed checkpoints (a later phase) are needed for stronger tamper evidence.
 */
public final class EvidenceChain {
    public static final String GENESIS = "0".repeat(64);

    /** Already-serialised JSON that is written as is. */
    public record RawJson(String json) {}

    private EvidenceChain() {}

    public static String canonicalJson(Object o) {
        StringBuilder sb = new StringBuilder();
        write(sb, o);
        return sb.toString();
    }

    private static void write(StringBuilder sb, Object o) {
        if (o == null) {
            sb.append("null");
        } else if (o instanceof RawJson r) {
            sb.append(r.json());
        } else if (o instanceof Record r) {
            // A record is written as an object of its components (in canonical key order, like a map).
            var m = new java.util.LinkedHashMap<String, Object>();
            for (var c : r.getClass().getRecordComponents()) {
                try {
                    m.put(c.getName(), c.getAccessor().invoke(r));
                } catch (ReflectiveOperationException e) {
                    throw new IllegalStateException("cannot read record component " + c.getName(), e);
                }
            }
            write(sb, m);
        } else if (o instanceof Map<?, ?> m) {
            var keys = new TreeSet<String>();
            for (Object k : m.keySet()) keys.add(String.valueOf(k));
            sb.append('{');
            boolean first = true;
            for (String k : keys) {
                if (!first) sb.append(',');
                first = false;
                str(sb, k);
                sb.append(':');
                write(sb, m.get(k));
            }
            sb.append('}');
        } else if (o instanceof Collection<?> c) {
            sb.append('[');
            boolean first = true;
            for (Object e : c) {
                if (!first) sb.append(',');
                first = false;
                write(sb, e);
            }
            sb.append(']');
        } else if (o instanceof Boolean b) {
            sb.append(b);
        } else if (o instanceof BigDecimal d) {
            sb.append(d.toPlainString());
        } else if (o instanceof Number n) {
            if ((n instanceof Double d && !Double.isFinite(d)) || (n instanceof Float f && !Float.isFinite(f)))
                throw new IllegalArgumentException("non-finite number");
            sb.append(n);
        } else {
            str(sb, String.valueOf(o));
        }
    }

    private static void str(StringBuilder sb, String s) {
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            switch (ch) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (ch < 0x20) sb.append(String.format("\\u%04x", (int) ch));
                    else sb.append(ch);
                }
            }
        }
        sb.append('"');
    }

    public static String sha256Hex(String s) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(64);
            for (byte b : d) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public static String recordHash(String prevHash, String instanceId, long seq, String eventType,
                                    String observedAtIso, int schemaVersion, String payloadSha256) {
        return sha256Hex(String.join("\n", prevHash, instanceId, Long.toString(seq), eventType,
            observedAtIso, Integer.toString(schemaVersion), payloadSha256));
    }
}
