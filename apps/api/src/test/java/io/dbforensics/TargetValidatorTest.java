package io.dbforensics;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

class TargetValidatorTest {
    @Test
    void alwaysRefusesMetadataWildcardAndLinkLocal() {
        for (String h : new String[] {"169.254.169.254", "0.0.0.0", "fe80::1", "224.0.0.1", "::ffff:169.254.169.254"}) {
            assertThrows(IllegalArgumentException.class, () -> TargetValidator.check(h, true), h);
        }
    }

    @Test
    void privateRangesOnlyWhenAllowed() {
        for (String h : new String[] {"127.0.0.1", "10.0.0.5", "192.168.1.1", "172.16.0.1", "fd00::1", "100.64.0.1"}) {
            assertThrows(IllegalArgumentException.class, () -> TargetValidator.check(h, false), h);
            assertDoesNotThrow(() -> TargetValidator.check(h, true), h);
        }
    }

    @Test
    void embeddedIpv4AndSpecialRangesAreRefused() {
        // NAT64 and 6to4 forms of the metadata address, "this network" and broadcast.
        for (String h : new String[] {"64:ff9b::a9fe:a9fe", "2002:a9fe:a9fe::1", "0.1.2.3", "255.255.255.255"}) {
            assertThrows(IllegalArgumentException.class, () -> TargetValidator.check(h, true), h);
        }
        // Private addresses smuggled the same way still need allowPrivate.
        assertThrows(IllegalArgumentException.class, () -> TargetValidator.check("64:ff9b::a00:5", false));
        assertDoesNotThrow(() -> TargetValidator.check("64:ff9b::a00:5", true));
    }

    @Test
    void theSocketChecksTheAddressItActuallyConnectsTo() throws Exception {
        // This is what closes DNS rebinding: whatever the name resolved to earlier, the socket refuses a forbidden address.
        var f = new GuardedSocketFactory("public");
        try (var s = f.createSocket()) {
            var e = assertThrows(java.io.IOException.class,
                () -> s.connect(new java.net.InetSocketAddress(java.net.InetAddress.getByName("169.254.169.254"), 80), 500));
            org.junit.jupiter.api.Assertions.assertEquals("target address is not allowed", e.getMessage());
        }
        try (var s = f.createSocket()) {
            assertThrows(java.io.IOException.class,
                () -> s.connect(new java.net.InetSocketAddress(java.net.InetAddress.getByName("127.0.0.1"), 5432), 500));
        }
        try (var s = new GuardedSocketFactory("private").createSocket()) {
            assertThrows(java.io.IOException.class,
                () -> s.connect(java.net.InetSocketAddress.createUnresolved("db.example", 5432), 500));
        }
    }

    @Test
    void publicAddressAllowed() {
        assertDoesNotThrow(() -> TargetValidator.check("93.184.216.34", false));
    }
}
