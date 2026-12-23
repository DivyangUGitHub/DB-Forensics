package io.dbforensics;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/v1/incidents")
class IncidentController {
    record NewIncident(@NotNull UUID instanceId, @NotBlank @Size(max = 200) String title,
                       @NotNull Instant windowStart, @NotNull Instant windowEnd) {}

    record Incident(UUID id, UUID instanceId, String title, OffsetDateTime windowStart, OffsetDateTime windowEnd,
                    OffsetDateTime createdAt) {}

    /** One stored snapshot, summarised. Values are read from the stored payload; nothing is inferred. */
    record Point(UUID id, long seq, OffsetDateTime observedAt, String hash, Integer blockedSessions,
                 Double longestXactSeconds, Long deadlocks) {}

    private static final String COLS = "id, instance_id, title, window_start, window_end, created_at";
    private static final int MAX_POINTS = 2000; // shortcut: no paging yet, so a window is capped here

    private final JdbcClient db;
    private final Tenants tenants;

    IncidentController(JdbcClient db, Tenants tenants) { this.db = db; this.tenants = tenants; }

    @Policy.Requires("incident.write")

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    Incident create(@Valid @RequestBody NewIncident b, Authentication a) {
        UUID org = tenants.org(a);
        if (!b.windowEnd().isAfter(b.windowStart())) throw new IllegalArgumentException("windowEnd must be after windowStart");
        if (Duration.between(b.windowStart(), b.windowEnd()).compareTo(Duration.ofHours(24)) > 0)
            throw new IllegalArgumentException("an incident window is limited to 24 hours");
        Integer owned = db.sql("select count(*) from db_instances where id = :i and org_id = :o")
            .param("i", b.instanceId()).param("o", org).query(Integer.class).single();
        if (owned == 0) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "instance not found");
        return db.sql("insert into incidents(org_id, instance_id, title, window_start, window_end, created_by) "
                + "values (:o, :i, :t, :s, :e, :u) returning " + COLS)
            .param("o", org).param("i", b.instanceId()).param("t", b.title())
            .param("s", OffsetDateTime.ofInstant(b.windowStart(), ZoneOffset.UTC))
            .param("e", OffsetDateTime.ofInstant(b.windowEnd(), ZoneOffset.UTC))
            .param("u", UUID.fromString(a.getName())).query(Incident.class).single();
    }

    @Policy.Requires("incident.read")

    @GetMapping
    List<Incident> list(Authentication a) {
        return db.sql("select " + COLS + " from incidents where org_id = :o order by created_at desc limit 50")
            .param("o", tenants.org(a)).query(Incident.class).list();
    }

    @Policy.Requires("incident.read")

    @GetMapping("/{id}/timeline")
    List<Point> timeline(@PathVariable UUID id, Authentication a) {
        UUID org = tenants.org(a);
        Incident inc = db.sql("select " + COLS + " from incidents where id = :i and org_id = :o")
            .param("i", id).param("o", org).query(Incident.class).optional()
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        return db.sql("""
            select id, seq, observed_at, hash,
                   jsonb_array_length(payload_json::jsonb -> 'blocking') as blocked_sessions,
                   (select max((x ->> 'xact_seconds')::float8)
                      from jsonb_array_elements(coalesce(payload_json::jsonb -> 'longTransactions', '[]'::jsonb)) x) as longest_xact_seconds,
                   (payload_json::jsonb #>> '{database,0,deadlocks}')::bigint as deadlocks
            from evidence
            where instance_id = :i and org_id = :o and event_type = 'snapshot' and observed_at between :s and :e
            order by seq limit\s""" + MAX_POINTS)
            .param("i", inc.instanceId()).param("o", org).param("s", inc.windowStart()).param("e", inc.windowEnd())
            .query(Point.class).list();
    }
}
