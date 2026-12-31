package com.example.usbwifi

/** 802.11 çerçeve oluşturma / çözümleme yardımcıları. */
object Ieee80211 {

    val BROADCAST = ByteArray(6) { 0xff.toByte() }

    // Desteklenen hızlar (500 kbps birimi, 0x80 = temel hız)
    private val RATES_24 = byteArrayOf(0x82.toByte(), 0x84.toByte(), 0x8b.toByte(), 0x96.toByte(),
        0x0c, 0x12, 0x18, 0x24)
    private val EXT_RATES_24 = byteArrayOf(0x30, 0x48, 0x60, 0x6c)
    private val RATES_5 = byteArrayOf(0x8c.toByte(), 0x12, 0x98.toByte(), 0x24,
        0xb0.toByte(), 0x48, 0x60, 0x6c)

    fun macToString(b: ByteArray, off: Int = 0): String =
        (off until off + 6).joinToString(":") { "%02X".format(b[it].toInt() and 0xff) }

    fun parseMac(s: String): ByteArray =
        s.split(":").map { it.toInt(16).toByte() }.toByteArray()

    private fun ie(id: Int, data: ByteArray): ByteArray = byteArrayOf(id.toByte(), data.size.toByte()) + data

    /** 24 baytlık yönetim çerçevesi başlığı. */
    fun mgmtHeader(subtype: Int, da: ByteArray, sa: ByteArray, bssid: ByteArray): ByteArray {
        val h = ByteArray(24)
        h[0] = (subtype shl 4).toByte()   // type = 0 (management)
        h[1] = 0
        System.arraycopy(da, 0, h, 4, 6)
        System.arraycopy(sa, 0, h, 10, 6)
        System.arraycopy(bssid, 0, h, 16, 6)
        return h
    }

    /** Probe request (subtype 4). ssid boşsa joker (tüm ağlar). */
    fun probeRequest(sa: ByteArray, ssid: String, channel: Int,
                     da: ByteArray = BROADCAST, bssid: ByteArray = BROADCAST): ByteArray {
        var body = ie(0, ssid.toByteArray(Charsets.UTF_8))
        if (channel <= 14) {
            body += ie(1, RATES_24) + ie(50, EXT_RATES_24) + ie(3, byteArrayOf(channel.toByte()))
        } else {
            body += ie(1, RATES_5)
        }
        return mgmtHeader(4, da, sa, bssid) + body
    }

    /** Open System authentication (subtype 11), sıra 1. */
    fun authRequest(sa: ByteArray, bssid: ByteArray, channel: Int): ByteArray {
        val h = mgmtHeader(11, bssid, sa, bssid)
        setDuration(h, channel)
        return h + byteArrayOf(0, 0, 1, 0, 0, 0)   // algoritma 0, sıra 1, durum 0
    }

    /**
     * Association request (subtype 0). apRsn: router'ın beacon'daki RSN IE gövdesi;
     * grup şifresini oradan alıp CCMP + PSK ile cevap veririz.
     */
    fun assocRequest(sa: ByteArray, bssid: ByteArray, ssid: String, channel: Int, apRsn: ByteArray?,
                     ht: Boolean = false, wmm: Boolean = false): ByteArray {
        val h = mgmtHeader(0, bssid, sa, bssid)
        setDuration(h, channel)
        var cap = 0x0001 or (if (apRsn != null) 0x0010 else 0)   // ESS (+ Privacy: şifreli ağ)
        if (channel <= 14) cap = cap or 0x0020 or 0x0400 // kısa preamble + kısa slot
        var body = byteArrayOf(cap.toByte(), (cap ushr 8).toByte(), 10, 0)  // listen interval = 10
        body += ie(0, ssid.toByteArray(Charsets.UTF_8))
        body += if (channel <= 14) ie(1, RATES_24) + ie(50, EXT_RATES_24) else ie(1, RATES_5)
        if (apRsn != null) body += staRsnElement(apRsn)
        if (ht) body += htCapElement()
        if (wmm) body += WMM_IE
        return h + body
    }

    /** RSN IE'deki AKM türleri (00-0F-AC:x → x), ör. 1 = 802.1X (kurumsal), 2 = PSK. */
    fun akmSuites(rsn: ByteArray): List<Int> = try {
        var p = 6
        val pc = (rsn[p].toInt() and 0xff) or ((rsn[p + 1].toInt() and 0xff) shl 8); p += 2 + pc * 4
        val ac = (rsn[p].toInt() and 0xff) or ((rsn[p + 1].toInt() and 0xff) shl 8); p += 2
        (0 until ac).map { rsn[p + it * 4 + 3].toInt() and 0xff }
    } catch (e: Exception) { emptyList() }

    /** Kullanılacak AKM: PSK varsa PSK, yoksa 802.1X. */
    fun chooseAkm(apRsn: ByteArray): Int = akmSuites(apRsn).let { if (2 in it || 1 !in it) 2 else 1 }

    /** STA RSN IE: grup şifresi = router'ınki, ikili = CCMP, AKM = PSK veya 802.1X. */
    fun rsnIe(apRsn: ByteArray): ByteArray {
        val group = if (apRsn.size >= 6) apRsn.copyOfRange(2, 6) else CCMP
        val akm = if (chooseAkm(apRsn) == 1) AKM_8021X else AKM_PSK
        return byteArrayOf(1, 0) + group + byteArrayOf(1, 0) + CCMP + byteArrayOf(1, 0) + akm + byteArrayOf(0, 0)
    }

    /** İstemci RSN öğesi (id + uzunluk dahil) — association isteği ve EAPOL 2/4 için aynı olmalı. */
    fun staRsnElement(apRsn: ByteArray): ByteArray = ie(48, rsnIe(apRsn))

    /**
     * HT Capabilities (id 45), Linux rt2800 ile aynı; tek fark yalnızca 20 MHz.
     * SM-PS kapalı | Greenfield | SGI-20 | TX STBC | RX STBC 2 akış; A-MPDU 64 KB, yoğunluk 4;
     * MCS 0–15 alınabilir.
     */
    fun htCapElement(): ByteArray {
        val cap = 0x000c or 0x0010 or 0x0020 or 0x0080 or (2 shl 8)
        val b = ByteArray(26)
        b[0] = cap.toByte(); b[1] = (cap ushr 8).toByte()
        b[2] = (3 or (4 shl 2)).toByte()          // A-MPDU parametreleri
        b[3] = 0xff.toByte(); b[4] = 0xff.toByte() // RX MCS 0–7, 8–15
        b[7] = 0x01                                // MCS32
        b[15] = 0x01                               // TX MCS seti tanımlı
        return ie(45, b)
    }

    /** WMM bilgi öğesi (QoS); 11n hızları için router'lar bunu bekler. */
    val WMM_IE = byteArrayOf(0xdd.toByte(), 7, 0x00, 0x50, 0xf2.toByte(), 0x02, 0x00, 0x01, 0x00)

    /** WMM öğesi mi? Alt tip 0 = Information (istemci), 1 = Parameter (router beacon/assoc cevabı). */
    fun isWmmIe(v: ByteArray) = v.size >= 5 && v[0].toInt() == 0x00 && v[1].toInt() == 0x50 &&
        (v[2].toInt() and 0xff) == 0xf2 && v[3].toInt() == 0x02 && (v[4].toInt() == 0x00 || v[4].toInt() == 0x01)

    /**
     * ADDBA isteğine (Block Ack kurulumu) kabul cevabı: action kategori 3, eylem 1.
     * req = isteğin gövdesi (24. bayttan itibaren).
     */
    fun addbaResponse(sa: ByteArray, bssid: ByteArray, req: ByteArray, channel: Int, accept: Boolean = true): ByteArray {
        val h = mgmtHeader(13, bssid, sa, bssid)
        setDuration(h, channel)
        val dialog = req[2]
        var param = (req[3].toInt() and 0xff) or ((req[4].toInt() and 0xff) shl 8)
        val tid = (param ushr 2) and 0xf
        var bufSize = param ushr 6
        if (bufSize == 0 || bufSize > 64) bufSize = 64
        param = 0x2 or (tid shl 2) or (bufSize shl 6)    // A-MSDU yok, hemen-BA politikası
        val status = if (accept) 0 else 37      // 37 = istek reddedildi
        val body = byteArrayOf(3, 1, dialog, status.toByte(), 0, param.toByte(), (param ushr 8).toByte(), req[5], req[6])
        return h + body
    }

    val CCMP = byteArrayOf(0x00, 0x0f, 0xac.toByte(), 0x04)
    val AKM_PSK = byteArrayOf(0x00, 0x0f, 0xac.toByte(), 0x02)
    val AKM_8021X = byteArrayOf(0x00, 0x0f, 0xac.toByte(), 0x01)

    /** Deauthentication (subtype 12). */
    fun deauth(sa: ByteArray, bssid: ByteArray, reason: Int = 3): ByteArray =
        mgmtHeader(12, bssid, sa, bssid) + byteArrayOf(reason.toByte(), 0)

    /** ACK süresi (NAV): 1 Mbps CCK'da SIFS+ACK = 314 µs, 6 Mbps OFDM'de 44 µs. */
    private fun setDuration(h: ByteArray, channel: Int) {
        val d = if (channel <= 14) 314 else 44
        h[2] = d.toByte(); h[3] = (d ushr 8).toByte()
    }

    /** RSN IE'nin okunabilir özeti (grup / ikili şifreler, AKM). */
    fun describeRsn(rsn: ByteArray): String {
        fun suite(b: ByteArray, o: Int): String {
            val t = b[o + 3].toInt() and 0xff
            return when (t) { 1 -> "WEP40"; 2 -> "TKIP"; 4 -> "CCMP"; 5 -> "WEP104"; 6 -> "BIP"; else -> "?$t" }
        }
        fun akm(b: ByteArray, o: Int): String {
            val t = b[o + 3].toInt() and 0xff
            return when (t) { 1 -> "802.1X"; 2 -> "PSK"; 6 -> "PSK-SHA256"; 8 -> "SAE"; else -> "?$t" }
        }
        return try {
            var p = 2
            val g = suite(rsn, p); p += 4
            val pc = (rsn[p].toInt() and 0xff) or ((rsn[p + 1].toInt() and 0xff) shl 8); p += 2
            val pw = (0 until pc).map { suite(rsn, p + it * 4) }; p += pc * 4
            val ac = (rsn[p].toInt() and 0xff) or ((rsn[p + 1].toInt() and 0xff) shl 8); p += 2
            val ak = (0 until ac).map { akm(rsn, p + it * 4) }
            loc("grup=$g ikili=${pw.joinToString("/")} akm=${ak.joinToString("/")}", "group=$g pairwise=${pw.joinToString("/")} akm=${ak.joinToString("/")}")
        } catch (e: Exception) { loc("çözülemedi", "could not parse") }
    }

    // ---------------- Çözümleme ----------------

    fun frameType(f: ByteArray) = ((f[0].toInt() and 0xff) ushr 2) and 3
    fun frameSubtype(f: ByteArray) = ((f[0].toInt() and 0xff) ushr 4) and 0xf
    fun addr1(f: ByteArray) = f.copyOfRange(4, 10)
    fun addr2(f: ByteArray) = f.copyOfRange(10, 16)
    fun addr3(f: ByteArray) = f.copyOfRange(16, 22)

    /** Beacon / probe response gövdesindeki bilgi öğelerini (IE) id → veri olarak döndürür. */
    fun parseIes(f: ByteArray, start: Int): Map<Int, ByteArray> {
        val m = LinkedHashMap<Int, ByteArray>()
        var p = start
        while (p + 2 <= f.size) {
            val id = f[p].toInt() and 0xff
            val len = f[p + 1].toInt() and 0xff
            if (p + 2 + len > f.size) break
            if (!m.containsKey(id)) m[id] = f.copyOfRange(p + 2, p + 2 + len)
            p += 2 + len
        }
        return m
    }
}
