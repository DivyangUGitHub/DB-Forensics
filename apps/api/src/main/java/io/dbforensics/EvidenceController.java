package io.dbforensics;

import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/v1")
class EvidenceController {
    record CollectResult(UUID evidenceId, long seq) {}

    record Row(UUID id, UUID instanceId, long seq, String eventType, OffsetDateTime observedAt, OffsetDateTime collectedAt,
               String source, int schemaVersion, String payloadJson, String payloadSha256, String prevHash, String hash) {}

    private static final String COLS = "id, instance_id, seq, event_type, observed_at, collected_at, source, schema_version, "
        + "payload_json, payload_sha256, prev_hash, hash";

    private final JdbcClient db;
    private final Tenants tenants;
    private final Collector collector;

    EvidenceController(JdbcClient db, Tenants tenants, Collector collector) {
        this.db = db; this.tenants = tenants; this.collector = collector;
    }

    @PostMapping("/instances/{id}/collectors/start")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void start(@PathVariable UUID id, Authentication a) { setCollecting(id, a, true); }

    @PostMapping("/instances/{id}/collectors/stop")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void stop(@PathVariable UUID id, Authentication a) { setCollecting(id, a, false); }

    private void setCollecting(UUID id, Authentication a, boolean on) {
        int n = db.sql("update db_instances set collecting = :c where id = :i and org_id = :o")
            .param("c", on).param("i", id).param("o", tenants.org(a)).update();
        if (n == 0) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
    }

    /** One snapshot, appended to the evidence chain right now. */
    @PostMapping("/instances/{id}/collect")
    CollectResult collect(@PathVariable UUID id, Authentication a) {
        UUID org = tenants.org(a);
        try {
            var rec = collector.collectNow(org, id);
            return new CollectResult(rec.id(), rec.seq());
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, e.getMessage());
        } catch (SQLException e) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "target query failed (SQLSTATE " + e.getSQLState() + ")");
        }
    }

    /** One evidence record with its full payload. The payload is returned exactly as stored and hashed. */
    @GetMapping("/evidence/{id}")
    ResponseEntity<String> evidence(@PathVariable UUID id, Authentication a) {
        Row r = db.sql("select " + COLS + " from evidence where id = :i and org_id = :o")
            .param("i", id).param("o", tenants.org(a)).query(Row.class).optional()
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        var m = new LinkedHashMap<String, Object>();
        m.put("id", r.id()); m.put("instanceId", r.instanceId()); m.put("seq", r.seq());
        m.put("eventType", r.eventType()); m.put("observedAt", r.observedAt().toInstant().toString());
        m.put("collectedAt", r.collectedAt().toInstant().toString()); m.put("source", r.source());
        m.put("schemaVersion", r.schemaVersion()); m.put("payloadSha256", r.payloadSha256());
        m.put("prevHash", r.prevHash()); m.put("hash", r.hash());
        m.put("payload", new EvidenceChain.RawJson(r.payloadJson()));
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(EvidenceChain.canonicalJson(m));
    }

    /** Recomputes the whole chain. Detects edited, reordered or removed records (and a removed head), not a rewritten chain. */
    // shortcut: loads the full chain into memory; page it, and add signed checkpoints, with retention work.
    @GetMapping("/instances/{id}/evidence/verify")
    Map<String, Object> verify(@PathVariable UUID id, Authentication a) {
        UUID org = tenants.org(a);
        List<Row> rows = db.sql("select " + COLS + " from evidence where instance_id = :i and org_id = :o order by seq")
            .param("i", id).param("o", org).query(Row.class).list();

        String prev = EvidenceChain.GENESIS;
        long expectedSeq = 1;
        var out = new LinkedHashMap<String, Object>();
        for (Row r : rows) {
            String problem = null;
            if (r.seq() != expectedSeq) problem = "sequence gap: expected " + expectedSeq;
            else if (!r.prevHash().equals(prev)) problem = "chain link does not match the previous record";
            else if (!EvidenceChain.sha256Hex(r.payloadJson()).equals(r.payloadSha256())) problem = "payload does not match its checksum";
            else if (!EvidenceChain.recordHash(prev, id.toString(), r.seq(), r.eventType(), r.observedAt().toInstant().toString(),
                r.schemaVersion(), r.payloadSha256()).equals(r.hash())) problem = "record hash does not match its contents";
            if (problem != null) {
                out.put("ok", false); out.put("records", rows.size()); out.put("brokenAtSeq", r.seq()); out.put("problem", problem);
                return out;
            }
            prev = r.hash();
            expectedSeq++;
        }
        out.put("ok", true); out.put("records", rows.size());
        out.put("headHash", rows.isEmpty() ? null : prev);
        return out;
    }
}
