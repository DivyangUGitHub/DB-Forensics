package io.dbforensics;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * AES-256-GCM with a key ring. New values are written as "v1:&lt;keyId&gt;:base64(iv || ciphertext+tag)" under the
 * active key; the key id is the first 8 hex digits of the key's SHA-256, so it names the key without revealing it.
 * Values from before key ids (plain base64) are still read by trying each key: GCM authentication rejects a wrong key.
 * The key id is bound to the ciphertext as associated data, so a value cannot be relabelled to another key.
 */
// shortcut: keys come from the environment; a KMS (envelope encryption with per-row data keys) is not integrated.
public final class CredentialCipher {
    private static final int IV_LEN = 12;
    private static final String V1 = "v1:";
    private final String activeId;
    private final Map<String, SecretKeySpec> keys = new LinkedHashMap<>(); // active first
    private final SecureRandom random = new SecureRandom();

    public CredentialCipher(String base64Key) { this(base64Key, null); }

    /** previousKeys: comma-separated base64 keys that can still decrypt but never encrypt. */
    public CredentialCipher(String base64Key, String previousKeys) {
        if (base64Key == null || base64Key.isBlank()) throw new IllegalStateException("dbf.encryption-key is required");
        activeId = add(base64Key);
        if (previousKeys != null)
            for (String k : previousKeys.split(","))
                if (!k.isBlank()) add(k.trim());
    }

    private String add(String base64Key) {
        byte[] k;
        try {
            k = Base64.getDecoder().decode(base64Key.trim());
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("encryption keys must be base64-encoded");
        }
        if (k.length != 32) throw new IllegalStateException("encryption keys must be 32 bytes, base64-encoded");
        String id = keyId(k);
        keys.putIfAbsent(id, new SecretKeySpec(k, "AES"));
        return id;
    }

    static String keyId(byte[] key) {
        try {
            byte[] d = java.security.MessageDigest.getInstance("SHA-256").digest(key);
            return String.format("%02x%02x%02x%02x", d[0], d[1], d[2], d[3]);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    public String activeKeyId() { return activeId; }

    /** True when the value is already under the active key (nothing to rotate). */
    public boolean isCurrent(String enc) { return enc != null && enc.startsWith(V1 + activeId + ":"); }

    public String encrypt(String plain) {
        try {
            byte[] iv = new byte[IV_LEN];
            random.nextBytes(iv);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, keys.get(activeId), new GCMParameterSpec(128, iv));
            c.updateAAD(activeId.getBytes(StandardCharsets.US_ASCII));
            byte[] ct = c.doFinal(plain.getBytes(StandardCharsets.UTF_8));
            byte[] out = new byte[IV_LEN + ct.length];
            System.arraycopy(iv, 0, out, 0, IV_LEN);
            System.arraycopy(ct, 0, out, IV_LEN, ct.length);
            return V1 + activeId + ":" + Base64.getEncoder().encodeToString(out);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("encryption failed", e);
        }
    }

    public String decrypt(String enc) {
        if (enc.startsWith(V1)) {
            int sep = enc.indexOf(':', V1.length());
            if (sep < 0) throw new IllegalStateException("malformed ciphertext");
            String id = enc.substring(V1.length(), sep);
            SecretKeySpec k = keys.get(id);
            if (k == null) throw new IllegalStateException("ciphertext is under key " + id + ", which is not configured");
            try {
                return open(k, Base64.getDecoder().decode(enc.substring(sep + 1)), id.getBytes(StandardCharsets.US_ASCII));
            } catch (GeneralSecurityException e) {
                throw new IllegalStateException("decryption failed", e);
            }
        }
        byte[] in = Base64.getDecoder().decode(enc); // legacy: no key id, no associated data
        List<GeneralSecurityException> errors = new ArrayList<>();
        for (SecretKeySpec k : keys.values()) {
            try {
                return open(k, in, null);
            } catch (GeneralSecurityException e) {
                errors.add(e);
            }
        }
        throw new IllegalStateException("decryption failed with every configured key (" + errors.size() + ")");
    }

    private static String open(SecretKeySpec k, byte[] in, byte[] aad) throws GeneralSecurityException {
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.DECRYPT_MODE, k, new GCMParameterSpec(128, in, 0, IV_LEN));
        if (aad != null) c.updateAAD(aad);
        return new String(c.doFinal(in, IV_LEN, in.length - IV_LEN), StandardCharsets.UTF_8);
    }
}
