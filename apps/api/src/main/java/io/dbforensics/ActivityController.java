package io.dbforensics;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * One read-only snapshot of a monitored database. Every statement below is a fixed constant (no caller input reaches SQL),
 * bounded to 50 rows, and runs under the connector's statement timeout. Raw query text is deliberately not collected.
 */
@RestController
@RequestMapping("/api/v1/instances")
class ActivityController {
    private static final int MAX_ROWS = 50;

    private final Tenants tenants;
    private final TargetConnector connector;

    ActivityController(Tenants tenants, TargetConnector connector) {
        this.tenants = tenants; this.connector = connector;
    }

    @GetMapping("/{id}/activity")
    Map<String, Object> activity(@PathVariable UUID id, Authentication a) {
        UUID org = tenants.org(a);
        try {
            return connector.with(org, id, ActivityController::collect);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, e.getMessage());
        } catch (SQLException e) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "target query failed (SQLSTATE " + e.getSQLState() + ")");
        }
    }

    static Map<String, Object> collect(Connection c) throws SQLException {
        var out = new LinkedHashMap<String, Object>();
        out.put("collectedAt", OffsetDateTime.now().toString());
        out.put("sessionsByState", rows(c, """
            select coalesce(state, 'unknown') as state, count(*) as sessions
            from pg_stat_activity
            where datname = current_database() and backend_type = 'client backend'
            group by 1 order by 1"""));
        out.put("longTransactions", rows(c, """
            select pid, usename, state, wait_event_type, wait_event,
                   extract(epoch from now() - xact_start)::float8 as xact_seconds
            from pg_stat_activity
            where datname = current_database() and backend_type = 'client backend'
              and pid <> pg_backend_pid() and xact_start is not null
            order by xact_start limit 20"""));
        // wait_seconds is time since the blocked statement started, an upper bound on the lock wait, not the exact wait.
        out.put("blocking", rows(c, """
            select a.pid as blocked_pid, b.pid as blocking_pid,
                   extract(epoch from now() - a.query_start)::float8 as wait_seconds
            from pg_stat_activity a
            cross join lateral unnest(pg_blocking_pids(a.pid)) as b(pid)
            where a.datname = current_database()"""));
        out.put("database", rows(c, """
            select numbackends, xact_commit, xact_rollback, deadlocks, blks_read, blks_hit, temp_files, temp_bytes
            from pg_stat_database where datname = current_database()"""));

        if (rows(c, "select 1 from pg_extension where extname = 'pg_stat_statements'").isEmpty()) {
            out.put("statementsNote", "pg_stat_statements is not installed in this database");
        } else {
            try {
                out.put("topStatements", rows(c, """
                    select queryid::text as queryid, calls,
                           round(total_exec_time::numeric, 2) as total_ms,
                           round(mean_exec_time::numeric, 2) as mean_ms, rows
                    from pg_stat_statements
                    where dbid = (select oid from pg_database where datname = current_database())
                    order by total_exec_time desc limit 20"""));
            } catch (SQLException e) {
                out.put("statementsNote", "pg_stat_statements is installed but not readable (SQLSTATE " + e.getSQLState()
                    + "); check shared_preload_libraries and privileges");
            }
        }
        return out;
    }

    private static List<Map<String, Object>> rows(Connection c, String sql) throws SQLException {
        try (var st = c.createStatement(); var rs = st.executeQuery(sql)) {
            var md = rs.getMetaData();
            var out = new ArrayList<Map<String, Object>>();
            while (out.size() < MAX_ROWS && rs.next()) {
                var m = new LinkedHashMap<String, Object>();
                for (int i = 1; i <= md.getColumnCount(); i++) m.put(md.getColumnLabel(i), rs.getObject(i));
                out.add(m);
            }
            return out;
        }
    }
}
