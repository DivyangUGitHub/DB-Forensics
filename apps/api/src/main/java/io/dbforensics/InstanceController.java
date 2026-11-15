package io.dbforensics;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Properties;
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
                    Boolean lastTestOk, OffsetDateTime lastTestAt, String lastTestMessage) {}

    record Conn(String host, int port, String database, String username, String passwordEnc, String sslmode) {}
    record TestResult(boolean ok, String message) {}

    private static final String COLS =
        "id, name, host, port, database, username, sslmode, last_test_ok, last_test_at, last_test_message";

    private final JdbcClient db;
    private final Tenants tenants;
    private final CredentialCipher cipher;
    private final Props props;

    InstanceController(JdbcClient db, Tenants tenants, CredentialCipher cipher, Props props) {
        this.db = db; this.tenants = tenants; this.cipher = cipher; this.props = props;
    }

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

    @GetMapping
    List<Instance> list(Authentication a) {
        return db.sql("select " + COLS + " from db_instances where org_id = :o order by name")
            .param("o", tenants.org(a)).query(Instance.class).list();
    }

    @GetMapping("/{id}")
    Instance get(@PathVariable UUID id, Authentication a) {
        return db.sql("select " + COLS + " from db_instances where id = :i and org_id = :o")
            .param("i", id).param("o", tenants.org(a)).query(Instance.class).optional()
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }

    @PostMapping("/{id}/test-connection")
    TestResult test(@PathVariable UUID id, Authentication a) {
        UUID org = tenants.org(a);
        Conn c = db.sql("select host, port, database, username, password_enc, sslmode from db_instances where id = :i and org_id = :o")
            .param("i", id).param("o", org).query(Conn.class).optional()
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));

        boolean ok = false;
        String msg;
        try {
            TargetValidator.check(c.host(), props.allowPrivateTargets());
            Properties p = new Properties();
            p.setProperty("user", c.username());
            p.setProperty("password", cipher.decrypt(c.passwordEnc()));
            p.setProperty("sslmode", c.sslmode());
            p.setProperty("connectTimeout", "5");
            p.setProperty("loginTimeout", "5");
            p.setProperty("socketTimeout", "10");
            p.setProperty("ApplicationName", "dbforensics-test");
            p.setProperty("options", "-c statement_timeout=5000 -c default_transaction_read_only=on");
            String host = c.host().contains(":") ? "[" + c.host() + "]" : c.host();
            try (var conn = DriverManager.getConnection("jdbc:postgresql://" + host + ":" + c.port() + "/" + c.database(), p);
                 var st = conn.createStatement();
                 var rs = st.executeQuery("select current_setting('server_version'), "
                     + "(select rolsuper from pg_roles where rolname = current_user)")) {
                rs.next();
                if (rs.getBoolean(2)) {
                    msg = "refused: the role is a superuser; use a least-privilege monitoring role";
                } else {
                    ok = true;
                    msg = "connected, PostgreSQL " + rs.getString(1);
                }
            }
        } catch (IllegalArgumentException e) {
            msg = e.getMessage();
        } catch (SQLException e) {
            msg = "connection failed (SQLSTATE " + e.getSQLState() + ")"; // driver message may echo host details
        }
        db.sql("update db_instances set last_test_at = now(), last_test_ok = :ok, last_test_message = :m where id = :i and org_id = :o")
            .param("ok", ok).param("m", msg).param("i", id).param("o", org).update();
        return new TestResult(ok, msg);
    }
}
