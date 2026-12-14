package com.swsk33.mcserversync.util;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

public final class HashUtils {
    private HashUtils() {
    }

    public record FileHashes(String sha256, String sha1, String sha512, long fingerprint) {
    }

    public static FileHashes computeAll(Path file) throws IOException {
        byte[] data = Files.readAllBytes(file);
        return new FileHashes(
                digestHex(data, "SHA-256"),
                digestHex(data, "SHA-1"),
                digestHex(data, "SHA-512"),
                computeCurseForgeFingerprint(data)
        );
    }

    public static String computeSha256(Path file) throws IOException {
        byte[] data = Files.readAllBytes(file);
        return digestHex(data, "SHA-256");
    }

    private static String digestHex(byte[] data, String algorithm) {
        try {
            MessageDigest md = MessageDigest.getInstance(algorithm);
            byte[] hash = md.digest(data);
            StringBuilder sb = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16));
                sb.append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("Missing digest algorithm: " + algorithm, e);
        }
    }

    /**
     * Computes CurseForge's MurmurHash2 fingerprint (seed = 1, ignoring whitespace bytes 0x09, 0x0A, 0x0D, 0x20).
     */
    public static long computeCurseForgeFingerprint(byte[] data) {
        final int m = 0x5bd1e995;
        final int r = 24;

        int normalizedLen = 0;
        for (byte b : data) {
            if (!isWhitespace(b)) {
                normalizedLen++;
            }
        }

        int h = 1 ^ normalizedLen;
        int chunk = 0;
        int shift = 0;

        for (byte b : data) {
            if (isWhitespace(b)) {
                continue;
            }
            chunk |= (b & 0xFF) << shift;
            shift += 8;
            if (shift == 32) {
                chunk *= m;
                chunk ^= (chunk >>> r);
                chunk *= m;

                h *= m;
                h ^= chunk;

                chunk = 0;
                shift = 0;
            }
        }

        if (shift > 0) {
            h ^= chunk;
            h *= m;
        }

        h ^= (h >>> 13);
        h *= m;
        h ^= (h >>> 15);

        return Integer.toUnsignedLong(h);
    }

    private static boolean isWhitespace(byte b) {
        return b == 9 || b == 10 || b == 13 || b == 32;
    }
}
