package com.marodriguezd.enlace.config

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.core.content.edit
import com.marodriguezd.enlace.channel.CounterpartAuth
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Stores the per-counterpart tokens encrypted with a device-bound
 * Android Keystore key (AES-256/GCM) — the same scheme the F1 pairing
 * token used, generalised to named, separately revocable counterparts
 * (docs/PROTOCOL.md). Tokens never appear in code, the repo, or logs;
 * The owner manages them from the app's counterpart screen.
 */
class CounterpartStore(context: Context) {

    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun names(): List<String> =
        (prefs.getStringSet(KEY_NAMES, emptySet()) ?: emptySet()).sorted()

    /** Creates a counterpart and returns its token (for the one-time copy). */
    fun create(name: String): String {
        val token = CounterpartAuth.generateToken()
        prefs.edit {
            putStringSet(KEY_NAMES, (names() + name).toSet())
            putString(tokenKey(name), encrypt(token))
        }
        return token
    }

    fun revoke(name: String) {
        prefs.edit {
            putStringSet(KEY_NAMES, (names() - name).toSet())
            remove(tokenKey(name))
        }
    }

    /** The token of [name] in clear, for the app's own copy button only. */
    fun tokenOf(name: String): String? {
        val stored = prefs.getString(tokenKey(name), null) ?: return null
        return decrypt(stored)
    }

    /** name → token for every counterpart, for authentication checks. */
    fun tokenMap(): Map<String, String> =
        names().mapNotNull { name -> tokenOf(name)?.let { name to it } }.toMap()

    private fun tokenKey(name: String) = "cp.$name"

    private fun encrypt(plain: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val payload = cipher.iv + cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(payload, Base64.NO_WRAP)
    }

    private fun decrypt(stored: String): String? = runCatching {
        val payload = Base64.decode(stored, Base64.NO_WRAP)
        val iv = payload.copyOfRange(0, IV_BYTES)
        val body = payload.copyOfRange(IV_BYTES, payload.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(TAG_BITS, iv))
        String(cipher.doFinal(body), Charsets.UTF_8)
    }.getOrNull()

    private fun getOrCreateKey(): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keyStore.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }

    private companion object {
        const val PREFS = "enlace_counterparts"
        const val KEY_NAMES = "names"
        const val KEY_ALIAS = "enlace_pairing_token_key"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_BYTES = 12
        const val TAG_BITS = 128
    }
}
