package io.dbforensics;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.Authentication;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

/** People in the caller's organisation and their roles. Service accounts are managed by ServiceAccountController. */
@RestController
@RequestMapping("/api/v1/organisations/members")
class MemberController {
    static final String ROLES = "^(ORGANISATION_ADMIN|INVESTIGATOR|VIEWER|AUDITOR)$";

    record Member(UUID id, String email, String role, OffsetDateTime createdAt) {}
    record AddMember(@NotBlank @Email @Size(max = 254) String email, @NotBlank @Pattern(regexp = ROLES) String role) {}
    record RoleChange(@NotBlank @Pattern(regexp = ROLES) String role) {}

    private final JdbcClient db;
    private final Tenants tenants;
    private final SecurityLog security;

    MemberController(JdbcClient db, Tenants tenants, SecurityLog security) {
        this.db = db;
        this.tenants = tenants;
        this.security = security;
    }

    @Policy.Requires("members.read")
    @GetMapping
    List<Member> list(Authentication a) {
        return db.sql("select id, email, role, created_at from users where org_id = :o and kind = 'human' order by email")
            .param("o", tenants.org(a)).query(Member.class).list();
    }

    /**
     * Adds a registered person who does not yet belong to an organisation. The same 404 is returned whether the email
     * is unknown or already in an organisation, so the endpoint does not reveal which accounts exist elsewhere.
     */
    @Policy.Requires("members.manage")
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    Member add(@Valid @RequestBody AddMember b, Authentication a, HttpServletRequest req) {
        UUID org = tenants.org(a);
        Member m = db.sql("""
                update users set org_id = :o, role = :r
                where email = lower(:e) and org_id is null and kind = 'human' and disabled_at is null
                returning id, email, role, created_at""")
            .param("o", org).param("r", b.role()).param("e", b.email()).query(Member.class).optional()
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,
                "no registered person with that email is free to join"));
        security.record("MEMBER_ADDED", org, actor(a), m.id().toString(), req.getRemoteAddr(), Map.of("role", m.role()));
        return m;
    }

    @Policy.Requires("members.manage")
    @PutMapping("/{id}/role")
    @Transactional
    Member changeRole(@PathVariable UUID id, @Valid @RequestBody RoleChange b, Authentication a, HttpServletRequest req) {
        UUID org = tenants.org(a);
        String before = currentRole(org, id);
        if ("ORGANISATION_ADMIN".equals(before) && !"ORGANISATION_ADMIN".equals(b.role())) requireAnotherAdmin(org, id);
        Member m = db.sql("update users set role = :r where id = :i and org_id = :o and kind = 'human' returning id, email, role, created_at")
            .param("r", b.role()).param("i", id).param("o", org).query(Member.class).single();
        security.record("ROLE_CHANGED", org, actor(a), id.toString(), req.getRemoteAddr(), Map.of("from", before, "to", m.role()));
        return m;
    }

    @Policy.Requires("members.manage")
    @DeleteMapping("/{id}")
    @Transactional
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void remove(@PathVariable UUID id, Authentication a, HttpServletRequest req) {
        UUID org = tenants.org(a);
        String before = currentRole(org, id);
        if ("ORGANISATION_ADMIN".equals(before)) requireAnotherAdmin(org, id);
        db.sql("update users set org_id = null, role = null where id = :i and org_id = :o and kind = 'human'")
            .param("i", id).param("o", org).update();
        security.record("MEMBER_REMOVED", org, actor(a), id.toString(), req.getRemoteAddr(), Map.of("role", before));
    }

    private String currentRole(UUID org, UUID id) {
        return db.sql("select role from users where id = :i and org_id = :o and kind = 'human' for update")
            .param("i", id).param("o", org).query(String.class).optional()
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }

    /** An organisation must always keep at least one administrator, or nobody could manage it again. */
    private void requireAnotherAdmin(UUID org, UUID leaving) {
        // Lock every admin row so two concurrent demotions cannot both pass this check.
        List<UUID> admins = db.sql("""
                select id from users where org_id = :o and role = 'ORGANISATION_ADMIN' and kind = 'human'
                  and disabled_at is null for update""")
            .param("o", org).query(UUID.class).list();
        if (admins.stream().noneMatch(x -> !x.equals(leaving)))
            throw new ResponseStatusException(HttpStatus.CONFLICT, "an organisation needs at least one administrator");
    }

    private static UUID actor(Authentication a) { return UUID.fromString(a.getName()); }
}
