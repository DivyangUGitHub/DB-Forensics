package io.dbforensics;

import java.util.UUID;
import java.util.concurrent.Callable;

/**
 * Which organisation's rows the current thread may see in the metadata database. Every connection taken from the pool is
 * stamped with it ({@link ScopedDataSource}), and PostgreSQL row-level security (V8 migration) filters tenant tables on it.
 * This is a second line of defence: queries still filter by organisation themselves, but a forgotten filter now returns
 * nothing instead of another tenant's data.
 *
 * <ul>
 *   <li>unset: no tenant rows at all (the default for any thread that did not ask for more)</li>
 *   <li>an organisation id: that organisation's rows</li>
 *   <li>{@link #SYSTEM}: all organisations, for scheduled jobs and the security log, which choose the organisation themselves</li>
 *   <li>{@link #MIGRATION}: Flyway, connected as the schema owner</li>
 * </ul>
 */
final class DbScope {
    static final String NONE = "";
    static final String SYSTEM = "*";
    static final String MIGRATION = "migration";

    private static final ThreadLocal<String> CURRENT = new ThreadLocal<>();

    private DbScope() {}

    static String current() {
        String s = CURRENT.get();
        return s == null ? NONE : s;
    }

    static void set(UUID org) { CURRENT.set(org == null ? NONE : org.toString()); }

    static void clear() { CURRENT.remove(); }

    static <T> T call(String scope, Callable<T> work) {
        String prev = CURRENT.get();
        CURRENT.set(scope);
        try {
            return work.call();
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        } finally {
            if (prev == null) CURRENT.remove(); else CURRENT.set(prev);
        }
    }

    static void run(String scope, Runnable work) { call(scope, () -> { work.run(); return null; }); }

    static <T> T asOrg(UUID org, Callable<T> work) { return call(org.toString(), work); }

    static void asOrg(UUID org, Runnable work) { run(org.toString(), work); }

    static <T> T asSystem(Callable<T> work) { return call(SYSTEM, work); }

    static void asSystem(Runnable work) { run(SYSTEM, work); }
}
