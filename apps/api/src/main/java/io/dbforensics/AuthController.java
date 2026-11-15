package io.dbforensics;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.Map;
import org.springframework.dao.DuplicateKeyException;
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

    private static final long TTL_SECONDS = 900;
    private final JdbcClient db;
    private final PasswordEncoder encoder;
    private final JwtEncoder jwt;
    private final String dummyHash; // verified against when the email is unknown, to keep timing similar

    AuthController(JdbcClient db, PasswordEncoder encoder, JwtEncoder jwt) {
        this.db = db;
        this.encoder = encoder;
        this.jwt = jwt;
        this.dummyHash = encoder.encode("not-a-real-password");
    }

    // shortcut: open self-registration, no login throttling, no refresh token or MFA; add in Phase 9.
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

    @PostMapping("/login")
    Map<String, Object> login(@Valid @RequestBody Creds c) {
        var row = db.sql("select id::text, password_hash from users where email = lower(:e)")
            .param("e", c.email()).query((rs, i) -> new String[] {rs.getString(1), rs.getString(2)}).optional();
        boolean ok = encoder.matches(c.password(), row.map(r -> r[1]).orElse(dummyHash));
        if (row.isEmpty() || !ok) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "invalid credentials");

        Instant now = Instant.now();
        var claims = JwtClaimsSet.builder().issuer("dbforensics").subject(row.get()[0])
            .issuedAt(now).expiresAt(now.plusSeconds(TTL_SECONDS)).build();
        String token = jwt.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims)).getTokenValue();
        return Map.of("accessToken", token, "expiresIn", TTL_SECONDS);
    }
}
