package io.dbforensics;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * Replays run only in the dedicated replay instance from configuration, one at a time, each in its own throwaway database that is
 * dropped afterwards. A replay never connects to a monitored database, and refuses to start if the replay instance is registered as one.
 */
// shortcut: a per-replay database, not a per-replay container. A container needs control of the Docker daemon (root on the host);
// that belongs in a separate, locked-down replay service in the security phase. Resource limits are set on the replay instance itself.
@Service
class ReplayService {
    private static final Logger log = LoggerFactory.getLogger(ReplayService.class);
    private static final Pattern URL = Pattern.compile("^(jdbc:postgresql://)([^/:?]+)(?::(\\d+))?/([^?]*)(\\?.*)?$");

    record Req(String scenario, Long seed, Integer depth, Integer repeat, UUID incidentId) {}

    record Row(UUID id, UUID incidentId, String scenario, long seed, String status, boolean exact,
               OffsetDateTime createdAt, OffsetDateTime finishedAt, String error) {}

    record Full(UUID id, UUID incidentId, String scenario, long seed, String status, boolean exact, OffsetDateTime createdAt,
                OffsetDateTime finishedAt, String params, String resultJson, String error) {}

    private final JdbcClient db;
    private final Props props;
    private final LockGraphService graphs;
    private final ExecutorService pool = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "replay");
        t.setDaemon(true);
        return t;
    });

    private final ObservationRegistry observations;

    ReplayService(JdbcClient db, Props props, LockGraphService graphs, ObservationRegistry observations) {
        this.db = db; this.props = props; this.graphs = graphs; this.observations = observations;
    }

    UUID start(UUID org, UUID user, Req r) {
        Props.Replay cfg = props.replay();
        if (cfg == null || blank(cfg.url()) || blank(cfg.user()))
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "replay is not configured on this deployment");
        Matcher m = URL.matcher(cfg.url());
        if (!m.matches()) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "replay is not configured correctly");
        int port = m.group(3) == null ? 5432 : Integer.parseInt(m.group(3));
        Integer registered = db.sql("select count(*) from db_instances where lower(host) = lower(:h) and port = :p")
            .param("h", m.group(2)).param("p", port).query(Integer.class).single();
        if (registered > 0)
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                "the replay instance is also registered as a monitored database; replays must never run on a monitored target");
        Integer active = db.sql("select count(*) from replays where status in ('queued', 'running')").query(Integer.class).single();
        if (active >= 3) throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "too many replays are queued");

        if (r.incidentId() != null) {
            Integer owned = db.sql("select count(*) from incidents where id = :i and org_id = :o")
                .param("i", r.incidentId()).param("o", org).query(Integer.class).single();
            if (owned == 0) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "incident not found");
        }
        long seed = r.seed() == null ? 1 : r.seed();
        int repeat = r.repeat() == null ? 2 : r.repeat();
        int depth = r.depth() == null ? 3 : r.depth();
        String depthFrom = r.depth() != null ? "request" : "default";
        if (r.depth() == null && r.incidentId() != null && "LOCK_CHAIN".equals(r.scenario())) {
            int fromIncident = chainDepth(org, r.incidentId());
            if (fromIncident > 0) { depth = Math.min(5, Math.max(2, fromIncident)); depthFrom = "incident"; }
        }

        var params = new LinkedHashMap<String, Object>();
        params.put("depth", depth);
        params.put("depthFrom", depthFrom);
        params.put("repeat", repeat);
        UUID id = db.sql("""
            insert into replays(org_id, incident_id, scenario, seed, params, status, created_by)
            values (:o, :i, :s, :seed, :p, 'queued', :u) returning id""")
            .param("o", org).param("i", r.incidentId()).param("s", r.scenario()).param("seed", seed)
            .param("p", EvidenceChain.canonicalJson(params)).param("u", user).query(UUID.class).single();
        int d = depth;
        // The run happens on the replay thread; its span is a child of the request that queued it.
        Observation parent = observations.getCurrentObservation();
        pool.submit(() -> Observation.createNotStarted("dbf.replay", observations).contextualName("replay " + r.scenario())
            .parentObservation(parent).lowCardinalityKeyValue("dbf.scenario", r.scenario())
            .highCardinalityKeyValue("dbf.replay", id.toString())
            .observe(() -> DbScope.asOrg(org, () -> run(id, r.scenario(), seed, d, repeat))));
        return id;
    }

    /** The longest blocking chain seen at the incident's worst moment, or 0 when there is none. */
    private int chainDepth(UUID org, UUID incidentId) {
        var dep = graphs.dependency(org, incidentId);
        int longest = 0;
        if (dep != null && dep.get("peak") instanceof Map<?, ?> peak && peak.get("roots") instanceof List<?> roots) {
            for (Object o : roots) if (o instanceof WaitGraph.Root root) longest = Math.max(longest, root.longestChain().size());
        }
        return longest;
    }

    private void run(UUID id, String scenario, long seed, int depth, int repeat) {
        db.sql("update replays set status = 'running', started_at = now() where id = :i").param("i", id).update();
        try {
            List<Map<String, Object>> runs = new ArrayList<>();
            Set<String> signatures = new LinkedHashSet<>();
            for (int n = 1; n <= repeat; n++) {
                ReplayScenarios.Run r = oneRun(scenario, seed, depth);
                signatures.add(r.signature());
                var m = new LinkedHashMap<String, Object>();
                m.put("run", n);
                m.put("signature", r.signature());
                m.put("detail", r.detail());
                runs.add(m);
            }
            var result = new LinkedHashMap<String, Object>();
            result.put("exact", false);
            result.put("scenario", scenario);
            result.put("seed", seed);
            result.put("reproducible", signatures.size() == 1);
            result.put("signature", signatures.iterator().next());
            result.put("runs", runs);
            result.put("notes", List.of(
                "Approximate, never exact: synthetic data and a fixed scenario that rebuilds the shape of the incident, not its statements.",
                "Reproducible means every run produced the same structure (the signature). Timings are shown but never compared.",
                "The replay ran in a throwaway database on the replay instance and did not contact any monitored database."));
            db.sql("update replays set status = 'done', finished_at = now(), result_json = :r where id = :i")
                .param("r", EvidenceChain.canonicalJson(result)).param("i", id).update();
        } catch (Exception e) {
            String why = e instanceof SQLException s ? "SQLSTATE " + s.getSQLState()
                : e instanceof IllegalStateException ? e.getMessage() : e.getClass().getSimpleName();
            log.warn("replay {} failed: {}", id, why);
            db.sql("update replays set status = 'failed', finished_at = now(), error = :e where id = :i")
                .param("e", why).param("i", id).update();
        }
    }

    private ReplayScenarios.Run oneRun(String scenario, long seed, int depth) throws Exception {
        Props.Replay cfg = props.replay();
        String name = "replay_" + UUID.randomUUID().toString().replace("-", ""); // hex only, so safe to place in SQL
        Properties admin = base(cfg);
        try (Connection c = DriverManager.getConnection(cfg.url(), admin)) {
            try (var st = c.createStatement()) { st.execute("create database " + name); }
            try {
                Matcher m = URL.matcher(cfg.url());
                m.matches();
                String url = m.group(1) + m.group(2) + (m.group(3) == null ? "" : ":" + m.group(3)) + "/" + name
                    + (m.group(5) == null ? "" : m.group(5));
                Properties session = base(cfg);
                session.setProperty("options", "-c statement_timeout=30000 -c idle_in_transaction_session_timeout=60000");
                ReplayScenarios.Db open = () -> DriverManager.getConnection(url, session);
                return switch (scenario) {
                    case "LOCK_CHAIN" -> ReplayScenarios.lockChain(open, depth, seed);
                    case "DEADLOCK" -> ReplayScenarios.deadlock(open, seed);
                    case "SLOW_QUERY" -> ReplayScenarios.slowQuery(open, seed);
                    default -> throw new IllegalStateException("unknown scenario");
                };
            } finally {
                try (var st = c.createStatement()) {
                    st.execute("drop database if exists " + name + " with (force)");
                } catch (SQLException e) {
                    log.warn("could not drop throwaway database {} (SQLSTATE {})", name, e.getSQLState());
                }
            }
        }
    }

    private static Properties base(Props.Replay cfg) {
        Properties p = new Properties();
        p.setProperty("user", cfg.user());
        p.setProperty("password", cfg.password() == null ? "" : cfg.password());
        p.setProperty("connectTimeout", "5");
        p.setProperty("loginTimeout", "5");
        p.setProperty("socketTimeout", "60");
        p.setProperty("ApplicationName", "dbforensics-replay");
        return p;
    }

    List<Row> list(UUID org) {
        return db.sql("select id, incident_id, scenario, seed, status, exact, created_at, finished_at, error "
                + "from replays where org_id = :o order by created_at desc limit 20")
            .param("o", org).query(Row.class).list();
    }

    /** One replay with its result exactly as stored; null when it is not in this organisation. */
    String detail(UUID org, UUID id) {
        var f = db.sql("select id, incident_id, scenario, seed, status, exact, created_at, finished_at, params, result_json, error "
                + "from replays where id = :i and org_id = :o")
            .param("i", id).param("o", org).query(Full.class).optional();
        if (f.isEmpty()) return null;
        Full r = f.get();
        var m = new LinkedHashMap<String, Object>();
        m.put("id", r.id());
        m.put("incidentId", r.incidentId());
        m.put("scenario", r.scenario());
        m.put("seed", r.seed());
        m.put("status", r.status());
        m.put("exact", r.exact());
        m.put("createdAt", r.createdAt().toInstant().toString());
        m.put("finishedAt", r.finishedAt() == null ? null : r.finishedAt().toInstant().toString());
        m.put("params", new EvidenceChain.RawJson(r.params()));
        m.put("result", r.resultJson() == null ? null : new EvidenceChain.RawJson(r.resultJson()));
        m.put("error", r.error());
        return EvidenceChain.canonicalJson(m);
    }

    /** A replay that has been running or queued for a quarter of an hour was lost (for example in a restart). */
    @Scheduled(fixedDelay = 60_000, initialDelay = 30_000)
    void failStale() {
        DbScope.asSystem(() -> db.sql("update replays set status = 'failed', finished_at = now(), error = 'interrupted' "
            + "where status in ('queued', 'running') and created_at < now() - interval '15 minutes'").update());
    }

    private static boolean blank(String s) { return s == null || s.isBlank(); }
}
