package info.cdljob.driverhub

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal object DeviceCredentials {
    data class Identity(val installationId: String, val credential: String)
    private const val ALIAS = "cdl_device_auth_v2"
    private const val PREFS = "cdl_device_auth_v2"

    private fun randomHex(size: Int): String =
        ByteArray(size).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it.toInt() and 255) }

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).build())
        }.generateKey()
    }

    @Synchronized
    fun loadOrCreate(context: Context): Identity {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val id = prefs.getString("id", null)
        val encrypted = prefs.getString("encrypted", null)
        val iv = prefs.getString("iv", null)
        if (id != null || encrypted != null || iv != null) {
            check(id != null && encrypted != null && iv != null) { "Incomplete device credential" }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, Base64.decode(iv, Base64.NO_WRAP)))
            cipher.updateAAD(id.toByteArray(Charsets.UTF_8))
            val credential = cipher.doFinal(Base64.decode(encrypted, Base64.NO_WRAP)).toString(Charsets.UTF_8)
            check(id.matches(Regex("v2-[a-f0-9]{32}")) && credential.matches(Regex("[a-f0-9]{64}")))
            return Identity(id, credential)
        }
        val identity = Identity("v2-" + randomHex(16), randomHex(32))
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        cipher.updateAAD(identity.installationId.toByteArray(Charsets.UTF_8))
        val ciphertext = cipher.doFinal(identity.credential.toByteArray(Charsets.UTF_8))
        check(prefs.edit().putString("id", identity.installationId)
            .putString("encrypted", Base64.encodeToString(ciphertext, Base64.NO_WRAP))
            .putString("iv", Base64.encodeToString(cipher.iv, Base64.NO_WRAP)).commit())
        return identity
    }
}
