package de.lichtlokal

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Zugangsdaten für die FRITZ!Box. Das Kennwort wird mit einem Schlüssel aus dem Android-Schlüsselspeicher
 * (AndroidKeyStore) verschlüsselt, der das Gerät nicht verlassen kann. Außerdem merkt sich die Klasse,
 * welche Lampen gerade freigegeben sind – damit sie nach einem Absturz wieder gesperrt werden.
 */
class FritzStore(context: Context) {
    data class Config(val url: String, val user: String, val password: String)

    private val prefs = context.getSharedPreferences("fritzbox", Context.MODE_PRIVATE)

    fun load(): Config? {
        val url = prefs.getString("url", null) ?: return null
        val user = prefs.getString("user", null) ?: return null
        val pw = prefs.getString("pw", null)?.let { runCatching { decrypt(it) }.getOrNull() } ?: return null
        return Config(url, user, pw)
    }

    fun save(c: Config) {
        prefs.edit().putString("url", c.url.trim().trimEnd('/')).putString("user", c.user.trim())
            .putString("pw", encrypt(c.password)).apply()
    }

    fun clear() {
        prefs.edit().remove("url").remove("user").remove("pw").apply()
    }

    @Synchronized fun pending(): Set<String> = prefs.getStringSet("offen", emptySet())!!.toSet()
    @Synchronized fun addPending(ip: String) { prefs.edit().putStringSet("offen", pending() + ip).commit() }
    @Synchronized fun removePending(ip: String) { prefs.edit().putStringSet("offen", pending() - ip).commit() }

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build(),
        )
        return gen.generateKey()
    }

    private fun encrypt(plain: String): String {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key())
        return Base64.getEncoder().encodeToString(c.iv + c.doFinal(plain.toByteArray()))
    }

    private fun decrypt(stored: String): String {
        val all = Base64.getDecoder().decode(stored)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, all.copyOfRange(0, 12)))
        return c.doFinal(all.copyOfRange(12, all.size)).decodeToString()
    }

    companion object {
        private const val ALIAS = "licht-lokal-fritzbox"
    }
}
