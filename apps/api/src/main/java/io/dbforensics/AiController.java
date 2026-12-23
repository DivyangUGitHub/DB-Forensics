package io.dbforensics;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

/** The optional AI copilot. Everything here works on stored evidence; nothing reaches a monitored database. */
@RestController
@RequestMapping("/api/v1/ai")
class AiController {
    record DecisionReq(@NotBlank @Pattern(regexp = "^(approved|rejected)$") String decision, @Size(max = 500) String note) {}

    private final AiService service;
    private final Tenants tenants;

    AiController(AiService service, Tenants tenants) { this.service = service; this.tenants = tenants; }

    @Policy.Requires("ai.read")

    @GetMapping("/status")
    Map<String, Object> status() { return service.status(); }

    @Policy.Requires("ai.investigate")

    @PostMapping("/incidents/{id}/investigate")
    @ResponseStatus(HttpStatus.ACCEPTED)
    Map<String, Object> investigate(@PathVariable UUID id, Authentication a) {
        UUID inv = service.start(tenants.org(a), UUID.fromString(a.getName()), id);
        return Map.of("id", inv, "status", "queued");
    }

    @Policy.Requires("ai.read")

    @GetMapping("/incidents/{id}/investigations")
    List<AiService.Row> list(@PathVariable UUID id, Authentication a) { return service.list(tenants.org(a), id); }

    @Policy.Requires("ai.read")

    @GetMapping("/investigations/{id}")
    ResponseEntity<String> get(@PathVariable UUID id, Authentication a) {
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(service.detail(tenants.org(a), id));
    }

    @Policy.Requires("ai.read")

    @GetMapping("/investigations/{id}/audit")
    List<AiService.AuditRow> audit(@PathVariable UUID id, Authentication a) { return service.audit(tenants.org(a), id); }

    /** A human decision on one suggested SQL statement. Recording "approved" executes nothing. */
    @Policy.Requires("ai.sql.decide")
    @PostMapping("/investigations/{id}/sql/{index}/decision")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void decide(@PathVariable UUID id, @PathVariable @Min(0) @Max(4) int index, @Valid @RequestBody DecisionReq b, Authentication a) {
        if (index < 0 || index > 4) throw new IllegalArgumentException("index must be between 0 and 4");
        service.decide(tenants.org(a), UUID.fromString(a.getName()), id, index, b.decision(), b.note());
    }
}
