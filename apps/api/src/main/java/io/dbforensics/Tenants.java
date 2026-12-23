package io.dbforensics;

import java.util.Optional;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.server.ResponseStatusException;

/**
 * Resolves the caller from the database on every request, never from token claims or client input, so a removed
 * member, a changed role, a disabled account or a revoked service-account key takes effect on the next request.
 */
@Component
class Tenants {
    /** kind is 'human' or 'service'; org and role are null for a person who has not joined an organisation. */
    record Caller(UUID id, String kind, UUID org, String role) {
        Policy.Subject subject() { return new Policy.Subject(kind, role, org != null); }
    }

    private static final String ATTR = Tenants.class.getName() + ".caller";
    private final JdbcClient db;

    Tenants(JdbcClient db) { this.db = db; }

    UUID org(Authentication a) {
        UUID org = caller(a).org();
        if (org == null) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "create an organisation first");
        return org;
    }

    Caller caller(Authentication a) {
        RequestAttributes attrs = RequestContextHolder.getRequestAttributes();
        if (attrs != null && attrs.getAttribute(ATTR, RequestAttributes.SCOPE_REQUEST) instanceof Caller c) return c;
        Caller c = load(a);
        if (attrs != null) attrs.setAttribute(ATTR, c, RequestAttributes.SCOPE_REQUEST);
        return c;
    }

    private Caller load(Authentication a) {
        UUID id;
        try {
            id = UUID.fromString(a.getName());
        } catch (IllegalArgumentException | NullPointerException e) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "invalid token subject");
        }
        Optional<Caller> row = db.sql("select id, kind, org_id, role from users where id = :id and disabled_at is null")
            .param("id", id).query((rs, n) -> new Caller(rs.getObject(1, UUID.class), rs.getString(2),
                rs.getObject(3, UUID.class), rs.getString(4))).optional();
        if (row.isEmpty()) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "account not found or disabled");
        Caller c = row.get();
        if ("service".equals(c.kind())) {
            // A service token is only good while the key it was exchanged for is still valid.
            String key = a instanceof JwtAuthenticationToken j ? j.getToken().getClaimAsString("sak") : null;
            UUID keyId;
            try {
                keyId = UUID.fromString(key);
            } catch (IllegalArgumentException | NullPointerException e) {
                throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "service token without a key");
            }
            // Before the caller's organisation is known, so system scope; the key and account ids pin the row.
            long live = DbScope.asSystem(() -> db.sql("""
                    select count(*) from service_account_keys
                    where id = :k and account_id = :a and revoked_at is null and expires_at > now()""")
                .param("k", keyId).param("a", id).query(Long.class).single());
            if (live == 0) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "service account key revoked or expired");
        }
        return c;
    }
}
