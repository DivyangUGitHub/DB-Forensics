package io.dbforensics;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.security.SecureRandom;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.Authentication;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

/**
 * Service accounts: non-human identities for pipelines and other workloads. A workload holds a key, exchanges it at
 * POST /api/v1/auth/token for a 15-minute access token, and acts with the account's role, never as an administrator.
 * Keys expire, can be rotated (two live keys at most, so a new one can be rolled out before the old is revoked) and
 * revoked; a revoked key's tokens stop working on their next request.
 */
@RestController
@RequestMapping("/api/v1/service-accounts")
class ServiceAccountController {
    static final String KEY_PREFIX = "dbf_sa_";
    static final int MAX_LIVE_KEYS = 2;

    record Account(UUID id, String name, String role, OffsetDateTime createdAt, OffsetDateTime disabledAt, List<Key> keys) {}
    record Key(UUID id, String prefix, OffsetDateTime createdAt, OffsetDateTime expiresAt, OffsetDateTime revokedAt,
               OffsetDateTime lastUsedAt) {}
    record NewAccount(@NotBlank @Size(max = 100) @Pattern(regexp = "^[A-Za-z0-9 ._-]+$") String name,
                      @NotBlank @Pattern(regexp = "^(INVESTIGATOR|VIEWER|AUDITOR)$") String role,
                      @Min(1) @Max(365) Integer ttlDays) {}
    record NewKey(@Min(1) @Max(365) Integer ttlDays) {}

    private final JdbcClient db;
    private final Tenants tenants;
    private final SecurityLog security;
    private final SecureRandom random = new SecureRandom();

    ServiceAccountController(JdbcClient db, Tenants tenants, SecurityLog security) {
        this.db = db;
        this.tenants = tenants;
        this.security = security;
    }

    @Policy.Requires("service_accounts.read")
    @GetMapping
    List<Account> list(Authentication a) {
        UUID org = tenants.org(a);
        return db.sql("select id, display_name, role, created_at, disabled_at from users where org_id = :o and kind = 'service' order by display_name")
            .param("o", org).query((rs, n) -> {
                UUID id = rs.getObject(1, UUID.class);
                return new Account(id, rs.getString(2), rs.getString(3), rs.getObject(4, OffsetDateTime.class),
                    rs.getObject(5, OffsetDateTime.class), keys(org, id));
            }).list();
    }

    /** Creates the account and its first key. The key is in this response only; it is stored as a SHA-256 hash. */
    @Policy.Requires("service_accounts.manage")
    @PostMapping
    @Transactional
    @ResponseStatus(HttpStatus.CREATED)
    Map<String, Object> create(@Valid @RequestBody NewAccount b, Authentication a, HttpServletRequest req) {
        UUID org = tenants.org(a);
        UUID id = db.sql("insert into users(kind, display_name, org_id, role) values ('service', :n, :o, :r) returning id")
            .param("n", b.name()).param("o", org).param("r", b.role()).query(UUID.class).single();
        var issued = issue(org, id, actor(a), b.ttlDays());
        security.record("SERVICE_ACCOUNT_CREATED", org, actor(a), id.toString(), req.getRemoteAddr(),
            Map.of("name", b.name(), "role", b.role(), "keyId", issued.get("keyId").toString()));
        var out = new LinkedHashMap<String, Object>();
        out.put("id", id);
        out.putAll(issued);
        return out;
    }

    @Policy.Requires("service_accounts.manage")
    @PostMapping("/{id}/keys")
    @Transactional
    @ResponseStatus(HttpStatus.CREATED)
    Map<String, Object> newKey(@PathVariable UUID id, @Valid @RequestBody(required = false) NewKey b, Authentication a,
                               HttpServletRequest req) {
        UUID org = tenants.org(a);
        lockLiveAccount(org, id);
        long live = db.sql("select count(*) from service_account_keys where account_id = :a and revoked_at is null and expires_at > now()")
            .param("a", id).query(Long.class).single();
        if (live >= MAX_LIVE_KEYS)
            throw new ResponseStatusException(HttpStatus.CONFLICT, "revoke an existing key first (at most " + MAX_LIVE_KEYS + " live keys)");
        var issued = issue(org, id, actor(a), b == null ? null : b.ttlDays());
        security.record("SERVICE_KEY_CREATED", org, actor(a), id.toString(), req.getRemoteAddr(), Map.of("keyId", issued.get("keyId").toString()));
        return issued;
    }

    @Policy.Requires("service_accounts.manage")
    @DeleteMapping("/{id}/keys/{keyId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void revokeKey(@PathVariable UUID id, @PathVariable UUID keyId, Authentication a, HttpServletRequest req) {
        UUID org = tenants.org(a);
        int n = db.sql("update service_account_keys set revoked_at = now() where id = :k and account_id = :a and org_id = :o and revoked_at is null")
            .param("k", keyId).param("a", id).param("o", org).update();
        if (n == 0) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        security.record("SERVICE_KEY_REVOKED", org, actor(a), id.toString(), req.getRemoteAddr(), Map.of("keyId", keyId.toString()));
    }

    /** Disables the account and revokes all of its keys. Its records stay, so history keeps its author. */
    @Policy.Requires("service_accounts.manage")
    @DeleteMapping("/{id}")
    @Transactional
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void disable(@PathVariable UUID id, Authentication a, HttpServletRequest req) {
        UUID org = tenants.org(a);
        lockLiveAccount(org, id);
        db.sql("update users set disabled_at = now() where id = :a").param("a", id).update();
        int keys = db.sql("update service_account_keys set revoked_at = now() where account_id = :a and revoked_at is null")
            .param("a", id).update();
        security.record("SERVICE_ACCOUNT_DISABLED", org, actor(a), id.toString(), req.getRemoteAddr(), Map.of("keysRevoked", keys));
    }

    private void lockLiveAccount(UUID org, UUID id) {
        db.sql("select id from users where id = :a and org_id = :o and kind = 'service' and disabled_at is null for update")
            .param("a", id).param("o", org).query(UUID.class).optional()
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }

    private Map<String, Object> issue(UUID org, UUID account, UUID by, Integer ttlDays) {
        byte[] raw = new byte[32];
        random.nextBytes(raw);
        String key = KEY_PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        int days = ttlDays == null ? 90 : ttlDays;
        var row = db.sql("""
                insert into service_account_keys(account_id, org_id, key_hash, prefix, created_by, expires_at)
                values (:a, :o, :h, :p, :b, now() + make_interval(days => :d)) returning id, expires_at""")
            .param("a", account).param("o", org).param("h", EvidenceChain.sha256Hex(key))
            .param("p", key.substring(0, KEY_PREFIX.length() + 6)).param("b", by).param("d", days)
            .query((rs, n) -> new Object[] {rs.getObject(1, UUID.class), rs.getObject(2, OffsetDateTime.class)}).single();
        var out = new LinkedHashMap<String, Object>();
        out.put("keyId", row[0]);
        out.put("key", key);
        out.put("expiresAt", row[1]);
        out.put("notice", "Store this key now; it cannot be shown again.");
        return out;
    }

    private List<Key> keys(UUID org, UUID account) {
        return db.sql("""
                select id, prefix, created_at, expires_at, revoked_at, last_used_at from service_account_keys
                where account_id = :a and org_id = :o order by created_at desc""")
            .param("a", account).param("o", org).query(Key.class).list();
    }

    private static UUID actor(Authentication a) { return UUID.fromString(a.getName()); }
}
