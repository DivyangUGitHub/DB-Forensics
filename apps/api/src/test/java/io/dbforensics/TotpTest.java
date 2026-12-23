package io.dbforensics;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class TotpTest {
    // RFC 6238 appendix B, SHA-1 seed "12345678901234567890"; the RFC lists 8 digits, authenticator apps use the last 6.
    static final String RFC_SECRET = Totp.base32("12345678901234567890".getBytes(StandardCharsets.US_ASCII));

    @Test
    void matchesTheRfcTestVectors() {
        assertEquals("GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ", RFC_SECRET);
        assertEquals("287082", Totp.code(RFC_SECRET, Totp.step(59)));
        assertEquals("081804", Totp.code(RFC_SECRET, Totp.step(1111111109)));
        assertEquals("050471", Totp.code(RFC_SECRET, Totp.step(1111111111)));
        assertEquals("005924", Totp.code(RFC_SECRET, Totp.step(1234567890)));
        assertEquals("279037", Totp.code(RFC_SECRET, Totp.step(2000000000)));
    }

    @Test
    void verifyAllowsOneStepOfDriftAndNothingMore() {
        long t = 1234567890;
        long s = Totp.step(t);
        assertEquals(s, Totp.verify(RFC_SECRET, Totp.code(RFC_SECRET, s), t).getAsLong());
        assertEquals(s - 1, Totp.verify(RFC_SECRET, Totp.code(RFC_SECRET, s - 1), t).getAsLong());
        assertEquals(s + 1, Totp.verify(RFC_SECRET, Totp.code(RFC_SECRET, s + 1), t).getAsLong());
        assertTrue(Totp.verify(RFC_SECRET, Totp.code(RFC_SECRET, s - 2), t).isEmpty());
        assertTrue(Totp.verify(RFC_SECRET, "12345", t).isEmpty());
        assertTrue(Totp.verify(RFC_SECRET, "abcdef", t).isEmpty());
        assertTrue(Totp.verify(RFC_SECRET, null, t).isEmpty());
    }

    @Test
    void base32RoundTripsAndSecretsAre160Bits() {
        byte[] b = {0, 1, 2, (byte) 250, (byte) 255, 17, 99};
        assertArrayEquals(b, Totp.base32Decode(Totp.base32(b)));
        assertEquals(20, Totp.base32Decode(Totp.newSecret()).length);
    }
}
