package id.prasetya.jwebdbadmin;

import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Encrypts saved database passwords (DBUSERS.PASSWORD) with AES-GCM.
 * Key: SHA-256 of passwordkey= from the configuration, or of openid.secret when
 * passwordkey is unset. Changing that value makes saved passwords unreadable
 * (users then enter them again). Old plaintext values still read as before.
 */
final class Secret {

    private Secret() {}

    private static final String PREFIX = "enc1:";
    private static final SecureRandom RND = new SecureRandom();

    private static SecretKeySpec key() throws Exception {
        String k = Config.get("passwordkey", null);
        if (k == null) k = Config.oidcSecret();
        if (k == null) return null;
        byte[] h = MessageDigest.getInstance("SHA-256").digest(("jwebdbadmin:" + k).getBytes("UTF-8"));
        return new SecretKeySpec(h, "AES");
    }

    static boolean isEncrypted(String v) { return v != null && v.startsWith(PREFIX); }

    /** Encrypted form, or the plain value when no key is configured. */
    static String encrypt(String plain) {
        if (plain == null) return null;
        try {
            SecretKeySpec k = key();
            if (k == null) return plain;
            byte[] iv = new byte[12];
            RND.nextBytes(iv);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, k, new GCMParameterSpec(128, iv));
            byte[] ct = c.doFinal(plain.getBytes("UTF-8"));
            byte[] all = new byte[iv.length + ct.length];
            System.arraycopy(iv, 0, all, 0, iv.length);
            System.arraycopy(ct, 0, all, iv.length, ct.length);
            return PREFIX + Base64.getEncoder().encodeToString(all);
        } catch (Exception e) {
            throw new IllegalStateException("Cannot encrypt password: " + e);
        }
    }

    /** Plain value; null if it was encrypted with another key. */
    static String decrypt(String stored) {
        if (!isEncrypted(stored)) return stored;
        try {
            SecretKeySpec k = key();
            if (k == null) return null;
            byte[] all = Base64.getDecoder().decode(stored.substring(PREFIX.length()));
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, k, new GCMParameterSpec(128, all, 0, 12));
            return new String(c.doFinal(all, 12, all.length - 12), "UTF-8");
        } catch (Exception e) {
            return null;
        }
    }
}
