package io.dbforensics;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;

class CredentialCipherTest {
    static String key(int fill) {
        byte[] k = new byte[32];
        java.util.Arrays.fill(k, (byte) fill);
        return Base64.getEncoder().encodeToString(k);
    }

    private final CredentialCipher c = new CredentialCipher(key(0));

    @Test
    void roundTripUsesFreshIv() {
        String a = c.encrypt("s3cret"), b = c.encrypt("s3cret");
        assertNotEquals(a, b);
        assertEquals("s3cret", c.decrypt(a));
        assertTrue(a.startsWith("v1:" + c.activeKeyId() + ":"), a);
        assertTrue(c.isCurrent(a));
    }

    @Test
    void tamperedCiphertextIsRejected() {
        String enc = c.encrypt("s3cret");
        int sep = enc.lastIndexOf(':');
        byte[] raw = Base64.getDecoder().decode(enc.substring(sep + 1));
        raw[raw.length - 1] ^= 1;
        String bad = enc.substring(0, sep + 1) + Base64.getEncoder().encodeToString(raw);
        assertThrows(IllegalStateException.class, () -> c.decrypt(bad));
    }

    @Test
    void rejectsWrongKeyLength() {
        assertThrows(IllegalStateException.class, () -> new CredentialCipher(Base64.getEncoder().encodeToString(new byte[16])));
    }

    @Test
    void rotationKeepsOldValuesReadableAndWritesUnderTheNewKey() {
        CredentialCipher old = new CredentialCipher(key(1));
        String underOld = old.encrypt("monitor-pass");
        CredentialCipher rotated = new CredentialCipher(key(2), key(1));
        assertNotEquals(old.activeKeyId(), rotated.activeKeyId());
        assertFalse(rotated.isCurrent(underOld));
        assertEquals("monitor-pass", rotated.decrypt(underOld));
        String re = rotated.encrypt("monitor-pass");
        assertTrue(rotated.isCurrent(re));
        // Once the old key is dropped, values under it can no longer be read: rotate before removing it.
        var ex = assertThrows(IllegalStateException.class, () -> new CredentialCipher(key(2)).decrypt(underOld));
        assertTrue(ex.getMessage().contains(old.activeKeyId()), ex.getMessage());
    }

    @Test
    void readsValuesWrittenBeforeKeyIds() throws Exception {
        // The pre-Phase 9 format: base64(iv || ciphertext+tag), no key id, no associated data.
        byte[] k = Base64.getDecoder().decode(key(1));
        byte[] iv = new byte[12];
        Cipher ci = Cipher.getInstance("AES/GCM/NoPadding");
        ci.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(k, "AES"), new GCMParameterSpec(128, iv));
        byte[] ct = ci.doFinal("legacy-pass".getBytes(StandardCharsets.UTF_8));
        byte[] out = new byte[12 + ct.length];
        System.arraycopy(ct, 0, out, 12, ct.length);
        String legacy = Base64.getEncoder().encodeToString(out);

        CredentialCipher rotated = new CredentialCipher(key(2), key(1));
        assertFalse(rotated.isCurrent(legacy));
        assertEquals("legacy-pass", rotated.decrypt(legacy));
        assertThrows(IllegalStateException.class, () -> new CredentialCipher(key(3)).decrypt(legacy));
    }

    @Test
    void aValueCannotBeRelabelledToAnotherKey() {
        CredentialCipher both = new CredentialCipher(key(2), key(1));
        String underNew = both.encrypt("x");
        String oldId = new CredentialCipher(key(1)).activeKeyId();
        String relabelled = "v1:" + oldId + underNew.substring(underNew.indexOf(':', 3));
        assertThrows(IllegalStateException.class, () -> both.decrypt(relabelled));
    }
}
