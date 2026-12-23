package io.dbforensics;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Properties;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/** The only way the app opens a connection to a monitored database. */
// shortcut: a fresh connection per call, no pooling or rate limit; add a bounded per-target pool with the Phase 3 scheduler.
@Component
class TargetConnector {
    interface Work<T> { T run(Connection c) throws SQLException; }

    record Conn(String host, int port, String database, String username, String passwordEnc, String sslmode) {}

    private final JdbcClient db;
    private final CredentialCipher cipher;
    private final Props props;

    TargetConnector(JdbcClient db, CredentialCipher cipher, Props props) {
        this.db = db; this.cipher = cipher; this.props = props;
    }

    /** 404 if the instance is not in the caller's organisation; IllegalArgumentException for refused targets or roles. */
    <T> T with(UUID org, UUID id, Work<T> work) throws SQLException {
        Conn c = db.sql("select host, port, database, username, password_enc, sslmode from db_instances where id = :i and org_id = :o")
            .param("i", id).param("o", org).query(Conn.class).optional()
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        TargetValidator.check(c.host(), props.allowPrivateTargets());

        Properties p = new Properties();
        p.setProperty("user", c.username());
        p.setProperty("password", cipher.decrypt(c.passwordEnc()));
        p.setProperty("sslmode", c.sslmode());
        p.setProperty("connectTimeout", "5");
        p.setProperty("loginTimeout", "5");
        p.setProperty("socketTimeout", "10");
        p.setProperty("ApplicationName", "dbforensics");
        // Re-checks the address the driver actually connects to (DNS rebinding); see GuardedSocketFactory.
        p.setProperty("socketFactory", GuardedSocketFactory.class.getName());
        p.setProperty("socketFactoryArg", props.allowPrivateTargets() ? "private" : "public");
        // lock_timeout bounds how long planning or a catalog read may wait behind someone else's lock.
        p.setProperty("options", "-c statement_timeout=5000 -c lock_timeout=2000 -c default_transaction_read_only=on");
        // Simple query mode: EXPLAIN (GENERIC_PLAN) accepts $1-style placeholders only when the server sees the text as is.
        p.setProperty("preferQueryMode", "simple");
        String host = c.host().contains(":") ? "[" + c.host() + "]" : c.host();

        try (Connection conn = DriverManager.getConnection("jdbc:postgresql://" + host + ":" + c.port() + "/" + c.database(), p)) {
            conn.setReadOnly(true);
            try (var st = conn.createStatement();
                 var rs = st.executeQuery("select rolsuper from pg_roles where rolname = current_user")) {
                if (rs.next() && rs.getBoolean(1))
                    throw new IllegalArgumentException("refused: the role is a superuser; use a least-privilege monitoring role");
            }
            return work.run(conn);
        }
    }
}
