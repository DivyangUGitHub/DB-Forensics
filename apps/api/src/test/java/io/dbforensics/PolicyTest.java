package io.dbforensics;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class PolicyTest {
    private final Policy.Data data = Policy.Data.load();
    private final Policy p = new Policy.Builtin(data);

    static Policy.Subject human(String role) { return new Policy.Subject("human", role, true); }
    static Policy.Subject service(String role) { return new Policy.Subject("service", role, true); }

    @Test
    void rolesGrantWhatTheyShould() {
        assertTrue(p.allows(human("VIEWER"), "incident.read"));
        assertFalse(p.allows(human("VIEWER"), "incident.write"));
        assertFalse(p.allows(human("VIEWER"), "security.read"));
        assertFalse(p.allows(human("VIEWER"), "members.read"));
        assertTrue(p.allows(human("AUDITOR"), "security.read"));
        assertFalse(p.allows(human("AUDITOR"), "replay.run"));
        assertFalse(p.allows(human("AUDITOR"), "plan.capture"));
        assertTrue(p.allows(human("INVESTIGATOR"), "plan.capture"));
        assertFalse(p.allows(human("INVESTIGATOR"), "instance.write"));
        assertFalse(p.allows(human("INVESTIGATOR"), "members.manage"));
        assertTrue(p.allows(human("ORGANISATION_ADMIN"), "members.manage"));
    }

    @Test
    void onlyPeopleMakeHumanOnlyDecisions() {
        assertTrue(p.allows(human("INVESTIGATOR"), "ai.sql.decide"));
        assertFalse(p.allows(service("INVESTIGATOR"), "ai.sql.decide"));
        assertTrue(p.allows(service("INVESTIGATOR"), "incident.write"));
        for (String a : data.humanOnly()) assertFalse(p.allows(service("ORGANISATION_ADMIN"), a), a);
    }

    @Test
    void withoutAnOrganisationOnlyOrganisationSetupIsAllowed() {
        var none = new Policy.Subject("human", null, false);
        assertTrue(p.allows(none, "org.create"));
        assertTrue(p.allows(none, "org.read"));
        assertFalse(p.allows(none, "instance.read"));
        assertFalse(p.allows(human("ORGANISATION_ADMIN"), "org.create"), "one organisation per person");
    }

    @Test
    void unknownRolesActionsAndEmptyInputAreDenied() {
        assertFalse(p.allows(human("ROOT"), "instance.read"));
        assertFalse(p.allows(human(null), "instance.read"));
        assertFalse(p.allows(human("ORGANISATION_ADMIN"), "shell.exec"));
        assertFalse(p.allows(null, "instance.read"));
        assertFalse(p.allows(human("ORGANISATION_ADMIN"), null));
    }

    @Test
    void everyRoleIsStrictlyWithinAdmin() {
        var admin = data.roles().get("ORGANISATION_ADMIN");
        data.roles().forEach((role, actions) -> assertTrue(admin.containsAll(actions), role));
    }

    @Test
    void metadataDbTlsCheckAcceptsOnlyVerifiedModes() {
        assertDoesNotThrow(() -> SecretRotation.requireVerifiedTls("jdbc:postgresql://db:5432/x?sslmode=verify-full&sslrootcert=/c/ca.crt"));
        assertDoesNotThrow(() -> SecretRotation.requireVerifiedTls("jdbc:postgresql://db:5432/x?ssl=true&sslmode=verify-ca"));
        assertThrows(IllegalStateException.class, () -> SecretRotation.requireVerifiedTls("jdbc:postgresql://db:5432/x"));
        assertThrows(IllegalStateException.class, () -> SecretRotation.requireVerifiedTls("jdbc:postgresql://db:5432/x?sslmode=require"));
        assertThrows(IllegalStateException.class, () -> SecretRotation.requireVerifiedTls("jdbc:postgresql://db:5432/x?sslmode=verify-full-not"));
        assertThrows(IllegalStateException.class, () -> SecretRotation.requireVerifiedTls(null));
    }
}
