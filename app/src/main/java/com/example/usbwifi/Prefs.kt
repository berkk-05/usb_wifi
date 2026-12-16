package com.example.usbwifi

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
ESKİ SÜRÜM (yalnızca NetworkStore.migrateLegacy için). Kayıtlı ağ. Şifrenin kendisi değil, ondan türetilen PMK saklanır;
 * o da Android Keystore'daki (dışarı çıkarılamayan) bir AES anahtarıyla şifrelenir.
 */
class LegacyNetwork(
    val ssid: String,
    val bssid: ByteArray,
    val channel: Int,
    val rsn: ByteArray,
    val pmk: ByteArray
)

object Prefs {
    private const val FILE = "usbwifi"
    private const val KEY_ALIAS = "usbwifi_pmk_key"

    private fun secretKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(KeyGenParameterSpec.Builder(KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .build())
        return gen.generateKey()
    }

    private fun b64(b: ByteArray) = Base64.encodeToString(b, Base64.NO_WRAP)
    private fun unb64(s: String) = Base64.decode(s, Base64.NO_WRAP)

    fun save(ctx: Context, n: LegacyNetwork) {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, secretKey())
        val enc = c.doFinal(n.pmk)
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putString("ssid", n.ssid)
            .putString("bssid", b64(n.bssid))
            .putInt("channel", n.channel)
            .putString("rsn", b64(n.rsn))
            .putString("pmk", b64(enc))
            .putString("iv", b64(c.iv))
            .apply()
    }

    fun load(ctx: Context): LegacyNetwork? {
        val p = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        val ssid = p.getString("ssid", null) ?: return null
        return try {
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, unb64(p.getString("iv", "")!!)))
            val pmk = c.doFinal(unb64(p.getString("pmk", "")!!))
            LegacyNetwork(ssid, unb64(p.getString("bssid", "")!!), p.getInt("channel", 1),
                unb64(p.getString("rsn", "")!!), pmk)
        } catch (e: Exception) {
            null   // anahtar silinmiş / bozulmuş: ağ yeniden seçilmeli
        }
    }

    /** Kanal/BSSID değişirse (router kanal değiştirdi) PMK'ye dokunmadan güncelle. */
    fun updateLocation(ctx: Context, bssid: ByteArray, channel: Int, rsn: ByteArray) {
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putString("bssid", b64(bssid)).putInt("channel", channel).putString("rsn", b64(rsn)).apply()
    }

    /** Yalnızca ağ adı (şifre çözmeden; arayüz için hafif). */
    fun savedSsid(ctx: Context): String? =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString("ssid", null)

    fun forget(ctx: Context) {
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().clear().apply()
    }
}
