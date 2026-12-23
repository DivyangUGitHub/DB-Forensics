package io.dbforensics;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.Authentication;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

/**
 * A person's own authenticator (TOTP) settings. Every action needs a signed-in person; turning MFA on needs a code from
 * the new authenticator, and turning it off needs both the password and a current code. Either change ends all other
 * sign-ins of that person.
 */
@RestController
@RequestMapping("/api/v1/auth/mfa")
class MfaController {
    record Code(@NotBlank @Pattern(regexp = "^[0-9]{6}$") String otp) {}
    record Disable(@NotBlank @Size(max = 128) String password, @NotBlank @Pattern(regexp = "^[0-9]{6}$") String otp) {}

    private record Me(UUID id, String email, UUID org, String passwordHash, String mfaSecretEnc, String mfaPendingEnc) {}

    private final JdbcClient db;
    private final Tenants tenants;
    private final CredentialCipher cipher;
    private final PasswordEncoder encoder;
    private final SecurityLog security;
    private final Sessions sessions;
    private final AuthController auth;

    MfaController(JdbcClient db, Tenants tenants, CredentialCipher cipher, PasswordEncoder encoder, SecurityLog security,
                  Sessions sessions, AuthController auth) {
        this.db = db; this.tenants = tenants; this.cipher = cipher; this.encoder = encoder; this.security = security;
        this.sessions = sessions; this.auth = auth;
    }

    @GetMapping
    Map<String, Object> status(Authentication a) {
        Me me = me(a);
        var m = new LinkedHashMap<String, Object>();
        m.put("enabled", me.mfaSecretEnc() != null);
        m.put("pending", me.mfaPendingEnc() != null);
        return m;
    }

    /** Creates a new secret to add to an authenticator app. It is not used for sign-in until confirmed with a code. */
    @PostMapping("/setup")
    Map<String, Object> setup(Authentication a) {
        Me me = me(a);
        if (me.mfaSecretEnc() != null) throw new ResponseStatusException(HttpStatus.CONFLICT, "MFA is already on; turn it off first");
        String secret = Totp.newSecret();
        db.sql("update users set mfa_pending_enc = :p where id = :u").param("p", cipher.encrypt(secret)).param("u", me.id()).update();
        var m = new LinkedHashMap<String, Object>();
        m.put("secret", secret);
        m.put("otpauthUri", Totp.otpauthUri("DBForensics", me.email(), secret));
        return m;
    }

    @PostMapping("/enable")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void enable(@Valid @RequestBody Code b, Authentication a, HttpServletRequest req) {
        Me me = me(a);
        if (me.mfaPendingEnc() == null) throw new ResponseStatusException(HttpStatus.CONFLICT, "start with /setup");
        String secret = cipher.decrypt(me.mfaPendingEnc());
        if (!auth.acceptCode(me.id(), secret, b.otp())) {
            security.record("MFA_CODE_REJECTED", me.org(), me.id(), me.email(), req.getRemoteAddr(), Map.of("action", "enable"));
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "code does not match; check the device clock");
        }
        db.sql("update users set mfa_secret_enc = mfa_pending_enc, mfa_pending_enc = null, mfa_enabled_at = now() where id = :u")
            .param("u", me.id()).update();
        sessions.revokeAll(me.id());
        security.record("MFA_ENABLED", me.org(), me.id(), me.email(), req.getRemoteAddr(), Map.of());
    }

    @PostMapping("/disable")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void disable(@Valid @RequestBody Disable b, Authentication a, HttpServletRequest req) {
        Me me = me(a);
        if (me.mfaSecretEnc() == null) throw new ResponseStatusException(HttpStatus.CONFLICT, "MFA is not on");
        boolean ok = encoder.matches(b.password(), me.passwordHash())
            && auth.acceptCode(me.id(), cipher.decrypt(me.mfaSecretEnc()), b.otp());
        if (!ok) {
            security.record("MFA_CODE_REJECTED", me.org(), me.id(), me.email(), req.getRemoteAddr(), Map.of("action", "disable"));
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "password or code is wrong");
        }
        db.sql("update users set mfa_secret_enc = null, mfa_pending_enc = null, mfa_enabled_at = null where id = :u")
            .param("u", me.id()).update();
        sessions.revokeAll(me.id());
        security.record("MFA_DISABLED", me.org(), me.id(), me.email(), req.getRemoteAddr(), Map.of());
    }

    /** The signed-in person; service accounts have no MFA. These paths are outside the policy interceptor, so check here. */
    private Me me(Authentication a) {
        if (a == null || !a.isAuthenticated()) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        Tenants.Caller c = tenants.caller(a);
        if (!"human".equals(c.kind())) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "only people have MFA");
        return db.sql("select id, email, org_id as org, password_hash, mfa_secret_enc, mfa_pending_enc from users where id = :u")
            .param("u", c.id()).query(Me.class).single();
    }
}
