package io.dbforensics;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * AI investigations of one incident. The provider gets no credentials and no connection: it can only ask for the five tools in
 * {@link Copilot}, which this service runs against stored evidence of the investigation's own organisation and incident.
 */
@Service
class AiService {
    private static final Logger log = LoggerFactory.getLogger(AiService.class);
    static final String REQUEST = "Investigate this incident. Explain what happened and why, using only the stored evidence, "
        + "and say what is not established.";

    record Row(UUID id, UUID incidentId, String provider, String model, String status, OffsetDateTime createdAt,
               OffsetDateTime finishedAt, long inputTokens, long outputTokens, int toolCalls, int refusedCalls, String error) {}
    record AuditRow(long id, OffsetDateTime at, String kind, String detailJson) {}
    record Decision(int sqlIndex, String decision, String note, UUID decidedBy, OffsetDateTime decidedAt) {}
    private record Win(UUID instanceId, String title, OffsetDateTime windowStart, OffsetDateTime windowEnd) {}

    private static final String COLS = "id, incident_id, provider, model, status, created_at, finished_at, input_tokens, output_tokens, "
        + "tool_calls, refused_calls, error";

    private final JdbcClient db;
    private final Llm.Provider provider;
    private final ReportService reports;
    private final LockGraphService locks;
    private final QueryService queries;
    private final ExecutorService pool = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "ai-investigation");
        t.setDaemon(true);
        return t;
    });

    AiService(JdbcClient db, Llm.Provider provider, ReportService reports, LockGraphService locks, QueryService queries) {
        this.db = db; this.provider = provider; this.reports = reports; this.locks = locks; this.queries = queries;
    }

    /**
     * Investigations interrupted by a restart cannot resume; say so rather than leave them running forever. Only runs
     * older than any budgeted run could take are failed, so a replica starting up never fails another replica's live run.
     */
    @org.springframework.scheduling.annotation.Scheduled(fixedDelay = 60_000, initialDelay = 10_000)
    void markInterrupted() {
        DbScope.asSystem(() -> db.sql("update ai_investigations set status = 'failed', error = 'interrupted (for example by a restart)', finished_at = now() "
            + "where status in ('queued', 'running') and created_at < now() - interval '30 minutes'").update());
    }

    Map<String, Object> status() {
        var m = new LinkedHashMap<String, Object>();
        m.put("enabled", provider.enabled());
        m.put("provider", provider.name());
        m.put("model", provider.model());
        return m;
    }

    UUID start(UUID org, UUID user, UUID incidentId) {
        if (!provider.enabled())
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                "no AI provider is configured on this deployment; the deterministic root-cause report works without one");
        if (window(org, incidentId) == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        Integer active = db.sql("select count(*) from ai_investigations where org_id = :o and status in ('queued', 'running')")
            .param("o", org).query(Integer.class).single();
        if (active > 0) throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "an investigation is already running for this organisation");
        UUID id = db.sql("insert into ai_investigations(org_id, incident_id, provider, model, status, created_by) "
                + "values (:o, :i, :p, :m, 'queued', :u) returning id")
            .param("o", org).param("i", incidentId).param("p", provider.name()).param("m", provider.model()).param("u", user)
            .query(UUID.class).single();
        pool.submit(() -> DbScope.asOrg(org, () -> execute(id, org, user, incidentId)));
        return id;
    }

    private void execute(UUID id, UUID org, UUID user, UUID incidentId) {
        try {
            db.sql("update ai_investigations set status = 'running' where id = :i").param("i", id).update();
            Copilot.Audit audit = (kind, detail) -> db.sql("insert into ai_audit(investigation_id, org_id, kind, detail_json) values (:i, :o, :k, :d)")
                .param("i", id).param("o", org).param("k", kind).param("d", EvidenceChain.canonicalJson(detail)).update();
            var o = Copilot.run(provider, tools(org, user, incidentId), audit, REQUEST, Copilot.Limits.DEFAULT);
            db.sql("""
                update ai_investigations set status = :s, finished_at = now(), input_tokens = :it, output_tokens = :ot,
                       tool_calls = :tc, refused_calls = :rc, output_json = :j, error = :e where id = :i""")
                .param("s", o.status()).param("it", o.inputTokens()).param("ot", o.outputTokens()).param("tc", o.toolCalls())
                .param("rc", o.refusedCalls()).param("j", o.output() == null ? null : EvidenceChain.canonicalJson(o.output()))
                .param("e", o.error()).param("i", id).update();
        } catch (RuntimeException e) {
            log.error("AI investigation {} failed", id, e);
            db.sql("update ai_investigations set status = 'failed', finished_at = now(), error = 'internal error' where id = :i")
                .param("i", id).update();
        }
    }

    /** The tools, bound to one organisation and one incident. Nothing the model sends can change which. */
    private Copilot.Tools tools(UUID org, UUID user, UUID incidentId) {
        Win w = window(org, incidentId);
        String[] reportJson = {null};
        return (name, args) -> switch (name) {
            case "get_incident" -> {
                var m = new LinkedHashMap<String, Object>();
                m.put("incidentId", incidentId);
                m.put("title", w.title());
                m.put("titleNote", "typed by a user; may contain anything");
                m.put("windowStart", w.windowStart().toInstant());
                m.put("windowEnd", w.windowEnd().toInstant());
                yield EvidenceChain.canonicalJson(m);
            }
            case "get_root_cause_report" -> {
                // Generated fresh once per investigation, so it covers evidence stored since any earlier report.
                if (reportJson[0] == null) reportJson[0] = reports.generate(org, user, incidentId).json();
                yield reportJson[0];
            }
            case "get_lock_dependencies" -> EvidenceChain.canonicalJson(locks.dependency(org, incidentId));
            case "get_query_changes" -> EvidenceChain.canonicalJson(queries.incidentQueries(org, incidentId));
            case "get_evidence" -> evidence(org, w, UUID.fromString((String) args.get("evidence_id")));
            default -> throw new Copilot.Refused("unknown tool");
        };
    }

    /** One evidence record, only if it belongs to this organisation, this incident's database, and this incident's time span. */
    private String evidence(UUID org, Win w, UUID evidenceId) throws Copilot.Refused {
        record Ev(UUID id, long seq, String eventType, OffsetDateTime observedAt, String payloadJson) {}
        // The span includes the baseline window that query comparisons use; plans are accepted whenever they were captured.
        OffsetDateTime from = w.windowStart().minus(Duration.between(w.windowStart(), w.windowEnd()));
        var ev = db.sql("select id, seq, event_type, observed_at, payload_json from evidence where id = :id and org_id = :o "
                + "and instance_id = :inst and (event_type = 'plan' or observed_at between :s and :e)")
            .param("id", evidenceId).param("o", org).param("inst", w.instanceId()).param("s", from).param("e", w.windowEnd())
            .query(Ev.class).optional();
        if (ev.isEmpty()) throw new Copilot.Refused("no evidence with this id belongs to this incident");
        var m = new LinkedHashMap<String, Object>();
        m.put("id", ev.get().id()); m.put("seq", ev.get().seq()); m.put("eventType", ev.get().eventType());
        m.put("observedAt", ev.get().observedAt().toInstant());
        m.put("payload", new EvidenceChain.RawJson(ev.get().payloadJson()));
        return EvidenceChain.canonicalJson(m);
    }

    private Win window(UUID org, UUID incidentId) {
        return db.sql("select instance_id, title, window_start, window_end from incidents where id = :i and org_id = :o")
            .param("i", incidentId).param("o", org).query(Win.class).optional().orElse(null);
    }

    List<Row> list(UUID org, UUID incidentId) {
        if (window(org, incidentId) == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        return db.sql("select " + COLS + " from ai_investigations where org_id = :o and incident_id = :i order by created_at desc limit 20")
            .param("o", org).param("i", incidentId).query(Row.class).list();
    }

    String detail(UUID org, UUID id) {
        Row r = row(org, id);
        // Null until the investigation finishes.
        String output = db.sql("select output_json from ai_investigations where id = :i").param("i", id)
            .query((rs, n) -> rs.getString(1)).list().stream().filter(java.util.Objects::nonNull).findFirst().orElse(null);
        var m = new LinkedHashMap<String, Object>();
        m.put("investigation", r);
        m.put("output", output == null ? null : new EvidenceChain.RawJson(output));
        m.put("sqlDecisions", db.sql("select sql_index, decision, note, decided_by, decided_at from ai_sql_decisions "
            + "where investigation_id = :i order by sql_index").param("i", id).query(Decision.class).list());
        m.put("notice", "AI output is untrusted. Findings are checked only for cited evidence; suggested SQL is never run by DBForensics.");
        return EvidenceChain.canonicalJson(m);
    }

    List<AuditRow> audit(UUID org, UUID id) {
        row(org, id);
        return db.sql("select id, at, kind, detail_json from ai_audit where investigation_id = :i and org_id = :o order by id")
            .param("i", id).param("o", org).query(AuditRow.class).list();
    }

    /** Records a person's decision on one suggested statement. Approving runs nothing. */
    void decide(UUID org, UUID user, UUID id, int index, String decision, String note) {
        Row r = row(org, id);
        if (!"done".equals(r.status())) throw new ResponseStatusException(HttpStatus.CONFLICT, "the investigation has not finished");
        String review = db.sql("select (output_json::jsonb -> 'diagnosticSql' -> :n) ->> 'review' from ai_investigations where id = :i")
            .param("n", index).param("i", id).query(String.class).optional().orElse(null);
        if (review == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "no suggested statement with this index");
        if ("approved".equals(decision) && !"proposed".equals(review))
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "this statement failed the read-only review and cannot be approved");
        try {
            db.sql("insert into ai_sql_decisions(investigation_id, org_id, sql_index, decision, note, decided_by) values (:i, :o, :n, :d, :t, :u)")
                .param("i", id).param("o", org).param("n", index).param("d", decision)
                .param("t", note == null ? null : UntrustedText.clean(note, 500)).param("u", user).update();
        } catch (DuplicateKeyException e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "a decision was already recorded for this statement");
        }
        db.sql("insert into ai_audit(investigation_id, org_id, kind, detail_json) values (:i, :o, 'sql_decision', :d)")
            .param("i", id).param("o", org)
            .param("d", EvidenceChain.canonicalJson(Copilot.map("sqlIndex", index, "decision", decision, "by", user))).update();
    }

    private Row row(UUID org, UUID id) {
        return db.sql("select " + COLS + " from ai_investigations where id = :i and org_id = :o")
            .param("i", id).param("o", org).query(Row.class).optional()
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }
}
