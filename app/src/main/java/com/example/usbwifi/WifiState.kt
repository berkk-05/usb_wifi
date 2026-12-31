package com.example.usbwifi

import java.util.concurrent.CopyOnWriteArrayList

/** Taramada görülen bir erişim noktası (BSSID). */
class ScanResult(val bssidStr: String) {
    val bssid: ByteArray = Ieee80211.parseMac(bssidStr)
    var ssid = ""
    var channel = 0
    var rssi = -128
    var rsn: ByteArray? = null
    var wpa = false
    var privacy = false
    var htCap: ByteArray? = null
    var wmm = false
    var lastSeen = 0L

    val is5GHz get() = channel > 14
    val secured get() = rsn != null || wpa || privacy
    /** WPA2-Enterprise (802.1X): kullanıcı adı + şifre ister */
    val isEnterprise get() = rsn?.let { Ieee80211.chooseAkm(it) == 1 } ?: false
    val security get() = when {
        isEnterprise -> loc("WPA2-Kurumsal", "WPA2-Enterprise")
        rsn != null -> loc("WPA2-Kişisel", "WPA2-Personal")
        wpa -> loc("WPA-Kişisel", "WPA-Personal")
        privacy -> "WEP"
        else -> loc("Açık", "Open")
    }
    /** Şifresiz (açık) ağ */
    val isOpen get() = !secured
    /** WPA2-Kişisel (PSK), WPA2-Kurumsal (PEAP-MSCHAPv2) ve açık ağlar desteklenir. */
    val supported get() = rsn != null || isOpen
}

/** Servis ile ekran arasında paylaşılan durum. */
object WifiState {

    enum class Status { NO_ADAPTER, OFF, STARTING, IDLE, CONNECTING, OBTAINING_IP, CONNECTED, RECONNECTING }

    @Volatile var status = Status.NO_ADAPTER
    /** Bağlanılan / bağlanılmaya çalışılan ağın adı */
    @Volatile var currentSsid: String? = null
    /** Son hata (ağ adı → mesaj), örn. "Kimlik doğrulama sorunu" */
    val errors = java.util.concurrent.ConcurrentHashMap<String, String>()
    /** Adaptörün MAC adresi */
    @Volatile var mac: String? = null
    /** Son tarama sonuçları (BSSID → sonuç) */
    val scan = java.util.concurrent.ConcurrentHashMap<String, ScanResult>()
    @Volatile var scanning = false
    @Volatile var vpnPermissionNeeded = false
    /** VPN'in sisteme bildirdiği alt ağın açıklaması, örn. "Otomatik (alt ağ yok)" */
    @Volatile var vpnSourceInfo = loc("Otomatik", "Automatic")
    /** Telefonda şu an görünen mobil veri / dahili Wi-Fi ağları var mı */
    @Volatile var cellularAvailable = false
    @Volatile var builtinWifiAvailable = false

    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private val logLines = ArrayDeque<String>()

    fun addListener(l: () -> Unit) { listeners += l }
    fun removeListener(l: () -> Unit) { listeners -= l }
    fun changed() { listeners.forEach { try { it() } catch (_: Exception) {} } }

    fun set(s: Status, ssid: String? = currentSsid) {
        status = s
        currentSsid = ssid
        changed()
    }

    @Synchronized fun log(s: String) {
        android.util.Log.d("UsbWifi", s)
        logLines.addLast(s)
        while (logLines.size > 400) logLines.removeFirst()
    }

    @Synchronized fun logText(): String = logLines.joinToString("\n")

    /** Aynı ağ adı için en güçlü BSSID'ler; görünürlük süresi dolanları atar. */
    fun networksBySsid(maxAgeMs: Long = 90_000): List<ScanResult> {
        val now = System.currentTimeMillis()
        return scan.values.filter { it.ssid.isNotEmpty() && now - it.lastSeen < maxAgeMs }
            .groupBy { it.ssid }
            // Aynı adla hem şifreli hem açık ağ varsa şifreli olan gösterilir (açık olan taklit olabilir)
            .map { (_, v) -> (v.filter { it.secured }.ifEmpty { v }).maxByOrNull { it.rssi }!! }
            .sortedByDescending { it.rssi }
    }
}
