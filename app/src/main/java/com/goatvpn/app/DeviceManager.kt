package com.goatvpn.app

import android.content.Context
import java.util.UUID
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

object DeviceManager {

    private const val PREFS_NAME = "goatvpn_device"
    private const val KEY_ALIAS = "GoatVPN_Token_Key"

    private fun getSecretKey(): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore")
        keyStore.load(null)

        val existingKey = keyStore.getKey(KEY_ALIAS, null) as? SecretKey
        if (existingKey != null) return existingKey

        val keyGenerator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES,
            "AndroidKeyStore"
        )

        val keySpec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setRandomizedEncryptionRequired(true)
            .build()

        keyGenerator.init(keySpec)
        return keyGenerator.generateKey()
    }
    fun saveToken(context: Context, token: String) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, getSecretKey())

        val encryptedToken = cipher.doFinal(token.toByteArray(Charsets.UTF_8))
        val iv = cipher.iv

        val encodedToken = Base64.encodeToString(encryptedToken, Base64.NO_WRAP)
        val encodedIv = Base64.encodeToString(iv, Base64.NO_WRAP)

        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString("access_token", encodedToken)
            .putString("token_iv", encodedIv)
            .apply()
    }
    fun getToken(context: Context): String? {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val encryptedToken = prefs.getString("access_token", null)
        val encodedIv = prefs.getString("token_iv", null)

        if (encryptedToken == null && encodedIv == null) return null

        if (encryptedToken.isNullOrBlank() || encodedIv.isNullOrBlank()) {
            android.util.Log.w("GoatVPN", "Incomplete saved device token; resetting registration")
            resetRegistration(context)
            return null
        }

        return try {
            val encryptedBytes = Base64.decode(encryptedToken, Base64.NO_WRAP)
            val iv = Base64.decode(encodedIv, Base64.NO_WRAP)

            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            val spec = javax.crypto.spec.GCMParameterSpec(128, iv)

            cipher.init(Cipher.DECRYPT_MODE, getSecretKey(), spec)

            String(cipher.doFinal(encryptedBytes), Charsets.UTF_8)
        } catch (e: Exception) {
            android.util.Log.e("GoatVPN", "Token decryption failed; resetting device registration", e)
            resetRegistration(context)
            null
        }
    }

    /**
     * Clears only local registration material. The next registration uses a
     * fresh installation UUID because the backend stores only a one-way token
     * hash and cannot recover a lost access token.
     */
    fun resetRegistration(context: Context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove("access_token")
            .remove("token_iv")
            .remove("device_id")
            .apply()
    }

    fun getDeviceId(context: Context): String {
        val prefs = context.getSharedPreferences(
            PREFS_NAME,
            Context.MODE_PRIVATE
        )

        var deviceId = prefs.getString("device_id", null)

        if (deviceId == null) {
            deviceId = UUID.randomUUID().toString()

            prefs.edit()
                .putString("device_id", deviceId)
                .apply()
        }

        return deviceId
    }
}