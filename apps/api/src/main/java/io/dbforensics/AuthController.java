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
    /** otp: the 6-digit authenticator code, required once MFA is on for the account. */
    record Login(@NotBlank @Email @Size(max = 254) String email, @NotBlank @Size(min = 12, max = 128) String password,
                 @jakarta.validation.constraints.Pattern(regexp = "^[0-9]{6}$") String otp) {}
    record Refresh(@NotBlank @Size(max = 100) String refreshToken) {}

    static final long TTL_SECONDS = 900;
    /** After this many failed logins for one email within LOCKOUT, further attempts are refused until the window passes. */
    static final int MAX_FAILURES = 5;
    static final Duration LOCKOUT = Duration.ofMinutes(15);

    private final JdbcClient db;
    private final PasswordEncoder encoder;
    private final JwtEncoder jwt;
    private final SecurityLog security;
    private final String dummyHash; // verified against when the email is unknown, to keep timing similar
    private final Sessions sessions;
    private final CredentialCipher cipher;

    AuthController(JdbcClient db, PasswordEncoder encoder, JwtEncoder jwt, SecurityLog security, Sessions sessions,
                   CredentialCipher cipher) {
        this.sessions = sessions;
        this.cipher = cipher;
        this.db = db;
        this.encoder = encoder;
        this.jwt = jwt;
        this.security = security;
        this.dummyHash = encoder.encode("not-a-real-password");
    }

    // Open self-registration: a new account can do nothing until it creates an organisation or an organisation's
    // administrator adds it.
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

    private record Account(UUID id, String hash, UUID org, String mfaSecretEnc) {}

    /**
     * Failed attempts are counted per email. The lockout is checked before the password, so a locked account gives
     * the same answer for a right or wrong password. Trade-off: anyone can lock an account for 15 minutes by failing
     * on purpose; that is preferred to unlimited guessing.
     */
    @PostMapping("/login")
    Object login(@Valid @RequestBody Login c, HttpServletRequest req) {
        String email = c.email().toLowerCase(Locale.ROOT);
        String ip = req.getRemoteAddr();
        var row = db.sql("select id, password_hash as hash, org_id as org, mfa_secret_enc from users where email = :e and kind = 'human' and disabled_at is null")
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
        String mfaSecret = ok && row.isPresent() && row.get().mfaSecretEnc() != null ? cipher.decrypt(row.get().mfaSecretEnc()) : null;
        if (ok && mfaSecret != null && c.otp() == null) {
            // Not a failure: the client asks for the code and sends both again.
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "mfa_required");
        }
        String failure = row.isEmpty() || !ok ? "password" : null;
        if (failure == null && mfaSecret != null && !acceptCode(uid, mfaSecret, c.otp())) failure = "mfa";
        if (failure != null) {
            security.record("LOGIN_FAILED", org, uid, email, ip, Map.of("knownAccount", row.isPresent(), "factor", failure));
            if (security.recentFailures(email, LOCKOUT) == MAX_FAILURES)
                security.record("SECURITY_ALERT", org, uid, email, ip,
                    Map.of("reason", "login locked after repeated failures", "failures", MAX_FAILURES));
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "invalid credentials");
        }
        security.record("LOGIN_OK", org, uid, email, ip, Map.of("mfa", mfaSecret != null));
        return withRefresh(token(uid.toString(), null), sessions.start(uid));
    }

    /** Accepts a TOTP code once: the matched time step must be newer than the last one used for this account. */
    boolean acceptCode(UUID user, String secret, String code) {
        var step = Totp.verify(secret, code, Instant.now().getEpochSecond());
        if (step.isEmpty()) return false;
        return db.sql("update users set mfa_last_step = :s where id = :u and (mfa_last_step is null or mfa_last_step < :s)")
            .param("s", step.getAsLong()).param("u", user).update() == 1;
    }

    /** A new access token and a new refresh token for a refresh token that has not been used before. */
    @PostMapping("/refresh")
    Object refresh(@Valid @RequestBody Refresh b, HttpServletRequest req) {
        var r = sessions.rotate(b.refreshToken(), req.getRemoteAddr())
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED, "invalid, expired or reused refresh token"));
        return withRefresh(token(r.user().toString(), null), r.refreshToken());
    }

    /** Ends the sign-in this refresh token belongs to. Always 204, so it reveals nothing about the token. */
    @PostMapping("/logout")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void logout(@Valid @RequestBody Refresh b) { sessions.revoke(b.refreshToken()); }

    private static Map<String, Object> withRefresh(Map<String, Object> access, String refresh) {
        var out = new java.util.LinkedHashMap<String, Object>(access);
        out.put("refreshToken", refresh);
        out.put("refreshExpiresIn", Sessions.TOKEN_TTL.toSeconds());
        return out;
    }

    /**
     * Workload sign-in: a service-account key is exchanged for a short-lived access token bound to that key. The key
     * is looked up by its SHA-256, so the database never holds anything that could be replayed as a key.
     */
    @PostMapping("/token")
    Object exchange(@Valid @RequestBody KeyExchange b, HttpServletRequest req) {
        String ip = req.getRemoteAddr();
        record Hit(UUID keyId, UUID account, UUID org) {}
        var hit = DbScope.asSystem(() -> db.sql("""
                update service_account_keys k set last_used_at = now()
                from users u
                where k.key_hash = :h and k.revoked_at is null and k.expires_at > now()
                  and u.id = k.account_id and u.kind = 'service' and u.disabled_at is null
                returning k.id as key_id, k.account_id as account, k.org_id as org""")
            .param("h", EvidenceChain.sha256Hex(b.key())).query(Hit.class).optional());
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
