package io.dbforensics;

import java.sql.SQLException;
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
@RequestMapping("/api/v1/instances")
class ActivityController {
    private final Tenants tenants;
    private final Collector collector;

    ActivityController(Tenants tenants, Collector collector) {
        this.tenants = tenants; this.collector = collector;
    }

    /** Live look, nothing is stored. */
    @Policy.Requires("evidence.read")
    @GetMapping("/{id}/activity")
    Map<String, Object> activity(@PathVariable UUID id, Authentication a) {
        UUID org = tenants.org(a);
        try {
            return collector.snapshot(org, id);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, e.getMessage());
        } catch (SQLException e) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "target query failed (SQLSTATE " + e.getSQLState() + ")");
        }
    }
}
