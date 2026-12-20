package com.launchdarkly.sdk.clientcore;

import java.nio.charset.Charset;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * Hashing helpers. Internal: not part of either SDK's public API.
 */
public abstract class Digests {
    private Digests() {}

    /**
     * A hash for a file or directory name. It does not go through the Android framework's Base64, so it
     * also runs on a plain JVM, and it has no padding character.
     *
     * @param bytes how many bytes of the digest to render, so a caller can trade length for headroom
     * @return the first {@code bytes} bytes of the input's SHA-256, in lowercase hex
     */
    public static String hexDigest(String input, int bytes) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256")
                    .digest(input.getBytes(Charset.forName("UTF-8")));
            StringBuilder hex = new StringBuilder(bytes * 2);
            for (int i = 0; i < bytes; i++) {
                hex.append(Character.forDigit((hash[i] >> 4) & 0xf, 16));
                hex.append(Character.forDigit(hash[i] & 0xf, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new RuntimeException(e); // shouldn't be possible; SHA-256 is built in
        }
    }

    /**
     * The SHA-256 of a string's UTF-8 bytes in URL-safe Base64, with padding: the same as Android's
     * {@code Base64.encodeToString(hash, URL_SAFE | NO_WRAP)}, which named stored data before this moved
     * to core, so existing storage keys stay the same.
     */
    public static String sha256Base64Url(String input) {
        try {
            return Base64Url.encode(MessageDigest.getInstance("SHA-256")
                    .digest(input.getBytes(Charset.forName("UTF-8"))));
        } catch (NoSuchAlgorithmException e) {
            throw new RuntimeException(e); // shouldn't be possible; SHA-256 is built in
        }
    }
}
