package io.dbforensics;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Research experiment for docs/research.md. Not part of the normal build: Surefire only picks up *Test classes, so this runs
 * only when named, e.g. {@code mvn test -Dtest=ReconstructionExperiment}.
 *
 * <p>Question: how completely and how accurately can periodic snapshots (the production {@link Collector#collect}) reconstruct
 * lock-blocking episodes, as the snapshot interval changes, and what does collection cost the monitored database?
 * Ground truth comes from a generated workload whose blocking episodes are created and timed by this class. Raw results go to
 * target/experiment/.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ReconstructionExperiment {
    static final long[] INTERVALS_MS = {100, 250, 500, 1000, 2000, 5000};
    static final long[] OVERHEAD_INTERVALS_MS = {0, 5000, 1000, 250, 100}; // 0 = no collector
    static final int SEEDS = Integer.getInteger("experiment.seeds", 3);
    static final int EPISODES = Integer.getInteger("experiment.episodes", 150);
    static final int OVERHEAD_REPS = Integer.getInteger("experiment.reps", 3);
    static final int PGBENCH_SECONDS = Integer.getInteger("experiment.pgbenchSeconds", 30);
    static final int IN_FLIGHT = 8;              // concurrent episodes
    static final double MEAN_GAP_MS = 250;       // Poisson arrivals
    static final double MIN_HOLD_MS = 20, MAX_HOLD_MS = 5000; // log-uniform lock hold time
    static final Path OUT = Path.of("target", "experiment");

    // log_lock_waits is the baseline: PostgreSQL's own record of lock waits, written once a wait exceeds deadlock_timeout.
    final PostgreSQLContainer pg = new PostgreSQLContainer("postgres:18").withCommand("postgres",
        "-c", "log_lock_waits=on", "-c", "deadlock_timeout=1s", "-c", "max_connections=200",
        "-c", "log_line_prefix=%m [%p] ");

    record Episode(int seed, int idx, int waiters, double holdMs, int blockerPid, List<Integer> waiterPids,
                   double start, double end, double acquired, double release) {
        double blockedMs() { return end - start; }
    }
    record Edge(int blocked, int blocker, double waitSeconds) {}
    record Snap(long intervalMs, double t0, double t1, List<Edge> edges) {}
    record LogWait(double at, int waiter, List<Integer> holders, double afterMs) {}

    @BeforeAll
    void start() throws Exception {
        pg.start();
        Files.createDirectories(OUT);
        try (Connection c = admin(); var st = c.createStatement()) {
            st.execute("create table exp_rows (id int primary key, v int not null default 0)");
            st.execute("insert into exp_rows (id) select g from generate_series(0, 99999) g");
            // The collector runs with the same privileges a production deployment grants: pg_monitor, nothing more.
            st.execute("create role collector login password 'collector' in role pg_monitor");
        }
    }

    @AfterAll
    void stop() { pg.stop(); }

    Connection admin() throws SQLException { return DriverManager.getConnection(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword()); }
    Connection collectorConn() throws SQLException { return DriverManager.getConnection(pg.getJdbcUrl(), "collector", "collector"); }

    static double now() {
        Instant i = Instant.now();
        return i.getEpochSecond() * 1000.0 + i.getNano() / 1e6;
    }

    static void sleepUntil(double t) throws InterruptedException {
        double d = t - now();
        if (d > 0) Thread.sleep((long) d, (int) ((d % 1) * 1e6));
    }

    static int pid(Connection c) throws SQLException {
        try (var st = c.createStatement(); var rs = st.executeQuery("select pg_backend_pid()")) { rs.next(); return rs.getInt(1); }
    }

    // ---------------------------------------------------------------- reconstruction accuracy

    @Test
    void reconstruction() throws Exception {
        List<Episode> episodes = new ArrayList<>();
        List<Snap> snaps = new ArrayList<>();
        for (int seed = 1; seed <= SEEDS; seed++) {
            var r = runWorkload(seed);
            episodes.addAll(r.episodes);
            snaps.addAll(r.snaps);
        }
        Thread.sleep(1000); // let the server flush its log
        List<LogWait> logs = parseLockWaitLog(pg.getLogs());
        var report = analyse(episodes, snaps, logs);
        Files.writeString(OUT.resolve("reconstruction-summary.md"), report);
        writeEpisodes(episodes);
        writeSnaps(snaps);
        System.out.println(report);
        assertTrue(episodes.size() == SEEDS * EPISODES);
    }

    record Run(List<Episode> episodes, List<Snap> snaps) {}

    Run runWorkload(int seed) throws Exception {
        Random rnd = new Random(seed);
        var snaps = new ConcurrentLinkedQueue<Snap>();
        var stop = new AtomicBoolean(false);
        var episodes = new ConcurrentLinkedQueue<Episode>();
        int rowBase = seed * 1000;
        try (ExecutorService pool = Executors.newCachedThreadPool()) {
            List<Future<?>> samplers = new ArrayList<>();
            for (long iv : INTERVALS_MS) {
                long phase = (long) (rnd.nextDouble() * iv);
                samplers.add(pool.submit(() -> { sample(iv, phase, stop, snaps); return null; }));
            }
            Thread.sleep(500);
            Semaphore slots = new Semaphore(IN_FLIGHT);
            List<Future<?>> running = new ArrayList<>();
            for (int i = 0; i < EPISODES; i++) {
                double hold = Math.exp(Math.log(MIN_HOLD_MS) + rnd.nextDouble() * (Math.log(MAX_HOLD_MS) - Math.log(MIN_HOLD_MS)));
                int waiters = 1 + rnd.nextInt(3);
                double gap = -Math.log(1 - rnd.nextDouble()) * MEAN_GAP_MS;
                Thread.sleep((long) gap);
                slots.acquire();
                int idx = i;
                running.add(pool.submit(() -> {
                    try { episodes.add(episode(pool, seed, idx, rowBase + idx, waiters, hold)); }
                    finally { slots.release(); }
                    return null;
                }));
            }
            for (var f : running) f.get();
            Thread.sleep(500);
            stop.set(true);
            for (var f : samplers) f.get();
        }
        var eps = new ArrayList<>(episodes);
        eps.sort((a, b) -> Integer.compare(a.idx(), b.idx()));
        return new Run(eps, new ArrayList<>(snaps));
    }

    Episode episode(ExecutorService pool, int seed, int idx, int row, int k, double holdMs) throws Exception {
        List<Connection> ws = new ArrayList<>();
        try (Connection b = admin()) {
            for (int i = 0; i < k; i++) ws.add(admin());
            int bp = pid(b);
            List<Integer> wp = new ArrayList<>();
            for (Connection w : ws) wp.add(pid(w));
            b.setAutoCommit(false);
            try (var ps = b.prepareStatement("update exp_rows set v = v + 1 where id = ?")) { ps.setInt(1, row); ps.executeUpdate(); }
            double acquired = now();
            List<Future<double[]>> fs = new ArrayList<>();
            for (int i = 0; i < k; i++) {
                if (i > 0) Thread.sleep(20); // queue the waiters in a known order
                Connection w = ws.get(i);
                fs.add(pool.submit(() -> {
                    double s = now();
                    try (var ps = w.prepareStatement("update exp_rows set v = v + 1 where id = ?")) { ps.setInt(1, row); ps.executeUpdate(); }
                    return new double[] {s, now()};
                }));
            }
            sleepUntil(acquired + holdMs);
            b.commit();
            double released = now();
            double start = Double.MAX_VALUE, end = 0;
            for (var f : fs) { double[] t = f.get(); start = Math.min(start, t[0]); end = Math.max(end, t[1]); }
            return new Episode(seed, idx, k, holdMs, bp, wp, start, end, acquired, released);
        } finally {
            for (Connection w : ws) w.close();
        }
    }

    void sample(long intervalMs, long phaseMs, AtomicBoolean stop, ConcurrentLinkedQueue<Snap> out) throws Exception {
        try (Connection c = collectorConn()) {
            double next = now() + phaseMs;
            while (!stop.get()) {
                sleepUntil(next);
                double t0 = now();
                Map<String, Object> m = Collector.collect(c);
                double t1 = now();
                out.add(new Snap(intervalMs, t0, t1, edges(m)));
                next += intervalMs;
                while (next < now()) next += intervalMs; // a slow snapshot skips ticks instead of bunching up
            }
        }
    }

    @SuppressWarnings("unchecked")
    static List<Edge> edges(Map<String, Object> snapshot) {
        List<Edge> out = new ArrayList<>();
        for (var row : (List<Map<String, Object>>) snapshot.get("blocking")) {
            out.add(new Edge(((Number) row.get("blocked_pid")).intValue(), ((Number) row.get("blocking_pid")).intValue(),
                ((Number) row.get("wait_seconds")).doubleValue()));
        }
        return out;
    }

    // "2026-12-23 10:11:12.345 UTC [123] LOG:  process 123 still waiting for ShareLock on transaction 9 after 1000.087 ms"
    static final Pattern WAIT = Pattern.compile(
        "^(\\d{4}-\\d\\d-\\d\\d \\d\\d:\\d\\d:\\d\\d\\.\\d{3}) \\S+ \\[(\\d+)\\] LOG:  process (\\d+) still waiting for .* after ([\\d.]+) ms");
    static final Pattern HOLDERS = Pattern.compile("^\\S+ \\S+ \\S+ \\[(\\d+)\\] DETAIL:  Process(?:es)? holding the lock: ([\\d, ]+)\\.");
    static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS");

    static List<LogWait> parseLockWaitLog(String log) {
        List<LogWait> out = new ArrayList<>();
        String[] lines = log.split("\\R");
        for (int i = 0; i < lines.length; i++) {
            Matcher w = WAIT.matcher(lines[i]);
            if (!w.find()) continue;
            String pidTag = w.group(2);
            List<Integer> holders = new ArrayList<>();
            for (int j = i + 1; j < Math.min(lines.length, i + 6); j++) {
                Matcher h = HOLDERS.matcher(lines[j]);
                if (h.find() && h.group(1).equals(pidTag)) {
                    for (String p : h.group(2).split(",\\s*")) holders.add(Integer.parseInt(p.trim()));
                    break;
                }
            }
            double at = LocalDateTime.parse(w.group(1), TS).toInstant(ZoneOffset.UTC).toEpochMilli();
            out.add(new LogWait(at, Integer.parseInt(w.group(3)), holders, Double.parseDouble(w.group(4))));
        }
        return out;
    }

    // ---------------------------------------------------------------- analysis

    static final double[][] BUCKETS = {{0, 100}, {100, 500}, {500, 1000}, {1000, 2000}, {2000, Double.MAX_VALUE}};

    record Outcome(boolean detected, Double startErrFirstSeen, Double startErrWaitSeconds, Boolean rootOk) {}

    static String analyse(List<Episode> eps, List<Snap> snaps, List<LogWait> logs) {
        Map<Integer, Episode> byPid = new HashMap<>();
        for (Episode e : eps) {
            byPid.put(e.blockerPid(), e);
            for (int p : e.waiterPids()) byPid.put(p, e);
        }
        var sb = new StringBuilder();
        sb.append("Episodes: ").append(eps.size()).append(" (").append(SEEDS).append(" seeds x ").append(EPISODES).append(")\n\n");
        sb.append("| Method | Detected | Recall | Predicted min(1,B/interval) | Root correct | Start error, first-seen: median / p95 abs (ms) "
            + "| Start error, wait_seconds: median / p95 abs (ms) | Unmatched edges | Snapshots | Snapshot time p50 / p95 / max (ms) |\n");
        sb.append("|---|---|---|---|---|---|---|---|---|---|\n");
        Map<String, Map<Episode, Outcome>> all = new LinkedHashMap<>();
        for (long iv : INTERVALS_MS) {
            List<Snap> mine = snaps.stream().filter(s -> s.intervalMs() == iv).toList();
            Map<Episode, List<Snap>> seen = new HashMap<>();
            int unmatched = 0;
            for (Snap s : mine) {
                Set<Episode> in = new HashSet<>();
                for (Edge ed : s.edges()) {
                    Episode a = byPid.get(ed.blocked()), b = byPid.get(ed.blocker());
                    if (a != null && a == b) in.add(a); else unmatched++;
                }
                for (Episode e : in) seen.computeIfAbsent(e, x -> new ArrayList<>()).add(s);
            }
            Map<Episode, Outcome> res = new LinkedHashMap<>();
            for (Episode e : eps) {
                List<Snap> ss = seen.get(e);
                if (ss == null) { res.put(e, new Outcome(false, null, null, null)); continue; }
                Snap first = ss.stream().min((x, y) -> Double.compare(x.t0(), y.t0())).orElseThrow();
                double maxWait = first.edges().stream().filter(ed -> byPid.get(ed.blocked()) == e)
                    .mapToDouble(Edge::waitSeconds).max().orElseThrow();
                Boolean root = null;
                for (Snap s : ss) {
                    if (s.t1() >= e.release()) continue; // after the blocker commits, a waiter legitimately becomes the head
                    var g = WaitGraph.analyze(s.edges().stream().filter(ed -> byPid.get(ed.blocked()) == e && byPid.get(ed.blocker()) == e)
                        .map(ed -> new WaitGraph.Edge(ed.blocked(), ed.blocker())).toList());
                    boolean ok = g.roots().size() == 1 && g.roots().get(0).pid() == e.blockerPid() && g.cycles().isEmpty();
                    root = (root == null ? ok : root && ok);
                }
                res.put(e, new Outcome(true, first.t0() - e.start(), first.t0() - maxWait * 1000 - e.start(), root));
            }
            all.put(iv + " ms snapshots", res);
            double predicted = eps.stream().mapToDouble(e -> Math.min(1, e.blockedMs() / iv)).average().orElse(0);
            List<Double> durs = mine.stream().map(s -> s.t1() - s.t0()).sorted().toList();
            sb.append(row(iv + " ms snapshots", res, String.format("%.3f", predicted), unmatched, mine.size(),
                String.format("%.1f / %.1f / %.1f", pct(durs, 50), pct(durs, 95), durs.isEmpty() ? 0 : durs.get(durs.size() - 1))));
        }
        // Baseline: log_lock_waits (one line per wait that outlasts deadlock_timeout = 1 s).
        Map<Episode, List<LogWait>> logged = new HashMap<>();
        int unmatched = 0;
        for (LogWait l : logs) {
            Episode a = byPid.get(l.waiter());
            boolean ok = a != null && l.holders().stream().anyMatch(h -> byPid.get(h) == a);
            if (ok) logged.computeIfAbsent(a, x -> new ArrayList<>()).add(l); else unmatched++;
        }
        Map<Episode, Outcome> base = new LinkedHashMap<>();
        for (Episode e : eps) {
            List<LogWait> ls = logged.get(e);
            if (ls == null) { base.put(e, new Outcome(false, null, null, null)); continue; }
            LogWait first = ls.stream().min((x, y) -> Double.compare(x.at() - x.afterMs(), y.at() - y.afterMs())).orElseThrow();
            Boolean root = ls.stream().filter(l -> l.waiter() == e.waiterPids().get(0)).findFirst()
                .map(l -> l.holders().equals(List.of(e.blockerPid()))).orElse(null);
            base.put(e, new Outcome(true, first.at() - e.start(), first.at() - first.afterMs() - e.start(), root));
        }
        all.put("log_lock_waits (baseline)", base);
        double predictedLog = eps.stream().filter(e -> e.blockedMs() > 1000).count() / (double) eps.size();
        sb.append(row("log_lock_waits (baseline)", base, String.format("%.3f (share with B > 1 s)", predictedLog), unmatched,
            logs.size(), "n/a (log lines)"));

        sb.append("\nRecall by true blocked duration B:\n\n| Method |");
        for (double[] bk : BUCKETS) sb.append(bucketName(bk)).append(" |");
        sb.append("\n|---|");
        for (int i = 0; i < BUCKETS.length; i++) sb.append("---|");
        sb.append('\n');
        for (var en : all.entrySet()) {
            sb.append("| ").append(en.getKey()).append(" |");
            for (double[] bk : BUCKETS) {
                long n = 0, d = 0;
                for (var o : en.getValue().entrySet()) {
                    double bms = o.getKey().blockedMs();
                    if (bms >= bk[0] && bms < bk[1]) { n++; if (o.getValue().detected()) d++; }
                }
                sb.append(String.format(" %d/%d (%.0f%%) |", d, n, n == 0 ? 0 : 100.0 * d / n));
            }
            sb.append('\n');
        }
        List<Double> blocked = eps.stream().map(Episode::blockedMs).sorted().toList();
        List<Double> overrun = eps.stream().map(e -> e.release() - e.acquired() - e.holdMs()).sorted().toList();
        sb.append(String.format("%nHarness check, actual minus planned lock hold: median %.1f ms, p95 %.1f ms, max %.1f ms.",
            pct(overrun, 50), pct(overrun, 95), overrun.get(overrun.size() - 1)));
        sb.append(String.format("%nTrue blocked duration B: p5 %.0f ms, median %.0f ms, p95 %.0f ms.%n",
            pct(blocked, 5), pct(blocked, 50), pct(blocked, 95)));
        return sb.toString();
    }

    static String row(String name, Map<Episode, Outcome> res, String predicted, int unmatched, int count, String timing) {
        long n = res.size(), d = res.values().stream().filter(Outcome::detected).count();
        long rootChecked = res.values().stream().filter(o -> o.rootOk() != null).count();
        long rootOk = res.values().stream().filter(o -> Boolean.TRUE.equals(o.rootOk())).count();
        List<Double> a = res.values().stream().filter(Outcome::detected).map(Outcome::startErrFirstSeen).sorted().toList();
        List<Double> b = res.values().stream().filter(Outcome::detected).map(Outcome::startErrWaitSeconds).sorted().toList();
        return String.format("| %s | %d/%d | %.3f | %s | %d/%d | %.0f / %.0f | %.0f / %.0f | %d | %d | %s |%n", name, d, n, d / (double) n,
            predicted, rootOk, rootChecked, pct(a, 50), pct(abs(a), 95), pct(b, 50), pct(abs(b), 95), unmatched, count, timing);
    }

    static List<Double> abs(List<Double> xs) { return xs.stream().map(Math::abs).sorted().toList(); }

    static double pct(List<Double> sorted, double p) {
        if (sorted.isEmpty()) return Double.NaN;
        int i = (int) Math.ceil(p / 100 * sorted.size()) - 1;
        return sorted.get(Math.max(0, Math.min(sorted.size() - 1, i)));
    }

    static String bucketName(double[] b) {
        return b[1] == Double.MAX_VALUE ? " B >= " + (long) b[0] + " ms" : " " + (long) b[0] + "-" + (long) b[1] + " ms";
    }

    void writeEpisodes(List<Episode> eps) throws IOException {
        var sb = new StringBuilder("seed,episode,waiters,hold_ms,actual_hold_ms,blocked_ms,blocker_pid,waiter_pids\n");
        for (Episode e : eps) sb.append(String.format("%d,%d,%d,%.1f,%.1f,%.1f,%d,%s%n", e.seed(), e.idx(), e.waiters(), e.holdMs(),
            e.release() - e.acquired(), e.blockedMs(), e.blockerPid(), String.join(" ", e.waiterPids().stream().map(String::valueOf).toList())));
        Files.writeString(OUT.resolve("episodes.csv"), sb);
    }

    void writeSnaps(List<Snap> snaps) throws IOException {
        var sb = new StringBuilder("interval_ms,t0_epoch_ms,duration_ms,edges\n");
        for (Snap s : snaps) sb.append(String.format("%d,%.3f,%.3f,%s%n", s.intervalMs(), s.t0(), s.t1() - s.t0(),
            String.join(" ", s.edges().stream().map(e -> e.blocked() + ">" + e.blocker()).toList())));
        Files.writeString(OUT.resolve("snapshots.csv"), sb);
    }

    // ---------------------------------------------------------------- overhead on the monitored database

    static final Pattern TPS = Pattern.compile("tps = ([\\d.]+) \\(without initial connection time\\)");
    static final Pattern LAT = Pattern.compile("latency average = ([\\d.]+) ms");

    @Test
    void overhead() throws Exception {
        var init = pg.execInContainer("pgbench", "-i", "-s", "10", "-q", "-U", pg.getUsername(), pg.getDatabaseName());
        assertTrue(init.getExitCode() == 0, init.getStderr());
        var csv = new StringBuilder("rep,interval_ms,tps,latency_avg_ms,snapshots,snapshot_p50_ms,snapshot_p95_ms\n");
        Map<Long, List<double[]>> results = new LinkedHashMap<>();
        Random order = new Random(42);
        // Warm-up run, discarded: the first run after initialisation is slower while caches fill.
        var warm = pg.execInContainer("pgbench", "-n", "-c", "8", "-j", "4", "-T", String.valueOf(PGBENCH_SECONDS),
            "-U", pg.getUsername(), pg.getDatabaseName());
        assertTrue(warm.getExitCode() == 0, warm.getStderr());
        for (int rep = 1; rep <= OVERHEAD_REPS; rep++) {
            List<Long> configs = new ArrayList<>();
            for (long iv : OVERHEAD_INTERVALS_MS) configs.add(iv);
            Collections.shuffle(configs, order); // interleave so drift over time does not favour one setting
            for (long iv : configs) {
                var snaps = new ConcurrentLinkedQueue<Snap>();
                var stop = new AtomicBoolean(false);
                try (ExecutorService pool = Executors.newCachedThreadPool()) {
                    Future<?> sampler = iv == 0 ? null : pool.submit(() -> { sample(iv, 0, stop, snaps); return null; });
                    var r = pg.execInContainer("pgbench", "-n", "-c", "8", "-j", "4", "-T", String.valueOf(PGBENCH_SECONDS),
                        "-U", pg.getUsername(), pg.getDatabaseName());
                    stop.set(true);
                    if (sampler != null) sampler.get();
                    assertTrue(r.getExitCode() == 0, r.getStderr());
                    Matcher t = TPS.matcher(r.getStdout()), l = LAT.matcher(r.getStdout());
                    assertTrue(t.find() && l.find(), r.getStdout());
                    List<Double> durs = snaps.stream().map(s -> s.t1() - s.t0()).sorted().toList();
                    double tps = Double.parseDouble(t.group(1)), lat = Double.parseDouble(l.group(1));
                    results.computeIfAbsent(iv, x -> new ArrayList<>()).add(new double[] {tps, lat});
                    csv.append(String.format("%d,%d,%.2f,%.3f,%d,%.2f,%.2f%n", rep, iv, tps, lat, durs.size(), pct(durs, 50), pct(durs, 95)));
                }
            }
        }
        Files.writeString(OUT.resolve("overhead.csv"), csv);
        double baseTps = mean(results.get(0L), 0);
        var sb = new StringBuilder("| Collector | TPS mean (sd) | vs no collector | Latency avg mean (sd), ms |\n|---|---|---|---|\n");
        for (long iv : OVERHEAD_INTERVALS_MS) {
            List<double[]> xs = results.get(iv);
            sb.append(String.format("| %s | %.0f (%.0f) | %+.1f%% | %.2f (%.2f) |%n", iv == 0 ? "off" : "every " + iv + " ms",
                mean(xs, 0), sd(xs, 0), 100 * (mean(xs, 0) / baseTps - 1), mean(xs, 1), sd(xs, 1)));
        }
        Files.writeString(OUT.resolve("overhead-summary.md"), sb);
        System.out.println(sb);
    }

    static double mean(List<double[]> xs, int i) { return xs.stream().mapToDouble(x -> x[i]).average().orElse(Double.NaN); }

    static double sd(List<double[]> xs, int i) {
        double m = mean(xs, i);
        return Math.sqrt(xs.stream().mapToDouble(x -> (x[i] - m) * (x[i] - m)).sum() / Math.max(1, xs.size() - 1));
    }
}
