package com.marodriguezd.enlace.channel

import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Per-counterpart token logic (Buddy's tailnet pattern): each counterpart
 * of the channel (e.g. «VM del agente») has its own token, revocable
 * separately from the app. Pure logic, unit-tested; the encrypted
 * storage lives in CounterpartStore.
 */
object CounterpartAuth {

    private const val TOKEN_BYTES = 32

    /** A fresh counterpart token: 64 lowercase hex characters. */
    fun generateToken(): String {
        val bytes = ByteArray(TOKEN_BYTES)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    /**
     * Returns the name of the counterpart whose token is
     * [presentedToken], or null. Compares every entry in constant time
     * per entry and does not early-exit on a match, so the timing does
     * not reveal which counterpart matched.
     */
    fun authenticate(presentedToken: String?, storedTokens: Map<String, String>): String? {
        if (presentedToken.isNullOrBlank()) return null
        val presented = presentedToken.toByteArray(Charsets.UTF_8)
        var match: String? = null
        for ((name, token) in storedTokens) {
            if (MessageDigest.isEqual(presented, token.toByteArray(Charsets.UTF_8))) {
                match = name
            }
        }
        return match
    }
}
