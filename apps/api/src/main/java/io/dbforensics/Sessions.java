package io.dbforensics;

import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Rotating refresh tokens. Each sign-in starts a family; each refresh marks the presented token used and issues a new one
 * in the same family. A token that is presented a second time was copied, so the whole family is revoked and a security
 * alert is raised. Only SHA-256 hashes are stored.
 */
@Component
class Sessions {
    static final Duration TOKEN_TTL = Duration.ofHours(8);
    static final Duration FAMILY_TTL = Duration.ofDays(7);
    static final String PREFIX = "dbfr_";
    private static final SecureRandom RANDOM = new SecureRandom();

    record Rotated(UUID user, String refreshToken) {}

    private record Row(UUID id, UUID userId, UUID family, OffsetDateTime familyStartedAt, OffsetDateTime expiresAt,
                       OffsetDateTime usedAt, OffsetDateTime revokedAt) {}

    private final JdbcClient db;
    private final SecurityLog security;

    Sessions(JdbcClient db, SecurityLog security) { this.db = db; this.security = security; }

    /** Starts a new family for a person who just signed in. */
    String start(UUID user) { return issue(user, UUID.randomUUID(), OffsetDateTime.now(ZoneOffset.UTC)); }

    /** Exchanges a refresh token for a new one; empty if it is unknown, expired, revoked or reused. */
    Optional<Rotated> rotate(String token, String ip) {
        if (token == null || !token.startsWith(PREFIX) || token.length() > 100) return Optional.empty();
        var found = db.sql("""
                select id, user_id, family, family_started_at, expires_at, used_at, revoked_at
                from refresh_tokens where token_hash = :h""")
            .param("h", EvidenceChain.sha256Hex(token)).query(Row.class).optional();
        if (found.isEmpty()) return Optional.empty();
        Row r = found.get();
        if (r.revokedAt() != null) return Optional.empty();
        if (r.usedAt() != null) {
            reused(r, ip);
            return Optional.empty();
        }
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        if (r.expiresAt().isBefore(now) || r.familyStartedAt().plus(FAMILY_TTL).isBefore(now)) return Optional.empty();
        boolean active = db.sql("select count(*) from users where id = :u and kind = 'human' and disabled_at is null")
            .param("u", r.userId()).query(Long.class).single() == 1;
        if (!active) return Optional.empty();
        // Compare-and-set: of two concurrent refreshes with the same token, only one wins; the other counts as reuse.
        int claimed = db.sql("update refresh_tokens set used_at = now() where id = :i and used_at is null and revoked_at is null")
            .param("i", r.id()).update();
        if (claimed == 0) {
            reused(r, ip);
            return Optional.empty();
        }
        return Optional.of(new Rotated(r.userId(), issue(r.userId(), r.family(), r.familyStartedAt())));
    }

    /** Ends the sign-in the token belongs to. Unknown tokens are ignored. */
    void revoke(String token) {
        if (token == null || !token.startsWith(PREFIX) || token.length() > 100) return;
        db.sql("""
            update refresh_tokens set revoked_at = now()
            where revoked_at is null and family = (select family from refresh_tokens where token_hash = :h)""")
            .param("h", EvidenceChain.sha256Hex(token)).update();
    }

    /** Ends every sign-in of a person, for example after MFA is switched on or off. */
    void revokeAll(UUID user) {
        db.sql("update refresh_tokens set revoked_at = now() where user_id = :u and revoked_at is null").param("u", user).update();
    }

    private void reused(Row r, String ip) {
        db.sql("update refresh_tokens set revoked_at = now() where family = :f and revoked_at is null").param("f", r.family()).update();
        UUID org = db.sql("select org_id from users where id = :u").param("u", r.userId()).query(UUID.class).optional().orElse(null);
        security.record("SECURITY_ALERT", org, r.userId(), null, ip,
            Map.of("reason", "refresh token reused; the sign-in was revoked", "family", r.family().toString()));
    }

    private String issue(UUID user, UUID family, OffsetDateTime familyStarted) {
        byte[] b = new byte[32];
        RANDOM.nextBytes(b);
        String token = PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(b);
        db.sql("""
            insert into refresh_tokens(user_id, family, family_started_at, token_hash, expires_at)
            values (:u, :f, :s, :h, :e)""")
            .param("u", user).param("f", family).param("s", familyStarted).param("h", EvidenceChain.sha256Hex(token))
            .param("e", OffsetDateTime.ofInstant(Instant.now().plus(TOKEN_TTL), ZoneOffset.UTC)).update();
        return token;
    }
}
