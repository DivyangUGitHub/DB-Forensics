package io.dbforensics;

import java.sql.SQLException;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Collects every instance whose collector is switched on. A failing target is recorded and retried on the next tick. */
// shortcut: one thread, instances collected one after another (each bounded by the 5s/10s connector timeouts);
// add per-instance scheduling, backoff and a bounded queue when the fleet grows.
@Component
class CollectorJob {
    private static final Logger log = LoggerFactory.getLogger(CollectorJob.class);

    private final JdbcClient db;
    private final Collector collector;
    private final long intervalMs;
    private final Counter ok, failed;

    CollectorJob(JdbcClient db, Collector collector, MeterRegistry meters,
                 @Value("${dbf.collect-interval-ms:15000}") long intervalMs) {
        this.db = db;
        this.collector = collector;
        this.intervalMs = intervalMs;
        this.ok = Counter.builder("dbf.collections").tag("result", "ok").description("Scheduled evidence collections").register(meters);
        this.failed = Counter.builder("dbf.collections").tag("result", "failed").description("Scheduled evidence collections").register(meters);
    }

    @Scheduled(fixedDelayString = "${dbf.collect-interval-ms:15000}")
    void tick() {
        // Claim atomically: with several replicas, the first to claim an instance in this interval collects it.
        var targets = DbScope.asSystem(() -> db.sql("""
                update db_instances set collect_claimed_at = now()
                where collecting and (collect_claimed_at is null or collect_claimed_at < now() - make_interval(secs => :s))
                returning id, org_id""")
            .param("s", intervalMs * 0.8 / 1000.0)
            .query((rs, n) -> new UUID[] {rs.getObject(1, UUID.class), rs.getObject(2, UUID.class)}).list());
        for (UUID[] t : targets) DbScope.asOrg(t[1], () -> collect(t));
    }

    /** One claimed instance, with that organisation's database scope. */
    private void collect(UUID[] t) {
        try {
            collector.collectNow(t[1], t[0]);
            ok.increment();
        } catch (Exception e) {
            failed.increment();
            String why = e instanceof SQLException s ? "SQLSTATE " + s.getSQLState()
                : e instanceof IllegalArgumentException ? e.getMessage() : e.getClass().getSimpleName();
            log.warn("collection failed for instance {}: {}", t[0], why);
            db.sql("update db_instances set last_collect_error = :m where id = :i").param("m", why).param("i", t[0]).update();
        }
    }
}
