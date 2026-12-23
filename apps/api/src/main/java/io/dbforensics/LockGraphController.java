package io.dbforensics;

import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/v1")
class LockGraphController {
    private final LockGraphService service;
    private final Tenants tenants;

    LockGraphController(LockGraphService service, Tenants tenants) { this.service = service; this.tenants = tenants; }

    @Policy.Requires("evidence.read")

    @GetMapping("/evidence/{id}/lock-graph")
    Map<String, Object> lockGraph(@PathVariable UUID id, Authentication a) {
        var g = service.graph(tenants.org(a), id);
        if (g == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        return g;
    }

    @Policy.Requires("incident.read")

    @GetMapping("/incidents/{id}/dependency-graph")
    Map<String, Object> dependencyGraph(@PathVariable UUID id, Authentication a) {
        var g = service.dependency(tenants.org(a), id);
        if (g == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        return g;
    }
}
