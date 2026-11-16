package io.dbforensics;

import java.sql.SQLException;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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

    CollectorJob(JdbcClient db, Collector collector) { this.db = db; this.collector = collector; }

    @Scheduled(fixedDelayString = "${dbf.collect-interval-ms:15000}")
    void tick() {
        var targets = db.sql("select id, org_id from db_instances where collecting")
            .query((rs, n) -> new UUID[] {rs.getObject(1, UUID.class), rs.getObject(2, UUID.class)}).list();
        for (UUID[] t : targets) {
            try {
                collector.collectNow(t[1], t[0]);
            } catch (Exception e) {
                String why = e instanceof SQLException s ? "SQLSTATE " + s.getSQLState()
                    : e instanceof IllegalArgumentException ? e.getMessage() : e.getClass().getSimpleName();
                log.warn("collection failed for instance {}: {}", t[0], why);
                db.sql("update db_instances set last_collect_error = :m where id = :i").param("m", why).param("i", t[0]).update();
            }
        }
    }
}
