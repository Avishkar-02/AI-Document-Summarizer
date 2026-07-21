package com.avs.summarizer.util;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * SHA-256 hashing for cache-key generation.
 *
 * WHY HASH THE TEXT INSTEAD OF USING IT DIRECTLY AS THE KEY: document text can be up to
 * 50,000 characters -- a terrible Redis key (memory overhead, and Redis keys have practical
 * length/performance considerations). A fixed-length 64-character hex digest is a much
 * better key regardless of input size, and this is the standard "content-addressed cache
 * key" pattern.
 *
 * WHY SHA-256 AND NOT SOMETHING FASTER (e.g. MD5): collision resistance matters here in a
 * way it might not for, say, a checksum -- two *different* documents producing the same key
 * would silently serve the wrong cached summary. SHA-256 collisions are astronomically
 * unlikely; MD5 is a cryptographically broken algorithm and is the wrong default even for a
 * "non-cryptographic" use like this one, when a modern JDK provides SHA-256 for free.
 */
public final class HashUtil {

    private HashUtil() {
        // utility class -- no instances
    }

    public static String sha256Hex(String input) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hashBytes = digest.digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hashBytes);
        } catch (NoSuchAlgorithmException e) {
            // SHA-256 is guaranteed present on every standard JDK; this branch is unreachable
            // in practice, but we don't want to force every caller to declare a checked
            // exception for something that will never actually happen.
            throw new IllegalStateException("SHA-256 algorithm not available on this JVM", e);
        }
    }
}
