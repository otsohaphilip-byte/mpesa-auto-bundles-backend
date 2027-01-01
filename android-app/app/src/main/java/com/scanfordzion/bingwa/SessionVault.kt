package com.scanfordzion.bingwa

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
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
 * Hardware-backed Android Keystore (AES-256-GCM) durable session store:
 * - Encrypts the signed-in session token and admin phone so an already-authenticated session
 *   stays signed in offline, survives SMS bursts, and never forces a logout on network pauses.
 * - Uses explicit block bodies around synchronized(lock) (no Kotlin expression-body Unit mismatch).
 * - Guarded against Keystore/OEM/JSON/PBKDF2 throwables so startup/login never crashes.
 */
object SessionVault {
    private const val TAG = "SessionVault"
    private const val PREFS_NAME = "sze_secure_session_vault"
    private const val KEY_ALIAS = "sze_session_aes_key"
    private const val KEY_CIPHERTEXT = "session_ct"
    private const val KEY_IV = "session_iv"
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val PBKDF2_ITERATIONS = 50_000
    private const val PBKDF2_KEY_BITS = 256

    data class SessionSnapshot(
        val isAuthenticated: Boolean,
        val token: String,
        val phone: String,
        val savedAtMs: Long = 0L
    )

    private val lock = Any()

    @Volatile
    private var activeSnapshot: SessionSnapshot = SessionSnapshot(
        isAuthenticated = false,
        token = "",
        phone = "",
        savedAtMs = 0L
    )

    fun currentSnapshot(): SessionSnapshot = activeSnapshot

    fun getOrRestore(context: Context): SessionSnapshot {
        val current = activeSnapshot
        if (current.isAuthenticated && current.token.isNotBlank()) return current
        return synchronized(lock) {
            val recheck = activeSnapshot
            if (recheck.isAuthenticated && recheck.token.isNotBlank()) return@synchronized recheck
            try {
                val blob = loadRawBlob(context) ?: return@synchronized recheck
                val token = safeStr(blob, "token")
                if (token.isBlank()) return@synchronized recheck
                val restored = SessionSnapshot(
                    isAuthenticated = true,
                    token = token,
                    phone = safeStr(blob, "phone"),
                    savedAtMs = blob.optLong("saved_at", 0L)
                )
                activeSnapshot = restored
                restored
            } catch (t: Throwable) {
                Log.w(TAG, "getOrRestore failed safely: ${t.message}")
                recheck
            }
        }
    }

    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = try {
            ks.getKey(KEY_ALIAS, null) as? SecretKey
        } catch (t: Throwable) {
            Log.w(TAG, "Existing keystore key unreadable; recreating: ${t.message}")
            try { ks.deleteEntry(KEY_ALIAS) } catch (_: Throwable) {}
            null
        }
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
            if (ctB64.isBlank() || ivB64.isBlank()) return null
            val ct = Base64.decode(ctB64, Base64.NO_WRAP)
            val iv = Base64.decode(ivB64, Base64.NO_WRAP)
            if (ct.isEmpty() || iv.isEmpty()) return null
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, iv))
            val text = String(cipher.doFinal(ct), Charsets.UTF_8)
            if (text.isBlank()) return null
            JSONObject(text)
        } catch (t: Throwable) {
            Log.w(TAG, "Vault read skipped safely: ${t.message}")
            null
        }
    }

    private fun saveRawBlob(context: Context, json: JSONObject): Boolean {
        return try {
            val payload = json.toString().toByteArray(Charsets.UTF_8)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
            val ct = cipher.doFinal(payload)
            val iv = cipher.iv ?: return false
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_CIPHERTEXT, Base64.encodeToString(ct, Base64.NO_WRAP))
                .putString(KEY_IV, Base64.encodeToString(iv, Base64.NO_WRAP))
                .apply()
            true
        } catch (t: Throwable) {
            Log.w(TAG, "Vault write failed safely: ${t.message}")
            false
        }
    }

    private fun pbkdf2(password: String, salt: ByteArray): ByteArray {
        val spec = PBEKeySpec(password.toCharArray(), salt, PBKDF2_ITERATIONS, PBKDF2_KEY_BITS)
        return try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }

    private fun normalizePhoneKey(raw: String?): String {
        val digits = (raw ?: "").replace(Regex("""\D"""), "")
        return when {
            digits.startsWith("254") && digits.length == 12 -> "0${digits.substring(3)}"
            (digits.startsWith("7") || digits.startsWith("1")) && digits.length == 9 -> "0$digits"
            else -> digits
        }
    }

    private fun safeStr(json: JSONObject, key: String): String {
        if (json.isNull(key)) return ""
        val v = json.optString(key, "").trim()
        return if (v.equals("null", ignoreCase = true)) "" else v
    }

    fun save(context: Context, token: String?, phone: String?): Boolean {
        return synchronized(lock) {
            try {
                val cleanToken = (token ?: "").trim()
                if (cleanToken.isBlank()) return@synchronized false
                val cleanPhone = (phone ?: "").trim()
                val nowMs = System.currentTimeMillis()
                val existing = loadRawBlob(context) ?: JSONObject()
                existing.put("token", cleanToken)
                existing.put("phone", cleanPhone)
                existing.put("unlocked", true)
                existing.put("saved_at", nowMs)
                activeSnapshot = SessionSnapshot(
                    isAuthenticated = true,
                    token = cleanToken,
                    phone = cleanPhone,
                    savedAtMs = nowMs
                )
                val persisted = saveRawBlob(context, existing)
                if (!persisted) {
                    Log.w(TAG, "Keystore write unavailable; retaining active session in singleton memory")
                }
                true
            } catch (t: Throwable) {
                Log.w(TAG, "save failed safely: ${t.message}")
                false
            }
        }
    }

    fun saveOfflineCredential(context: Context, phone: String?, password: String?): Boolean {
        return synchronized(lock) {
            try {
                val cleanPhone = (phone ?: "").trim()
                val cleanPassword = password ?: ""
                if (cleanPassword.isBlank()) return@synchronized false
                val existing = loadRawBlob(context) ?: JSONObject()
                val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
                val hash = pbkdf2(cleanPassword, salt)
                if (cleanPhone.isNotBlank()) {
                    existing.put("phone", cleanPhone)
                    existing.put("phone_norm", normalizePhoneKey(cleanPhone))
                }
                existing.put("pw_salt", Base64.encodeToString(salt, Base64.NO_WRAP))
                existing.put("pw_hash", Base64.encodeToString(hash, Base64.NO_WRAP))
                saveRawBlob(context, existing)
            } catch (t: Throwable) {
                Log.w(TAG, "saveOfflineCredential failed safely: ${t.message}")
                false
            }
        }
    }

    fun verifyOfflineCredential(context: Context, phone: String?, password: String?): JSONObject? {
        return synchronized(lock) {
            try {
                val cleanPassword = password ?: ""
                if (cleanPassword.isBlank()) return@synchronized null
                val blob = loadRawBlob(context) ?: return@synchronized null
                val token = safeStr(blob, "token")
                val saltB64 = safeStr(blob, "pw_salt")
                val hashB64 = safeStr(blob, "pw_hash")
                if (token.isBlank() || saltB64.isBlank() || hashB64.isBlank()) return@synchronized null
                val storedNorm = safeStr(blob, "phone_norm").ifBlank { normalizePhoneKey(safeStr(blob, "phone")) }
                if (storedNorm.isNotBlank() && normalizePhoneKey(phone) != storedNorm) return@synchronized null
                val salt = Base64.decode(saltB64, Base64.NO_WRAP)
                val expected = Base64.decode(hashB64, Base64.NO_WRAP)
                val actual = pbkdf2(cleanPassword, salt)
                if (!MessageDigest.isEqual(actual, expected)) return@synchronized null
                blob.put("unlocked", true)
                saveRawBlob(context, blob)
                val resolvedPhone = safeStr(blob, "phone")
                activeSnapshot = SessionSnapshot(true, token, resolvedPhone, blob.optLong("saved_at", 0L))
                JSONObject().apply {
                    put("token", token)
                    put("phone", resolvedPhone)
                    put("offline", true)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "verifyOfflineCredential failed safely: ${t.message}")
                null
            }
        }
    }

    fun markUnlocked(context: Context): JSONObject? {
        return synchronized(lock) {
            try {
                val blob = loadRawBlob(context) ?: return@synchronized null
                val token = safeStr(blob, "token")
                if (token.isBlank()) return@synchronized null
                blob.put("unlocked", true)
                saveRawBlob(context, blob)
                val resolvedPhone = safeStr(blob, "phone")
                activeSnapshot = SessionSnapshot(true, token, resolvedPhone, blob.optLong("saved_at", 0L))
                JSONObject().apply {
                    put("token", token)
                    put("phone", resolvedPhone)
                    put("offline", true)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "markUnlocked failed safely: ${t.message}")
                null
            }
        }
    }

    fun lock(context: Context) {
        synchronized<Unit>(lock) {
            try {
                // Keep activeSnapshot alive so background SMS/events never log the operator out;
                // only explicit clear() from Settings Sign out terminates a session.
                val blob = loadRawBlob(context) ?: return@synchronized
                blob.put("unlocked", false)
                saveRawBlob(context, blob)
            } catch (t: Throwable) {
                Log.w(TAG, "lock failed safely: ${t.message}")
            }
        }
    }

    fun hasCachedSession(context: Context): Boolean {
        if (activeSnapshot.isAuthenticated && activeSnapshot.token.isNotBlank()) return true
        return synchronized(lock) {
            try {
                val blob = loadRawBlob(context) ?: return@synchronized false
                safeStr(blob, "token").isNotBlank()
            } catch (t: Throwable) {
                Log.w(TAG, "hasCachedSession failed safely: ${t.message}")
                false
            }
        }
    }

    fun load(context: Context): JSONObject? {
        val mem = activeSnapshot
        if (mem.isAuthenticated && mem.token.isNotBlank()) {
            return JSONObject().apply {
                put("token", mem.token)
                put("phone", mem.phone)
                put("saved_at", mem.savedAtMs)
            }
        }
        return synchronized(lock) {
            try {
                val blob = loadRawBlob(context) ?: return@synchronized null
                val token = safeStr(blob, "token")
                if (token.isBlank()) return@synchronized null
                val phone = safeStr(blob, "phone")
                val savedAt = blob.optLong("saved_at", 0L)
                activeSnapshot = SessionSnapshot(true, token, phone, savedAt)
                JSONObject().apply {
                    put("token", token)
                    put("phone", phone)
                    put("saved_at", savedAt)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "load failed safely: ${t.message}")
                null
            }
        }
    }

    /** Called ONLY on explicit user Sign out action from Settings. */
    fun clear(context: Context) {
        synchronized<Unit>(lock) {
            activeSnapshot = SessionSnapshot(false, "", "", 0L)
            try {
                context.applicationContext
                    .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .remove(KEY_CIPHERTEXT)
                    .remove(KEY_IV)
                    .apply()
            } catch (t: Throwable) {
                Log.w(TAG, "clear failed safely: ${t.message}")
            }
        }
    }
}
