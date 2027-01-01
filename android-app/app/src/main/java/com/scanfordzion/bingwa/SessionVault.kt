package com.scanfordzion.bingwa

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec

/**
 * Hardware-backed Android Keystore (AES-256-GCM) durable session store with offline unlock:
 * - Encrypts session token, admin phone, unlock state, and a salted PBKDF2 password verifier
 *   (NEVER stores plaintext passwords).
 * - Survives SMS bursts, notifications, process pauses, and full offline/airplane mode so an
 *   already-authenticated user can sign back in using password or device PIN/biometric.
 */
object SessionVault {
    private const val PREFS_NAME = "sze_secure_session_vault"
    private const val KEY_ALIAS = "sze_session_aes_key"
    private const val KEY_CIPHERTEXT = "session_ct"
    private const val KEY_IV = "session_iv"
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val PBKDF2_ITERATIONS = 100_000
    private const val PBKDF2_KEY_BITS = 256

    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = ks.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        gen.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    private fun loadRawBlob(context: Context): JSONObject? {
        return try {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val ctB64 = prefs.getString(KEY_CIPHERTEXT, null) ?: return null
            val ivB64 = prefs.getString(KEY_IV, null) ?: return null
            val ct = Base64.decode(ctB64, Base64.NO_WRAP)
            val iv = Base64.decode(ivB64, Base64.NO_WRAP)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, iv))
            JSONObject(String(cipher.doFinal(ct), Charsets.UTF_8))
        } catch (_: Exception) {
            null
        }
    }

    private fun saveRawBlob(context: Context, json: JSONObject): Boolean {
        return try {
            val payload = json.toString().toByteArray(Charsets.UTF_8)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
            val ct = cipher.doFinal(payload)
            val iv = cipher.iv
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_CIPHERTEXT, Base64.encodeToString(ct, Base64.NO_WRAP))
                .putString(KEY_IV, Base64.encodeToString(iv, Base64.NO_WRAP))
                .apply()
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun pbkdf2(password: String, salt: ByteArray): ByteArray {
        val spec = PBEKeySpec(password.toCharArray(), salt, PBKDF2_ITERATIONS, PBKDF2_KEY_BITS)
        return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
    }

    private fun normalizePhoneKey(raw: String): String {
        val digits = raw.replace(Regex("""\D"""), "")
        return when {
            digits.startsWith("254") && digits.length == 12 -> "0${digits.substring(3)}"
            (digits.startsWith("7") || digits.startsWith("1")) && digits.length == 9 -> "0$digits"
            else -> digits
        }
    }

    fun save(context: Context, token: String, phone: String): Boolean {
        val cleanToken = token.trim()
        if (cleanToken.isBlank()) return false
        val existing = loadRawBlob(context) ?: JSONObject()
        existing.put("token", cleanToken)
        existing.put("phone", phone.trim())
        existing.put("unlocked", true)
        existing.put("saved_at", System.currentTimeMillis())
        return saveRawBlob(context, existing)
    }

    /** Stores a salted PBKDF2 password hash inside the Keystore-encrypted vault for offline unlock. */
    fun saveOfflineCredential(context: Context, phone: String, password: String): Boolean {
        if (password.isBlank()) return false
        return try {
            val existing = loadRawBlob(context) ?: JSONObject()
            val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
            val hash = pbkdf2(password, salt)
            existing.put("phone", phone.trim())
            existing.put("phone_norm", normalizePhoneKey(phone))
            existing.put("pw_salt", Base64.encodeToString(salt, Base64.NO_WRAP))
            existing.put("pw_hash", Base64.encodeToString(hash, Base64.NO_WRAP))
            saveRawBlob(context, existing)
        } catch (_: Exception) {
            false
        }
    }

    /** Verifies phone + password offline against the encrypted PBKDF2 verifier and unlocks the session. */
    fun verifyOfflineCredential(context: Context, phone: String, password: String): JSONObject? {
        val blob = loadRawBlob(context) ?: return null
        val token = blob.optString("token").trim()
        val saltB64 = blob.optString("pw_salt").trim()
        val hashB64 = blob.optString("pw_hash").trim()
        if (token.isBlank() || saltB64.isBlank() || hashB64.isBlank()) return null
        val storedNorm = blob.optString("phone_norm", normalizePhoneKey(blob.optString("phone")))
        if (storedNorm.isNotBlank() && normalizePhoneKey(phone) != storedNorm) return null
        return try {
            val salt = Base64.decode(saltB64, Base64.NO_WRAP)
            val expected = Base64.decode(hashB64, Base64.NO_WRAP)
            val actual = pbkdf2(password, salt)
            if (!MessageDigest.isEqual(actual, expected)) return null
            blob.put("unlocked", true)
            saveRawBlob(context, blob)
            JSONObject().apply {
                put("token", token)
                put("phone", blob.optString("phone"))
                put("offline", true)
            }
        } catch (_: Exception) {
            null
        }
    }

    /** Marks the cached encrypted session unlocked after device PIN/pattern/biometric confirmation. */
    fun markUnlocked(context: Context): JSONObject? {
        val blob = loadRawBlob(context) ?: return null
        val token = blob.optString("token").trim()
        if (token.isBlank()) return null
        blob.put("unlocked", true)
        saveRawBlob(context, blob)
        return JSONObject().apply {
            put("token", token)
            put("phone", blob.optString("phone"))
            put("offline", true)
        }
    }

    /** Locks active access while retaining the encrypted session & verifier for offline re-entry. */
    fun lock(context: Context) {
        val blob = loadRawBlob(context) ?: return
        blob.put("unlocked", false)
        saveRawBlob(context, blob)
    }

    fun hasCachedSession(context: Context): Boolean {
        val blob = loadRawBlob(context) ?: return false
        return blob.optString("token").isNotBlank()
    }

    fun load(context: Context): JSONObject? {
        val blob = loadRawBlob(context) ?: return null
        if (blob.optString("token").isBlank()) return null
        if (!blob.optBoolean("unlocked", true)) return null
        return JSONObject().apply {
            put("token", blob.optString("token"))
            put("phone", blob.optString("phone"))
            put("saved_at", blob.optLong("saved_at", 0L))
        }
    }

    fun clear(context: Context) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_CIPHERTEXT)
            .remove(KEY_IV)
            .apply()
    }
}
