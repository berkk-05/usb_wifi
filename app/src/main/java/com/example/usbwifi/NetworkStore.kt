package com.example.usbwifi

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Kayıtlı ağlar. Şifrenin kendisi değil, ondan türetilen PMK saklanır;
 * o da Android Keystore'daki (dışarı çıkarılamayan) bir AES anahtarıyla şifrelenir.
 */
class SavedNetwork(
    val ssid: String,
    val pmk: ByteArray,
    var autoConnect: Boolean = true,
    var authFailed: Boolean = false,
    var hidden: Boolean = false,
    var lastBssid: ByteArray? = null,
    var lastChannel: Int = 0,
    var lastConnected: Long = 0,
    /** Kurumsal ağ (WPA2-Enterprise) ise kimlik bilgileri; pmk bu durumda boştur */
    var eap: EapCredentials? = null,
    /** 802.11n bu ağ için: 0 = genel ayar, 1 = açık, 2 = kapalı */
    var htMode: Int = 0
) {
    /** Şifresiz ağ: ne anahtar ne kimlik bilgisi var */
    val open get() = pmk.isEmpty() && eap == null

    /** Görülen ağ bu kayda uyuyor mu? Şifreli kayıt aynı adlı açık ağa asla uymaz (taklit ağa karşı). */
    fun matches(r: ScanResult) = r.ssid == ssid && r.supported && r.isOpen == open
}

object NetworkStore {
    private const val FILE = "usbwifi"
    private const val KEY_ALIAS = "usbwifi_pmk_key"

    @Volatile private var cache: MutableList<SavedNetwork>? = null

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

    @Synchronized
    fun all(ctx: Context): List<SavedNetwork> {
        cache?.let { return it.toList() }
        val list = ArrayList<SavedNetwork>()
        val p = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        val json = p.getString("networks", null)
        if (json != null) {
            val key = try { secretKey() } catch (e: Exception) { null }
            val arr = JSONArray(json)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                try {
                    val c = Cipher.getInstance("AES/GCM/NoPadding")
                    c.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, unb64(o.getString("iv"))))
                    val pmk = c.doFinal(unb64(o.getString("pmk")))
                    val eap = o.optJSONObject("eap")?.let { e ->
                        val c2 = Cipher.getInstance("AES/GCM/NoPadding")
                        c2.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, unb64(e.getString("iv"))))
                        EapCredentials(e.getString("identity"), String(c2.doFinal(unb64(e.getString("pw"))), Charsets.UTF_8),
                            e.optString("anon", ""), e.optString("pin", "").takeIf { it.isNotEmpty() },
                            e.optBoolean("pinCert", true))
                    }
                    list += SavedNetwork(
                        o.getString("ssid"), pmk,
                        o.optBoolean("auto", true), o.optBoolean("authFailed", false), o.optBoolean("hidden", false),
                        o.optString("bssid", "").takeIf { it.isNotEmpty() }?.let { unb64(it) },
                        o.optInt("channel", 0), o.optLong("lastConnected", 0), eap, o.optInt("htMode", 0))
                } catch (e: Exception) {
                    // Anahtar çözülemedi (ör. Keystore sıfırlandı): bu kaydı atla
                }
            }
        }
        cache = list
        return list.toList()
    }

    @Synchronized
    private fun persist(ctx: Context, list: List<SavedNetwork>) {
        val key = secretKey()
        val arr = JSONArray()
        for (n in list) {
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.ENCRYPT_MODE, key)
            val enc = c.doFinal(n.pmk)
            val eapJson = n.eap?.let { e ->
                val c2 = Cipher.getInstance("AES/GCM/NoPadding")
                c2.init(Cipher.ENCRYPT_MODE, key)
                val pw = c2.doFinal(e.password.toByteArray(Charsets.UTF_8))
                JSONObject().put("identity", e.identity).put("anon", e.anonIdentity)
                    .put("pw", b64(pw)).put("iv", b64(c2.iv))
                    .put("pin", e.certPin ?: "").put("pinCert", e.pinCert)
            }
            arr.put(JSONObject()
                .put("ssid", n.ssid)
                .put("pmk", b64(enc))
                .put("iv", b64(c.iv))
                .put("auto", n.autoConnect)
                .put("authFailed", n.authFailed)
                .put("hidden", n.hidden)
                .put("bssid", n.lastBssid?.let { b64(it) } ?: "")
                .put("channel", n.lastChannel)
                .put("lastConnected", n.lastConnected)
                .put("htMode", n.htMode)
                .apply { if (eapJson != null) put("eap", eapJson) })
        }
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putString("networks", arr.toString()).apply()
        cache = list.toMutableList()
    }

    fun get(ctx: Context, ssid: String): SavedNetwork? = all(ctx).firstOrNull { it.ssid == ssid }

    /** Ekler ya da aynı adlı kaydı değiştirir. */
    @Synchronized
    fun put(ctx: Context, n: SavedNetwork) {
        val list = all(ctx).filter { it.ssid != n.ssid }.toMutableList()
        list.add(0, n)
        persist(ctx, list)
    }

    @Synchronized
    fun update(ctx: Context, ssid: String, change: (SavedNetwork) -> Unit) {
        val list = all(ctx)
        list.firstOrNull { it.ssid == ssid }?.let { change(it); persist(ctx, list) }
    }

    @Synchronized
    fun forget(ctx: Context, ssid: String) {
        persist(ctx, all(ctx).filter { it.ssid != ssid })
    }

    // ---- Ayarlar ----
    fun wifiEnabled(ctx: Context) =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).getBoolean("enabled", true)

    fun setWifiEnabled(ctx: Context, on: Boolean) {
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putBoolean("enabled", on).apply()
    }

    // Gelişmiş ayarlar
    const val OPT_HT = "opt_ht_v2"              // 802.11n (varsayılan kapalı: 11g bu adaptörde daha hızlı çıktı)
    const val OPT_BLOCKACK = "opt_blockack"     // A-MPDU / Block Ack
    const val OPT_BGSCAN = "opt_bgscan"         // bağlıyken tarama
    const val OPT_VPN_COMPAT = "opt_vpn_compat" // VPN kendini alt ağ olarak bildirsin (eski API uyumluluğu)
    const val OPT_POWERSAVE = "opt_powersave"   // ekran kapalıyken tasarruf modu
    const val OPT_QUIET_NOTIF = "opt_quiet_notif" // bildirimi gizle (simgesiz, en altta, hız göstermez)

    private val DEFAULTS = mapOf(OPT_HT to false, OPT_QUIET_NOTIF to false)

    fun flag(ctx: Context, name: String, def: Boolean = DEFAULTS[name] ?: true) =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).getBoolean(name, def)

    /** Bu ağa bağlanırken 802.11n kullanılsın mı (ağa özel ayar yoksa genel ayar). */
    fun htFor(ctx: Context, ssid: String): Boolean = when (get(ctx, ssid)?.htMode) {
        1 -> true
        2 -> false
        else -> flag(ctx, OPT_HT)
    }

    fun setFlag(ctx: Context, name: String, on: Boolean) {
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putBoolean(name, on).apply()
    }

    // VPN'in sisteme bildirdiği alt ağ (uygulamaların gördüğü bağlantı türü)
    const val SRC_AUTO = "auto"          // sistem seçsin (varsayılan)
    const val SRC_CELL = "cellular"      // mobil veri (SIM varsa)
    const val SRC_WIFI = "wifi"          // telefonun kendi Wi-Fi'ı (çalışıyorsa)

    fun vpnSource(ctx: Context): String =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString("vpn_source", SRC_AUTO) ?: SRC_AUTO

    fun setVpnSource(ctx: Context, v: String) {
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putString("vpn_source", v).apply()
    }

    /** Eski sürümün (tek kayıtlı ağ) verisini yeni listeye taşır. */
    fun migrateLegacy(ctx: Context) {
        val p = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        if (p.getString("networks", null) != null || p.getString("ssid", null) == null) return
        try {
            val old = Prefs.load(ctx)
            if (old != null) put(ctx, SavedNetwork(old.ssid, old.pmk, lastBssid = old.bssid, lastChannel = old.channel))
        } catch (_: Exception) {}
        p.edit().remove("ssid").remove("bssid").remove("channel").remove("rsn").remove("pmk").remove("iv").apply()
    }
}
