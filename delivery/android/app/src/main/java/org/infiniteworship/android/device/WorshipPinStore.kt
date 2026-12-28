package org.infiniteworship.android.device

import android.content.Context
import android.util.Base64
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

enum class PinCheck { OK, WRONG, NOT_SET }

/**
 * Stores the Kiosk Mode exit PIN as a salted PBKDF2-HMAC-SHA256 hash.
 * Writes use commit() so the credential survives an immediate process kill.
 */
object WorshipPinStore {
    const val PREFS_NAME = "worship_pin"
    private const val KEY_HASH = "pin_hash"
    private const val KEY_SALT = "pin_salt"
    private const val KEY_LENGTH = "pin_length"

    private const val SALT_BYTES = 16
    private const val ITERATIONS = 120_000
    private const val KEY_BITS = 256
    private const val ALGORITHM = "PBKDF2WithHmacSHA256"

    private val keyFactory: SecretKeyFactory by lazy {
        SecretKeyFactory.getInstance(ALGORITHM)
    }

    fun hasPin(context: Context): Boolean {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val hash = prefs.getString(KEY_HASH, null)
        val salt = prefs.getString(KEY_SALT, null)
        return !hash.isNullOrBlank() && !salt.isNullOrBlank()
    }

    fun setPin(context: Context, pin: String): Boolean {
        if (!WorshipPinPolicy.isValidPin(pin)) return false
        val salt = ByteArray(SALT_BYTES)
        val password = pin.toCharArray()
        var derived: ByteArray? = null
        try {
            SecureRandom().nextBytes(salt)
            derived = derive(pin, salt)
            val hashB64 = Base64.encodeToString(derived, Base64.NO_WRAP)
            val saltB64 = Base64.encodeToString(salt, Base64.NO_WRAP)
            return context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_HASH, hashB64)
                .putString(KEY_SALT, saltB64)
                .putInt(KEY_LENGTH, pin.length)
                .commit()
        } catch (e: Exception) {
            return false
        } finally {
            password.fill('\u0000')
            salt.fill(0)
            derived?.fill(0)
        }
    }

    fun verifyPin(context: Context, pin: String): PinCheck {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val hashB64 = prefs.getString(KEY_HASH, null)
        val saltB64 = prefs.getString(KEY_SALT, null)
        if (hashB64.isNullOrBlank() || saltB64.isNullOrBlank()) return PinCheck.NOT_SET
        var salt: ByteArray? = null
        var expected: ByteArray? = null
        var actual: ByteArray? = null
        try {
            salt = Base64.decode(saltB64, Base64.NO_WRAP)
            expected = Base64.decode(hashB64, Base64.NO_WRAP)
            actual = derive(pin, salt)
            return if (WorshipPinPolicy.constantTimeEquals(actual, expected)) {
                PinCheck.OK
            } else {
                PinCheck.WRONG
            }
        } catch (e: Exception) {
            return PinCheck.WRONG
        } finally {
            salt?.fill(0)
            expected?.fill(0)
            actual?.fill(0)
        }
    }

    fun clearPin(context: Context): Boolean =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_HASH)
            .remove(KEY_SALT)
            .remove(KEY_LENGTH)
            .commit()

    private fun derive(pin: String, salt: ByteArray): ByteArray {
        val spec = PBEKeySpec(pin.toCharArray(), salt, ITERATIONS, KEY_BITS)
        try {
            return keyFactory.generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }
}
