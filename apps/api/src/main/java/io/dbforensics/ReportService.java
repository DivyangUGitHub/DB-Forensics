package io.dbforensics;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/**
 * Reads an incident's stored evidence, runs the deterministic rules over it and stores the result as an immutable report.
 * Nothing here contacts the monitored database: a report is built from evidence alone, so it can be regenerated later and,
 * given the same evidence (same evidence digest) and the same engine version, gives the same findings.
 */
@Service
class ReportService {
    record Summary(UUID id, OffsetDateTime createdAt, String engine, int findingCount, String reportSha256) {}
    record Stored(String json, String sha256) {}

    private record Win(UUID instanceId, String title, OffsetDateTime windowStart, OffsetDateTime windowEnd) {}
    private record Snap(UUID id, long seq, OffsetDateTime observedAt, String hash, Long deadlocks, Integer clientBackends,
                        Integer maxConnections, Integer reservedConnections) {}
    private record EdgeRow(UUID evidenceId, int blocked, int blocker) {}
    private record SessionRow(UUID evidenceId, int pid, String usename, String state, Double xactSeconds) {}
    private record WaitRow(UUID evidenceId, int pid, String locktype, String mode, String relation) {}

    private static final int MAX_SNAPSHOTS = 2000; // same cap as the timeline; a 24 h window at 15 s is 5760, so long windows are cut
    private static final String WINDOW = "e.instance_id = :i and e.org_id = :o and e.event_type = 'snapshot' "
        + "and e.observed_at between :s and :e";

    private final JdbcClient db;
    private final EvidenceService evidence;
    private final QueryService queries;
    private final Duration interval;
    private final ObservationRegistry observations;

    ReportService(JdbcClient db, EvidenceService evidence, QueryService queries,
                  @Value("${dbf.collect-interval-ms:15000}") long intervalMs, ObservationRegistry observations) {
        this.db = db; this.evidence = evidence; this.queries = queries; this.interval = Duration.ofMillis(intervalMs);
        this.observations = observations;
    }

    private Win incident(UUID org, UUID incidentId) {
        return db.sql("select instance_id, title, window_start, window_end from incidents where id = :i and org_id = :o")
            .param("i", incidentId).param("o", org).query(Win.class).optional().orElse(null);
    }

    /** Builds, stores and returns a report; null when the incident is not in this organisation. */
    Stored generate(UUID org, UUID user, UUID incidentId) {
        return Observation.createNotStarted("dbf.report", observations).contextualName("generate report")
            .highCardinalityKeyValue("dbf.incident", incidentId.toString())
            .observe(() -> build(org, user, incidentId));
    }

    private Stored build(UUID org, UUID user, UUID incidentId) {
        Win w = incident(org, incidentId);
        if (w == null) return null;

        var v = evidence.verify(org, w.instanceId());
        var integrity = new RootCause.Integrity(v.ok(), (int) Math.min(v.records(), Integer.MAX_VALUE), v.brokenAtSeq(), v.problem());

        List<Snap> snaps = db.sql("""
            select e.id, e.seq, e.observed_at, e.hash,
                   (j.p #>> '{database,0,deadlocks}')::bigint as deadlocks,
                   (j.p #>> '{connections,0,client_backends}')::int as client_backends,
                   (j.p #>> '{connections,0,max_connections}')::int as max_connections,
                   (j.p #>> '{connections,0,reserved_connections}')::int as reserved_connections
            from evidence e cross join lateral (select e.payload_json::jsonb as p) j
            where\s""" + WINDOW + " order by e.seq limit " + MAX_SNAPSHOTS)
            .params(window(w, org)).query(Snap.class).list();

        Map<UUID, List<WaitGraph.Edge>> edges = new HashMap<>();
        for (EdgeRow r : db.sql("select e.id as evidence_id, (x ->> 'blocked_pid')::int as blocked, (x ->> 'blocking_pid')::int as blocker "
                + "from evidence e cross join lateral jsonb_array_elements(coalesce(e.payload_json::jsonb -> 'blocking', '[]'::jsonb)) x where "
                + WINDOW).params(window(w, org)).query(EdgeRow.class).list())
            edges.computeIfAbsent(r.evidenceId(), k -> new ArrayList<>()).add(new WaitGraph.Edge(r.blocked(), r.blocker()));

        Map<UUID, Map<Integer, RootCause.Session>> sessions = new HashMap<>();
        for (SessionRow r : db.sql("""
                select e.id as evidence_id, (x ->> 'pid')::int as pid, x ->> 'usename' as usename, x ->> 'state' as state,
                       (x ->> 'xact_seconds')::float8 as xact_seconds
                from evidence e cross join lateral jsonb_array_elements(coalesce(e.payload_json::jsonb -> 'longTransactions', '[]'::jsonb)) x
                where\s""" + WINDOW).params(window(w, org)).query(SessionRow.class).list())
            sessions.computeIfAbsent(r.evidenceId(), k -> new HashMap<>())
                .put(r.pid(), new RootCause.Session(r.pid(), r.usename(), r.state(), r.xactSeconds()));

        Map<UUID, List<RootCause.WaitTarget>> waits = new HashMap<>();
        for (WaitRow r : db.sql("""
                select e.id as evidence_id, (x ->> 'pid')::int as pid, x ->> 'locktype' as locktype, x ->> 'mode' as mode,
                       x ->> 'relation' as relation
                from evidence e cross join lateral jsonb_array_elements(coalesce(e.payload_json::jsonb -> 'lockWaits', '[]'::jsonb)) x
                where\s""" + WINDOW).params(window(w, org)).query(WaitRow.class).list())
            waits.computeIfAbsent(r.evidenceId(), k -> new ArrayList<>())
                .add(new RootCause.WaitTarget(r.pid(), LockKind.describe(r.locktype(), r.mode()).kind(), r.relation()));

        List<RootCause.Snapshot> input = snaps.stream().map(s -> new RootCause.Snapshot(s.id(), s.seq(), s.observedAt().toInstant(),
            edges.getOrDefault(s.id(), List.of()), sessions.getOrDefault(s.id(), Map.of()), waits.getOrDefault(s.id(), List.of()),
            s.deadlocks(), s.clientBackends(), s.maxConnections(), s.reservedConnections())).toList();

        List<UUID> queryEvidence = new ArrayList<>();
        OffsetDateTime baseStart = w.windowStart().minus(Duration.between(w.windowStart(), w.windowEnd()));
        queryEvidence.addAll(endpoints(org, w.instanceId(), baseStart, w.windowStart()));
        queryEvidence.addAll(endpoints(org, w.instanceId(), w.windowStart(), w.windowEnd()));

        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        var report = RootCause.diagnose(new RootCause.Input(w.windowStart().toInstant(), w.windowEnd().toInstant(), interval, input,
            queries.windowChanges(org, w.instanceId(), w.windowStart(), w.windowEnd()), queryEvidence,
            queries.planShapes(org, w.instanceId(), OffsetDateTime.now()), integrity));

        // The digest pins exactly which evidence the report was built from.
        StringBuilder chain = new StringBuilder();
        for (Snap s : snaps) chain.append(s.seq()).append(':').append(s.hash()).append('\n');
        var digest = new LinkedHashMap<String, Object>();
        digest.put("snapshots", snaps.size());
        digest.put("truncated", snaps.size() == MAX_SNAPSHOTS);
        digest.put("sha256", EvidenceChain.sha256Hex(chain.toString()));

        UUID id = UUID.randomUUID();
        var envelope = new LinkedHashMap<String, Object>();
        envelope.put("reportId", id);
        envelope.put("incidentId", incidentId);
        envelope.put("instanceId", w.instanceId());
        envelope.put("incidentTitle", w.title());
        envelope.put("generatedAt", now);
        envelope.put("generatedBy", user);
        envelope.put("evidenceDigest", digest);
        envelope.put("report", report);
        String json = EvidenceChain.canonicalJson(envelope);
        String sha = EvidenceChain.sha256Hex(json);

        db.sql("insert into reports(id, org_id, incident_id, engine, finding_count, created_by, report_json, report_sha256) "
                + "values (:id, :o, :inc, :eng, :n, :u, :j, :h)")
            .param("id", id).param("o", org).param("inc", incidentId).param("eng", report.engine())
            .param("n", report.findings().size()).param("u", user).param("j", json).param("h", sha).update();
        return new Stored(json, sha);
    }

    /** Null when the incident is not in this organisation. */
    List<Summary> list(UUID org, UUID incidentId) {
        if (incident(org, incidentId) == null) return null;
        return db.sql("select id, created_at, engine, finding_count, report_sha256 from reports "
                + "where org_id = :o and incident_id = :i order by created_at desc limit 50")
            .param("o", org).param("i", incidentId).query(Summary.class).list();
    }

    Stored get(UUID org, UUID reportId) {
        return db.sql("select report_json as json, report_sha256 as sha256 from reports where id = :i and org_id = :o")
            .param("i", reportId).param("o", org).query(Stored.class).optional().orElse(null);
    }

    /** The first and last snapshot that carry statement statistics in [from, to): the counters a query comparison is computed from. */
    private List<UUID> endpoints(UUID org, UUID instance, OffsetDateTime from, OffsetDateTime to) {
        String base = "from evidence where instance_id = :i and org_id = :o and event_type = 'snapshot' "
            + "and observed_at >= :s and observed_at < :e and payload_json::jsonb -> 'topStatements' is not null "; // not the jsonb ? operator: JDBC reads ? as a placeholder
        List<UUID> out = new ArrayList<>();
        for (String order : List.of("asc", "desc"))
            db.sql("select id " + base + "order by seq " + order + " limit 1")
                .param("i", instance).param("o", org).param("s", from).param("e", to).query(UUID.class).optional()
                .filter(id -> !out.contains(id)).ifPresent(out::add);
        return out;
    }

    private static Map<String, Object> window(Win w, UUID org) {
        return Map.of("i", w.instanceId(), "o", org, "s", w.windowStart(), "e", w.windowEnd());
    }
}
