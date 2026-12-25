package com.limelight.applecast.data

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.security.KeyPairGeneratorSpec
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.annotation.RequiresApi
import com.limelight.LimeLog
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.SecureRandom
import java.util.Calendar
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.security.auth.x500.X500Principal

/**
 * Android Keystore-backed secret storage for VPN API tokens.
 * - API 23+: AES-256-GCM key directly in AndroidKeyStore.
 * - API 21-22: Random AES-128 key wrapped with an AndroidKeyStore RSA keypair (KeyPairGeneratorSpec).
 * Avoids deprecated security-crypto / Tink dependencies while supporting Android 5.0+.
 */
class SecurePrefs(context: Context) {
    private val appContext = context.applicationContext
    private val prefs: SharedPreferences =
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun putSecret(key: String, value: String): Boolean {
        if (value.isBlank()) {
            prefs.edit().remove(key).apply()
            return true
        }
        return try {
            val combined = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                encryptGcm(value.toByteArray(Charsets.UTF_8))
            } else {
                encryptLegacyWrapped(value.toByteArray(Charsets.UTF_8))
            }
            prefs.edit().putString(key, Base64.encodeToString(combined, Base64.NO_WRAP)).apply()
            true
        } catch (e: Exception) {
            LimeLog.severe("SecurePrefs encryption failed for $key: ${e.message}")
            false
        }
    }

    fun getSecret(key: String): String {
        val encoded = prefs.getString(key, null) ?: return ""
        return try {
            val combined = Base64.decode(encoded, Base64.NO_WRAP)
            if (combined.isEmpty()) return ""
            val plaintext = if ((combined[0].toInt() and 0xFF) == LEGACY_FORMAT_MARKER) {
                decryptLegacyWrapped(combined)
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                decryptGcm(combined)
            } else {
                ByteArray(0)
            }
            if (plaintext.isEmpty()) "" else String(plaintext, Charsets.UTF_8)
        } catch (e: Exception) {
            LimeLog.warning("SecurePrefs decryption failed for $key: ${e.message}")
            ""
        }
    }

    @RequiresApi(Build.VERSION_CODES.M)
    private fun encryptGcm(plaintext: ByteArray): ByteArray {
        val secretKey = getOrCreateGcmKey()
        val cipher = Cipher.getInstance(GCM_TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey)
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(plaintext)
        val combined = ByteArray(1 + iv.size + ciphertext.size)
        combined[0] = iv.size.toByte()
        System.arraycopy(iv, 0, combined, 1, iv.size)
        System.arraycopy(ciphertext, 0, combined, 1 + iv.size, ciphertext.size)
        return combined
    }

    @RequiresApi(Build.VERSION_CODES.M)
    private fun decryptGcm(combined: ByteArray): ByteArray {
        if (combined.size < 1 + 12 + 16) return ByteArray(0)
        val ivLen = combined[0].toInt() and 0xFF
        if (combined.size <= 1 + ivLen) return ByteArray(0)
        val iv = combined.copyOfRange(1, 1 + ivLen)
        val ciphertext = combined.copyOfRange(1 + ivLen, combined.size)
        val cipher = Cipher.getInstance(GCM_TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateGcmKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
        return cipher.doFinal(ciphertext)
    }

    @RequiresApi(Build.VERSION_CODES.M)
    private fun getOrCreateGcmKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = keyStore.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        generator.init(spec)
        return generator.generateKey()
    }

    @Suppress("DEPRECATION")
    private fun encryptLegacyWrapped(plaintext: ByteArray): ByteArray {
        val aesKey = getOrCreateLegacyAesKey()
        val iv = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance(LEGACY_AES_TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, aesKey, IvParameterSpec(iv))
        val ciphertext = cipher.doFinal(plaintext)
        val combined = ByteArray(2 + iv.size + ciphertext.size)
        combined[0] = LEGACY_FORMAT_MARKER.toByte()
        combined[1] = iv.size.toByte()
        System.arraycopy(iv, 0, combined, 2, iv.size)
        System.arraycopy(ciphertext, 0, combined, 2 + iv.size, ciphertext.size)
        return combined
    }

    @Suppress("DEPRECATION")
    private fun decryptLegacyWrapped(combined: ByteArray): ByteArray {
        if (combined.size < 2 + 16 + 16) return ByteArray(0)
        val ivLen = combined[1].toInt() and 0xFF
        if (combined.size <= 2 + ivLen) return ByteArray(0)
        val iv = combined.copyOfRange(2, 2 + ivLen)
        val ciphertext = combined.copyOfRange(2 + ivLen, combined.size)
        val aesKey = getOrCreateLegacyAesKey()
        val cipher = Cipher.getInstance(LEGACY_AES_TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, aesKey, IvParameterSpec(iv))
        return cipher.doFinal(ciphertext)
    }

    @Suppress("DEPRECATION")
    private fun getOrCreateLegacyAesKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        if (!keyStore.containsAlias(LEGACY_RSA_ALIAS)) {
            val start = Calendar.getInstance()
            val end = Calendar.getInstance().apply { add(Calendar.YEAR, 30) }
            val spec = KeyPairGeneratorSpec.Builder(appContext)
                .setAlias(LEGACY_RSA_ALIAS)
                .setSubject(X500Principal("CN=AppleCastReceiver"))
                .setSerialNumber(BigInteger.ONE)
                .setStartDate(start.time)
                .setEndDate(end.time)
                .build()
            KeyPairGenerator.getInstance("RSA", ANDROID_KEYSTORE).apply {
                initialize(spec)
                generateKeyPair()
            }
        }

        val entry = keyStore.getEntry(LEGACY_RSA_ALIAS, null) as KeyStore.PrivateKeyEntry
        val wrappedBase64 = prefs.getString(LEGACY_WRAPPED_AES_KEY, null)
        if (!wrappedBase64.isNullOrBlank()) {
            val wrapped = Base64.decode(wrappedBase64, Base64.NO_WRAP)
            val unwrapCipher = Cipher.getInstance(LEGACY_RSA_TRANSFORMATION)
            unwrapCipher.init(Cipher.DECRYPT_MODE, entry.privateKey)
            val rawKey = unwrapCipher.doFinal(wrapped)
            return SecretKeySpec(rawKey, "AES")
        }

        val rawKey = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val wrapCipher = Cipher.getInstance(LEGACY_RSA_TRANSFORMATION)
        wrapCipher.init(Cipher.ENCRYPT_MODE, entry.certificate.publicKey)
        val wrapped = wrapCipher.doFinal(rawKey)
        prefs.edit().putString(LEGACY_WRAPPED_AES_KEY, Base64.encodeToString(wrapped, Base64.NO_WRAP)).apply()
        return SecretKeySpec(rawKey, "AES")
    }

    companion object {
        private const val PREFS_NAME = "applecast_secure_prefs"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "applecast_vpn_secrets_v1"
        private const val GCM_TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_BITS = 128

        private const val LEGACY_FORMAT_MARKER = 0xFE
        private const val LEGACY_RSA_ALIAS = "applecast_vpn_secrets_rsa_v1"
        private const val LEGACY_RSA_TRANSFORMATION = "RSA/ECB/PKCS1Padding"
        private const val LEGACY_AES_TRANSFORMATION = "AES/CBC/PKCS5Padding"
        private const val LEGACY_WRAPPED_AES_KEY = "__legacy_wrapped_aes_key"
    }
}
