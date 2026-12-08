package com.sololatino

import java.security.MessageDigest

internal object SoloLatinoShield {
    private const val SALT = "sololatino_render_shield_2026"

    fun render(token: String, nowMillis: Long = System.currentTimeMillis()): String {
        val payload = "$token:${nowMillis / 60000}:$SALT"
        val digest = MessageDigest.getInstance("SHA-256").digest(payload.toByteArray(Charsets.UTF_8))
        val hex = StringBuilder(digest.size * 2)
        for (byte in digest) hex.append(String.format("%02x", byte))
        return hex.substring(0, 16)
    }

    fun fnv1a(value: String): String {
        var hash = 2166136261u
        for (char in value) {
            hash = hash xor char.code.toUInt()
            hash = hash * 16777619u
        }
        return hash.toString(16)
    }
}