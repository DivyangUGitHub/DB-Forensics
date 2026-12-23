package io.dbforensics;

import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * First-pass review of SQL that the AI copilot suggests. DBForensics never executes suggested SQL: a person reads it, records a
 * decision, and runs it (or not) with their own access. This check only refuses suggestions that are plainly not read-only
 * diagnostics, so a reviewer is not asked to approve them. It is deliberately strict and errs towards rejecting; passing it does
 * not make a statement safe to run, it makes it worth a human look.
 */
public final class SqlReview {
    public record Verdict(boolean proposed, String reason) {}

    static final int MAX_LENGTH = 4000;
    private static final Set<String> FIRST_WORDS = Set.of("select", "with", "explain", "show", "table", "values");
    private static final Pattern FIRST_WORD = Pattern.compile("^[(\\s]*([A-Za-z]+)");
    private static final Pattern WRITE_OR_ADMIN = Pattern.compile("\\b(insert|update|delete|merge|upsert|drop|alter|create|truncate|grant|revoke|"
        + "copy|call|do|vacuum|analyze|analyse|reindex|cluster|lock|set|reset|refresh|comment|security|listen|notify|unlisten|prepare|"
        + "execute|deallocate|discard|load|import|into|checkpoint)\\b",
        Pattern.CASE_INSENSITIVE);
    private static final Pattern DANGEROUS_FUNCTION = Pattern.compile("\\b(pg_terminate_backend|pg_cancel_backend|pg_reload_conf|"
        + "pg_rotate_logfile|pg_read_\\w*|pg_ls_\\w*|pg_stat_file|pg_file_\\w*|lo_\\w+|dblink\\w*|set_config|pg_sleep\\w*|"
        + "pg_advisory\\w*|pg_try_advisory\\w*|pg_promote|pg_switch_wal|pg_create_\\w+|pg_drop_\\w+|pg_replication_\\w+|"
        + "pg_logical_\\w+|nextval|setval|pg_notify|query_to_xml\\w*|query_to_json\\w*|xpath\\w*|pg_import_system_collations|"
        + "pg_log_backend_memory_contexts|pg_wal_replay_\\w+)\\s*\\(", Pattern.CASE_INSENSITIVE);

    private SqlReview() {}

    public static Verdict review(String sql) {
        if (sql == null || sql.isBlank()) return reject("empty");
        if (sql.length() > MAX_LENGTH) return reject("longer than " + MAX_LENGTH + " characters");
        for (int i = 0; i < sql.length(); i++) {
            char c = sql.charAt(i);
            if (c > 126 || (c < 32 && c != '\n' && c != '\t' && c != '\r'))
                return reject("contains non-ASCII or control characters, which can make a statement read differently from what it does");
        }
        String body = sql.strip();
        if (body.endsWith(";")) body = body.substring(0, body.length() - 1).strip();
        // Literal and quoted-identifier contents are data; check the statement's structure without them.
        String noStrings = body.replaceAll("'(?:[^']|'')*'", "''").replaceAll("\"(?:[^\"]|\"\")*\"", "\"x\"");
        if (noStrings.contains("$")) return reject("dollar quoting or positional parameters are not accepted in a suggestion");
        if (noStrings.contains("/*") || noStrings.contains("--"))
            return reject("comments are not accepted: they can hide part of a statement from a reviewer");
        if (noStrings.contains(";")) return reject("more than one statement");
        if (noStrings.chars().filter(ch -> ch == '\'').count() % 2 != 0) return reject("unbalanced quotes");
        Matcher m = FIRST_WORD.matcher(noStrings);
        if (!m.find() || !FIRST_WORDS.contains(m.group(1).toLowerCase(Locale.ROOT)))
            return reject("only SELECT, WITH, EXPLAIN (without ANALYZE), SHOW, TABLE and VALUES are proposed");
        Matcher w = WRITE_OR_ADMIN.matcher(noStrings);
        if (w.find()) return reject("contains '" + w.group(1).toUpperCase(Locale.ROOT) + "', which can change data, settings or "
            + "sessions (EXPLAIN ANALYZE executes the statement)");
        Matcher f = DANGEROUS_FUNCTION.matcher(noStrings);
        if (f.find()) return reject("calls " + f.group(1) + "(), which can affect sessions, files or server state");
        return new Verdict(true, "read-only shape; review before running it yourself");
    }

    private static Verdict reject(String why) { return new Verdict(false, why); }
}
