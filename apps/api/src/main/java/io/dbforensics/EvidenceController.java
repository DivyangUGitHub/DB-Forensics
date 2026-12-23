package io.dbforensics;

import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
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
    private final EvidenceService evidence;

    EvidenceController(JdbcClient db, Tenants tenants, Collector collector, EvidenceService evidence) {
        this.db = db; this.tenants = tenants; this.collector = collector; this.evidence = evidence;
    }

    @Policy.Requires("collector.control")

    @PostMapping("/instances/{id}/collectors/start")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void start(@PathVariable UUID id, Authentication a) { setCollecting(id, a, true); }

    @Policy.Requires("collector.control")

    @PostMapping("/instances/{id}/collectors/stop")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void stop(@PathVariable UUID id, Authentication a) { setCollecting(id, a, false); }

    private void setCollecting(UUID id, Authentication a, boolean on) {
        int n = db.sql("update db_instances set collecting = :c where id = :i and org_id = :o")
            .param("c", on).param("i", id).param("o", tenants.org(a)).update();
        if (n == 0) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
    }

    /** One snapshot, appended to the evidence chain right now. */
    @Policy.Requires("collector.control")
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
    @Policy.Requires("evidence.read")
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

    @Policy.Requires("evidence.read")

    @GetMapping("/instances/{id}/evidence/verify")
    Map<String, Object> verify(@PathVariable UUID id, Authentication a) {
        var v = evidence.verify(tenants.org(a), id);
        var out = new LinkedHashMap<String, Object>();
        out.put("ok", v.ok()); out.put("records", v.records());
        if (v.prunedThroughSeq() != null) out.put("prunedThroughSeq", v.prunedThroughSeq());
        if (v.ok()) out.put("headHash", v.headHash());
        else { out.put("brokenAtSeq", v.brokenAtSeq()); out.put("problem", v.problem()); }
        return out;
    }
}
