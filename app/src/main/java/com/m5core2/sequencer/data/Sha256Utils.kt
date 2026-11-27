package com.m5core2.sequencer.data

import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import java.util.Locale

object Sha256Utils {

    /**
     * Standard SHA-256 over the entire raw file bytes (0..EOF), 64 lowercase hex characters.
     * Matches CHECKSUM_SPEC_RU.md v1.1 (certutil, shasum, Desktop Editor v4.32+, Firmware v4.32+).
     */
    fun computeFileSha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(64 * 1024)
        FileInputStream(file).use { fis ->
            while (true) {
                val read = fis.read(buf)
                if (read <= 0) break
                digest.update(buf, 0, read)
            }
        }
        return bytesToHex(digest.digest())
    }

    /**
     * Computes full-file SHA-256 and compares case-insensitively with [expectedSha256] from manifest.json.
     * Returns Pair(isMatch, computedLowercaseSha256).
     */
    fun verifyFileSha256(file: File, expectedSha256: String): Pair<Boolean, String> {
        val computed = computeFileSha256(file)
        val expectedNormalized = expectedSha256.trim().lowercase(Locale.ROOT)
        if (expectedNormalized.isEmpty()) {
            return true to computed
        }
        return (computed == expectedNormalized) to computed
    }

    private fun bytesToHex(bytes: ByteArray): String {
        val hexChars = "0123456789abcdef"
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            sb.append(hexChars[v ushr 4])
            sb.append(hexChars[v and 0x0F])
        }
        return sb.toString()
    }
}
