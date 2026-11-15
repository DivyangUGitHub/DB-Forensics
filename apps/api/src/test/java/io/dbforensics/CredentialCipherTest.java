package io.dbforensics;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.Base64;
import org.junit.jupiter.api.Test;

class CredentialCipherTest {
    private final CredentialCipher c = new CredentialCipher(Base64.getEncoder().encodeToString(new byte[32]));

    @Test
    void roundTripUsesFreshIv() {
        String a = c.encrypt("s3cret"), b = c.encrypt("s3cret");
        assertNotEquals(a, b);
        assertEquals("s3cret", c.decrypt(a));
    }

    @Test
    void tamperedCiphertextIsRejected() {
        byte[] raw = Base64.getDecoder().decode(c.encrypt("s3cret"));
        raw[raw.length - 1] ^= 1;
        String bad = Base64.getEncoder().encodeToString(raw);
        assertThrows(IllegalStateException.class, () -> c.decrypt(bad));
    }

    @Test
    void rejectsWrongKeyLength() {
        assertThrows(IllegalStateException.class, () -> new CredentialCipher(Base64.getEncoder().encodeToString(new byte[16])));
    }
}
