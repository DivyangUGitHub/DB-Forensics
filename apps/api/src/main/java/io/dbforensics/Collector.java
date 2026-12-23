package io.dbforensics;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Reads one read-only snapshot of a monitored database. Every statement is a fixed constant (no caller input reaches SQL),
 * bounded to 50 rows, and runs under the connector's statement timeout. Raw query text is deliberately not collected.
 */
@Component
class Collector {
    private static final int MAX_ROWS = 50;
    static final String SOURCES = "pg_stat_activity,pg_locks(pg_blocking_pids),pg_stat_database,pg_stat_statements";

    private final TargetConnector connector;
    private final EvidenceService evidence;
    private final JdbcClient db;
    private final ObservationRegistry observations;

    Collector(TargetConnector connector, EvidenceService evidence, JdbcClient db, ObservationRegistry observations) {
        this.connector = connector; this.evidence = evidence; this.db = db; this.observations = observations;
    }

    Map<String, Object> snapshot(UUID org, UUID instance) throws SQLException {
        return connector.with(org, instance, Collector::collect);
    }

    /** Takes a snapshot and appends it to the instance's evidence chain. */
    EvidenceService.Rec collectNow(UUID org, UUID instance) throws SQLException {
        // A span per collection (and the timer dbf_collect_seconds); ids are high-cardinality, so they go on the span only.
        return Observation.createNotStarted("dbf.collect", observations).contextualName("collect snapshot")
            .highCardinalityKeyValue("dbf.org", org.toString()).highCardinalityKeyValue("dbf.instance", instance.toString())
            .observeChecked(() -> collectAndRecord(org, instance));
    }

    private EvidenceService.Rec collectAndRecord(UUID org, UUID instance) throws SQLException {
        Instant at = Instant.now().truncatedTo(ChronoUnit.MICROS);
        Map<String, Object> payload = snapshot(org, instance);
        EvidenceService.Rec rec = evidence.record(org, instance, "snapshot", at, SOURCES, payload);
        db.sql("update db_instances set last_collect_at = now(), last_collect_error = null where id = :i and org_id = :o")
            .param("i", instance).param("o", org).update();
        return rec;
    }

    static Map<String, Object> collect(Connection c) throws SQLException {
        var out = new LinkedHashMap<String, Object>();
        out.put("collectedAt", OffsetDateTime.now().toString());
        out.put("sessionsByState", rows(c, """
            select coalesce(state, 'unknown') as state, count(*) as sessions
            from pg_stat_activity
            where datname = current_database() and backend_type = 'client backend'
              and pid <> pg_backend_pid()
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
        // What each waiting session is waiting for. Additive: older evidence simply lacks this section.
        out.put("lockWaits", rows(c, """
            select l.pid, l.locktype, l.mode,
                   case when l.relation is not null
                         and l.database = (select oid from pg_database where datname = current_database())
                        then l.relation::regclass::text end as relation
            from pg_locks l
            where not l.granted and l.pid <> pg_backend_pid()
              and l.pid in (select pid from pg_stat_activity where datname = current_database())"""));
        out.put("database", rows(c, """
            select numbackends, xact_commit, xact_rollback, deadlocks, blks_read, blks_hit, temp_files, temp_bytes
            from pg_stat_database where datname = current_database()"""));
        // Connection headroom for the whole server. Additive: older evidence lacks this section. current_setting needs no privilege.
        out.put("connections", rows(c, """
            select (select count(*) from pg_stat_activity where backend_type = 'client backend') as client_backends,
                   current_setting('max_connections')::int as max_connections,
                   current_setting('superuser_reserved_connections')::int
                     + coalesce(nullif(current_setting('reserved_connections', true), '')::int, 0) as reserved_connections"""));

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
                    order by total_exec_time desc limit 50"""));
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
