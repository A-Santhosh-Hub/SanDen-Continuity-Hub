package com.sanden.data.transfer

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.inject.Inject
import javax.inject.Singleton

/**
 * SECURITY FIX (A-C1): stores the pairing key encrypted with an Android-Keystore AES-GCM key.
 * A random key is generated on first use, so the server can never run "open" (no key).
 */
@Singleton
class PairingKeyStore @Inject constructor(
    @ApplicationContext private val context: Context
) {
    private companion object {
        const val PREFS = "sanden_prefs"
        const val PREF_ENC_KEY = "pairing_key_enc"
        const val LEGACY_PREF = "lan_passkey"
        const val KEYSTORE_ALIAS = "sanden_pairing_wrap_v1"
    }

    private val prefs get() = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    @Volatile
    private var cached: String? = null

    private val _keyVersion = MutableStateFlow(0)
    /** Increments whenever the key changes (UI and hub observe this). */
    val keyVersion: StateFlow<Int> = _keyVersion.asStateFlow()

    @Synchronized
    fun getKey(): String {
        cached?.let { return it }
        val stored = prefs.getString(PREF_ENC_KEY, null)?.let { runCatching { decrypt(it) }.getOrNull() }
        val normalized = PairingAuth.normalizeKey(stored)
        if (normalized.length >= PairingAuth.MIN_KEY_LENGTH) {
            cached = normalized
            return normalized
        }
        // Migrate a legacy plain-text value if one exists, otherwise generate a new key.
        val legacy = PairingAuth.normalizeKey(prefs.getString(LEGACY_PREF, null))
        val key = if (legacy.length >= PairingAuth.MIN_KEY_LENGTH) legacy else PairingAuth.generateKey()
        persist(key)
        prefs.edit().remove(LEGACY_PREF).apply()
        cached = key
        return key
    }

    /** Replaces the key (e.g. pasted from the PC). Returns false when it is too short. */
    @Synchronized
    fun setKey(raw: String): Boolean {
        val key = PairingAuth.normalizeKey(raw)
        if (key.length < PairingAuth.MIN_KEY_LENGTH) return false
        persist(key)
        cached = key
        _keyVersion.value = _keyVersion.value + 1
        return true
    }

    @Synchronized
    fun regenerate(): String {
        val key = PairingAuth.generateKey()
        persist(key)
        cached = key
        _keyVersion.value = _keyVersion.value + 1
        return key
    }

    fun displayKey(): String = PairingAuth.formatForDisplay(getKey())

    private fun persist(key: String) {
        val enc = runCatching { encrypt(key) }.getOrNull()
        if (enc != null) {
            prefs.edit().putString(PREF_ENC_KEY, enc).commit()
        }
    }

    private fun wrappingKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry(KEYSTORE_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(
                KEYSTORE_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    private fun encrypt(plain: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, wrappingKey())
        val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(cipher.iv + ct, Base64.NO_WRAP)
    }

    private fun decrypt(encoded: String): String {
        val all = Base64.decode(encoded, Base64.NO_WRAP)
        val iv = all.copyOfRange(0, 12)
        val ct = all.copyOfRange(12, all.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, wrappingKey(), GCMParameterSpec(128, iv))
        return String(cipher.doFinal(ct), Charsets.UTF_8)
    }
}
