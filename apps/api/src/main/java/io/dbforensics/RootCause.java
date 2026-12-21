package io.dbforensics;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Deterministic diagnosis of one incident window from stored evidence. No model, no randomness: the same evidence always
 * gives the same findings. A rule reports what the evidence shows; when it goes further than that, the finding says so
 * ({@code basis = "inferred"}) and its confidence is capped. Rules that cannot run on the evidence available say "not evaluated"
 * instead of staying silent, so an absent finding is never mistaken for a clean bill of health.
 */
public final class RootCause {
    public static final String ENGINE = "rules/1";

    // --- input, already read out of stored evidence ---
    public record Session(int pid, String usename, String state, Double xactSeconds) {}
    public record WaitTarget(int pid, String kind, String relation) {}
    public record Snapshot(UUID evidenceId, long seq, Instant observedAt, List<WaitGraph.Edge> edges, Map<Integer, Session> sessions,
                           List<WaitTarget> waits, Long deadlocks, Integer clientBackends, Integer maxConnections,
                           Integer reservedConnections) {}
    public record PlanCapture(UUID evidenceId, Instant capturedAt, String queryId, String shape) {}
    public record Integrity(boolean ok, int records, Long brokenAtSeq, String problem) {}
    public record Input(Instant windowStart, Instant windowEnd, Duration collectInterval, List<Snapshot> snapshots,
                        List<QueryStats.Change> queryChanges, List<UUID> queryEvidence, List<PlanCapture> plans, Integrity integrity) {}

    // --- output ---
    public record Finding(String rule, String title, String confidence, String basis, String statement, List<UUID> evidenceIds,
                          int evidenceOmitted, Instant firstSeen, Instant lastSeen, List<String> alternatives,
                          List<String> recommendations, List<String> limitations) {}
    public record Check(String rule, String outcome, String reason) {}
    public record Coverage(int snapshots, Instant firstObserved, Instant lastObserved, Double maxGapSeconds, long expectedIntervalSeconds) {}
    public record Report(String engine, Instant windowStart, Instant windowEnd, Coverage coverage, Integrity integrity, String summary,
                         List<Finding> findings, List<Check> checks, List<String> limitations) {}

    // Thresholds. Each is a judgement call, kept in one place and named in the finding that uses it.
    public static final double BLOCKER_XACT_SECONDS = 60;   // a blocker open this long is treated as a long transaction
    public static final double LONG_XACT_SECONDS = 300;     // an open transaction this long is reported even if it blocks no one
    public static final double SATURATION = 0.9;            // share of usable connection slots in use
    static final int MAX_EVIDENCE = 50;                     // evidence ids listed per finding

    static final String MATCHED = "matched", NOT_MATCHED = "not matched", NOT_EVALUATED = "not evaluated";

    private static final List<String> ORDER = List.of("DEADLOCK", "LONG_TRANSACTION_BLOCKING", "CONNECTION_SATURATION",
        "LOCK_CONTENTION", "QUERY_REGRESSION", "PLAN_CHANGE", "LONG_TRANSACTION");
    private static final List<String> SNAPSHOT_RULES = List.of("DEADLOCK", "LONG_TRANSACTION_BLOCKING", "CONNECTION_SATURATION",
        "LOCK_CONTENTION", "LONG_TRANSACTION");

    private RootCause() {}

    public static Report diagnose(Input in) {
        List<Snapshot> snaps = new ArrayList<>(in.snapshots());
        snaps.sort(Comparator.comparingLong(Snapshot::seq));
        List<Finding> findings = new ArrayList<>();
        List<Check> checks = new ArrayList<>();
        Coverage coverage = coverage(snaps, in.collectInterval());

        if (snaps.isEmpty()) {
            for (String r : SNAPSHOT_RULES) checks.add(new Check(r, NOT_EVALUATED, "no stored snapshots in this window"));
        } else {
            Blocking b = blocking(snaps);
            deadlock(snaps, b, findings, checks);
            longTransactionBlocking(b, findings, checks);
            saturation(snaps, findings, checks);
            contention(snaps, b, findings, checks);
            longTransaction(snaps, b, findings, checks);
        }
        queryRegression(in, findings, checks);
        planChange(in, findings, checks);

        List<String> limits = new ArrayList<>(List.of(
            "Findings rest only on stored snapshots. Anything that started and ended between two snapshots is not visible.",
            "Sessions are matched by process id; a process id can be reused by a new connection over a long window.",
            "Query text, application names and client addresses are not collected, so a finding names sessions and query ids, not code."));
        if (coverage.maxGapSeconds() != null && coverage.maxGapSeconds() > 2.0 * coverage.expectedIntervalSeconds())
            limits.add("The longest gap between snapshots was " + Math.round(coverage.maxGapSeconds()) + " s, more than twice the "
                + coverage.expectedIntervalSeconds() + " s collection interval: the collector was off or failing for part of the window.");

        if (!in.integrity().ok()) {
            // Evidence that fails verification cannot support a confident conclusion.
            String warn = "The evidence chain failed verification at record #" + in.integrity().brokenAtSeq() + " ("
                + in.integrity().problem() + "). This finding may rest on altered records; its confidence was lowered to low.";
            findings.replaceAll(f -> new Finding(f.rule(), f.title(), "low", f.basis(), f.statement(), f.evidenceIds(), f.evidenceOmitted(),
                f.firstSeen(), f.lastSeen(), f.alternatives(), f.recommendations(), concat(f.limitations(), warn)));
            limits.add(0, "EVIDENCE INTEGRITY FAILED: the chain is broken at record #" + in.integrity().brokenAtSeq()
                + ". Treat every finding as unverified.");
        }

        findings.sort(Comparator.<Finding>comparingInt(f -> ORDER.indexOf(f.rule()))
            .thenComparingInt(f -> confidenceRank(f.confidence())));
        checks.sort(Comparator.comparingInt(c -> ORDER.indexOf(c.rule())));
        return new Report(ENGINE, in.windowStart(), in.windowEnd(), coverage, in.integrity(), summary(findings, snaps.size(), in.integrity()),
            List.copyOf(findings), List.copyOf(checks), List.copyOf(limits));
    }

    // ---------------------------------------------------------------- blocking, shared by several rules

    private record RootSeen(int pid, List<Snapshot> at, int maxBlocked, Double maxXact, Set<String> states, Set<String> users) {}
    private record Blocking(Map<Integer, RootSeen> roots, List<Snapshot> withBlocking, List<Snapshot> withCycle, List<List<Integer>> cycles) {}

    private static Blocking blocking(List<Snapshot> snaps) {
        Map<Integer, RootSeen> roots = new TreeMap<>();
        List<Snapshot> withBlocking = new ArrayList<>(), withCycle = new ArrayList<>();
        Set<List<Integer>> cycles = new LinkedHashSet<>();
        for (Snapshot s : snaps) {
            if (s.edges().isEmpty()) continue;
            withBlocking.add(s);
            var a = WaitGraph.analyze(s.edges());
            if (!a.cycles().isEmpty()) { withCycle.add(s); cycles.addAll(a.cycles()); }
            for (var r : a.roots()) {
                Session sess = s.sessions().get(r.pid());
                RootSeen prev = roots.get(r.pid());
                List<Snapshot> at = prev == null ? new ArrayList<>() : new ArrayList<>(prev.at());
                at.add(s);
                Set<String> states = prev == null ? new LinkedHashSet<>() : new LinkedHashSet<>(prev.states());
                Set<String> users = prev == null ? new LinkedHashSet<>() : new LinkedHashSet<>(prev.users());
                Double xact = prev == null ? null : prev.maxXact();
                if (sess != null) {
                    if (sess.state() != null) states.add(sess.state());
                    if (sess.usename() != null) users.add(sess.usename());
                    if (sess.xactSeconds() != null) xact = xact == null ? sess.xactSeconds() : Math.max(xact, sess.xactSeconds());
                }
                roots.put(r.pid(), new RootSeen(r.pid(), at, Math.max(prev == null ? 0 : prev.maxBlocked(), r.blockedTotal()), xact, states, users));
            }
        }
        return new Blocking(roots, withBlocking, withCycle, List.copyOf(cycles));
    }

    private static boolean isLongBlocker(RootSeen r) { return r.maxXact() != null && r.maxXact() >= BLOCKER_XACT_SECONDS; }

    // ---------------------------------------------------------------- rules

    private static void deadlock(List<Snapshot> snaps, Blocking b, List<Finding> out, List<Check> checks) {
        List<UUID> ev = new ArrayList<>();
        long total = 0;
        Instant first = null, last = null;
        Snapshot prev = null;
        boolean anyCounter = false, reset = false;
        for (Snapshot s : snaps) {
            if (s.deadlocks() == null) continue;
            anyCounter = true;
            if (prev != null) {
                if (s.deadlocks() < prev.deadlocks()) reset = true;
                else if (s.deadlocks() > prev.deadlocks()) {
                    total += s.deadlocks() - prev.deadlocks();
                    ev.add(prev.evidenceId()); ev.add(s.evidenceId());
                    if (first == null) first = prev.observedAt();
                    last = s.observedAt();
                }
            }
            prev = s;
        }
        for (Snapshot s : b.withCycle()) {
            ev.add(s.evidenceId());
            first = min(first, s.observedAt()); last = max(last, s.observedAt());
        }
        if (total == 0 && b.withCycle().isEmpty()) {
            checks.add(new Check("DEADLOCK", anyCounter ? NOT_MATCHED : NOT_EVALUATED, anyCounter
                ? "the deadlock counter did not rise between stored snapshots and no wait cycle was captured"
                : "no snapshot in the window carries the deadlock counter"));
            return;
        }
        StringBuilder st = new StringBuilder();
        if (total > 0) st.append("PostgreSQL counted ").append(total).append(total == 1 ? " deadlock" : " deadlocks")
            .append(" in this database between ").append(first).append(" and ").append(last).append('.');
        if (!b.withCycle().isEmpty()) st.append(st.isEmpty() ? "" : " ").append("A wait cycle was captured in ")
            .append(b.withCycle().size()).append(" snapshot(s), between process ids ")
            .append(b.cycles().stream().map(Object::toString).collect(Collectors.joining(", "))).append('.');
        List<String> lim = new ArrayList<>(List.of(
            "PostgreSQL resolves a deadlock within about a second (deadlock_timeout) by aborting one transaction, so the sessions "
                + "involved are rarely visible in a snapshot. Which statements deadlocked is written to the server log, which is not collected."));
        if (reset) lim.add("The counter went down at least once (statistics reset or restart); that step was skipped, so the count may be low.");
        out.add(finding("DEADLOCK", total > 0 ? "Deadlocks occurred" : "A wait cycle was captured", "high", "observed", st.toString(), ev, first, last,
            List.of("The deadlocks may come from a different workload than the one the incident is about: the counter covers the whole database."),
            List.of("Search the server log for 'deadlock detected' in this window to see the statements and lock order.",
                "Check whether the transactions involved lock the same rows or tables in different orders, and make the order consistent.",
                "Run the DEADLOCK replay to see the shape on synthetic data."),
            lim));
        checks.add(new Check("DEADLOCK", MATCHED, total > 0 ? "deadlock counter rose by " + total : "wait cycle captured"));
    }

    private static void longTransactionBlocking(Blocking b, List<Finding> out, List<Check> checks) {
        if (b.withBlocking().isEmpty()) {
            checks.add(new Check("LONG_TRANSACTION_BLOCKING", NOT_MATCHED, "no blocking in the stored snapshots"));
            return;
        }
        int n = 0;
        for (RootSeen r : b.roots().values()) {
            if (!isLongBlocker(r)) continue;
            n++;
            boolean idle = r.states().stream().anyMatch(s -> s.startsWith("idle in transaction"));
            String who = "Session " + r.pid() + (r.users().isEmpty() ? "" : " (user " + String.join(", ", r.users()) + ")");
            String st = who + " had a transaction open for up to " + Math.round(r.maxXact()) + " s while it blocked up to " + r.maxBlocked()
                + (r.maxBlocked() == 1 ? " other session" : " other sessions") + ", directly or through a chain. It was the root blocker in "
                + r.at().size() + " stored snapshot(s)."
                + (idle ? " In at least one snapshot it was idle in transaction: holding its locks while running nothing." : "");
            List<Snapshot> at = r.at();
            out.add(finding("LONG_TRANSACTION_BLOCKING", "A long transaction blocked other sessions", at.size() >= 2 ? "high" : "medium",
                "observed", st, at.stream().map(Snapshot::evidenceId).toList(), at.get(0).observedAt(), at.get(at.size() - 1).observedAt(),
                List.of("The same process id may belong to different connections at different times if the window is long.",
                    "The blocker may itself have been slowed by something else (I/O, CPU, a lock outside this database), "
                        + "making its transaction long rather than idle."),
                idle ? List.of("Find the application code that opens a transaction and does not commit or roll back promptly.",
                        "Consider idle_in_transaction_session_timeout for this role so an abandoned transaction is ended automatically.",
                        "If it must be ended now, a human can review and run pg_terminate_backend on this pid; DBForensics never does.")
                    : List.of("Find what this transaction was doing; long batch work holding row locks should commit in smaller pieces.",
                        "Consider lock_timeout for the waiting sessions so they fail fast instead of queueing."),
                List.of("Open transactions are taken from the 20 oldest in each snapshot; a blocker outside that list has no duration and is "
                    + "reported under LOCK_CONTENTION instead.")));
        }
        checks.add(new Check("LONG_TRANSACTION_BLOCKING", n > 0 ? MATCHED : NOT_MATCHED, n > 0 ? n + " root blocker(s) open at least "
            + Math.round(BLOCKER_XACT_SECONDS) + " s" : "no root blocker had a transaction open " + Math.round(BLOCKER_XACT_SECONDS) + " s or more"));
    }

    private static void contention(List<Snapshot> snaps, Blocking b, List<Finding> out, List<Check> checks) {
        List<RootSeen> other = b.roots().values().stream().filter(r -> !isLongBlocker(r)).toList();
        if (b.withBlocking().isEmpty()) {
            checks.add(new Check("LOCK_CONTENTION", NOT_MATCHED, "no blocking in the stored snapshots"));
            return;
        }
        if (other.isEmpty()) {
            checks.add(new Check("LOCK_CONTENTION", NOT_MATCHED, "all blocking is explained by LONG_TRANSACTION_BLOCKING or DEADLOCK"));
            return;
        }
        Set<Integer> otherPids = other.stream().map(RootSeen::pid).collect(Collectors.toCollection(LinkedHashSet::new));
        List<Snapshot> at = b.withBlocking().stream().filter(s -> WaitGraph.analyze(s.edges()).roots().stream()
            .anyMatch(r -> otherPids.contains(r.pid()))).toList();
        Map<String, Integer> targets = new LinkedHashMap<>();
        for (Snapshot s : at) for (WaitTarget w : s.waits())
            targets.merge(w.kind() + (w.relation() == null ? "" : " on " + w.relation()), 1, Integer::sum);
        String top = targets.entrySet().stream().sorted(Map.Entry.<String, Integer>comparingByValue().reversed()
            .thenComparing(Map.Entry.comparingByKey())).limit(3).map(e -> e.getKey() + " (" + e.getValue() + ")")
            .collect(Collectors.joining(", "));
        int maxBlocked = other.stream().mapToInt(RootSeen::maxBlocked).max().orElse(0);
        double share = (double) at.size() / snaps.size();
        String st = "Sessions waited for locks in " + at.size() + " of " + snaps.size() + " stored snapshots. Root blockers: process "
            + (otherPids.size() == 1 ? "id " : "ids ") + otherPids.stream().limit(10).map(String::valueOf).collect(Collectors.joining(", "))
            + (otherPids.size() > 10 ? " and " + (otherPids.size() - 10) + " more" : "") + "; at most " + maxBlocked
            + " session(s) behind one blocker." + (top.isEmpty() ? "" : " Most often waited for: " + top + ".");
        String conf = at.size() >= 2 && share >= 0.25 ? "medium" : "low";
        out.add(finding("LOCK_CONTENTION", "Sessions were blocked by other sessions' locks", conf, "observed", st,
            at.stream().map(Snapshot::evidenceId).toList(), at.get(0).observedAt(), at.get(at.size() - 1).observedAt(),
            List.of("Short lock waits are normal under concurrent writes; this only matters if it lines up with the symptom being investigated.",
                "The waiting sessions may be the symptom, not the cause, of a slower blocker (see QUERY_REGRESSION)."),
            List.of("Open the dependency graph for this incident to see the worst moment and each blocker's chain.",
                "Check whether the waiting statements update the same rows (hot rows) and whether their transactions can be shorter."),
            List.of("A snapshot shows that a wait existed, not how long it lasted: wait_seconds is time since the waiting statement started.")));
        checks.add(new Check("LOCK_CONTENTION", MATCHED, at.size() + " snapshot(s) with blocking not explained by a long transaction"));
    }

    private static void saturation(List<Snapshot> snaps, List<Finding> out, List<Check> checks) {
        List<Snapshot> known = snaps.stream().filter(s -> s.clientBackends() != null && s.maxConnections() != null).toList();
        if (known.isEmpty()) {
            checks.add(new Check("CONNECTION_SATURATION", NOT_EVALUATED,
                "the snapshots in this window predate connection-limit collection (or the limit was not readable)"));
            return;
        }
        List<Snapshot> hot = new ArrayList<>();
        int peak = 0, limit = 0;
        for (Snapshot s : known) {
            int usable = s.maxConnections() - (s.reservedConnections() == null ? 0 : s.reservedConnections());
            if (usable > 0 && s.clientBackends() >= SATURATION * usable) hot.add(s);
            if (s.clientBackends() > peak) { peak = s.clientBackends(); limit = usable; }
        }
        if (hot.isEmpty()) {
            checks.add(new Check("CONNECTION_SATURATION", NOT_MATCHED, "peak " + peak + " client connections of " + limit + " usable"));
            return;
        }
        out.add(finding("CONNECTION_SATURATION", "The server was close to its connection limit", "high", "observed",
            "Client connections reached " + peak + " of " + limit + " usable slots (max_connections minus reserved slots), at or above "
                + Math.round(SATURATION * 100) + "% in " + hot.size() + " of " + known.size() + " snapshots.",
            hot.stream().map(Snapshot::evidenceId).toList(), hot.get(0).observedAt(), hot.get(hot.size() - 1).observedAt(),
            List.of("Many connections may be a symptom: if sessions are blocked or slow, a pool opens more connections to keep up."),
            List.of("Check whether new connections were refused (the server log reports 'too many clients').",
                "Compare with LOCK_CONTENTION and QUERY_REGRESSION in this report: if either matched, fix that before raising the limit.",
                "Review the application pool sizes; put a pooler in front of the server rather than raising max_connections."),
            List.of("Counts all client backends on the server, not only those of this database.")));
        checks.add(new Check("CONNECTION_SATURATION", MATCHED, hot.size() + " snapshot(s) at or above " + Math.round(SATURATION * 100) + "%"));
    }

    private static void longTransaction(List<Snapshot> snaps, Blocking b, List<Finding> out, List<Check> checks) {
        Map<Integer, List<Snapshot>> at = new TreeMap<>();
        Map<Integer, Session> worst = new TreeMap<>();
        for (Snapshot s : snaps) for (Session sess : s.sessions().values()) {
            if (sess.xactSeconds() == null || sess.xactSeconds() < LONG_XACT_SECONDS) continue;
            RootSeen r = b.roots().get(sess.pid());
            if (r != null && isLongBlocker(r)) continue; // already reported as a blocker
            at.computeIfAbsent(sess.pid(), k -> new ArrayList<>()).add(s);
            worst.merge(sess.pid(), sess, (x, y) -> x.xactSeconds() >= y.xactSeconds() ? x : y);
        }
        if (at.isEmpty()) {
            checks.add(new Check("LONG_TRANSACTION", NOT_MATCHED, "no transaction open " + Math.round(LONG_XACT_SECONDS) + " s or more "
                + "(apart from blockers already reported)"));
            return;
        }
        for (var e : at.entrySet()) {
            Session w = worst.get(e.getKey());
            List<Snapshot> l = e.getValue();
            out.add(finding("LONG_TRANSACTION", "A transaction stayed open for a long time", "high", "observed",
                "Session " + w.pid() + (w.usename() == null ? "" : " (user " + w.usename() + ")") + " had a transaction open for "
                    + Math.round(w.xactSeconds()) + " s" + (w.state() == null ? "" : ", state " + w.state()) + ". It blocked no one in the stored snapshots.",
                l.stream().map(Snapshot::evidenceId).toList(), l.get(0).observedAt(), l.get(l.size() - 1).observedAt(),
                List.of("Some long transactions are intended (reports, backups, migrations)."),
                List.of("Check what the session is doing. A long open transaction can stop VACUUM from removing dead rows, which bloats tables over time."),
                List.of("This is reported because of its length alone; nothing in the evidence links it to the incident's symptom.")));
        }
        checks.add(new Check("LONG_TRANSACTION", MATCHED, at.size() + " session(s)"));
    }

    private static void queryRegression(Input in, List<Finding> out, List<Check> checks) {
        if (in.queryChanges() == null) {
            checks.add(new Check("QUERY_REGRESSION", NOT_EVALUATED, "no statement statistics in the stored snapshots (pg_stat_statements)"));
            return;
        }
        List<QueryStats.Change> reg = in.queryChanges().stream().filter(c -> "regressed".equals(c.status())).toList();
        if (reg.isEmpty()) {
            long compared = in.queryChanges().stream().filter(c -> c.baselineMeanMs() != null).count();
            checks.add(new Check("QUERY_REGRESSION", compared == 0 ? NOT_EVALUATED : NOT_MATCHED, compared == 0
                ? "no query ran often enough in both this window and the one before it to compare"
                : compared + " query id(s) compared, none at least " + QueryStats.RATIO + "x and " + QueryStats.FLOOR_MS + " ms slower per call"));
            return;
        }
        Instant s = in.windowStart(), e = in.windowEnd();
        for (QueryStats.Change c : reg) {
            out.add(finding("QUERY_REGRESSION", "A query became slower per call", c.confidence(), "observed",
                String.format("Query id %s averaged %.2f ms per call over %d calls in this window, against %.2f ms in the window of equal "
                    + "length before it (%.1fx). That added about %.0f ms in total.", c.queryId(), c.meanMs(), c.calls(),
                    c.baselineMeanMs(), c.ratio(), c.impactMs()),
                in.queryEvidence(), s, e,
                List.of("A changed plan (see PLAN_CHANGE).", "More data or different parameter values.",
                    "Time spent waiting for locks counts as execution time (see LOCK_CONTENTION).", "Heavier load on the server overall."),
                List.of("Capture a plan for query id " + c.queryId() + " and compare it with an earlier capture.",
                    "Check whether this query waited for locks in the same window."),
                List.of("Averages are computed from cumulative counters between snapshots; a query must be among the top 50 by total time "
                    + "to be recorded at all.")));
        }
        checks.add(new Check("QUERY_REGRESSION", MATCHED, reg.size() + " query id(s) regressed"));
    }

    private static void planChange(Input in, List<Finding> out, List<Check> checks) {
        if (in.plans().isEmpty()) {
            checks.add(new Check("PLAN_CHANGE", NOT_EVALUATED, "no plans captured for this instance"));
            return;
        }
        Set<String> regressed = in.queryChanges() == null ? Set.of() : in.queryChanges().stream()
            .filter(c -> "regressed".equals(c.status())).map(QueryStats.Change::queryId).collect(Collectors.toSet());
        Map<String, List<PlanCapture>> byQuery = new TreeMap<>();
        for (PlanCapture p : in.plans()) byQuery.computeIfAbsent(p.queryId(), k -> new ArrayList<>()).add(p);
        int changed = 0, comparable = 0;
        for (var e : byQuery.entrySet()) {
            List<PlanCapture> l = new ArrayList<>(e.getValue());
            l.sort(Comparator.comparing(PlanCapture::capturedAt));
            if (l.size() < 2) continue;
            comparable++;
            for (int i = 1; i < l.size(); i++) {
                PlanCapture a = l.get(i - 1), b = l.get(i);
                if (Objects.equals(a.shape(), b.shape())) continue;
                changed++;
                boolean alsoSlower = regressed.contains(e.getKey());
                out.add(finding("PLAN_CHANGE", "The planner chose a different plan for a query", alsoSlower ? "medium" : "low",
                    alsoSlower ? "inferred" : "observed",
                    "Query id " + e.getKey() + " was planned as [" + a.shape() + "] at " + a.capturedAt() + " and as [" + b.shape() + "] at "
                        + b.capturedAt() + "." + (alsoSlower ? " The same query id regressed in this window, so the new plan is a likely, "
                        + "not a proven, cause." : ""),
                    List.of(a.evidenceId(), b.evidenceId()), a.capturedAt(), b.capturedAt(),
                    List.of("Generic plans are estimates; the plan used for real parameter values can differ.",
                        "The change may be correct for the current data and not the cause of any slowdown."),
                    List.of("Check for a dropped or invalid index, or statistics that changed (ANALYZE), between the two captures."),
                    List.of("Plans are captured on request, not continuously, so the change happened at some point between the two captures.")));
            }
        }
        checks.add(new Check("PLAN_CHANGE", changed > 0 ? MATCHED : comparable == 0 ? NOT_EVALUATED : NOT_MATCHED,
            changed > 0 ? changed + " plan change(s)" : comparable == 0 ? "no query has two plan captures to compare"
                : comparable + " query id(s) with several captures, all with the same plan shape"));
    }

    // ---------------------------------------------------------------- helpers

    private static Finding finding(String rule, String title, String confidence, String basis, String statement, List<UUID> ids,
                                   Instant first, Instant last, List<String> alt, List<String> rec, List<String> lim) {
        List<UUID> distinct = new ArrayList<>(new LinkedHashSet<>(ids));
        int omitted = Math.max(0, distinct.size() - MAX_EVIDENCE);
        return new Finding(rule, title, confidence, basis, statement, List.copyOf(distinct.subList(0, Math.min(distinct.size(), MAX_EVIDENCE))),
            omitted, first, last, List.copyOf(alt), List.copyOf(rec), List.copyOf(lim));
    }

    private static Coverage coverage(List<Snapshot> snaps, Duration interval) {
        Double gap = null;
        for (int i = 1; i < snaps.size(); i++) {
            double g = Duration.between(snaps.get(i - 1).observedAt(), snaps.get(i).observedAt()).toMillis() / 1000.0;
            gap = gap == null ? g : Math.max(gap, g);
        }
        return new Coverage(snaps.size(), snaps.isEmpty() ? null : snaps.get(0).observedAt(),
            snaps.isEmpty() ? null : snaps.get(snaps.size() - 1).observedAt(), gap, interval.toSeconds());
    }

    private static String summary(List<Finding> f, int snapshots, Integrity integrity) {
        String prefix = integrity.ok() ? "" : "Evidence integrity failed; nothing below is verified. ";
        if (snapshots == 0 && f.isEmpty()) return prefix + "No stored snapshots in this window, so nothing could be diagnosed. "
            + "Start a collector before the next incident.";
        if (f.isEmpty()) return prefix + "No rule matched the " + snapshots + " stored snapshot(s) in this window. This does not prove that "
            + "nothing went wrong: see the checks for what was and was not evaluated.";
        Finding lead = f.get(0);
        String head = "high".equals(lead.confidence()) && "observed".equals(lead.basis())
            ? "Leading finding: " : "Most significant finding, not established as the cause: ";
        return prefix + f.size() + (f.size() == 1 ? " finding" : " findings") + " from " + snapshots + " stored snapshot(s). " + head
            + lead.title().toLowerCase(java.util.Locale.ROOT) + " (" + lead.rule() + ", confidence " + lead.confidence() + ").";
    }

    private static int confidenceRank(String c) { return switch (c) { case "high" -> 0; case "medium" -> 1; default -> 2; }; }
    private static Instant min(Instant a, Instant b) { return a == null || b.isBefore(a) ? b : a; }
    private static Instant max(Instant a, Instant b) { return a == null || b.isAfter(a) ? b : a; }
    private static List<String> concat(List<String> l, String s) { var o = new ArrayList<>(l); o.add(s); return List.copyOf(o); }
}
