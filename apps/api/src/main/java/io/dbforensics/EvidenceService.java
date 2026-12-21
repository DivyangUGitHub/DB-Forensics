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

    record Verification(boolean ok, int records, String headHash, Long brokenAtSeq, String problem) {}

    private record Link(long seq, String eventType, java.time.OffsetDateTime observedAt, int schemaVersion, String payloadJson,
                        String payloadSha256, String prevHash, String hash) {}

    private final JdbcClient db;

    EvidenceService(JdbcClient db) { this.db = db; }

    /** Recomputes an instance's whole chain. Detects edited, reordered or removed records (and a removed head), not a rewritten chain. */
    // shortcut: loads the full chain into memory; page it, and add signed checkpoints, with retention work.
    Verification verify(UUID org, UUID instance) {
        List<Link> rows = db.sql("select seq, event_type, observed_at, schema_version, payload_json, payload_sha256, prev_hash, hash "
                + "from evidence where instance_id = :i and org_id = :o order by seq")
            .param("i", instance).param("o", org).query(Link.class).list();
        String prev = EvidenceChain.GENESIS;
        long expectedSeq = 1;
        for (Link r : rows) {
            String problem = null;
            if (r.seq() != expectedSeq) problem = "sequence gap: expected " + expectedSeq;
            else if (!r.prevHash().equals(prev)) problem = "chain link does not match the previous record";
            else if (!EvidenceChain.sha256Hex(r.payloadJson()).equals(r.payloadSha256())) problem = "payload does not match its checksum";
            else if (!EvidenceChain.recordHash(prev, instance.toString(), r.seq(), r.eventType(), r.observedAt().toInstant().toString(),
                r.schemaVersion(), r.payloadSha256()).equals(r.hash())) problem = "record hash does not match its contents";
            if (problem != null) return new Verification(false, rows.size(), null, r.seq(), problem);
            prev = r.hash();
            expectedSeq++;
        }
        return new Verification(true, rows.size(), rows.isEmpty() ? null : prev, null, null);
    }

    /** observedAt must already be truncated to microseconds, the precision PostgreSQL stores. */
    @Transactional
    Rec record(UUID org, UUID instance, String eventType, Instant observedAt, String source, Map<String, Object> payload) {
        // Serialise writers per instance so seq and prev_hash form one unbroken chain.
        db.sql("select 1 from (select pg_advisory_xact_lock(hashtext(:k))) s").param("k", instance.toString())
            .query(Integer.class).single();
        List<Object[]> last = db.sql("select seq, hash from evidence where instance_id = :i order by seq desc limit 1")
            .param("i", instance).query((rs, n) -> new Object[] {rs.getLong(1), rs.getString(2)}).list();
        long seq = last.isEmpty() ? 1 : (Long) last.get(0)[0] + 1;
        String prev = last.isEmpty() ? EvidenceChain.GENESIS : (String) last.get(0)[1];

        String json = EvidenceChain.canonicalJson(payload);
        String payloadSha = EvidenceChain.sha256Hex(json);
        String hash = EvidenceChain.recordHash(prev, instance.toString(), seq, eventType,
            observedAt.toString(), SCHEMA_VERSION, payloadSha);

        UUID id = db.sql("""
            insert into evidence(org_id, instance_id, seq, event_type, observed_at, source, schema_version,
                                 payload_json, payload_sha256, prev_hash, hash)
            values (:o, :i, :s, :t, :at, :src, :v, :p, :ps, :ph, :h) returning id""")
            .param("o", org).param("i", instance).param("s", seq).param("t", eventType)
            .param("at", java.time.OffsetDateTime.ofInstant(observedAt, java.time.ZoneOffset.UTC))
            .param("src", source).param("v", SCHEMA_VERSION).param("p", json).param("ps", payloadSha)
            .param("ph", prev).param("h", hash).query(UUID.class).single();
        return new Rec(id, seq, hash);
    }
}
