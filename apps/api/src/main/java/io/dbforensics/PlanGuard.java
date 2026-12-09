package io.dbforensics;

import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Gate in front of EXPLAIN. The text never comes from an API caller: it is the normalised statement that the monitored server
 * itself recorded in pg_stat_statements, so it is still treated as untrusted. One statement only, and only kinds EXPLAIN can plan.
 */
public final class PlanGuard {
    private static final Set<String> ALLOWED = Set.of("select", "with", "values", "table", "insert", "update", "delete", "merge");
    private static final Pattern FIRST_WORD = Pattern.compile("^[(\\s]*([A-Za-z]+)");
    private static final int MAX_LENGTH = 10_000;

    private PlanGuard() {}

    public static String check(String text) {
        if (text == null || text.isBlank()) throw new IllegalArgumentException("no statement text is available for this query");
        if (text.equals("<insufficient privilege>"))
            throw new IllegalArgumentException("the monitoring role cannot read query text (it needs pg_monitor or pg_read_all_stats)");
        if (text.length() > MAX_LENGTH) throw new IllegalArgumentException("statement text is too long to plan");
        if (text.indexOf(';') >= 0 || text.indexOf('\0') >= 0)
            throw new IllegalArgumentException("the statement contains a semicolon and is not planned");
        Matcher m = FIRST_WORD.matcher(stripLeadingComments(text));
        if (!m.find() || !ALLOWED.contains(m.group(1).toLowerCase(Locale.ROOT)))
            throw new IllegalArgumentException("only SELECT, INSERT, UPDATE, DELETE, MERGE, WITH, VALUES and TABLE statements can be planned");
        return text.strip();
    }

    static String stripLeadingComments(String s) {
        while (true) {
            s = s.stripLeading();
            if (s.startsWith("/*")) {
                int end = s.indexOf("*/");
                if (end < 0) return "";
                s = s.substring(end + 2);
            } else if (s.startsWith("--")) {
                int nl = s.indexOf('\n');
                if (nl < 0) return "";
                s = s.substring(nl + 1);
            } else {
                return s;
            }
        }
    }
}
