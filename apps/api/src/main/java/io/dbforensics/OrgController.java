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
    record Org(UUID id, String name, String role) {}

    private final JdbcClient db;

    OrgController(JdbcClient db) { this.db = db; }

    // One organisation per user; its creator becomes its first ORGANISATION_ADMIN. Others join through MemberController.
    @Policy.Requires(value = "org.create", orgOptional = true)
    @PostMapping
    @Transactional
    @ResponseStatus(HttpStatus.CREATED)
    Org create(@Valid @RequestBody NewOrg b, Authentication a) {
        UUID id = db.sql("insert into organisations(name) values (:n) returning id")
            .param("n", b.name()).query(UUID.class).single();
        int n = db.sql("update users set org_id = :o, role = 'ORGANISATION_ADMIN' where id = :u and org_id is null and kind = 'human'")
            .param("o", id).param("u", UUID.fromString(a.getName())).update();
        if (n == 0) throw new ResponseStatusException(HttpStatus.CONFLICT, "user already belongs to an organisation");
        return new Org(id, b.name(), "ORGANISATION_ADMIN");
    }

    @Policy.Requires(value = "org.read", orgOptional = true)

    @GetMapping
    List<Org> mine(Authentication a) {
        return db.sql("select o.id, o.name, u.role from organisations o join users u on u.org_id = o.id where u.id = :u")
            .param("u", UUID.fromString(a.getName())).query(Org.class).list();
    }
}
