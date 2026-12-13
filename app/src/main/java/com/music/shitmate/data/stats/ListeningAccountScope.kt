package com.music.shitmate.data.stats

import java.security.MessageDigest
import java.util.Locale

/**
 * Normalizes Gmail/Google account identifiers into isolated local storage keys
 * so each Google account keeps its own listening history across devices and
 * never leaks into another account on the same device.
 */
object ListeningAccountScope {

    const val ANONYMOUS_KEY = "anonymous"

    /**
     * Returns the canonical lowercase email when [raw] looks like an email
     * address, or null for blank strings and YouTube `@handle` strings.
     */
    fun normalizeEmail(raw: String?): String? {
        val trimmed = raw?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() } ?: return null
        if (trimmed.startsWith("@") || '@' !in trimmed) return null
        return trimmed
    }

    /** Stable filesystem-safe folder name for [accountEmail]. */
    fun keyFor(accountEmail: String?): String {
        val normalized = normalizeEmail(accountEmail) ?: return ANONYMOUS_KEY
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(normalized.toByteArray())
            .joinToString("") { "%02x".format(it) }
            .take(24)
        return "acct_$digest"
    }
}
