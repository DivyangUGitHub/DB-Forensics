package io.dbforensics;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

/** The organisation's security log and its security posture, for administrators and auditors. */
@RestController
@RequestMapping("/api/v1/security")
class SecurityController {
    private final JdbcClient db;
    private final Tenants tenants;
    private final SecurityLog security;
    private final CredentialCipher cipher;
    private final Policy policy;
    private final Props props;
    private final ScopedDataSource scoped;
    private final EvidenceRetention retention;

    SecurityController(JdbcClient db, Tenants tenants, SecurityLog security, CredentialCipher cipher, Policy policy, Props props,
                       ScopedDataSource scoped, EvidenceRetention retention) {
        this.scoped = scoped;
        this.retention = retention;
        this.db = db;
        this.tenants = tenants;
        this.security = security;
        this.cipher = cipher;
        this.policy = policy;
        this.props = props;
    }

    @Policy.Requires("security.read")
    @GetMapping("/events")
    List<SecurityLog.Event> events(@RequestParam(defaultValue = "100") int limit, Authentication a) {
        return security.list(tenants.org(a), limit);
    }

    @Policy.Requires("security.read")
    @GetMapping("/events/verify")
    SecurityLog.Verification verify(Authentication a) {
        return security.verify(tenants.org(a));
    }

    @Policy.Requires("security.read")
    @GetMapping("/status")
    Map<String, Object> status(Authentication a) {
        UUID org = tenants.org(a);
        List<String> encs = db.sql("select password_enc from db_instances where org_id = :o").param("o", org).query(String.class).list();
        long stale = encs.stream().filter(e -> !cipher.isCurrent(e)).count();
        var out = new LinkedHashMap<String, Object>();
        out.put("policyEngine", policy.engine());
        out.put("encryptionKeyId", cipher.activeKeyId());
        out.put("credentialsOnOlderKeys", stale);
        out.put("previousJwtSecretAccepted", props.jwtSecretPrevious() != null && !props.jwtSecretPrevious().isBlank());
        out.put("metadataDbTlsRequired", props.security() != null && props.security().requireDbTls());
        var iso = scoped.enforcement();
        out.put("tenantIsolation", Map.of("rowLevelSecurity", iso.enforced(), "restrictedRole", iso.appRole(),
            "restrictedLogin", iso.loginRestricted(), "detail", iso.detail()));
        out.put("evidenceRetention", retention.statusMap(org));
        out.put("loginLockout", Map.of("failures", AuthController.MAX_FAILURES, "windowMinutes", AuthController.LOCKOUT.toMinutes()));
        return out;
    }
}
