package io.dbforensics;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/v1/replays")
class ReplayController {
    record NewReplay(@NotBlank @Pattern(regexp = "^(LOCK_CHAIN|DEADLOCK|SLOW_QUERY)$") String scenario,
                     Long seed, @Min(2) @Max(5) Integer depth, @Min(1) @Max(3) Integer repeat, UUID incidentId) {}

    private final ReplayService service;
    private final Tenants tenants;

    ReplayController(ReplayService service, Tenants tenants) { this.service = service; this.tenants = tenants; }

    /** Queues a replay and returns at once; poll GET /replays/{id}. */
    @Policy.Requires("replay.run")
    @PostMapping
    @ResponseStatus(HttpStatus.ACCEPTED)
    Map<String, Object> start(@Valid @RequestBody NewReplay b, Authentication a) {
        UUID id = service.start(tenants.org(a), UUID.fromString(a.getName()),
            new ReplayService.Req(b.scenario(), b.seed(), b.depth(), b.repeat(), b.incidentId()));
        return Map.of("id", id, "status", "queued");
    }

    @Policy.Requires("replay.read")

    @GetMapping
    List<ReplayService.Row> list(Authentication a) { return service.list(tenants.org(a)); }

    @Policy.Requires("replay.read")

    @GetMapping("/{id}")
    ResponseEntity<String> get(@PathVariable UUID id, Authentication a) {
        String json = service.detail(tenants.org(a), id);
        if (json == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(json);
    }
}
