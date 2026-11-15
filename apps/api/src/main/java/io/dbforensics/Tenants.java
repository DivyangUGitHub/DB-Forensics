package io.dbforensics;

import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/** Resolves the caller's tenant from the database on every request, never from client input. */
@Component
class Tenants {
    private final JdbcClient db;

    Tenants(JdbcClient db) { this.db = db; }

    UUID org(Authentication a) {
        List<UUID> r = db.sql("select org_id from users where id = :id")
            .param("id", UUID.fromString(a.getName()))
            .query((rs, i) -> rs.getObject(1, UUID.class)).list();
        if (r.isEmpty() || r.get(0) == null)
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "create an organisation first");
        return r.get(0);
    }
}
