package io.dbforensics;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.Authentication;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/v1/organisations")
class OrgController {
    record NewOrg(@NotBlank @Size(max = 100) String name) {}
    record Org(UUID id, String name) {}

    private final JdbcClient db;

    OrgController(JdbcClient db) { this.db = db; }

    // Phase 1: one organisation per user, creator becomes its only member (ORGANISATION_ADMIN).
    @PostMapping
    @Transactional
    @ResponseStatus(HttpStatus.CREATED)
    Org create(@Valid @RequestBody NewOrg b, Authentication a) {
        UUID id = db.sql("insert into organisations(name) values (:n) returning id")
            .param("n", b.name()).query(UUID.class).single();
        int n = db.sql("update users set org_id = :o, role = 'ORGANISATION_ADMIN' where id = :u and org_id is null")
            .param("o", id).param("u", UUID.fromString(a.getName())).update();
        if (n == 0) throw new ResponseStatusException(HttpStatus.CONFLICT, "user already belongs to an organisation");
        return new Org(id, b.name());
    }

    @GetMapping
    List<Org> mine(Authentication a) {
        return db.sql("select o.id, o.name from organisations o join users u on u.org_id = o.id where u.id = :u")
            .param("u", UUID.fromString(a.getName())).query(Org.class).list();
    }
}
