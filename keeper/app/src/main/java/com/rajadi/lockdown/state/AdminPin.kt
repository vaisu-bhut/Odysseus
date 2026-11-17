package com.rajadi.lockdown.state

import android.content.Context
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/** The Admin PIN, stored as a salted PBKDF2 hash. Five wrong tries lock Admin for five minutes. */
object AdminPin {
    private const val PREFS = "keeper_admin"
    private const val KEY_SALT = "salt"
    private const val KEY_HASH = "hash"
    private const val KEY_FAILS = "fails"
    private const val KEY_LOCKED_UNTIL = "locked_until"
    private const val MAX_FAILS = 5
    private const val LOCKOUT_MS = 5 * 60 * 1000L
    const val MIN_LENGTH = 6

    fun isSet(context: Context): Boolean = prefs(context).contains(KEY_HASH)

    fun set(context: Context, pin: String) {
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        prefs(context).edit()
            .putString(KEY_SALT, encode(salt))
            .putString(KEY_HASH, encode(hash(pin, salt)))
            .putInt(KEY_FAILS, 0)
            .apply()
    }

    /** Milliseconds until Admin can be tried again, or 0. */
    fun lockedFor(context: Context): Long =
        (prefs(context).getLong(KEY_LOCKED_UNTIL, 0L) - System.currentTimeMillis()).coerceAtLeast(0L)

    fun check(context: Context, pin: String): Boolean {
        if (lockedFor(context) > 0) return false
        val p = prefs(context)
        val salt = p.getString(KEY_SALT, null)?.let(::decode) ?: return false
        val expected = p.getString(KEY_HASH, null)?.let(::decode) ?: return false
        val ok = MessageDigest.isEqual(hash(pin, salt), expected)
        if (ok) {
            p.edit().putInt(KEY_FAILS, 0).apply()
        } else {
            val fails = p.getInt(KEY_FAILS, 0) + 1
            val editor = p.edit().putInt(KEY_FAILS, if (fails >= MAX_FAILS) 0 else fails)
            if (fails >= MAX_FAILS) editor.putLong(KEY_LOCKED_UNTIL, System.currentTimeMillis() + LOCKOUT_MS)
            editor.apply()
        }
        return ok
    }

    private fun hash(pin: String, salt: ByteArray): ByteArray {
        val spec = PBEKeySpec(pin.toCharArray(), salt, 120_000, 256)
        return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
    }

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private fun encode(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)
    private fun decode(text: String): ByteArray = Base64.getDecoder().decode(text)
}
