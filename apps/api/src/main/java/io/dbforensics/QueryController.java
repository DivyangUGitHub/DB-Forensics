package io.dbforensics;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import java.sql.SQLException;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/v1")
class QueryController {
    record PlanRequest(@NotBlank @Pattern(regexp = "^-?[0-9]{1,19}$") String queryId) {}

    private final QueryService service;
    private final Tenants tenants;

    QueryController(QueryService service, Tenants tenants) { this.service = service; this.tenants = tenants; }

    @Policy.Requires("query.read")

    @GetMapping("/incidents/{id}/queries")
    Map<String, Object> queries(@PathVariable UUID id, Authentication a) {
        var r = service.incidentQueries(tenants.org(a), id);
        if (r == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        return r;
    }

    @Policy.Requires("plan.capture")

    @PostMapping("/instances/{id}/plans")
    @ResponseStatus(HttpStatus.CREATED)
    Map<String, Object> capture(@PathVariable UUID id, @Valid @RequestBody PlanRequest b, Authentication a) {
        UUID org = tenants.org(a);
        long queryId = Long.parseLong(b.queryId()); // out of range becomes a 400
        try {
            var r = service.capturePlan(org, id, queryId);
            if (r == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "the server has no statement with this queryid");
            return r;
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, e.getMessage());
        } catch (SQLException e) {
            if ("42P01".equals(e.getSQLState()))
                throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "pg_stat_statements is not installed on the target");
            if ("42501".equals(e.getSQLState()))
                // EXPLAIN needs the same privileges as the statement itself: SELECT on every table it reads.
                throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "the monitoring role lacks privilege on a table this "
                    + "query uses; planning needs SELECT on those tables (grant it read-only, never write access)");
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "planning failed (SQLSTATE " + e.getSQLState() + ")");
        }
    }

    @Policy.Requires("query.read")

    @GetMapping("/evidence/{id}/plan-summary")
    Map<String, Object> planSummary(@PathVariable UUID id, Authentication a) {
        var r = service.planSummary(tenants.org(a), id);
        if (r == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        return r;
    }
}
