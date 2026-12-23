package io.dbforensics;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/** Builds wait-for graphs from stored evidence. Everything here is read from saved snapshots; nothing is inferred. */
@Service
class LockGraphService {
    record E(int blocked, int blocker, Double waitSeconds) {}
    record D(int pid, String usename, String state, String waitEvent, Double xactSeconds) {}
    record W(int pid, String locktype, String mode, String relation) {}
    record S(UUID evidenceId, long seq, OffsetDateTime observedAt, int blocked, int blocker, Double waitSeconds) {}
    record DL(long seq, OffsetDateTime observedAt, Long deadlocks) {}

    private static final String BLOCKING = "coalesce(e.payload_json::jsonb -> 'blocking', '[]'::jsonb)";
    private static final int MAX_ROWS = 20000;

    private final JdbcClient db;

    LockGraphService(JdbcClient db) { this.db = db; }

    /** One stored snapshot as a graph; null when the evidence is not in this organisation. */
    Map<String, Object> graph(UUID org, UUID evidenceId) {
        var at = db.sql("select observed_at from evidence where id = :i and org_id = :o")
            .param("i", evidenceId).param("o", org).query(OffsetDateTime.class).optional();
        if (at.isEmpty()) return null;

        List<E> edges = db.sql("select (x ->> 'blocked_pid')::int as blocked, (x ->> 'blocking_pid')::int as blocker, "
                + "(x ->> 'wait_seconds')::float8 as wait_seconds from evidence e cross join lateral jsonb_array_elements("
                + BLOCKING + ") x where e.id = :i and e.org_id = :o")
            .param("i", evidenceId).param("o", org).query(E.class).list();
        Map<Integer, D> details = new HashMap<>();
        for (D d : db.sql("""
            select (x ->> 'pid')::int as pid, x ->> 'usename' as usename, x ->> 'state' as state,
                   x ->> 'wait_event' as wait_event, (x ->> 'xact_seconds')::float8 as xact_seconds
            from evidence e cross join lateral jsonb_array_elements(coalesce(e.payload_json::jsonb -> 'longTransactions', '[]'::jsonb)) x
            where e.id = :i and e.org_id = :o""").param("i", evidenceId).param("o", org).query(D.class).list())
            details.put(d.pid(), d);
        Map<Integer, W> waits = new HashMap<>();
        for (W w : db.sql("""
            select (x ->> 'pid')::int as pid, x ->> 'locktype' as locktype, x ->> 'mode' as mode, x ->> 'relation' as relation
            from evidence e cross join lateral jsonb_array_elements(coalesce(e.payload_json::jsonb -> 'lockWaits', '[]'::jsonb)) x
            where e.id = :i and e.org_id = :o""").param("i", evidenceId).param("o", org).query(W.class).list())
            waits.putIfAbsent(w.pid(), w);

        var analysis = WaitGraph.analyze(edges.stream().map(e -> new WaitGraph.Edge(e.blocked(), e.blocker())).toList());
        Set<Integer> pids = new LinkedHashSet<>();
        for (E e : edges) { pids.add(e.blocker()); pids.add(e.blocked()); }

        List<Map<String, Object>> nodes = new ArrayList<>();
        for (int pid : pids) {
            var n = new LinkedHashMap<String, Object>();
            D d = details.get(pid);
            n.put("pid", pid);
            n.put("depth", analysis.depth().get(pid));
            n.put("usename", d == null ? null : d.usename());
            n.put("state", d == null ? null : d.state());
            n.put("waitEvent", d == null ? null : d.waitEvent());
            n.put("xactSeconds", d == null ? null : d.xactSeconds());
            W w = waits.get(pid);
            if (w == null) {
                n.put("waitsFor", null);
            } else {
                var k = LockKind.describe(w.locktype(), w.mode());
                var m = new LinkedHashMap<String, Object>();
                m.put("locktype", w.locktype()); m.put("mode", w.mode()); m.put("relation", w.relation());
                m.put("kind", k.kind()); m.put("meaning", k.meaning());
                n.put("waitsFor", m);
            }
            nodes.add(n);
        }

        var out = new LinkedHashMap<String, Object>();
        out.put("evidenceId", evidenceId);
        out.put("observedAt", at.get().toInstant().toString());
        out.put("nodes", nodes);
        out.put("edges", edges.stream().map(e -> {
            var m = new LinkedHashMap<String, Object>();
            m.put("blocker", e.blocker()); m.put("blocked", e.blocked()); m.put("waitSeconds", e.waitSeconds());
            return m;
        }).toList());
        out.put("roots", analysis.roots());
        out.put("cycles", analysis.cycles());
        return out;
    }

    /**
     * When the longest wait directly behind {@code root} began: snapshot time minus that edge's wait_seconds (time since the blocked
     * statement started). Null when no edge carries wait_seconds (older evidence).
     */
    static OffsetDateTime waitingSince(OffsetDateTime at, List<S> snap, int root) {
        Double max = null;
        for (S s : snap) {
            if (s.blocker() == root && s.waitSeconds() != null && s.waitSeconds() >= 0 && (max == null || s.waitSeconds() > max)) {
                max = s.waitSeconds();
            }
        }
        return max == null ? null : at.minusNanos(Math.round(max * 1e9));
    }

    private static OffsetDateTime earlier(OffsetDateTime a, OffsetDateTime b) {
        if (a == null) return b;
        if (b == null) return a;
        return a.isBefore(b) ? a : b;
    }

    /** Every blocking episode stored inside an incident window; null when the incident is not in this organisation. */
    Map<String, Object> dependency(UUID org, UUID incidentId) {
        record Win(UUID instanceId, OffsetDateTime windowStart, OffsetDateTime windowEnd) {}
        var win = db.sql("select instance_id, window_start, window_end from incidents where id = :i and org_id = :o")
            .param("i", incidentId).param("o", org).query(Win.class).optional();
        if (win.isEmpty()) return null;
        Win w = win.get();

        Integer inWindow = db.sql("select count(*) from evidence where instance_id = :i and org_id = :o and event_type = 'snapshot' and observed_at between :s and :e")
            .param("i", w.instanceId()).param("o", org).param("s", w.windowStart()).param("e", w.windowEnd()).query(Integer.class).single();

        List<S> rows = db.sql("select e.id as evidence_id, e.seq, e.observed_at, (x ->> 'blocked_pid')::int as blocked, "
                + "(x ->> 'blocking_pid')::int as blocker, (x ->> 'wait_seconds')::float8 as wait_seconds from evidence e cross join lateral jsonb_array_elements(" + BLOCKING + ") x "
                + "where e.instance_id = :i and e.org_id = :o and e.event_type = 'snapshot' and e.observed_at between :s and :e order by e.seq limit " + MAX_ROWS)
            .param("i", w.instanceId()).param("o", org).param("s", w.windowStart()).param("e", w.windowEnd()).query(S.class).list();
        Map<UUID, List<S>> bySnapshot = new LinkedHashMap<>();
        for (S s : rows) bySnapshot.computeIfAbsent(s.evidenceId(), k -> new ArrayList<>()).add(s);

        record Acc(OffsetDateTime first, OffsetDateTime last, int count, int maxBlocked, OffsetDateTime waitingSince) {}
        Map<Integer, Acc> blockers = new LinkedHashMap<>();
        UUID peak = null;
        int peakBlocked = 0;
        for (var entry : bySnapshot.entrySet()) {
            List<S> snap = entry.getValue();
            var a = WaitGraph.analyze(snap.stream().map(s -> new WaitGraph.Edge(s.blocked(), s.blocker())).toList());
            int distinctBlocked = (int) snap.stream().map(S::blocked).distinct().count();
            if (distinctBlocked > peakBlocked) { peakBlocked = distinctBlocked; peak = entry.getKey(); }
            OffsetDateTime at = snap.get(0).observedAt();
            for (var r : a.roots()) {
                OffsetDateTime since = waitingSince(at, snap, r.pid());
                blockers.merge(r.pid(), new Acc(at, at, 1, r.blockedTotal(), since),
                    (o, n) -> new Acc(o.first(), at, o.count() + 1, Math.max(o.maxBlocked(), n.maxBlocked()), earlier(o.waitingSince(), n.waitingSince())));
            }
        }

        List<DL> counters = db.sql("select e.seq, e.observed_at, (e.payload_json::jsonb #>> '{database,0,deadlocks}')::bigint as deadlocks "
                + "from evidence e where e.instance_id = :i and e.org_id = :o and e.event_type = 'snapshot' and e.observed_at between :s and :e order by e.seq limit 2000")
            .param("i", w.instanceId()).param("o", org).param("s", w.windowStart()).param("e", w.windowEnd()).query(DL.class).list();
        Long first = null, last = null, prev = null;
        List<Map<String, Object>> increases = new ArrayList<>();
        for (DL c : counters) {
            if (c.deadlocks() == null) continue;
            if (first == null) first = c.deadlocks();
            if (prev != null && c.deadlocks() > prev) {
                var m = new LinkedHashMap<String, Object>();
                m.put("seq", c.seq()); m.put("observedAt", c.observedAt().toInstant().toString());
                m.put("from", prev); m.put("to", c.deadlocks());
                increases.add(m);
            }
            prev = c.deadlocks(); last = c.deadlocks();
        }

        var out = new LinkedHashMap<String, Object>();
        out.put("incidentId", incidentId);
        out.put("snapshotsInWindow", inWindow);
        out.put("snapshotsWithBlocking", bySnapshot.size());
        out.put("peak", peak == null ? null : graph(org, peak));
        List<Map<String, Object>> bl = new ArrayList<>();
        for (var e : blockers.entrySet()) {
            var m = new LinkedHashMap<String, Object>();
            m.put("pid", e.getKey());
            m.put("firstSeen", e.getValue().first().toInstant().toString());
            m.put("lastSeen", e.getValue().last().toInstant().toString());
            var since = e.getValue().waitingSince();
            m.put("waitingSince", since == null ? null : since.toInstant().toString());
            m.put("snapshots", e.getValue().count());
            m.put("maxBlocked", e.getValue().maxBlocked());
            bl.add(m);
        }
        out.put("blockers", bl);
        var dl = new LinkedHashMap<String, Object>();
        dl.put("counterFirst", first); dl.put("counterLast", last); dl.put("increases", increases);
        out.put("deadlocks", dl);
        out.put("notes", List.of(
            "Only snapshots that were stored are used. Between two snapshots (15 s by default) anything can start and end unseen.",
            "PostgreSQL aborts one side of a deadlock within about a second, so the cycle is rarely visible in a snapshot. "
                + "The deadlock counter shows that one happened; the server log holds the details and is not read yet.",
            "Sessions are matched by process id only; a process id can be reused over a long window.",
            "waitingSince is when the longest-waiting session directly behind a blocker started its statement (snapshot time minus "
                + "wait_seconds). It is an upper bound on the wait and is usually far closer to the real start than firstSeen "
                + "(docs/research.md)."));
        return out;
    }
}
