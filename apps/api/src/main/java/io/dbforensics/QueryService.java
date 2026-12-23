package io.dbforensics;

import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/** Query performance from stored evidence, and plan capture on request. No query text is written to evidence. */
@Service
class QueryService {
    record SampleRow(long seq, String queryId, long calls, double totalMs, long rowCount) {}
    record NodeRow(String nodeType, String relation, String indexName, Double planRows, Double totalCost, String nodeCondition) {}
    record Captured(String planJson, String text) {}

    private static final int TOP = 15;

    private final JdbcClient db;
    private final TargetConnector connector;
    private final EvidenceService evidence;

    QueryService(JdbcClient db, TargetConnector connector, EvidenceService evidence) {
        this.db = db; this.connector = connector; this.evidence = evidence;
    }

    private List<QueryStats.Sample> samples(UUID org, UUID instance, OffsetDateTime from, OffsetDateTime to) {
        return db.sql("""
            select e.seq, x ->> 'queryid' as query_id, (x ->> 'calls')::bigint as calls,
                   (x ->> 'total_ms')::float8 as total_ms, (x ->> 'rows')::bigint as row_count
            from evidence e cross join lateral jsonb_array_elements(coalesce(e.payload_json::jsonb -> 'topStatements', '[]'::jsonb)) x
            where e.instance_id = :i and e.org_id = :o and e.event_type = 'snapshot' and e.observed_at >= :s and e.observed_at < :e
            order by e.seq limit 100000""")
            .param("i", instance).param("o", org).param("s", from).param("e", to).query(SampleRow.class).list().stream()
            .map(r -> new QueryStats.Sample(r.queryId(), r.seq(), r.calls(), r.totalMs(), r.rowCount())).toList();
    }

    private int snapshots(UUID org, UUID instance, OffsetDateTime from, OffsetDateTime to) {
        return db.sql("select count(*) from evidence where instance_id = :i and org_id = :o and event_type = 'snapshot' "
                + "and observed_at >= :s and observed_at < :e")
            .param("i", instance).param("o", org).param("s", from).param("e", to).query(Integer.class).single();
    }

    /**
     * Per-query changes between a window and the window of equal length before it, for the root-cause rules. Null when the window
     * holds no statement statistics at all, so "nothing to compare" is not mistaken for "nothing changed".
     */
    List<QueryStats.Change> windowChanges(UUID org, UUID instance, OffsetDateTime start, OffsetDateTime end) {
        var currentSamples = samples(org, instance, start, end);
        if (currentSamples.isEmpty()) return null;
        OffsetDateTime baseStart = start.minus(Duration.between(start, end));
        return QueryStats.compare(QueryStats.deltas(samples(org, instance, baseStart, start)), QueryStats.deltas(currentSamples));
    }

    /** Every stored plan of an instance captured up to a point in time, reduced to its shape: node types and relations, in plan order. */
    List<RootCause.PlanCapture> planShapes(UUID org, UUID instance, OffsetDateTime until) {
        record P(UUID id, OffsetDateTime observedAt, String queryId, String shape) {}
        return db.sql("""
            select e.id, e.observed_at, e.payload_json::jsonb ->> 'queryId' as query_id,
                   string_agg(x.node ->> 'Node Type' || coalesce(' on ' || (x.node ->> 'Relation Name'), ''), ' > ' order by x.n) as shape
            from evidence e
            cross join lateral jsonb_path_query(e.payload_json::jsonb -> 'plan', 'strict $.** ? (exists(@."Node Type"))')
                 with ordinality as x(node, n)
            where e.instance_id = :i and e.org_id = :o and e.event_type = 'plan' and e.observed_at <= :u
            group by e.id, e.collected_at
            order by e.observed_at desc limit 200""")
            .param("i", instance).param("o", org).param("u", until).query(P.class).list().stream()
            .map(p -> new RootCause.PlanCapture(p.id(), p.observedAt().toInstant(), p.queryId(), p.shape())).toList();
    }

    /** The incident window against the window of equal length just before it; null when the incident is not in this organisation. */
    Map<String, Object> incidentQueries(UUID org, UUID incidentId) {
        record Win(UUID instanceId, OffsetDateTime windowStart, OffsetDateTime windowEnd) {}
        var win = db.sql("select instance_id, window_start, window_end from incidents where id = :i and org_id = :o")
            .param("i", incidentId).param("o", org).query(Win.class).optional();
        if (win.isEmpty()) return null;
        Win w = win.get();
        OffsetDateTime baseStart = w.windowStart().minus(Duration.between(w.windowStart(), w.windowEnd()));

        var current = QueryStats.deltas(samples(org, w.instanceId(), w.windowStart(), w.windowEnd()));
        var baseline = QueryStats.deltas(samples(org, w.instanceId(), baseStart, w.windowStart()));
        double sum = current.values().stream().mapToDouble(QueryStats.Delta::totalMs).sum();

        List<Map<String, Object>> top = new ArrayList<>();
        current.entrySet().stream()
            .sorted((a, b) -> Double.compare(b.getValue().totalMs(), a.getValue().totalMs())).limit(TOP)
            .forEach(e -> {
                var d = e.getValue();
                var m = new LinkedHashMap<String, Object>();
                m.put("queryId", e.getKey()); m.put("calls", d.calls()); m.put("totalMs", d.totalMs());
                m.put("meanMs", d.meanMs()); m.put("rows", d.rows()); m.put("sharePct", sum > 0 ? 100 * d.totalMs() / sum : 0);
                top.add(m);
            });

        var out = new LinkedHashMap<String, Object>();
        out.put("windowStart", w.windowStart().toInstant().toString());
        out.put("windowEnd", w.windowEnd().toInstant().toString());
        out.put("baselineStart", baseStart.toInstant().toString());
        out.put("snapshotsInWindow", snapshots(org, w.instanceId(), w.windowStart(), w.windowEnd()));
        out.put("snapshotsInBaseline", snapshots(org, w.instanceId(), baseStart, w.windowStart()));
        out.put("top", top);
        out.put("changes", QueryStats.compare(baseline, current));
        out.put("notes", List.of(
            "Statements are identified by PostgreSQL's queryid; no query text is stored. A queryid changes if a referenced table is dropped and recreated.",
            "Each snapshot keeps the 50 statements with the most cumulative time. A query that is slow only recently may be missing until it accumulates enough.",
            "Time is counted as increases between stored snapshots. A counter reset (server restart or pg_stat_statements_reset) skips that step.",
            "A change in average time per call is shown, not explained. Capture a plan to look for a cause."));
        return out;
    }

    /**
     * Plans one statement that the monitored server itself recorded. The caller supplies only a queryid, never SQL. EXPLAIN without
     * ANALYZE does not run the statement; it may briefly take locks on referenced tables, bounded by lock_timeout and statement_timeout.
     * Returns null when the server has no such statement. Only the plan is stored, never the text.
     */
    Map<String, Object> capturePlan(UUID org, UUID instance, long queryId) throws SQLException {
        Captured c = connector.with(org, instance, conn -> {
            String text;
            try (var ps = conn.prepareStatement("select query from pg_stat_statements where queryid = ? "
                    + "and dbid = (select oid from pg_database where datname = current_database()) limit 1")) {
                ps.setLong(1, queryId);
                try (var rs = ps.executeQuery()) {
                    if (!rs.next()) return null;
                    text = rs.getString(1);
                }
            }
            String safe = PlanGuard.check(text);
            try (var st = conn.createStatement(); var rs = st.executeQuery("EXPLAIN (GENERIC_PLAN, FORMAT JSON) " + safe)) {
                rs.next();
                return new Captured(rs.getString(1), safe);
            }
        });
        if (c == null) return null;

        var payload = new LinkedHashMap<String, Object>();
        payload.put("queryId", Long.toString(queryId));
        payload.put("planner", "EXPLAIN (GENERIC_PLAN, FORMAT JSON)");
        payload.put("plan", new EvidenceChain.RawJson(c.planJson()));
        var rec = evidence.record(org, instance, "plan", Instant.now().truncatedTo(ChronoUnit.MICROS),
            "pg_stat_statements+EXPLAIN(GENERIC_PLAN)", payload);
        var out = new LinkedHashMap<String, Object>();
        out.put("evidenceId", rec.id());
        out.put("seq", rec.seq());
        out.put("normalizedText", c.text()); // shown now, not stored
        return out;
    }

    /** A stored plan read as a list of plan nodes and deterministic findings; null when it is not in this organisation. */
    Map<String, Object> planSummary(UUID org, UUID evidenceId) {
        var at = db.sql("select observed_at from evidence where id = :i and org_id = :o and event_type = 'plan'")
            .param("i", evidenceId).param("o", org).query(OffsetDateTime.class).optional();
        if (at.isEmpty()) return null;
        List<NodeRow> rows = db.sql("""
            select x ->> 'Node Type' as node_type, x ->> 'Relation Name' as relation, x ->> 'Index Name' as index_name,
                   (x ->> 'Plan Rows')::float8 as plan_rows, (x ->> 'Total Cost')::float8 as total_cost,
                   coalesce(x ->> 'Filter', x ->> 'Index Cond', x ->> 'Hash Cond', x ->> 'Join Filter') as node_condition
            from evidence e cross join lateral jsonb_path_query(e.payload_json::jsonb -> 'plan', 'strict $.** ? (exists(@."Node Type"))') x
            where e.id = :i and e.org_id = :o""").param("i", evidenceId).param("o", org).query(NodeRow.class).list();
        var nodes = rows.stream().map(r -> new PlanAdvisor.PlanNode(r.nodeType(), r.relation(), r.indexName(), r.planRows(),
            r.totalCost(), r.nodeCondition())).toList();

        var out = new LinkedHashMap<String, Object>();
        out.put("evidenceId", evidenceId);
        out.put("capturedAt", at.get().toInstant().toString());
        out.put("nodes", nodes);
        out.put("findings", PlanAdvisor.advise(nodes));
        out.put("limitations", "A generic plan with estimated rows and costs: real parameter values, actual timings and row counts are not known.");
        return out;
    }
}
