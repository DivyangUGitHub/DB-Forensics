package io.dbforensics;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Startup security work: refuses an unverified metadata-database connection when TLS is required, and re-encrypts
 * stored target credentials that are still under an older encryption key.
 *
 * Rotating the credential key: set DBF_ENCRYPTION_KEY to a new key and DBF_ENCRYPTION_KEYS_PREVIOUS to the old one,
 * restart (every row is re-encrypted here; the count is in the security log), then remove the old key.
 */
@Component
class SecretRotation {
    private static final Logger log = LoggerFactory.getLogger(SecretRotation.class);
    private final JdbcClient db;
    private final CredentialCipher cipher;
    private final SecurityLog security;

    SecretRotation(JdbcClient db, CredentialCipher cipher, SecurityLog security, Props props,
                   @Value("${spring.datasource.url:}") String dbUrl) {
        this.db = db;
        this.cipher = cipher;
        this.security = security;
        if (props.security() != null && props.security().requireDbTls()) requireVerifiedTls(dbUrl);
    }

    /** sslmode=verify-full checks the certificate chain and the host name; verify-ca only the chain. */
    static void requireVerifiedTls(String jdbcUrl) {
        String u = jdbcUrl == null ? "" : jdbcUrl.toLowerCase(java.util.Locale.ROOT);
        if (!u.matches(".*[?&]sslmode=(verify-full|verify-ca)(&.*)?$"))
            throw new IllegalStateException("dbf.security.require-db-tls is set but the metadata database URL does not use "
                + "sslmode=verify-full or verify-ca");
    }

    @EventListener(ApplicationReadyEvent.class)
    void reencryptOnStartup() {
        int n = reencrypt();
        if (n > 0) log.info("re-encrypted {} stored credentials under key {}", n, cipher.activeKeyId());
    }

    /** Returns how many rows were re-encrypted. Each row is compared-and-set, so concurrent writers are not overwritten. */
    int reencrypt() { return DbScope.asSystem(this::reencryptAll); } // runs across every organisation

    private int reencryptAll() {
        record Row(UUID id, UUID orgId, String passwordEnc) {}
        List<Row> rows = db.sql("select id, org_id, password_enc from db_instances").query(Row.class).list();
        int done = 0;
        java.util.Map<UUID, Integer> perOrg = new java.util.HashMap<>();
        for (Row r : rows) {
            if (cipher.isCurrent(r.passwordEnc())) continue;
            String plain;
            try {
                plain = cipher.decrypt(r.passwordEnc());
            } catch (IllegalStateException e) {
                log.error("instance {}: stored credentials cannot be decrypted with any configured key", r.id());
                continue;
            }
            int n = db.sql("update db_instances set password_enc = :n where id = :i and password_enc = :o")
                .param("n", cipher.encrypt(plain)).param("i", r.id()).param("o", r.passwordEnc()).update();
            if (n == 1) {
                done++;
                perOrg.merge(r.orgId(), 1, Integer::sum);
            }
        }
        perOrg.forEach((org, count) -> security.record("CREDENTIAL_KEY_ROTATED", org, null, null, null,
            Map.of("rows", count, "keyId", cipher.activeKeyId())));
        return done;
    }
}
