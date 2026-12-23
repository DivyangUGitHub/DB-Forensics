package io.dbforensics;

/**
 * Cleans text that came from a monitored database, a user or a model before it is shown to a model or a person. It removes
 * characters that change how text looks without being visible (bidirectional overrides, zero-width and tag characters, other
 * format and control characters) and bounds the length.
 *
 * This is hygiene, not a defence on its own: a prompt injection written in plain words survives it. What stops an injection is
 * that the model cannot do anything harmful whatever it is persuaded to try (see {@link Copilot}).
 */
public final class UntrustedText {
    private UntrustedText() {}

    public static String clean(String s, int maxChars) {
        if (s == null) return null;
        StringBuilder out = new StringBuilder(Math.min(s.length(), maxChars));
        int removed = 0;
        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);
            i += Character.charCount(cp);
            if (!visible(cp)) { removed++; continue; }
            if (out.length() >= maxChars) {
                out.append(" [truncated]");
                break;
            }
            out.appendCodePoint(cp);
        }
        return out.toString();
    }

    static boolean visible(int cp) {
        if (cp == '\n' || cp == '\t') return true;
        int t = Character.getType(cp);
        return t != Character.CONTROL && t != Character.FORMAT && t != Character.PRIVATE_USE && t != Character.SURROGATE
            && t != Character.UNASSIGNED;
    }
}
