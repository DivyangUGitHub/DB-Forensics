package io.dbforensics;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.nimbusds.jose.jwk.source.ImmutableSecret;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.DriverManager;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Phase 9 acceptance, with OPA as the live policy engine: roles, membership, service accounts, login lockout, the
 * security log and its tamper check, secret rotation, and a backup that is restored and verified.
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class SecurityAcceptanceTest {
    @Container static final PostgreSQLContainer pg = new PostgreSQLContainer("postgres:18")
        .withCommand("postgres", "-c", "shared_preload_libraries=pg_stat_statements")
        .withInitScript("app-login-role.sql"); // the production setup: the API logs in as dbf_api, not as the owner
    @Container static final GenericContainer<?> opa = OpaPolicyTest.opaContainer();

    static final String PREVIOUS_JWT = "previous-secret-previous-secret-previous-1";
    static final String OLD_KEY = CredentialCipherTest.key(7), NEW_KEY = CredentialCipherTest.key(8);

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        // Many sign-ins from one address; the limiter itself is tested in RequestLimitsTest and below.
        r.add("dbf.rate-limit.auth-per-minute", () -> "10000");
        r.add("spring.datasource.url", pg::getJdbcUrl);
        r.add("spring.datasource.username", () -> "dbf_api");
        r.add("spring.datasource.password", () -> "api-login-pass-1");
        r.add("spring.flyway.user", pg::getUsername);
        r.add("spring.flyway.password", pg::getPassword);
        r.add("spring.datasource.hikari.connection-timeout", () -> "3000");
        r.add("dbf.jwt-secret", () -> "current-secret-current-secret-current-12");
        r.add("dbf.jwt-secret-previous", () -> PREVIOUS_JWT);
        r.add("dbf.encryption-key", () -> NEW_KEY);
        r.add("dbf.encryption-keys-previous", () -> OLD_KEY);
        r.add("dbf.allow-private-targets", () -> "true");
        r.add("dbf.policy.engine", () -> "opa");
        r.add("dbf.policy.opa-url", () -> OpaPolicyTest.url(opa));
        // Scheduled collection is driven by hand below; a long interval keeps the background tick out of the way.
        r.add("dbf.collect-interval-ms", () -> "3600000");
    }

    @Value("${local.server.port}") int port;
    @Autowired JdbcClient db;
    @Autowired javax.sql.DataSource dataSource;
    @Autowired SecretRotation rotation;
    @Autowired CollectorJob collectorJob;
    @Autowired EvidenceService evidence;
    @Autowired EvidenceRetention retention;
    @Autowired CredentialCipher cipher;
    @Autowired SecurityLog securityLog;
    @Value("${local.management.port}") int managementPort;
    @Autowired @org.springframework.beans.factory.annotation.Qualifier("requestMappingHandlerMapping")
    RequestMappingHandlerMapping mappings;
    final HttpClient http = HttpClient.newHttpClient();

    HttpResponse<String> send(String method, String path, String token, String json) throws Exception {
        var b = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
            .header("Content-Type", "application/json")
            .method(method, json == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(json));
        if (token != null) b.header("Authorization", "Bearer " + token);
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    static String field(String body, String name) {
        Matcher m = Pattern.compile("\"" + name + "\":\"([^\"]+)\"").matcher(body);
        assertTrue(m.find(), name + " in " + body);
        return m.group(1);
    }

    static final String PASSWORD = "correct-horse-battery";

    String register(String email) throws Exception {
        assertEquals(201, send("POST", "/api/v1/auth/register", null, creds(email, PASSWORD)).statusCode());
        return login(email);
    }

    String login(String email) throws Exception {
        var r = send("POST", "/api/v1/auth/login", null, creds(email, PASSWORD));
        assertEquals(200, r.statusCode(), r.body());
        return field(r.body(), "accessToken");
    }

    static String creds(String email, String password) {
        return "{\"email\":\"" + email + "\",\"password\":\"" + password + "\"}";
    }

    String memberId(String admin, String email) throws Exception {
        String body = send("GET", "/api/v1/organisations/members", admin, null).body();
        Matcher m = Pattern.compile("\"id\":\"([^\"]+)\",\"email\":\"" + Pattern.quote(email) + "\"").matcher(body);
        assertTrue(m.find(), body);
        return m.group(1);
    }

    String exchange(String key) throws Exception {
        var r = send("POST", "/api/v1/auth/token", null, "{\"key\":\"" + key + "\"}");
        assertEquals(200, r.statusCode(), r.body());
        return field(r.body(), "accessToken");
    }

    /** Every API handler must declare the action it needs, and that action must exist in the policy. */
    @Test
    void everyHandlerDeclaresAKnownAction() {
        var actions = Policy.Data.load().allActions();
        List<String> missing = new ArrayList<>();
        int checked = 0;
        for (Map.Entry<org.springframework.web.servlet.mvc.method.RequestMappingInfo, HandlerMethod> e : mappings.getHandlerMethods().entrySet()) {
            var patterns = e.getKey().getPatternValues();
            if (patterns.stream().noneMatch(p -> p.startsWith("/api/v1/")) || patterns.stream().allMatch(p -> p.startsWith("/api/v1/auth/")))
                continue;
            checked++;
            Policy.Requires r = e.getValue().getMethodAnnotation(Policy.Requires.class);
            if (r == null || !actions.contains(r.value())) missing.add(patterns + " -> " + (r == null ? "none" : r.value()));
        }
        assertTrue(checked >= 40, "expected the whole API, saw " + checked);
        assertTrue(missing.isEmpty(), "handlers without a known @Requires action: " + missing);
    }

    /**
     * Row-level security and the restricted role, checked in the database itself: application connections see only their
     * organisation's rows, nothing without a scope, cannot write rows for another organisation, and cannot change or
     * delete append-only records even with system scope.
     */
    @Test
    void tenantRowsAreIsolatedByTheDatabaseItself() throws Exception {
        UUID a = UUID.randomUUID(), b = UUID.randomUUID();
        try (var c = java.sql.DriverManager.getConnection(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword());
             var st = c.createStatement()) {
            st.execute("insert into organisations(id, name) values ('" + a + "', 'rls-a'), ('" + b + "', 'rls-b')");
            for (UUID o : List.of(a, b)) {
                st.execute("insert into security_events(chain, seq, org_id, at, kind, detail_json, prev_hash, hash) values ('rls-"
                    + o + "', 1, '" + o + "', now(), 'RLS_PROBE', '{}', 'x', 'y')");
            }
        }
        String count = "select count(*) from security_events where kind = 'RLS_PROBE'";
        assertEquals(0L, db.sql(count).query(Long.class).single(), "no scope: no tenant rows");
        assertEquals(1L, DbScope.asOrg(a, () -> db.sql(count).query(Long.class).single()));
        assertEquals(0L, DbScope.asOrg(a, () -> db.sql(count + " and org_id = :b").param("b", b).query(Long.class).single()),
            "even an explicit filter for another organisation returns nothing");
        assertEquals(2L, DbScope.asSystem(() -> db.sql(count).query(Long.class).single()));

        // Writing a row for another organisation is refused by the policy's WITH CHECK.
        var wrongOrg = assertThrows(org.springframework.dao.DataAccessException.class, () -> DbScope.asOrg(a, () ->
            db.sql("insert into security_events(chain, seq, org_id, at, kind, detail_json, prev_hash, hash) "
                + "values ('rls-x', 1, :b, now(), 'RLS_PROBE', '{}', 'x', 'y')").param("b", b).update()));
        assertTrue(String.valueOf(wrongOrg.getMostSpecificCause().getMessage()).contains("row-level security"), wrongOrg.getMostSpecificCause().getMessage());

        // The application role may only insert into append-only tables and cannot touch the schema.
        for (String sql : List.of("update security_events set kind = 'X' where kind = 'RLS_PROBE'",
                                  "delete from evidence", "truncate evidence", "alter table evidence disable trigger all",
                                  "alter table security_events disable row level security", "drop table reports")) {
            var e = assertThrows(org.springframework.dao.DataAccessException.class,
                () -> DbScope.asSystem(() -> db.sql(sql).update()), sql);
            String why = String.valueOf(e.getMostSpecificCause().getMessage());
            assertTrue(why.contains("permission denied") || why.contains("must be owner"), sql + ": " + why);
        }

        // Escape attempt: a session that resets its role and its scope is still the non-owner login role dbf_api, so it
        // still cannot change the schema or append-only rows, and row-level security still hides every tenant's rows.
        try (var c = dataSource.getConnection(); var st = c.createStatement()) {
            st.execute("reset role");
            st.execute("select set_config('dbf.org', '', false)");
            try (var rs = st.executeQuery("select current_user, " + count.substring("select ".length()))) {
                rs.next();
                assertEquals("dbf_api", rs.getString(1));
                assertEquals(0L, rs.getLong(2));
            }
            for (String sql : List.of("delete from evidence", "alter table evidence disable trigger all",
                                      "alter table security_events no force row level security", "set role " + pg.getUsername())) {
                var e = assertThrows(java.sql.SQLException.class, () -> st.execute(sql), sql);
                assertTrue(e.getMessage().contains("permission denied") || e.getMessage().contains("must be owner")
                    || e.getMessage().contains("does not exist"), sql + ": " + e.getMessage());
            }
        }
    }

    /**
     * Retention removes whole months older than the period, but only after checkpointing each instance's last removed record;
     * the remaining chain verifies from the checkpoint, collection continues it, and a month that overlaps an incident is held.
     */
    @Test
    void evidenceRetentionKeepsTheChainVerifiable() throws Exception {
        UUID org = UUID.randomUUID(), inst = UUID.randomUUID(), user = UUID.randomUUID(), incident = UUID.randomUUID();
        java.time.OffsetDateTime oldMonth;
        try (var c = DriverManager.getConnection(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword()); var st = c.createStatement()) {
            st.execute("select set_config('dbf.org', '*', false)");
            st.execute("insert into organisations(id, name) values ('" + org + "', 'retention')");
            st.execute("insert into users(id, email, password_hash, org_id, role) values ('" + user + "', 'ret@sec.test', 'x', '"
                + org + "', 'ORGANISATION_ADMIN')");
            try (var ps = c.prepareStatement("insert into db_instances(id, org_id, name, host, port, database, username, password_enc, sslmode) "
                    + "values (?, ?, 'ret', 'localhost', 5432, 'x', 'x', ?, 'disable')")) {
                ps.setObject(1, inst); ps.setObject(2, org); ps.setString(3, cipher.encrypt("unused-password"));
                ps.executeUpdate();
            }
            try (var rs = st.executeQuery("select date_trunc('month', now(), 'UTC') - interval '4 months'")) {
                rs.next();
                oldMonth = rs.getObject(1, java.time.OffsetDateTime.class);
            }
            st.execute("select evidence_ensure_partitions('" + oldMonth + "', 2)");
            // Three records collected four months ago, chained exactly as EvidenceService would.
            String prev = EvidenceChain.GENESIS;
            try (var ps = c.prepareStatement("insert into evidence(org_id, instance_id, seq, event_type, observed_at, collected_at, source, "
                    + "schema_version, payload_json, payload_sha256, prev_hash, hash) values (?, ?, ?, 'snapshot', ?, ?, 'test', 1, ?, ?, ?, ?)")) {
                for (int seq = 1; seq <= 3; seq++) {
                    var at = oldMonth.plusDays(1).plusMinutes(seq);
                    String json = "{\"n\":" + seq + "}", sha = EvidenceChain.sha256Hex(json);
                    String hash = EvidenceChain.recordHash(prev, inst.toString(), seq, "snapshot", at.toInstant().toString(), 1, sha);
                    ps.setObject(1, org); ps.setObject(2, inst); ps.setLong(3, seq); ps.setObject(4, at); ps.setObject(5, at);
                    ps.setString(6, json); ps.setString(7, sha); ps.setString(8, prev); ps.setString(9, hash);
                    ps.executeUpdate();
                    prev = hash;
                }
            }
            // An incident over those days holds the month.
            st.execute("insert into incidents(id, org_id, instance_id, title, window_start, window_end, created_by) values ('" + incident
                + "', '" + org + "', '" + inst + "', 'hold', '" + oldMonth.plusDays(1) + "', '" + oldMonth.plusDays(2) + "', '" + user + "')");
            st.execute("update evidence_policy set retention_days = 30");
        }
        // Two more through the production path: the chain continues and collection time keeps increasing.
        for (int i = 0; i < 2; i++) {
            int n = i;
            DbScope.asOrg(org, () -> evidence.record(org, inst, "snapshot",
                Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS), "test", Map.<String, Object>of("live", n)));
        }
        var before = DbScope.asOrg(org, () -> evidence.verify(org, inst));
        assertTrue(before.ok() && before.records() == 5 && before.prunedThroughSeq() == null, before.toString());

        assertTrue(retention.run().stream().noneMatch(r -> r.instanceId().equals(inst)), "held by the incident");
        assertEquals(5, DbScope.asOrg(org, () -> evidence.verify(org, inst)).records());

        try (var c = DriverManager.getConnection(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword()); var st = c.createStatement()) {
            st.execute("select set_config('dbf.org', '*', false)");
            st.execute("delete from incidents where id = '" + incident + "'");
        }
        var removed = retention.run().stream().filter(r -> r.instanceId().equals(inst)).toList();
        assertEquals(1, removed.size(), removed.toString());
        assertEquals(3, removed.getFirst().seq());
        assertEquals(3, removed.getFirst().removed());

        var after = DbScope.asOrg(org, () -> evidence.verify(org, inst));
        assertTrue(after.ok() && after.records() == 2 && Long.valueOf(3).equals(after.prunedThroughSeq()), after.toString());
        assertEquals(before.headHash(), after.headHash(), "the head is unchanged");
        String part = "evidence_y" + oldMonth.getYear() + "m" + String.format("%02d", oldMonth.getMonthValue());
        assertEquals(null, DbScope.asSystem(() -> db.sql("select to_regclass(:p)::text").param("p", part).query(String.class).optional().orElse(null)),
            "the month partition is gone");
        assertTrue(DbScope.asOrg(org, () -> securityLog.list(org, 50)).stream().anyMatch(e -> e.kind().equals("EVIDENCE_EXPIRED")));
        assertTrue(DbScope.asOrg(org, () -> securityLog.verify(org)).ok(), "the security chain, now holding the checkpoint, verifies");

        var next = DbScope.asOrg(org, () -> evidence.record(org, inst, "snapshot",
            Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS), "test", Map.<String, Object>of("live", 2)));
        assertEquals(6, next.seq());
        assertTrue(DbScope.asOrg(org, () -> evidence.verify(org, inst)).ok());

        // The application role can neither shorten retention nor write or edit checkpoints.
        for (String sql : List.of("update evidence_policy set retention_days = 1",
                                  "insert into evidence_checkpoints(org_id, instance_id, seq, hash, removed, partition) "
                                      + "values ('" + org + "', '" + inst + "', 5, 'x', 1, 'p')",
                                  "drop table evidence_y" + oldMonth.plusMonths(4).getYear() + "m"
                                      + String.format("%02d", oldMonth.plusMonths(4).getMonthValue()))) {
            var e = assertThrows(org.springframework.dao.DataAccessException.class, () -> DbScope.asSystem(() -> db.sql(sql).update()), sql);
            String why = String.valueOf(e.getMostSpecificCause().getMessage());
            assertTrue(why.contains("permission denied") || why.contains("must be owner"), sql + ": " + why);
        }
        // Even the owner cannot edit a checkpoint, and a forged newer checkpoint breaks verification.
        try (var c = DriverManager.getConnection(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword()); var st = c.createStatement()) {
            st.execute("select set_config('dbf.org', '*', false)");
            var e = assertThrows(java.sql.SQLException.class, () -> st.execute("update evidence_checkpoints set hash = 'x'"));
            assertTrue(e.getMessage().contains("append-only"), e.getMessage());
            st.execute("insert into evidence_checkpoints(org_id, instance_id, seq, hash, removed, partition) values ('" + org + "', '"
                + inst + "', 4, '" + "f".repeat(64) + "', 1, 'forged')");
        }
        var forged = DbScope.asOrg(org, () -> evidence.verify(org, inst));
        assertFalse(forged.ok(), forged.toString());
        assertEquals(5L, forged.brokenAtSeq());
    }

    /** TOTP sign-in, one-time use of codes, rotating refresh tokens with reuse detection, logout, and the body size cap. */
    @Test
    void mfaRefreshTokensAndRequestLimits() throws Exception {
        String token = register("mfa@sec.test");
        assertEquals(201, send("POST", "/api/v1/organisations", token, "{\"name\":\"Mfa Org\"}").statusCode());
        assertEquals(401, send("POST", "/api/v1/auth/mfa/setup", null, null).statusCode(), "needs a signed-in person");

        // Set up: a secret, confirmed with a code from it.
        var setup = send("POST", "/api/v1/auth/mfa/setup", token, null);
        assertEquals(200, setup.statusCode(), setup.body());
        String secret = field(setup.body(), "secret");
        assertTrue(field(setup.body(), "otpauthUri").startsWith("otpauth://totp/DBForensics"));
        assertEquals(422, send("POST", "/api/v1/auth/mfa/enable", token, "{\"otp\":\"000000\"}").statusCode());
        assertEquals(204, send("POST", "/api/v1/auth/mfa/enable", token, "{\"otp\":\"" + freshCode(secret) + "\"}").statusCode());
        assertTrue(send("GET", "/api/v1/auth/mfa", token, null).body().contains("\"enabled\":true"));

        // Sign-in now needs the code, and a code works only once.
        assertEquals(401, send("POST", "/api/v1/auth/login", null, creds("mfa@sec.test", PASSWORD)).statusCode());
        assertEquals(401, send("POST", "/api/v1/auth/login", null, loginWithCode("123456")).statusCode());
        String code = freshCode(secret);
        var ok = send("POST", "/api/v1/auth/login", null, loginWithCode(code));
        assertEquals(200, ok.statusCode(), ok.body());
        assertEquals(401, send("POST", "/api/v1/auth/login", null, loginWithCode(code)).statusCode(), "a code works once");
        String refresh1 = field(ok.body(), "refreshToken");
        assertTrue(refresh1.startsWith("dbfr_"));

        // Refresh rotates the token. Presenting the old one again revokes the whole sign-in and raises an alert.
        var r2 = send("POST", "/api/v1/auth/refresh", null, "{\"refreshToken\":\"" + refresh1 + "\"}");
        assertEquals(200, r2.statusCode(), r2.body());
        String refresh2 = field(r2.body(), "refreshToken");
        assertEquals(200, send("GET", "/api/v1/organisations", field(r2.body(), "accessToken"), null).statusCode());
        assertEquals(401, send("POST", "/api/v1/auth/refresh", null, "{\"refreshToken\":\"" + refresh1 + "\"}").statusCode());
        assertEquals(401, send("POST", "/api/v1/auth/refresh", null, "{\"refreshToken\":\"" + refresh2 + "\"}").statusCode(),
            "after reuse, the newer token of the same sign-in is revoked too");
        assertEquals(1L, DbScope.asSystem(() -> db.sql("select count(*) from security_events where kind = 'SECURITY_ALERT' "
            + "and detail_json like '%refresh token reused%'").query(Long.class).single()));

        // Logout ends the sign-in.
        var r3 = send("POST", "/api/v1/auth/login", null, loginWithCode(freshCode(secret)));
        assertEquals(200, r3.statusCode(), r3.body());
        String refresh3 = field(r3.body(), "refreshToken");
        assertEquals(204, send("POST", "/api/v1/auth/logout", null, "{\"refreshToken\":\"" + refresh3 + "\"}").statusCode());
        assertEquals(401, send("POST", "/api/v1/auth/refresh", null, "{\"refreshToken\":\"" + refresh3 + "\"}").statusCode());

        // Turning MFA off needs the password and a current code.
        String access = field(r3.body(), "accessToken");
        assertEquals(422, send("POST", "/api/v1/auth/mfa/disable", access,
            "{\"password\":\"wrong-password-123\",\"otp\":\"" + freshCode(secret) + "\"}").statusCode());
        assertEquals(204, send("POST", "/api/v1/auth/mfa/disable", access,
            "{\"password\":\"" + PASSWORD + "\",\"otp\":\"" + freshCode(secret) + "\"}").statusCode());
        assertEquals(200, send("POST", "/api/v1/auth/login", null, creds("mfa@sec.test", PASSWORD)).statusCode());

        // Bodies over 1 MiB are refused before they reach a controller.
        var big = send("POST", "/api/v1/auth/login", null, "{\"email\":\"" + "a".repeat(1_100_000) + "\"}");
        assertEquals(413, big.statusCode());
    }

    /** A code for the current step. Clearing the last accepted step stands in for waiting 30 s for a new one. */
    String freshCode(String secret) {
        db.sql("update users set mfa_last_step = null where email = 'mfa@sec.test'").update();
        return Totp.code(secret, Totp.step(Instant.now().getEpochSecond()));
    }

    static String loginWithCode(String otp) {
        return "{\"email\":\"mfa@sec.test\",\"password\":\"" + PASSWORD + "\",\"otp\":\"" + otp + "\"}";
    }

    @Test
    void rolesServiceAccountsSecurityLogRotationAndBackup() throws Exception {
        String admin = register("admin@sec.test");
        assertEquals(201, send("POST", "/api/v1/organisations", admin, "{\"name\":\"Sec Org\"}").statusCode());
        assertTrue(send("GET", "/api/v1/organisations", admin, null).body().contains("\"role\":\"ORGANISATION_ADMIN\""));
        assertEquals(403, send("POST", "/api/v1/organisations", admin, "{\"name\":\"Second\"}").statusCode());

        // A registered person outside any organisation can do nothing but set one up.
        String carol = register("carol@sec.test");
        var noOrg = send("GET", "/api/v1/instances", carol, null);
        assertEquals(403, noOrg.statusCode());
        assertTrue(noOrg.body().contains("create an organisation first"), noOrg.body());
        assertEquals("[]", send("GET", "/api/v1/organisations", carol, null).body());

        // Membership. The same 404 for unknown people and people who already belong elsewhere.
        assertEquals(404, send("POST", "/api/v1/organisations/members", admin, "{\"email\":\"ghost@sec.test\",\"role\":\"VIEWER\"}").statusCode());
        assertEquals(400, send("POST", "/api/v1/organisations/members", admin, "{\"email\":\"carol@sec.test\",\"role\":\"ROOT\"}").statusCode());
        assertEquals(201, send("POST", "/api/v1/organisations/members", admin, "{\"email\":\"carol@sec.test\",\"role\":\"VIEWER\"}").statusCode());
        assertEquals(404, send("POST", "/api/v1/organisations/members", admin, "{\"email\":\"carol@sec.test\",\"role\":\"VIEWER\"}").statusCode());
        String carolId = memberId(admin, "carol@sec.test"), adminId = memberId(admin, "admin@sec.test");

        // A monitored instance with real evidence, for the role checks and the backup below.
        try (var c = DriverManager.getConnection(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword()); var st = c.createStatement()) {
            st.execute("create role mon login password 'mon-pass-123'");
            st.execute("grant pg_monitor to mon");
        }
        String inst = "{\"name\":\"meta\",\"host\":\"" + pg.getHost() + "\",\"port\":" + pg.getMappedPort(5432)
            + ",\"database\":\"" + pg.getDatabaseName() + "\",\"username\":\"mon\",\"password\":\"mon-pass-123\",\"sslmode\":\"disable\"}";
        assertEquals(403, send("POST", "/api/v1/instances", carol, inst).statusCode());
        var created = send("POST", "/api/v1/instances", admin, inst);
        assertEquals(201, created.statusCode(), created.body());
        String instId = field(created.body(), "id");

        // Viewer: reads, never writes, never sees the security log or the member list.
        assertEquals(200, send("GET", "/api/v1/instances", carol, null).statusCode());
        String incident = "{\"instanceId\":\"" + instId + "\",\"title\":\"sec\",\"windowStart\":\"" + Instant.now().minusSeconds(3600)
            + "\",\"windowEnd\":\"" + Instant.now().plusSeconds(600) + "\"}";
        var denied = send("POST", "/api/v1/incidents", carol, incident);
        assertEquals(403, denied.statusCode());
        assertTrue(denied.body().contains("incident.write"), denied.body());
        assertEquals(403, send("POST", "/api/v1/instances/" + instId + "/collect", carol, null).statusCode());
        assertEquals(403, send("GET", "/api/v1/organisations/members", carol, null).statusCode());
        assertEquals(403, send("GET", "/api/v1/security/events", carol, null).statusCode());
        assertEquals(403, send("PUT", "/api/v1/organisations/members/" + carolId + "/role", carol, "{\"role\":\"ORGANISATION_ADMIN\"}").statusCode());
        // Repeated refusals for one caller raise a security alert.
        for (int i = 0; i < SecurityLog.ALERT_DENIALS; i++)
            assertEquals(403, send("POST", "/api/v1/replays", carol, "{}").statusCode());

        // Investigator: may collect evidence and open incidents, may not register instances or manage people.
        assertEquals(200, send("PUT", "/api/v1/organisations/members/" + carolId + "/role", admin, "{\"role\":\"INVESTIGATOR\"}").statusCode());
        assertEquals(200, send("POST", "/api/v1/instances/" + instId + "/collect", carol, null).statusCode());
        assertEquals(200, send("POST", "/api/v1/instances/" + instId + "/collect", carol, null).statusCode());
        assertEquals(201, send("POST", "/api/v1/incidents", carol, incident).statusCode());
        assertEquals(403, send("POST", "/api/v1/instances/" + instId + "/credentials", carol, "{\"password\":\"x-new-pass-1\"}").statusCode());

        // The last administrator cannot be demoted or removed.
        assertEquals(409, send("PUT", "/api/v1/organisations/members/" + adminId + "/role", admin, "{\"role\":\"VIEWER\"}").statusCode());
        assertEquals(409, send("DELETE", "/api/v1/organisations/members/" + adminId, admin, null).statusCode());

        // Auditor: reads the security log and members, changes nothing.
        String dave = register("dave@sec.test");
        assertEquals(201, send("POST", "/api/v1/organisations/members", admin, "{\"email\":\"dave@sec.test\",\"role\":\"AUDITOR\"}").statusCode());
        assertEquals(200, send("GET", "/api/v1/security/events", dave, null).statusCode());
        assertEquals(200, send("GET", "/api/v1/organisations/members", dave, null).statusCode());
        assertEquals(403, send("POST", "/api/v1/instances/" + instId + "/collect", dave, null).statusCode());
        assertEquals(403, send("DELETE", "/api/v1/organisations/members/" + carolId, dave, null).statusCode());

        // Service accounts: never administrators, keys shown once, short-lived tokens bound to the key.
        assertEquals(400, send("POST", "/api/v1/service-accounts", admin, "{\"name\":\"ci\",\"role\":\"ORGANISATION_ADMIN\"}").statusCode());
        assertEquals(403, send("POST", "/api/v1/service-accounts", carol, "{\"name\":\"ci\",\"role\":\"VIEWER\"}").statusCode());
        var sa = send("POST", "/api/v1/service-accounts", admin, "{\"name\":\"ci pipeline\",\"role\":\"INVESTIGATOR\",\"ttlDays\":30}");
        assertEquals(201, sa.statusCode(), sa.body());
        String saId = field(sa.body(), "id"), key1 = field(sa.body(), "key"), key1Id = field(sa.body(), "keyId");
        assertTrue(key1.startsWith("dbf_sa_") && key1.length() > 40, key1);
        String saList = send("GET", "/api/v1/service-accounts", admin, null).body();
        assertTrue(saList.contains(saId) && !saList.contains(key1), "the key is never listed: " + saList);
        try (var c = DriverManager.getConnection(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword());
             var st = c.createStatement(); var rs = st.executeQuery("select string_agg(key_hash || prefix, ',') from service_account_keys")) {
            assertTrue(rs.next() && !rs.getString(1).contains(key1), "only a hash of the key is stored");
        }
        assertEquals(401, send("POST", "/api/v1/auth/token", null, "{\"key\":\"dbf_sa_not-a-real-key\"}").statusCode());
        String saToken1 = exchange(key1);
        assertEquals(200, send("GET", "/api/v1/instances", saToken1, null).statusCode());
        assertEquals(201, send("POST", "/api/v1/incidents", saToken1, incident).statusCode());
        var humanOnly = send("POST", "/api/v1/ai/investigations/" + UUID.randomUUID() + "/sql/0/decision", saToken1, "{\"decision\":\"approved\"}");
        assertEquals(403, humanOnly.statusCode(), "a service account must not approve AI-suggested SQL");
        assertEquals(403, send("GET", "/api/v1/organisations/members", saToken1, null).statusCode());
        assertEquals(401, send("POST", "/api/v1/auth/login", null, creds("admin@sec.test", key1)).statusCode());

        // Key rotation: a second key, a third is refused, revoking the first ends its tokens on the next request.
        var k2 = send("POST", "/api/v1/service-accounts/" + saId + "/keys", admin, "{}");
        assertEquals(201, k2.statusCode(), k2.body());
        String key2 = field(k2.body(), "key");
        assertEquals(409, send("POST", "/api/v1/service-accounts/" + saId + "/keys", admin, "{}").statusCode());
        assertEquals(204, send("DELETE", "/api/v1/service-accounts/" + saId + "/keys/" + key1Id, admin, null).statusCode());
        assertEquals(401, send("GET", "/api/v1/instances", saToken1, null).statusCode());
        assertEquals(401, send("POST", "/api/v1/auth/token", null, "{\"key\":\"" + key1 + "\"}").statusCode());
        String saToken2 = exchange(key2);
        assertEquals(200, send("GET", "/api/v1/instances", saToken2, null).statusCode());
        assertEquals(204, send("DELETE", "/api/v1/service-accounts/" + saId, admin, null).statusCode());
        assertEquals(401, send("GET", "/api/v1/instances", saToken2, null).statusCode());
        assertEquals(401, send("POST", "/api/v1/auth/token", null, "{\"key\":\"" + key2 + "\"}").statusCode());

        // Removing a member takes effect on their next request, without waiting for the token to expire.
        assertEquals(204, send("DELETE", "/api/v1/organisations/members/" + carolId, admin, null).statusCode());
        assertEquals(403, send("GET", "/api/v1/instances", carol, null).statusCode());

        // Login lockout: after 5 failures even the right password is refused for the window.
        register("eve@sec.test");
        for (int i = 0; i < AuthController.MAX_FAILURES; i++)
            assertEquals(401, send("POST", "/api/v1/auth/login", null, creds("eve@sec.test", "wrong-password-" + i)).statusCode());
        var locked = send("POST", "/api/v1/auth/login", null, creds("eve@sec.test", PASSWORD));
        assertEquals(429, locked.statusCode(), locked.body());
        assertEquals("900", locked.headers().firstValue("Retry-After").orElse(null));
        assertEquals(200, send("POST", "/api/v1/auth/login", null, creds("admin@sec.test", PASSWORD)).statusCode());

        // JWT secret rotation: a token signed with the previous secret is still accepted; an unknown secret is not.
        assertEquals(200, send("GET", "/api/v1/instances", jwt(PREVIOUS_JWT, adminId), null).statusCode());
        assertEquals(401, send("GET", "/api/v1/instances", jwt("unknown-secret-unknown-secret-unknown-123", adminId), null).statusCode());

        // Credential key rotation: a row still under the old key is re-encrypted, and still decrypts to the same password.
        String orgId = db.sql("select org_id::text from users where id = :u").param("u", UUID.fromString(adminId)).query(String.class).single();
        DbScope.asSystem(() -> db.sql("update db_instances set password_enc = :p where id = :i")
            .param("p", new CredentialCipher(OLD_KEY).encrypt("mon-pass-123")).param("i", UUID.fromString(instId)).update());
        assertTrue(send("GET", "/api/v1/security/status", admin, null).body().contains("\"credentialsOnOlderKeys\":1"));
        assertEquals(1, rotation.reencrypt());
        String status = send("GET", "/api/v1/security/status", admin, null).body();
        assertTrue(status.contains("\"restrictedLogin\":true") && status.contains("\"rowLevelSecurity\":true"), status);
        assertTrue(status.contains("\"credentialsOnOlderKeys\":0") && status.contains("\"policyEngine\":\"opa\"")
            && status.contains("\"previousJwtSecretAccepted\":true"), status);
        assertEquals(200, send("POST", "/api/v1/instances/" + instId + "/collect", admin, null).statusCode(), "rotated credentials still work");
        assertEquals(204, send("POST", "/api/v1/instances/" + instId + "/credentials", admin, "{\"password\":\"mon-pass-123\"}").statusCode());
        assertEquals(404, send("POST", "/api/v1/instances/" + UUID.randomUUID() + "/credentials", admin, "{\"password\":\"x-new-pass-1\"}").statusCode());

        // The security log: the organisation's chain records what happened and verifies.
        String events = send("GET", "/api/v1/security/events?limit=500", dave, null).body();
        for (String kind : List.of("MEMBER_ADDED", "ROLE_CHANGED", "MEMBER_REMOVED", "ACCESS_DENIED", "SECURITY_ALERT", "LOGIN_OK",
            "SERVICE_ACCOUNT_CREATED", "SERVICE_TOKEN_ISSUED", "SERVICE_KEY_REVOKED", "SERVICE_ACCOUNT_DISABLED",
            "CREDENTIAL_KEY_ROTATED", "CREDENTIALS_ROTATED"))
            assertTrue(events.contains("\"kind\":\"" + kind + "\""), kind + " missing from " + events);
        assertFalse(events.contains("mon-pass-123") || events.contains(key1) || events.contains(PASSWORD), "no secrets in the log");
        assertTrue(send("GET", "/api/v1/security/events/verify", dave, null).body().contains("\"ok\":true"));
        // Events without an organisation (eve's lockout, refused keys) are on the deployment chain.
        var deployment = DbScope.asSystem(() -> SecurityLog.verify(db, SecurityLog.DEPLOYMENT));
        assertTrue(deployment.ok() && deployment.checked() > 0, deployment.toString());
        assertEquals(1L, DbScope.asSystem(() -> db.sql("select count(*) from security_events where kind = 'LOGIN_THROTTLED' and subject = 'eve@sec.test'")
            .query(Long.class).single()));

        // Tampering: the trigger refuses edits; with it disabled, verification finds the edited event. Putting the
        // original value back makes the chain verify again.
        String originalSubject = DbScope.asSystem(() -> db.sql("select coalesce(subject, '') from security_events where chain = :c and seq = 2")
            .param("c", orgId).query(String.class).single());
        try (var c = DriverManager.getConnection(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword()); var st = c.createStatement()) {
            var ex = assertThrows(java.sql.SQLException.class, () -> st.execute("delete from security_events"));
            assertTrue(ex.getMessage().contains("append-only"), ex.getMessage());
            st.execute("alter table security_events disable trigger security_events_append_only");
            st.execute("update security_events set subject = 'someone-else' where chain = '" + orgId + "' and seq = 2");
        }
        var bad = send("GET", "/api/v1/security/events/verify", admin, null).body();
        assertTrue(bad.contains("\"ok\":false") && bad.contains("\"brokenAtSeq\":2"), bad);
        try (var c = DriverManager.getConnection(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword());
             var ps = c.prepareStatement("update security_events set subject = nullif(?, '') where chain = ? and seq = 2")) {
            ps.setString(1, originalSubject);
            ps.setString(2, orgId);
            ps.executeUpdate();
            try (var st = c.createStatement()) { st.execute("alter table security_events enable trigger security_events_append_only"); }
        }
        assertTrue(send("GET", "/api/v1/security/events/verify", admin, null).body().contains("\"ok\":true"));

        backupAndRestore(UUID.fromString(orgId), UUID.fromString(instId));

        // Phase 10, several replicas: the scheduled collector claims an instance per interval, so two ticks (as from two
        // replicas) store one snapshot, not two.
        assertEquals(204, send("POST", "/api/v1/instances/" + instId + "/collectors/start", admin, null).statusCode());
        String countSql = "select count(*) from evidence where instance_id = :i";
        long before = DbScope.asSystem(() -> db.sql(countSql).param("i", UUID.fromString(instId)).query(Long.class).single());
        Thread t = new Thread(collectorJob::tick);
        t.start();
        collectorJob.tick();
        t.join(30_000);
        assertEquals(before + 1, DbScope.asSystem(() -> db.sql(countSql).param("i", UUID.fromString(instId)).query(Long.class).single()));

        // Metrics on the management port (never on the API port), including the security and collector counters.
        var metrics = http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + managementPort + "/actuator/prometheus")).build(),
            HttpResponse.BodyHandlers.ofString());
        assertEquals(200, metrics.statusCode());
        for (String m : List.of("dbf_security_events_total{kind=\"SECURITY_ALERT\"", "dbf_collections_total{result=\"ok\"",
            "http_server_requests_seconds_bucket", "hikaricp_connections_active", "jvm_memory_used_bytes"))
            assertTrue(metrics.body().contains(m), m + " missing from metrics");
        assertTrue(managementPort != port, "metrics must not share the API port");
        var onApiPort = send("GET", "/actuator/prometheus", null, null);
        assertTrue(onApiPort.statusCode() != 200 && !onApiPort.body().contains("jvm_memory"), "metrics are not served on the API port");
    }

    String jwt(String secret, String subject) {
        var enc = new NimbusJwtEncoder(new ImmutableSecret<>(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256")));
        Instant now = Instant.now();
        var claims = JwtClaimsSet.builder().issuer("dbforensics").subject(subject).issuedAt(now).expiresAt(now.plusSeconds(300)).build();
        return enc.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims)).getTokenValue();
    }

    /**
     * The documented backup (pg_dump custom format) restored into an empty database: every table's rows are identical,
     * the evidence and security chains verify exactly as they do on the original, and append-only triggers still hold.
     */
    void backupAndRestore(UUID org, UUID instance) throws Exception {
        String u = pg.getUsername(), d = pg.getDatabaseName();
        exec("pg_dump", "-U", u, "-d", d, "--format=custom", "--no-owner", "--file=/tmp/meta.dump");
        exec("createdb", "-U", u, "restored");
        exec("pg_restore", "-U", u, "-d", "restored", "--no-owner", "--exit-on-error", "/tmp/meta.dump");

        var ds = new DriverManagerDataSource("jdbc:postgresql://" + pg.getHost() + ":" + pg.getMappedPort(5432) + "/restored", u, pg.getPassword());
        JdbcClient restored = JdbcClient.create(ds);
        List<String> tables = db.sql("select table_name from information_schema.tables where table_schema = 'public' "
            + "and table_type = 'BASE TABLE' order by 1").query(String.class).list();
        assertTrue(tables.containsAll(List.of("evidence", "security_events", "users", "db_instances", "service_account_keys")), tables.toString());
        Map<String, String> original = new LinkedHashMap<>(), copy = new LinkedHashMap<>();
        for (String t : tables) {
            String q = "select count(*)::text || ':' || coalesce(md5(string_agg(t::text, '|' order by t::text)), '') from \"" + t + "\" t";
            original.put(t, DbScope.asSystem(() -> db.sql(q).query(String.class).single()));
            copy.put(t, restored.sql(q).query(String.class).single());
        }
        assertEquals(original, copy, "every table must restore row for row");
        assertNotNull(original.get("evidence"));
        assertFalse(original.get("evidence").startsWith("0:"), "the backup should contain evidence");

        assertEquals(DbScope.asSystem(() -> SecurityLog.verify(db, org.toString())), SecurityLog.verify(restored, org.toString()));
        assertEquals(DbScope.asSystem(() -> SecurityLog.verify(db, SecurityLog.DEPLOYMENT)), SecurityLog.verify(restored, SecurityLog.DEPLOYMENT));
        var ev = new EvidenceService(restored).verify(org, instance);
        assertTrue(ev.ok() && ev.records() >= 3, ev.toString());
        assertThrows(Exception.class, () -> restored.sql("delete from evidence").update(), "append-only triggers survive a restore");
        assertThrows(Exception.class, () -> restored.sql("delete from security_events").update());
    }

    void exec(String... cmd) throws Exception {
        var r = pg.execInContainer(cmd);
        assertEquals(0, r.getExitCode(), String.join(" ", cmd) + ": " + r.getStderr());
    }
}
