package io.dbforensics;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/v1/auth")
class AuthController {
    record Creds(@NotBlank @Email @Size(max = 254) String email, @NotBlank @Size(min = 12, max = 128) String password) {}
    record KeyExchange(@NotBlank @Size(max = 200) String key) {}

    static final long TTL_SECONDS = 900;
    /** After this many failed logins for one email within LOCKOUT, further attempts are refused until the window passes. */
    static final int MAX_FAILURES = 5;
    static final Duration LOCKOUT = Duration.ofMinutes(15);

    private final JdbcClient db;
    private final PasswordEncoder encoder;
    private final JwtEncoder jwt;
    private final SecurityLog security;
    private final String dummyHash; // verified against when the email is unknown, to keep timing similar

    AuthController(JdbcClient db, PasswordEncoder encoder, JwtEncoder jwt, SecurityLog security) {
        this.db = db;
        this.encoder = encoder;
        this.jwt = jwt;
        this.security = security;
        this.dummyHash = encoder.encode("not-a-real-password");
    }

    // shortcut: open self-registration, no refresh token or MFA. A new account can do nothing until it creates an
    // organisation or an organisation's administrator adds it.
    @PostMapping("/register")
    @ResponseStatus(HttpStatus.CREATED)
    void register(@Valid @RequestBody Creds c) {
        try {
            db.sql("insert into users(email, password_hash) values (lower(:e), :h)")
                .param("e", c.email()).param("h", encoder.encode(c.password())).update();
        } catch (DuplicateKeyException e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "email already registered");
        }
    }

    private record Account(UUID id, String hash, UUID org) {}

    /**
     * Failed attempts are counted per email. The lockout is checked before the password, so a locked account gives
     * the same answer for a right or wrong password. Trade-off: anyone can lock an account for 15 minutes by failing
     * on purpose; that is preferred to unlimited guessing.
     */
    @PostMapping("/login")
    Object login(@Valid @RequestBody Creds c, HttpServletRequest req) {
        String email = c.email().toLowerCase(Locale.ROOT);
        String ip = req.getRemoteAddr();
        var row = db.sql("select id, password_hash as hash, org_id as org from users where email = :e and kind = 'human' and disabled_at is null")
            .param("e", email).query(Account.class).optional();
        UUID org = row.map(Account::org).orElse(null);
        UUID uid = row.map(Account::id).orElse(null);

        if (security.recentFailures(email, LOCKOUT) >= MAX_FAILURES) {
            security.record("LOGIN_THROTTLED", org, uid, email, ip, Map.of());
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "too many failed attempts; try again later") {
                @Override
                public HttpHeaders getHeaders() {
                    HttpHeaders h = new HttpHeaders();
                    h.set(HttpHeaders.RETRY_AFTER, Long.toString(LOCKOUT.toSeconds()));
                    return h;
                }
            };
        }
        boolean ok = encoder.matches(c.password(), row.map(Account::hash).orElse(dummyHash));
        if (row.isEmpty() || !ok) {
            security.record("LOGIN_FAILED", org, uid, email, ip, Map.of("knownAccount", row.isPresent()));
            if (security.recentFailures(email, LOCKOUT) == MAX_FAILURES)
                security.record("SECURITY_ALERT", org, uid, email, ip,
                    Map.of("reason", "login locked after repeated failures", "failures", MAX_FAILURES));
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "invalid credentials");
        }
        security.record("LOGIN_OK", org, uid, email, ip, Map.of());
        return token(uid.toString(), null);
    }

    /**
     * Workload sign-in: a service-account key is exchanged for a short-lived access token bound to that key. The key
     * is looked up by its SHA-256, so the database never holds anything that could be replayed as a key.
     */
    @PostMapping("/token")
    Object exchange(@Valid @RequestBody KeyExchange b, HttpServletRequest req) {
        String ip = req.getRemoteAddr();
        record Hit(UUID keyId, UUID account, UUID org) {}
        var hit = db.sql("""
                update service_account_keys k set last_used_at = now()
                from users u
                where k.key_hash = :h and k.revoked_at is null and k.expires_at > now()
                  and u.id = k.account_id and u.kind = 'service' and u.disabled_at is null
                returning k.id as key_id, k.account_id as account, k.org_id as org""")
            .param("h", EvidenceChain.sha256Hex(b.key())).query(Hit.class).optional();
        if (hit.isEmpty()) {
            String shown = b.key().startsWith(ServiceAccountController.KEY_PREFIX)
                ? b.key().substring(0, Math.min(b.key().length(), ServiceAccountController.KEY_PREFIX.length() + 6)) : "(not a key)";
            security.record("SERVICE_TOKEN_REFUSED", null, null, shown, ip, Map.of());
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "invalid, expired or revoked key");
        }
        security.record("SERVICE_TOKEN_ISSUED", hit.get().org(), hit.get().account(), hit.get().keyId().toString(), ip, Map.of());
        return token(hit.get().account().toString(), hit.get().keyId().toString());
    }

    private Map<String, Object> token(String subject, String serviceKey) {
        Instant now = Instant.now();
        var claims = JwtClaimsSet.builder().issuer("dbforensics").subject(subject)
            .issuedAt(now).expiresAt(now.plusSeconds(TTL_SECONDS));
        if (serviceKey != null) claims.claim("sak", serviceKey);
        String token = jwt.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims.build())).getTokenValue();
        return Map.of("accessToken", token, "expiresIn", TTL_SECONDS);
    }
}
