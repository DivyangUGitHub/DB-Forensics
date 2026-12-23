package io.dbforensics;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/v1/instances")
class InstanceController {
    record NewInstance(
        @NotBlank @Size(max = 100) String name,
        @NotBlank @Size(max = 253) @Pattern(regexp = "^[A-Za-z0-9.:-]+$") String host,
        @Min(1) @Max(65535) int port,
        @NotBlank @Pattern(regexp = "^[A-Za-z0-9_-]{1,63}$") String database,
        @NotBlank @Size(max = 63) String username,
        @NotBlank @Size(max = 256) String password,
        @Pattern(regexp = "^(disable|require|verify-ca|verify-full)$") String sslmode) {}

    record Instance(UUID id, String name, String host, int port, String database, String username, String sslmode,
                    Boolean lastTestOk, OffsetDateTime lastTestAt, String lastTestMessage,
                    boolean collecting, OffsetDateTime lastCollectAt, String lastCollectError) {}

    record TestResult(boolean ok, String message) {}

    /** New monitoring credentials for a target, for example after rotating the role's password on the server. */
    record NewCredentials(@Size(max = 63) String username, @NotBlank @Size(max = 256) String password) {}

    private static final String COLS =
        "id, name, host, port, database, username, sslmode, last_test_ok, last_test_at, last_test_message, "
        + "collecting, last_collect_at, last_collect_error";

    private final JdbcClient db;
    private final Tenants tenants;
    private final CredentialCipher cipher;
    private final Props props;
    private final TargetConnector connector;
    private final SecurityLog security;

    InstanceController(JdbcClient db, Tenants tenants, CredentialCipher cipher, Props props, TargetConnector connector,
                       SecurityLog security) {
        this.db = db; this.tenants = tenants; this.cipher = cipher; this.props = props; this.connector = connector;
        this.security = security;
    }

    @Policy.Requires("instance.write")

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    Instance create(@Valid @RequestBody NewInstance b, Authentication a) {
        UUID org = tenants.org(a);
        String ssl = b.sslmode() == null ? "verify-full" : b.sslmode();
        // Unencrypted connections are only acceptable where private targets are (local development).
        if (ssl.equals("disable") && !props.allowPrivateTargets())
            throw new IllegalArgumentException("sslmode=disable is not allowed in this deployment");
        TargetValidator.check(b.host(), props.allowPrivateTargets());
        try {
            return db.sql("""
                insert into db_instances(org_id, name, host, port, database, username, password_enc, sslmode)
                values (:o, :n, :h, :p, :d, :u, :pw, :s) returning\s""" + COLS)
                .param("o", org).param("n", b.name()).param("h", b.host()).param("p", b.port())
                .param("d", b.database()).param("u", b.username()).param("pw", cipher.encrypt(b.password()))
                .param("s", ssl).query(Instance.class).single();
        } catch (DuplicateKeyException e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "an instance with this name already exists");
        }
    }

    @Policy.Requires("instance.read")

    @GetMapping
    List<Instance> list(Authentication a) {
        return db.sql("select " + COLS + " from db_instances where org_id = :o order by name")
            .param("o", tenants.org(a)).query(Instance.class).list();
    }

    @Policy.Requires("instance.read")

    @GetMapping("/{id}")
    Instance get(@PathVariable UUID id, Authentication a) {
        return db.sql("select " + COLS + " from db_instances where id = :i and org_id = :o")
            .param("i", id).param("o", tenants.org(a)).query(Instance.class).optional()
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }

    @Policy.Requires("instance.test")

    @PostMapping("/{id}/test-connection")
    TestResult test(@PathVariable UUID id, Authentication a) {
        UUID org = tenants.org(a);
        TestResult r;
        try {
            r = connector.with(org, id, conn -> {
                try (var st = conn.createStatement(); var rs = st.executeQuery("select current_setting('server_version')")) {
                    rs.next();
                    return new TestResult(true, "connected, PostgreSQL " + rs.getString(1));
                }
            });
        } catch (IllegalArgumentException e) {
            r = new TestResult(false, e.getMessage());
        } catch (SQLException e) {
            r = new TestResult(false, "connection failed (SQLSTATE " + e.getSQLState() + ")"); // driver message may echo host details
        }
        db.sql("update db_instances set last_test_at = now(), last_test_ok = :ok, last_test_message = :m where id = :i and org_id = :o")
            .param("ok", r.ok()).param("m", r.message()).param("i", id).param("o", org).update();
        return r;
    }

    /** Replaces the stored credentials; the old password is overwritten, never returned, and the last test is cleared. */
    @Policy.Requires("instance.write")
    @PostMapping("/{id}/credentials")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void rotateCredentials(@PathVariable UUID id, @Valid @RequestBody NewCredentials b, Authentication a,
                           jakarta.servlet.http.HttpServletRequest req) {
        UUID org = tenants.org(a);
        boolean newUser = b.username() != null && !b.username().isBlank();
        int n = db.sql("""
                update db_instances set password_enc = :pw, username = coalesce(:u, username),
                  last_test_at = null, last_test_ok = null, last_test_message = null
                where id = :i and org_id = :o""")
            .param("pw", cipher.encrypt(b.password())).param("u", newUser ? b.username() : null)
            .param("i", id).param("o", org).update();
        if (n == 0) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        security.record("CREDENTIALS_ROTATED", org, UUID.fromString(a.getName()), id.toString(), req.getRemoteAddr(),
            java.util.Map.of("instance", id.toString(), "usernameChanged", newUser));
    }
}
