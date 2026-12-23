package io.dbforensics;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Keeps month partitions ahead of the clock and applies the retention period (migration V10). Both steps are database
 * functions owned by the schema owner; this job only triggers them. Every removed run of records is checkpointed in the
 * database and recorded in the organisation's security log, so the remaining chain still verifies and the removal itself is
 * tamper-evident.
 */
@Component
class EvidenceRetention {
    private static final Logger log = LoggerFactory.getLogger(EvidenceRetention.class);

    record Removed(UUID orgId, UUID instanceId, long seq, String hash, long removed, String partition) {}

    record Status(int retentionDays, int partitions, String oldestPartition, String newestPartition, long checkpoints) {}

    private final JdbcClient db;
    private final TransactionTemplate tx;
    private final SecurityLog security;

    private final ObservationRegistry observations;

    EvidenceRetention(JdbcClient db, TransactionTemplate tx, SecurityLog security, ObservationRegistry observations) {
        this.db = db; this.tx = tx; this.security = security; this.observations = observations;
    }

    @EventListener(ApplicationReadyEvent.class)
    void onStart() { run(); }

    @Scheduled(fixedDelayString = "${dbf.evidence-maintenance-interval-ms:3600000}", initialDelayString = "${dbf.evidence-maintenance-interval-ms:3600000}")
    void scheduled() { run(); }

    /** Returns what was removed. Safe to call concurrently from several replicas: the functions serialise themselves. */
    List<Removed> run() {
        return Observation.createNotStarted("dbf.evidence.maintenance", observations).contextualName("evidence partitions and retention")
            .observe(this::maintain);
    }

    private List<Removed> maintain() {
        try {
            return DbScope.asSystem(() -> {
                Integer made = tx.execute(s -> db.sql("select evidence_ensure_partitions(now(), 2)").query(Integer.class).single());
                if (made != null && made > 0) log.info("created {} evidence partition(s)", made);
                List<Removed> removed = tx.execute(s -> db.sql("select * from evidence_apply_retention()").query(Removed.class).list());
                for (Removed r : removed) {
                    var d = new LinkedHashMap<String, Object>();
                    d.put("instance", r.instanceId().toString());
                    d.put("throughSeq", r.seq());
                    d.put("checkpointHash", r.hash());
                    d.put("records", r.removed());
                    d.put("partition", r.partition());
                    security.record("EVIDENCE_EXPIRED", r.orgId(), null, r.instanceId().toString(), null, d);
                }
                if (!removed.isEmpty()) log.info("evidence retention removed {} instance run(s)", removed.size());
                return removed;
            });
        } catch (RuntimeException e) {
            // Collection keeps working on the partitions that exist; the next run retries.
            log.error("evidence partition maintenance failed: {}", e.toString());
            return List.of();
        }
    }

    /** Partition layout is deployment-wide; the checkpoint count is the organisation's own. */
    Status status(UUID org) {
        return DbScope.asSystem(() -> {
            int days = db.sql("select retention_days from evidence_policy").query(Integer.class).single();
            List<String> parts = db.sql("""
                    select c.relname from pg_inherits i join pg_class c on c.oid = i.inhrelid
                    where i.inhparent = 'evidence'::regclass order by c.relname""").query(String.class).list();
            long cps = db.sql("select count(*) from evidence_checkpoints where org_id = :o").param("o", org).query(Long.class).single();
            return new Status(days, parts.size(), parts.isEmpty() ? null : parts.getFirst(),
                parts.isEmpty() ? null : parts.getLast(), cps);
        });
    }

    Map<String, Object> statusMap(UUID org) {
        Status s = status(org);
        var m = new LinkedHashMap<String, Object>();
        m.put("retentionDays", s.retentionDays());
        m.put("partitions", s.partitions());
        m.put("oldestPartition", s.oldestPartition());
        m.put("newestPartition", s.newestPartition());
        m.put("checkpoints", s.checkpoints());
        return m;
    }
}
