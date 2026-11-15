package io.dbforensics;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Base64;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** Phase 1 acceptance: log in, create an organisation, register a PostgreSQL instance; plus tenant isolation. */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class AcceptanceTest {
    @Container static final PostgreSQLContainer pg = new PostgreSQLContainer("postgres:18");

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", pg::getJdbcUrl);
        r.add("spring.datasource.username", pg::getUsername);
        r.add("spring.datasource.password", pg::getPassword);
        r.add("dbf.jwt-secret", () -> "test-secret-test-secret-test-secret-123");
        r.add("dbf.encryption-key", () -> Base64.getEncoder().encodeToString(new byte[32]));
        r.add("dbf.allow-private-targets", () -> "true");
    }

    @Value("${local.server.port}") int port;
    final HttpClient http = HttpClient.newHttpClient();

    HttpResponse<String> send(String method, String path, String token, String json) throws Exception {
        var b = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
            .header("Content-Type", "application/json")
            .method(method, json == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(json));
        if (token != null) b.header("Authorization", "Bearer " + token);
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    String field(String body, String name) {
        Matcher m = Pattern.compile("\"" + name + "\":\"([^\"]+)\"").matcher(body);
        assertTrue(m.find(), body);
        return m.group(1);
    }

    String signUp(String email) throws Exception {
        String creds = "{\"email\":\"" + email + "\",\"password\":\"correct-horse-battery\"}";
        assertEquals(201, send("POST", "/api/v1/auth/register", null, creds).statusCode());
        var login = send("POST", "/api/v1/auth/login", null, creds);
        assertEquals(200, login.statusCode());
        String token = field(login.body(), "accessToken");
        assertEquals(201, send("POST", "/api/v1/organisations", token, "{\"name\":\"Org of " + email + "\"}").statusCode());
        return token;
    }

    @Test
    void registerInstanceAndIsolateTenants() throws Exception {
        assertEquals(401, send("GET", "/api/v1/instances", null, null).statusCode());
        assertEquals(401, send("POST", "/api/v1/auth/login", null,
            "{\"email\":\"nobody@example.com\",\"password\":\"wrong-password-123\"}").statusCode());

        String alice = signUp("alice@example.com"), bob = signUp("bob@example.com");

        String body = "{\"name\":\"local\",\"host\":\"" + pg.getHost() + "\",\"port\":" + pg.getMappedPort(5432)
            + ",\"database\":\"" + pg.getDatabaseName() + "\",\"username\":\"" + pg.getUsername()
            + "\",\"password\":\"" + pg.getPassword() + "\",\"sslmode\":\"disable\"}";
        var created = send("POST", "/api/v1/instances", alice, body);
        assertEquals(201, created.statusCode());
        assertFalse(created.body().contains(pg.getPassword()), "password must never be returned");
        String id = field(created.body(), "id");

        // The container's default user is a superuser, so the connection guard must refuse it.
        var test = send("POST", "/api/v1/instances/" + id + "/test-connection", alice, null);
        assertEquals(200, test.statusCode());
        assertTrue(test.body().contains("\"ok\":false") && test.body().contains("superuser"), test.body());

        // The collector shares the same guard: no snapshot from a superuser role.
        var refused = send("GET", "/api/v1/instances/" + id + "/activity", alice, null);
        assertEquals(422, refused.statusCode());
        assertTrue(refused.body().contains("superuser"), refused.body());

        // Phase 2: a pg_monitor role yields a real snapshot.
        try (var conn = java.sql.DriverManager.getConnection(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword());
             var st = conn.createStatement()) {
            st.execute("create role mon login password 'mon-pass-123'");
            st.execute("grant pg_monitor to mon");
        }
        String monBody = body.replace("\"name\":\"local\"", "\"name\":\"mon\"")
            .replace("\"username\":\"" + pg.getUsername() + "\"", "\"username\":\"mon\"")
            .replace("\"password\":\"" + pg.getPassword() + "\"", "\"password\":\"mon-pass-123\"");
        String monId = field(send("POST", "/api/v1/instances", alice, monBody).body(), "id");
        var snap = send("GET", "/api/v1/instances/" + monId + "/activity", alice, null);
        assertEquals(200, snap.statusCode(), snap.body());
        assertTrue(snap.body().contains("sessionsByState") && snap.body().contains("numbackends"), snap.body());
        assertEquals(404, send("GET", "/api/v1/instances/" + monId + "/activity", bob, null).statusCode());

        // Bob must not see or touch Alice's instance.
        assertEquals(404, send("GET", "/api/v1/instances/" + id, bob, null).statusCode());
        assertEquals(404, send("POST", "/api/v1/instances/" + id + "/test-connection", bob, null).statusCode());
        assertEquals("[]", send("GET", "/api/v1/instances", bob, null).body());
        assertTrue(send("GET", "/api/v1/instances", alice, null).body().contains("\"local\""));
    }
}
