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
    void publicAddressAllowed() {
        assertDoesNotThrow(() -> TargetValidator.check("93.184.216.34", false));
    }
}
