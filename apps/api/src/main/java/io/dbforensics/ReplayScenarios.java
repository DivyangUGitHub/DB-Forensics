
package io.dbforensics;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Fixed scenarios that rebuild the SHAPE of an incident (who blocks whom, a deadlock, an index that disappears) on synthetic
 * data in a throwaway database. All SQL here is written by this application; nothing from an incident or a caller is executed.
 * The result of a run is a signature of its structure, so two runs can be compared without comparing timings.
 */
final class ReplayScenarios {
    interface Db { Connection open() throws SQLException; }

    record Run(String signature, Map<String, Object> detail) {}

    private static final long WAIT_MS = 15_000;

    private ReplayScenarios() {}

    static String lockSignature(WaitGraph.Analysis a) {
        if (a.roots().isEmpty()) return "roots=0;blocked=0;chain=0;cycles=" + a.cycles().size();
        var r = a.roots().get(0);
        return "roots=" + a.roots().size() + ";blocked=" + r.blockedTotal() + ";chain=" + r.longestChain().size()
            + ";cycles=" + a.cycles().size();
    }

    /** Session 1 holds row 1; session k takes row k, then waits for row k-1. depth sessions in a line. */
    static Run lockChain(Db db, int depth, long seed) throws Exception {
        int mult = (int) Math.floorMod(seed, 97L) + 1; // the seed shapes the synthetic values, never the lock topology
        try (Connection admin = db.open()) {
            exec(admin, "create table chain(id int primary key, v int)");
            exec(admin, "insert into chain select g, (g * " + mult + ") % 1000 from generate_series(1, " + depth + ") g");
            List<Connection> conns = new ArrayList<>();
            List<Thread> threads = new ArrayList<>();
            try {
                Connection holder = db.open();
                conns.add(holder);
                holder.setAutoCommit(false);
                exec(holder, "update chain set v = v + 1 where id = 1");
                for (int k = 2; k <= depth; k++) {
                    Connection c = db.open();
                    conns.add(c);
                    c.setAutoCommit(false);
                    int own = k, prev = k - 1;
                    Thread t = new Thread(() -> {
                        try (Statement st = c.createStatement()) {
                            st.execute("update chain set v = v + 1 where id = " + own);
                            st.execute("update chain set v = v + 1 where id = " + prev);
                        } catch (SQLException ignored) {
                            // ends when the session above lets go, or when the replay is cleaned up
                        }
                    }, "replay-chain-" + k);
                    t.setDaemon(true);
                    t.start();
                    threads.add(t);
                    awaitWaiters(admin, k - 1);
                }
                List<WaitGraph.Edge> edges = edges(Collector.collect(admin));
                var analysis = WaitGraph.analyze(edges);
                var detail = new LinkedHashMap<String, Object>();
                detail.put("depth", depth);
                detail.put("edges", edges.size());
                detail.put("roots", analysis.roots());
                detail.put("cycles", analysis.cycles());
                return new Run(lockSignature(analysis), detail);
            } finally {
                release(conns, threads);
            }
        }
    }

    /** Two sessions take rows in opposite order; PostgreSQL must abort exactly one of them. */
    static Run deadlock(Db db, long seed) throws Exception {
        try (Connection admin = db.open()) {
            exec(admin, "create table dl(id int primary key, v int)");
            exec(admin, "insert into dl values (1, " + (seed % 100) + "), (2, " + (seed % 100) + ")");
            long before = deadlockCounter(admin);
            String[] state = new String[2];
            try (Connection a = db.open(); Connection b = db.open()) {
                a.setAutoCommit(false);
                b.setAutoCommit(false);
                exec(a, "update dl set v = v + 1 where id = 1");
                exec(b, "update dl set v = v + 1 where id = 2");
                Thread ta = new Thread(() -> state[0] = tryUpdate(a, 2), "replay-deadlock-a");
                Thread tb = new Thread(() -> state[1] = tryUpdate(b, 1), "replay-deadlock-b");
                ta.setDaemon(true);
                tb.setDaemon(true);
                ta.start();
                awaitWaiters(admin, 1);
                tb.start();
                ta.join(WAIT_MS);
                tb.join(WAIT_MS);
                a.rollback();
                b.rollback();
            }
            long after = before;
            long deadline = System.currentTimeMillis() + 5_000;
            while (after <= before && System.currentTimeMillis() < deadline) { // statistics reach other sessions a moment later
                exec(admin, "select pg_stat_clear_snapshot()");
                after = deadlockCounter(admin);
                if (after <= before) Thread.sleep(200);
            }
            int victims = 0;
            for (String s : state) if ("40P01".equals(s)) victims++;
            var detail = new LinkedHashMap<String, Object>();
            detail.put("victims", victims);
            detail.put("sqlStates", java.util.Arrays.asList(state));
            detail.put("counterDelta", after - before);
            return new Run("victims=" + victims + ";deadlockDetected=" + (victims == 1), detail);
        }
    }

    /** The same query before and after its index disappears: the plan should change from index-based to a sequential scan. */
    static Run slowQuery(Db db, long seed) throws Exception {
        int mult = (int) Math.floorMod(seed, 97L) + 1;
        String query = "select count(*), sum(amount) from orders_replay where customer = 42";
        try (Connection c = db.open()) {
            exec(c, "create table orders_replay(id int primary key, customer int, amount int)");
            exec(c, "insert into orders_replay select g, (g * " + mult + ") % 1000, g from generate_series(1, 200000) g");
            exec(c, "create index orders_replay_customer on orders_replay(customer)");
            exec(c, "analyze orders_replay");
            String planBefore = firstValue(c, "explain (format json) " + query);
            double msBefore = meanMs(c, query, 30);
            exec(c, "drop index orders_replay_customer");
            exec(c, "analyze orders_replay");
            String planAfter = firstValue(c, "explain (format json) " + query);
            double msAfter = meanMs(c, query, 30);
            String before = scanKind(planBefore), after = scanKind(planAfter);
            var detail = new LinkedHashMap<String, Object>();
            detail.put("planBefore", before);
            detail.put("planAfter", after);
            detail.put("meanMsBefore", msBefore);   // timings vary between runs and machines; only the plan kinds are compared
            detail.put("meanMsAfter", msAfter);
            return new Run("before=" + before + ";after=" + after, detail);
        }
    }

    static String scanKind(String planJson) {
        return planJson != null && planJson.contains("Seq Scan") ? "Seq Scan" : "index-based";
    }

    private static List<WaitGraph.Edge> edges(Map<String, Object> snapshot) {
        List<WaitGraph.Edge> out = new ArrayList<>();
        if (snapshot.get("blocking") instanceof List<?> rows) {
            for (Object o : rows) {
                if (o instanceof Map<?, ?> m) {
                    out.add(new WaitGraph.Edge(((Number) m.get("blocked_pid")).intValue(), ((Number) m.get("blocking_pid")).intValue()));
                }
            }
        }
        return out;
    }

    private static void awaitWaiters(Connection admin, int expected) throws SQLException, InterruptedException {
        long deadline = System.currentTimeMillis() + WAIT_MS;
        while (System.currentTimeMillis() < deadline) {
            try (Statement st = admin.createStatement();
                 ResultSet rs = st.executeQuery("select count(*) from pg_stat_activity "
                     + "where datname = current_database() and wait_event_type = 'Lock'")) {
                rs.next();
                if (rs.getInt(1) >= expected) return;
            }
            Thread.sleep(100);
        }
        throw new IllegalStateException("the scenario did not reach the expected waiting state");
    }

    /** Let go from the top so each waiter can finish before its own connection is rolled back. */
    private static void release(List<Connection> conns, List<Thread> threads) {
        for (int i = 0; i < conns.size(); i++) {
            try { conns.get(i).rollback(); } catch (SQLException ignored) { /* closing next */ }
            if (i < threads.size()) {
                try { threads.get(i).join(WAIT_MS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
        }
        for (Connection c : conns) {
            try { c.close(); } catch (SQLException ignored) { /* already gone */ }
        }
    }

    private static String tryUpdate(Connection c, int id) {
        try (Statement st = c.createStatement()) {
            st.execute("update dl set v = v + 1 where id = " + id);
            return null;
        } catch (SQLException e) {
            return e.getSQLState();
        }
    }

    private static long deadlockCounter(Connection c) throws SQLException {
        return Long.parseLong(firstValue(c, "select deadlocks from pg_stat_database where datname = current_database()"));
    }

    private static String firstValue(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getString(1);
        }
    }

    private static double meanMs(Connection c, String sql, int times) throws SQLException {
        long total = 0;
        for (int i = 0; i < times; i++) {
            long t0 = System.nanoTime();
            try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
                while (rs.next()) { /* drain */ }
            }
            total += System.nanoTime() - t0;
        }
        return total / 1e6 / times;
    }

    private static void exec(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement()) {
            st.execute(sql);
        }
    }
}
