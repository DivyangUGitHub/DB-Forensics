package io.dbforensics;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
class EvidenceService {
    static final int SCHEMA_VERSION = 1;

    record Rec(UUID id, long seq, String hash) {}

    /**
     * records counts the records still stored; prunedThroughSeq is the last record removed by retention (null if none), and
     * the remaining chain is checked from that checkpoint's hash.
     */
    record Verification(boolean ok, long records, String headHash, Long brokenAtSeq, String problem, Long prunedThroughSeq) {}

    private record Link(long seq, String eventType, java.time.OffsetDateTime observedAt, java.time.OffsetDateTime collectedAt,
                        int schemaVersion, String payloadJson, String payloadSha256, String prevHash, String hash) {}

    private record Checkpoint(long seq, String hash) {}

    private static final int PAGE = 500;

    private final JdbcClient db;

    EvidenceService(JdbcClient db) { this.db = db; }

    /**
     * Recomputes an instance's chain from genesis, or from the newest retention checkpoint. Detects edited, reordered or
     * removed records (and a removed head), not a rewritten chain. Reads in pages, so memory does not grow with the chain.
     */
    Verification verify(UUID org, UUID instance) {
        Checkpoint cp = db.sql("select seq, hash from evidence_checkpoints where instance_id = :i and org_id = :o "
                + "order by seq desc limit 1")
            .param("i", instance).param("o", org).query(Checkpoint.class).optional().orElse(null);
        String prev = cp == null ? EvidenceChain.GENESIS : cp.hash();
        long expectedSeq = cp == null ? 1 : cp.seq() + 1;
        Long pruned = cp == null ? null : cp.seq();
        java.time.OffsetDateTime lastCollected = null;
        long checked = 0;
        long after = expectedSeq - 1;
        while (true) {
            List<Link> rows = db.sql("select seq, event_type, observed_at, collected_at, schema_version, payload_json, "
                    + "payload_sha256, prev_hash, hash from evidence where instance_id = :i and org_id = :o and seq > :after "
                    + "order by seq limit " + PAGE)
                .param("i", instance).param("o", org).param("after", after).query(Link.class).list();
            for (Link r : rows) {
                String problem = null;
                if (r.seq() != expectedSeq) problem = "sequence gap: expected " + expectedSeq;
                else if (!r.prevHash().equals(prev)) problem = "chain link does not match the previous record";
                else if (!EvidenceChain.sha256Hex(r.payloadJson()).equals(r.payloadSha256())) problem = "payload does not match its checksum";
                else if (!EvidenceChain.recordHash(prev, instance.toString(), r.seq(), r.eventType(), r.observedAt().toInstant().toString(),
                    r.schemaVersion(), r.payloadSha256()).equals(r.hash())) problem = "record hash does not match its contents";
                else if (lastCollected != null && !r.collectedAt().isAfter(lastCollected))
                    problem = "collection time does not increase with the sequence";
                if (problem != null) return new Verification(false, checked, null, r.seq(), problem, pruned);
                prev = r.hash();
                lastCollected = r.collectedAt();
                expectedSeq++;
                checked++;
            }
            if (rows.size() < PAGE) break;
            after = rows.get(rows.size() - 1).seq();
        }
        // A duplicate seq would sort next to its twin and show up above as a gap, except a duplicate of the head.
        long stored = db.sql("select count(*) from evidence where instance_id = :i and org_id = :o")
            .param("i", instance).param("o", org).query(Long.class).single();
        if (stored != checked) return new Verification(false, checked, null, expectedSeq - 1, "a sequence number is stored twice", pruned);
        return new Verification(true, checked, checked == 0 ? (cp == null ? null : prev) : prev, null, null, pruned);
    }

    /** observedAt must already be truncated to microseconds, the precision PostgreSQL stores. */
    @Transactional
    Rec record(UUID org, UUID instance, String eventType, Instant observedAt, String source, Map<String, Object> payload) {
        // Serialise writers per instance so seq and prev_hash form one unbroken chain.
        db.sql("select 1 from (select pg_advisory_xact_lock(hashtext(:k))) s").param("k", instance.toString())
            .query(Integer.class).single();
        List<Object[]> last = db.sql("select seq, hash, collected_at from evidence where instance_id = :i order by seq desc limit 1")
            .param("i", instance)
            .query((rs, n) -> new Object[] {rs.getLong(1), rs.getString(2), rs.getObject(3, java.time.OffsetDateTime.class)}).list();
        long seq;
        String prev;
        java.time.OffsetDateTime prevCollected;
        if (last.isEmpty()) {
            // After retention removed every record, the chain continues from the checkpoint.
            var cp = db.sql("select seq, hash from evidence_checkpoints where instance_id = :i order by seq desc limit 1")
                .param("i", instance).query(Checkpoint.class).optional();
            seq = cp.map(c -> c.seq() + 1).orElse(1L);
            prev = cp.map(Checkpoint::hash).orElse(EvidenceChain.GENESIS);
            prevCollected = null;
        } else {
            seq = (Long) last.get(0)[0] + 1;
            prev = (String) last.get(0)[1];
            prevCollected = (java.time.OffsetDateTime) last.get(0)[2];
        }

        String json = EvidenceChain.canonicalJson(payload);
        String payloadSha = EvidenceChain.sha256Hex(json);
        String hash = EvidenceChain.recordHash(prev, instance.toString(), seq, eventType,
            observedAt.toString(), SCHEMA_VERSION, payloadSha);

        UUID id = db.sql("""
            insert into evidence(org_id, instance_id, seq, event_type, observed_at, collected_at, source, schema_version,
                                 payload_json, payload_sha256, prev_hash, hash)
            values (:o, :i, :s, :t, :at, greatest(clock_timestamp(), cast(:pc as timestamptz) + interval '1 microsecond'),
                    :src, :v, :p, :ps, :ph, :h) returning id""")
            .param("o", org).param("i", instance).param("s", seq).param("t", eventType)
            .param("at", java.time.OffsetDateTime.ofInstant(observedAt, java.time.ZoneOffset.UTC))
            .param("pc", prevCollected).param("src", source).param("v", SCHEMA_VERSION).param("p", json).param("ps", payloadSha)
            .param("ph", prev).param("h", hash).query(UUID.class).single();
        return new Rec(id, seq, hash);
    }
}
