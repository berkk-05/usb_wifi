package com.example.usbwifi

import android.content.Context
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import java.security.SecureRandom

/** Açık bir adaptör: USB bağlantısı + radyo. */
class Adapter(val conn: UsbDeviceConnection, val intf: UsbInterface, val radio: Rt3572) {
    @Volatile var closed = false
    fun close() {
        if (closed) return
        closed = true
        try { conn.releaseInterface(intf); conn.close() } catch (_: Exception) {}
    }
}

/** Bağlantı hatası türleri (arayüzde farklı mesajlar gösterilir). */
class JoinException(val kind: Kind, msg: String) : Exception(msg) {
    enum class Kind { NOT_FOUND, REJECTED, WRONG_PASSWORD, TIMEOUT, NO_IP, CANCELLED }
}

/**
 * Adaptör açma, tarama, WPA2 bağlantısı ve DHCP — ekrandan bağımsız.
 * Tüm fonksiyonlar çağıran iş parçacığında (servisin kontrol iş parçacığı) bloklayarak çalışır.
 */
class Connector(private val ctx: Context, private val isCancelled: () -> Boolean) {

    companion object {
        const val VID = 0x1737
        const val PID = 0x0079

        val CHANNELS_24 = (1..13).toList()
        val CHANNELS_5 = listOf(36, 40, 44, 48, 52, 56, 60, 64,
            100, 104, 108, 112, 116, 120, 124, 128, 132, 136, 140,
            149, 153, 157, 161, 165)

        fun findDevice(um: UsbManager): UsbDevice? =
            um.deviceList.values.firstOrNull { it.vendorId == VID && it.productId == PID }
    }

    private fun log(s: String) = WifiState.log(s)

    // ---------------- Adaptör ----------------

    fun openAdapter(um: UsbManager, dev: UsbDevice): Adapter {
        val conn = um.openDevice(dev) ?: throw Exception(loc("openDevice başarısız", "openDevice failed"))
        val intf = dev.getInterface(0)
        try {
            if (!conn.claimInterface(intf, true)) throw Exception(loc("claimInterface başarısız", "claimInterface failed"))
            val eps = (0 until intf.endpointCount).map { intf.getEndpoint(it) }
            val epIn = eps.first { it.direction == UsbConstants.USB_DIR_IN && it.type == UsbConstants.USB_ENDPOINT_XFER_BULK }
            // Linux: ilk bulk OUT endpoint'i AC_VO kuyruğuna (yönetim çerçeveleri) atanır
            val epOut = eps.first { it.direction == UsbConstants.USB_DIR_OUT && it.type == UsbConstants.USB_ENDPOINT_XFER_BULK }
            val hw = Rt2800Usb(conn) { log(it) }
            hw.waitCsrReady()
            val fw = ctx.assets.open("rt2870.bin").use { it.readBytes() }
            hw.checkFirmware(fw)?.let { throw Exception(loc("Firmware geçersiz: $it", "Invalid firmware: $it")) }
            hw.loadFirmware(fw)
            val ee = hw.readEeprom()
            val radio = Rt3572(hw, conn, epIn, epOut, ee) { log(it) }
            radio.enableRadio()
            WifiState.mac = radio.mac.joinToString(":") { "%02X".format(it.toInt() and 0xff) }
            log(loc("✅ Adaptör hazır (MAC ${WifiState.mac})", "✅ Adapter ready (MAC ${WifiState.mac})"))
            return Adapter(conn, intf, radio)
        } catch (e: Exception) {
            try { conn.releaseInterface(intf); conn.close() } catch (_: Exception) {}
            throw e
        }
    }

    // ---------------- Tarama ----------------

    /** Bir beacon / probe response çerçevesini tarama sonuçlarına işler. */
    fun parseBeacon(f: ByteArray, rssi: Int, scanChannel: Int) {
        if (f.size < 36) return
        val fc0 = f[0].toInt() and 0xff
        val type = (fc0 ushr 2) and 3
        val subtype = (fc0 ushr 4) and 0xf
        if (type != 0 || (subtype != 8 && subtype != 5)) return
        val bssidStr = Ieee80211.macToString(f, 16)
        val cap = (f[34].toInt() and 0xff) or ((f[35].toInt() and 0xff) shl 8)
        var ssid = ""
        var channel = scanChannel
        var rsn: ByteArray? = null
        var wpa = false
        var htCap: ByteArray? = null
        var wmm = false
        var p = 36
        while (p + 2 <= f.size) {
            val id = f[p].toInt() and 0xff
            val len = f[p + 1].toInt() and 0xff
            if (p + 2 + len > f.size) break
            val body = p + 2
            when (id) {
                0 -> ssid = String(f, body, len, Charsets.UTF_8)
                3 -> if (len >= 1) channel = f[body].toInt() and 0xff
                48 -> rsn = f.copyOfRange(body, body + len)
                45 -> if (len >= 26) htCap = f.copyOfRange(body, body + len)
                221 -> {
                    val v = f.copyOfRange(body, body + len)
                    if (len >= 4 && v[0].toInt() == 0 && (v[1].toInt() and 0xff) == 0x50 &&
                        (v[2].toInt() and 0xff) == 0xf2 && v[3].toInt() == 1) wpa = true
                    if (Ieee80211.isWmmIe(v)) wmm = true
                }
            }
            p = body + len
        }
        // Beacon'ı başka kanaldan "sızan" çerçeveleri yanlış kanala yazmamak için DS öğesine güven
        val r = WifiState.scan.getOrPut(bssidStr) { ScanResult(bssidStr) }
        if (ssid.isNotEmpty() && ssid.any { it != '\u0000' }) r.ssid = ssid
        r.channel = channel
        // RSSI: yeni değerle yumuşat
        r.rssi = if (System.currentTimeMillis() - r.lastSeen > 30_000 || r.rssi == -128) rssi else (r.rssi * 2 + rssi) / 3
        if (rsn != null) r.rsn = rsn
        else if ((cap and 0x0010) == 0) r.rsn = null      // ağın şifresi kaldırılmış
        r.wpa = wpa
        r.privacy = (cap and 0x0010) != 0
        if (htCap != null) r.htCap = htCap
        if (wmm) r.wmm = true
        r.lastSeen = System.currentTimeMillis()
    }

    /** Boşta (bağlı değilken) tam tarama. */
    fun scan(radio: Rt3572, channels: List<Int>, dwellMs: Int, probeSsids: List<String> = emptyList()) {
        for (ch in channels) {
            if (isCancelled()) return
            try { radio.setChannel(ch) } catch (e: Exception) { continue }
            radio.receive(5)
            // Gizli ağlar için yönlendirilmiş probe request
            for (s in probeSsids) radio.transmit(Ieee80211.probeRequest(radio.mac, s, ch), ack = false, pid = 0)
            val end = System.currentTimeMillis() + dwellMs
            while (System.currentTimeMillis() < end) {
                for (f in radio.receive(40)) if (!f.crcError) parseBeacon(f.data, f.rssi, ch)
            }
        }
    }

    // ---------------- Bağlanma ----------------

    /** ptk == null: şifresiz (açık) ağ */
    class JoinResult(val ptk: Wpa2.Ptk?, val ht: Boolean, val sgi: Boolean, val streams: Int,
                     val eapCertPin: String? = null)
    class DhcpResult(val ip: ByteArray, val mask: ByteArray, val gateway: ByteArray,
                     val gatewayMac: ByteArray, val dns: List<ByteArray>)

    private fun le16(b: ByteArray, o: Int) = (b[o].toInt() and 0xff) or ((b[o + 1].toInt() and 0xff) shl 8)

    private fun isMgmtFrom(d: ByteArray, subtype: Int, me: ByteArray, bssid: ByteArray) =
        d.size >= 24 && Ieee80211.frameType(d) == 0 && Ieee80211.frameSubtype(d) == subtype &&
        Ieee80211.addr1(d).contentEquals(me) && Ieee80211.addr2(d).contentEquals(bssid)

    private fun isDeauthFor(d: ByteArray, me: ByteArray, bssid: ByteArray) =
        isMgmtFrom(d, 12, me, bssid) || isMgmtFrom(d, 10, me, bssid)

    private fun sendAndWait(radio: Rt3572, frame: ByteArray, tries: Int, waitMs: Int,
                            match: (ByteArray) -> Boolean): ByteArray? {
        for (i in 1..tries) {
            if (isCancelled()) throw JoinException(JoinException.Kind.CANCELLED, loc("İptal edildi", "Cancelled"))
            radio.transmit(frame, ack = true, pid = 0)
            val end = System.currentTimeMillis() + waitMs
            while (System.currentTimeMillis() < end) {
                for (f in radio.receive(30)) if (f.data.size >= 24 && match(f.data)) return f.data
            }
        }
        return null
    }

    /**
     * Kurumsal ağ: 802.1X / PEAP-MSCHAPv2 ile kimlik doğrulama. Başarılıysa PMK (MSK'nın ilk 32 baytı)
     * ve bu sırada gelmiş EAPOL-Key çerçevelerini döndürür.
     */
    private fun eapAuthenticate(radio: Rt3572, me: ByteArray, bssid: ByteArray, channel: Int,
                                cred: EapCredentials): Triple<ByteArray, List<ByteArray>, String?> {
        val peap = PeapClient(cred, { log(it) }) { e ->
            android.net.ssl.SSLEngines.exportKeyingMaterial(e, "client EAP encryption", null, 64)
                ?: throw EapAuthException(false, loc("TLS anahtarı alınamadı (bu Android sürümü desteklemiyor)", "Could not get TLS key (not supported on this Android version)"))
        }
        val pending = ArrayList<ByteArray>()
        fun sendEapol(type: Int, body: ByteArray) {
            val e = byteArrayOf(1, type.toByte(), (body.size ushr 8).toByte(), body.size.toByte()) + body
            radio.transmit(Wpa2.eapolDataFrame(me, bssid, e, channel), ack = true, pid = 0)
        }
        log(loc("  802.1X kimlik doğrulama (PEAP-MSCHAPv2)…", "  802.1X authentication (PEAP-MSCHAPv2)…"))
        sendEapol(1, ByteArray(0))                       // EAPOL-Start
        var lastRx = System.currentTimeMillis()
        var starts = 1
        val t0 = lastRx
        while (!peap.done) {
            if (isCancelled()) throw JoinException(JoinException.Kind.CANCELLED, loc("İptal edildi", "Cancelled"))
            val now = System.currentTimeMillis()
            if (now - t0 > 30_000 || now - lastRx > 8_000)
                throw JoinException(JoinException.Kind.TIMEOUT, loc("Kimlik doğrulama sunucusu cevap vermedi", "Authentication server did not respond"))
            if (now - lastRx > 2_500 && starts < 3 && !peapStarted(peap)) { sendEapol(1, ByteArray(0)); starts++; lastRx = now }
            for (f in radio.receive(50)) {
                val d = f.data
                if (isDeauthFor(d, me, bssid))
                    throw JoinException(JoinException.Kind.REJECTED, loc("Router bağlantıyı kesti (${le16(d, 24)})", "Router disconnected (${le16(d, 24)})"))
                val e = Wpa2.extractEapol(d, me) ?: continue
                if (e.size < 4) continue
                when (e[1].toInt()) {
                    0 -> {
                        val len = minOf(((e[2].toInt() and 0xff) shl 8) or (e[3].toInt() and 0xff), e.size - 4)
                        lastRx = System.currentTimeMillis()
                        val resp = try { peap.handle(e.copyOfRange(4, 4 + len)) } catch (x: EapAuthException) {
                            radio.transmit(Ieee80211.deauth(me, bssid), ack = true, pid = 0)
                            throw JoinException(if (x.wrongPassword) JoinException.Kind.WRONG_PASSWORD
                                                else JoinException.Kind.REJECTED, x.message ?: loc("Kimlik doğrulama başarısız", "Authentication failed"))
                        }
                        if (resp != null) sendEapol(0, resp)
                    }
                    3 -> pending += e                     // EAP-Success'ten hemen sonra gelen 1/4
                }
            }
        }
        val msk = peap.msk!!
        return Triple(msk.copyOf(32), pending, peap.serverCertSha256)
    }

    private fun peapStarted(p: PeapClient) = p.serverCertSha256 != null

    /** Şu an kurulan bağlantı şifresiz mi (veri çerçeveleri korumasız gönderilir). */
    private var openLink = false

    private fun sendData(radio: Rt3572, bssid: ByteArray, da: ByteArray, ethertype: Int, payload: ByteArray, channel: Int): Boolean =
        radio.transmit(Net.dataFrame(radio.mac, bssid, da, ethertype, payload, channel, protected = !openLink),
            true, 0, if (openLink) -1 else radio.apWcid)

    /** Authentication + association + (kurumsalda 802.1X) + WPA2 4'lü el sıkışma + anahtarları donanıma yükleme. */
    fun join(radio: Rt3572, t: ScanResult, pmkIn: ByteArray, eap: EapCredentials? = null): JoinResult {
        val me = radio.mac
        val bssid = t.bssid
        val rsn = t.rsn
        if (rsn == null && t.secured) throw JoinException(JoinException.Kind.REJECTED, loc("Desteklenmeyen güvenlik", "Unsupported security"))
        // Şifreli kaydedilmiş ağ şimdi açık görünüyorsa bağlanma: aynı adlı taklit ağ olabilir
        if (rsn == null && (pmkIn.isNotEmpty() || eap != null))
            throw JoinException(JoinException.Kind.REJECTED, loc("Ağ artık şifresiz (taklit ağ olabilir)", "Network is now open (could be a fake)"))
        if (rsn != null && pmkIn.isEmpty() && eap == null)
            throw JoinException(JoinException.Kind.WRONG_PASSWORD, loc("Ağ artık şifre istiyor", "Network now requires a password"))
        openLink = rsn == null
        if (t.isEnterprise && eap == null) throw JoinException(JoinException.Kind.WRONG_PASSWORD, loc("Kurumsal ağ: kullanıcı adı gerekli", "Enterprise network: username required"))
        if (rsn != null && rsn.size >= 2) {   // yönetim çerçevesi koruması zorunluysa (MFP) bağlanamayız
            val caps = rsn.copyOfRange(rsn.size - 2, rsn.size)
            if (Ieee80211.akmSuites(rsn).isNotEmpty() && (caps[0].toInt() and 0x40) != 0)
                log(loc("  Uyarı: router yönetim çerçevesi koruması (802.11w) istiyor olabilir", "  Warning: router may require management frame protection (802.11w)"))
        }
        val sec = rsn?.let { Ieee80211.describeRsn(it) } ?: loc("şifresiz", "open")
        log(loc("— Bağlanılıyor: \"${t.ssid}\" kanal ${t.channel} (${sec}) —", "— Connecting: \"${t.ssid}\" channel ${t.channel} (${sec}) —"))
        radio.setChannel(t.channel)
        radio.receive(5)

        // 1) Authentication (Open System)
        val auth = sendAndWait(radio, Ieee80211.authRequest(me, bssid, t.channel), 4, 300) {
            isMgmtFrom(it, 11, me, bssid)
        } ?: throw JoinException(JoinException.Kind.TIMEOUT, loc("Router cevap vermedi", "Router did not respond"))
        val authStatus = le16(auth, 28)
        if (authStatus != 0) throw JoinException(JoinException.Kind.REJECTED, loc("Kimlik doğrulama reddedildi ($authStatus)", "Authentication rejected ($authStatus)"))

        // 2) Association (router 802.11n + WMM destekliyorsa HT olarak)
        val wantHt = t.htCap != null && t.wmm && NetworkStore.htFor(ctx, t.ssid)
        val assoc = sendAndWait(radio, Ieee80211.assocRequest(me, bssid, t.ssid, t.channel, rsn, wantHt, wantHt), 4, 300) {
            isMgmtFrom(it, 1, me, bssid)
        } ?: throw JoinException(JoinException.Kind.TIMEOUT, loc("İlişkilendirme cevabı gelmedi", "No association response"))
        val assocStatus = le16(assoc, 26)
        if (assocStatus != 0) throw JoinException(JoinException.Kind.REJECTED, loc("Router bağlantıyı reddetti ($assocStatus)", "Router rejected the connection ($assocStatus)"))
        val ies = Ieee80211.parseIes(assoc, 30)
        val apHtCap = ies[45]
        var respWmm = false
        var q = 30
        while (q + 2 <= assoc.size) {
            val id = assoc[q].toInt() and 0xff; val len = assoc[q + 1].toInt() and 0xff
            if (q + 2 + len > assoc.size) break
            if (id == 221 && Ieee80211.isWmmIe(assoc.copyOfRange(q + 2, q + 2 + len))) respWmm = true
            q += 2 + len
        }
        val htOn = wantHt && apHtCap != null && respWmm
        val sgi = htOn && (apHtCap!![0].toInt() and 0x20) != 0
        val streams = if (htOn && apHtCap!!.size >= 5 && apHtCap[4].toInt() != 0) 2 else 1
        log(loc("  İlişkilendirildi (AID=${le16(assoc, 28) and 0x3fff}, ", "  Associated (AID=${le16(assoc, 28) and 0x3fff}, ") +
            (if (htOn) loc("802.11n, $streams akış${if (sgi) ", SGI" else ""}", "802.11n, $streams stream(s)${if (sgi) ", SGI" else ""}") else "802.11g") + ")")
        radio.setBssid(bssid)
        radio.addStation(bssid, radio.apWcid)

        // Açık ağ: el sıkışma ve anahtar yok, ilişkilendirme yeterli
        if (rsn == null) {
            Ccmp.reset()
            radio.clearGroupKeys()
            return JoinResult(null, htOn, sgi, streams)
        }

        // 2b) Kurumsal ağ: önce 802.1X ile PMK elde edilir
        var pmk = pmkIn
        var pending: List<ByteArray> = emptyList()
        var certPin: String? = null
        if (eap != null) {
            val (k, p, pin) = eapAuthenticate(radio, me, bssid, t.channel, eap)
            pmk = k; pending = p; certPin = pin
        }

        // 3) 4'lü el sıkışma
        val snonce = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val staRsn = Ieee80211.staRsnElement(rsn)
        var ptk: Wpa2.Ptk? = null
        var msg1: Wpa2.KeyFrame? = null
        var msg3: Wpa2.KeyFrame? = null
        val t0 = System.currentTimeMillis()
        val queued = ArrayDeque(pending)
        while (msg3 == null && System.currentTimeMillis() - t0 < 6000) {
            if (isCancelled()) throw JoinException(JoinException.Kind.CANCELLED, loc("İptal edildi", "Cancelled"))
            val batch: List<ByteArray?> = if (queued.isNotEmpty()) listOf(null) else radio.receive(50).map { it.data }
            for (d0 in batch) {
                val k: Wpa2.KeyFrame
                if (d0 == null) {
                    k = Wpa2.KeyFrame.parse(queued.removeFirst()) ?: continue
                } else {
                    val d = d0
                    if (isDeauthFor(d, me, bssid)) {
                        if (msg1 != null && eap == null) throw JoinException(JoinException.Kind.WRONG_PASSWORD, loc("Şifre yanlış olabilir", "Password may be wrong"))
                        throw JoinException(JoinException.Kind.REJECTED, loc("Router bağlantıyı kesti (${le16(d, 24)})", "Router disconnected (${le16(d, 24)})"))
                    }
                    k = Wpa2.extractEapol(d, me)?.let { Wpa2.KeyFrame.parse(it) } ?: continue
                }
                if (k.isPairwise && k.hasAck && !k.hasMic) {
                    msg1 = k
                    ptk = Wpa2.ptk(pmk, bssid, me, k.nonce, snonce)
                    val m2 = Wpa2.buildKeyFrame(k.version, 0x010a, k.replayCounter, snonce, staRsn, ptk!!.kck)
                    radio.transmit(Wpa2.eapolDataFrame(me, bssid, m2, t.channel), ack = true, pid = 0)
                } else if (k.isPairwise && k.hasAck && k.hasMic && k.hasInstall) {
                    msg3 = k; break
                }
            }
        }
        if (msg3 == null) {
            radio.transmit(Ieee80211.deauth(me, bssid), ack = true, pid = 0)
            if (msg1 != null && eap != null) throw JoinException(JoinException.Kind.REJECTED, loc("Anahtar el sıkışması tamamlanamadı", "Key handshake did not complete"))
            if (msg1 != null) throw JoinException(JoinException.Kind.WRONG_PASSWORD, loc("Şifre yanlış", "Wrong password"))
            throw JoinException(JoinException.Kind.TIMEOUT, loc("Router el sıkışmayı başlatmadı", "Router did not start the handshake"))
        }
        val p = ptk!!
        if (!msg3.verifyMic(p.kck)) {
            radio.transmit(Ieee80211.deauth(me, bssid), ack = true, pid = 0)
            if (eap != null) throw JoinException(JoinException.Kind.REJECTED, loc("Anahtar doğrulanamadı (MSK uyuşmuyor)", "Key verification failed (MSK mismatch)"))
            throw JoinException(JoinException.Kind.WRONG_PASSWORD, loc("Şifre yanlış", "Wrong password"))
        }
        var gtk: Pair<Int, ByteArray>? = null
        if (msg3.isEncrypted) Wpa2.aesUnwrap(p.kek, msg3.keyData)?.let { gtk = Wpa2.extractGtk(it) }

        val m4 = Wpa2.buildKeyFrame(msg3.version, 0x030a, msg3.replayCounter, ByteArray(32), ByteArray(0), p.kck)
        radio.transmit(Wpa2.eapolDataFrame(me, bssid, m4, t.channel), ack = true, pid = 0)
        radio.installPairwiseKey(p.tk)
        gtk?.let { (id, g) -> radio.installGroupKey(id, g) }
        // Donanım bir çerçeveyi çözemezse yazılımla çözebilmek için anahtarları sakla
        Ccmp.reset()
        Ccmp.tk = p.tk
        gtk?.let { (id, g) -> Ccmp.gtk[id] = g }
        log(if (gtk != null) loc("  Grup anahtarı yüklendi (no ${gtk!!.first})", "  Group key installed (index ${gtk!!.first})")
            else loc("  Uyarı: grup anahtarı alınamadı", "  Warning: no group key received"))
        log(loc("  WPA2 el sıkışması tamam", "  WPA2 handshake complete"))

        // 3/4 tekrar gelirse 4/4'ü yeniden gönder; router atarsa hata
        val end = System.currentTimeMillis() + 500
        while (System.currentTimeMillis() < end) {
            for (f in radio.receive(50)) {
                val d = f.data
                if (isDeauthFor(d, me, bssid)) throw JoinException(JoinException.Kind.REJECTED, loc("Router bağlantıyı kesti", "Router disconnected"))
                val k = Wpa2.extractEapol(d, me)?.let { Wpa2.KeyFrame.parse(it) }
                if (k != null && k.hasInstall && k.hasMic) {
                    val m4b = Wpa2.buildKeyFrame(k.version, 0x030a, k.replayCounter, ByteArray(32), ByteArray(0), p.kck)
                    radio.transmit(Wpa2.eapolDataFrame(me, bssid, m4b, t.channel), ack = true, pid = 0)
                }
            }
        }
        return JoinResult(p, htOn, sgi, streams, certPin)
    }

    // ---------------- DHCP + ARP ----------------

    /** IP alınamazsa sorunun nerede olduğunu günlüğe yazmak için sayaçlar. */
    private class DhcpStats {
        var frames = 0; var unparsed = 0; var packets = 0; var dhcpOther = 0
        var notDecrypted = 0; var swDecrypted = 0; var cipherErr = 0; var htc = 0; var amsdu = 0
        var arp = 0; var ipv4 = 0; var ipv6 = 0; var other = 0; var fromServer = 0; var txFail = 0
        var sample: String? = null
    }
    private var dhcpStats = DhcpStats()

    /** Grup anahtarı başka bir numarada kullanılıyorsa donanıma o numarayla da yükle. */
    private fun applyRemap(radio: Rt3572) {
        val (id, k) = Ccmp.remapped ?: return
        Ccmp.remapped = null
        try { radio.installGroupKey(id, k) } catch (_: Exception) {}
        log(loc("  Router yayınları grup anahtarı no $id ile gönderiyor; anahtar oraya da yüklendi",
            "  Router sends broadcasts with group key index $id; key installed there too"))
    }

    private fun logDhcpStats() {
        val s = dhcpStats
        log(loc("  DHCP ayrıntı: ${s.frames} veri çerçevesi, ${s.unparsed} çözülemeyen, ${s.packets} paket, ${s.dhcpOther} başka DHCP",
            "  DHCP details: ${s.frames} data frames, ${s.unparsed} unparsed, ${s.packets} packets, ${s.dhcpOther} other DHCP"))
        log(loc("  Şifresi çözülmemiş ${s.notDecrypted}, yazılımla çözülen ${s.swDecrypted}, şifre hatası ${s.cipherErr}, HT Control ${s.htc}, A-MSDU ${s.amsdu}",
            "  Not decrypted ${s.notDecrypted}, software-decrypted ${s.swDecrypted}, cipher errors ${s.cipherErr}, HT Control ${s.htc}, A-MSDU ${s.amsdu}"))
        log(loc("  Paketler: ARP ${s.arp}, IPv4 ${s.ipv4}, IPv6 ${s.ipv6}, diğer ${s.other}, DHCP sunucusundan ${s.fromServer}, gönderilemeyen ${s.txFail}",
            "  Packets: ARP ${s.arp}, IPv4 ${s.ipv4}, IPv6 ${s.ipv6}, other ${s.other}, from DHCP server ${s.fromServer}, send failures ${s.txFail}"))
        s.sample?.let { log(loc("  Örnek çerçeve: $it", "  Sample frame: $it")) }
    }

    private fun pump(radio: Rt3572, me: ByteArray, bssid: ByteArray, channel: Int, myIp: ByteArray?, ms: Int,
                     handler: (Net.EthPacket) -> Boolean): Boolean {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) {
            if (isCancelled()) throw JoinException(JoinException.Kind.CANCELLED, loc("İptal edildi", "Cancelled"))
            for (f in radio.receive(30)) {
                var d = f.data
                if (isDeauthFor(d, me, bssid)) throw JoinException(JoinException.Kind.REJECTED, loc("Router bağlantıyı kesti", "Router disconnected"))
                if (d.size < 24 || Ieee80211.frameType(d) != 2) continue
                dhcpStats.frames++
                if ((d[1].toInt() and 0x40) != 0 && !f.decrypted) {
                    val sw = Ccmp.tryDecrypt(d)
                    if (sw != null) { d = sw; dhcpStats.swDecrypted++ } else dhcpStats.notDecrypted++
                    applyRemap(radio)
                }
                val fc1 = d[1].toInt() and 0xff
                val qos = (Ieee80211.frameSubtype(d) and 0x8) != 0
                if (f.cipherError != 0) dhcpStats.cipherErr++
                if (qos && (fc1 and 0x80) != 0) dhcpStats.htc++
                if (qos && d.size > 24 && (d[24].toInt() and 0x80) != 0) dhcpStats.amsdu++
                val pkts = Net.parseDataFrames(d)
                if (pkts.isEmpty()) {
                    dhcpStats.unparsed++
                    if (dhcpStats.sample == null && (Ieee80211.frameSubtype(d) and 0x4) == 0)
                        dhcpStats.sample = "len=${d.size} dec=${f.decrypted} err=${f.cipherError} " +
                            d.take(40).joinToString("") { "%02x".format(it) }
                    continue
                }
                for (pkt in pkts) {
                    dhcpStats.packets++
                    when (pkt.ethertype) {
                        Net.ETH_ARP -> dhcpStats.arp++
                        Net.ETH_IPV4 -> {
                            dhcpStats.ipv4++
                            val pl = pkt.payload
                            if (pl.size > 24 && pl[9].toInt() == 17 && (pl[20].toInt() and 0xff) == 0 && (pl[21].toInt() and 0xff) == 67) dhcpStats.fromServer++
                        }
                        0x86dd -> dhcpStats.ipv6++
                        else -> dhcpStats.other++
                    }
                    if (pkt.ethertype == Net.ETH_ARP && myIp != null && pkt.payload.size >= 28 &&
                        pkt.payload[7].toInt() == 1 && pkt.payload.copyOfRange(24, 28).contentEquals(myIp)) {
                        val reply = Net.arpReply(me, myIp, pkt.payload.copyOfRange(8, 14), pkt.payload.copyOfRange(14, 18))
                        sendData(radio, bssid, pkt.src, Net.ETH_ARP, reply, channel)
                    }
                    if (handler(pkt)) return true
                }
            }
        }
        return false
    }

    /** ARP ile bir IP'nin MAC adresini sorar; cevap gelmezse null. senderIp = 0.0.0.0 ise ARP yoklamasıdır. */
    private fun arpResolve(radio: Rt3572, bssid: ByteArray, channel: Int, senderIp: ByteArray, target: ByteArray,
                           tries: Int = 3, waitMs: Int = 800): ByteArray? {
        val me = radio.mac
        var mac: ByteArray? = null
        for (attempt in 1..tries) {
            sendData(radio, bssid, Ieee80211.BROADCAST, Net.ETH_ARP, Net.arpRequest(me, senderIp, target), channel)
            pump(radio, me, bssid, channel, null, waitMs) { pkt ->
                if (pkt.ethertype == Net.ETH_ARP && pkt.payload.size >= 28 && pkt.payload[7].toInt() == 2 &&
                    pkt.payload.copyOfRange(14, 18).contentEquals(target)) mac = pkt.payload.copyOfRange(8, 14)
                mac != null
            }
            if (mac != null) break
        }
        return mac
    }

    private fun windowsIcsFallback(radio: Rt3572, bssid: ByteArray, channel: Int): DhcpResult? {
        val gw = byteArrayOf(192.toByte(), 168.toByte(), 137.toByte(), 1)
        val me = radio.mac
        // Windows DHCP adresleri baştan dağıtır; çakışmasın diye 200-249 aralığından MAC'e göre seç
        var ip: ByteArray? = null
        for (k in 0 until 5) {
            val cand = byteArrayOf(192.toByte(), 168.toByte(), 137.toByte(), (200 + ((me[5].toInt() and 0xff) + k * 7) % 50).toByte())
            if (arpResolve(radio, bssid, channel, ByteArray(4), cand, tries = 2, waitMs = 400) == null) { ip = cand; break }
        }
        val myIp = ip ?: return null
        val gwMac = arpResolve(radio, bssid, channel, myIp, gw) ?: return null
        log(loc("  DHCP cevabı çözülemedi; Windows internet paylaşımı bulundu, sabit IP kullanılıyor: ${Net.ipToString(myIp)}",
            "  Could not read DHCP reply; found Windows internet sharing, using fixed IP: ${Net.ipToString(myIp)}"))
        return DhcpResult(myIp, byteArrayOf(-1, -1, -1, 0), gw, gwMac, listOf(gw))
    }

    fun dhcp(radio: Rt3572, bssid: ByteArray, channel: Int): DhcpResult {
        val me = radio.mac
        val zero = ByteArray(4)
        val bcastIp = byteArrayOf(-1, -1, -1, -1)
        val xid = SecureRandom().nextInt()
        fun send(da: ByteArray, ethertype: Int, payload: ByteArray) {
            val ok = try { sendData(radio, bssid, da, ethertype, payload, channel) }
                catch (e: Exception) { false }
            if (!ok) dhcpStats.txFail++
        }

        dhcpStats = DhcpStats()
        var offer: Net.DhcpInfo? = null
        // Bilgisayarların mobil etkin noktası gibi bazı DHCP sunucuları yavaş cevap verir: bekleme süresi artarak uzar.
        val waits = intArrayOf(1500, 2000, 2500, 3000, 4000, 4000)
        for (attempt in 1..waits.size) {
            send(Ieee80211.BROADCAST, Net.ETH_IPV4,
                Net.ipv4(zero, bcastIp, 17, Net.udp(68, 67, Net.dhcpPacket(me, xid, 1, attempt % 2 == 0))))
            pump(radio, me, bssid, channel, null, waits[attempt - 1]) { pkt ->
                if (pkt.ethertype == Net.ETH_IPV4) {
                    val r = Net.parseDhcpReply(pkt.payload, xid)
                    if (r?.type == 2) offer = r
                    else if (r == null && pkt.payload.size > 28 && pkt.payload[9].toInt() == 17 &&
                        (pkt.payload[22].toInt() and 0xff) == 0 && (pkt.payload[23].toInt() and 0xff) == 68) dhcpStats.dhcpOther++
                }
                offer != null
            }
            if (offer != null) break
        }
        val o = offer ?: run {
            logDhcpStats()
            // Windows "mobil etkin nokta" DHCP cevabını bazen çözemediğimiz bir grup anahtarıyla yayınlıyor.
            // Windows İnternet Bağlantı Paylaşımı her zaman 192.168.137.1 kullanır: orada bir ağ geçidi
            // varsa sabit IP ile devam et.
            windowsIcsFallback(radio, bssid, channel)?.let { return it }
            throw JoinException(JoinException.Kind.NO_IP, loc("IP adresi alınamadı", "Could not get an IP address"))
        }
        var ack: Net.DhcpInfo? = null
        for (attempt in 1..3) {
            send(Ieee80211.BROADCAST, Net.ETH_IPV4,
                Net.ipv4(zero, bcastIp, 17, Net.udp(68, 67, Net.dhcpPacket(me, xid, 3, attempt > 1, o.yiaddr, o.serverId))))
            pump(radio, me, bssid, channel, null, 1500) { pkt ->
                if (pkt.ethertype == Net.ETH_IPV4) Net.parseDhcpReply(pkt.payload, xid)
                    ?.takeIf { it.type == 5 || it.type == 6 }?.let { ack = it }
                ack != null
            }
            if (ack != null) break
        }
        val a = ack ?: run {
            logDhcpStats()
            throw JoinException(JoinException.Kind.NO_IP, loc("IP adresi alınamadı", "Could not get an IP address"))
        }
        if (a.type == 6) throw JoinException(JoinException.Kind.NO_IP, loc("DHCP sunucusu isteği reddetti", "DHCP server rejected the request"))
        val gw = a.router ?: throw JoinException(JoinException.Kind.NO_IP, loc("Ağ geçidi bilgisi yok", "No gateway information"))
        log(loc("  IP ${Net.ipToString(a.yiaddr)}, ağ geçidi ${Net.ipToString(gw)}", "  IP ${Net.ipToString(a.yiaddr)}, gateway ${Net.ipToString(gw)}"))

        var gwMac: ByteArray? = null
        for (attempt in 1..3) {
            send(Ieee80211.BROADCAST, Net.ETH_ARP, Net.arpRequest(me, a.yiaddr, gw))
            pump(radio, me, bssid, channel, a.yiaddr, 1000) { pkt ->
                if (pkt.ethertype == Net.ETH_ARP && pkt.payload.size >= 28 && pkt.payload[7].toInt() == 2 &&
                    pkt.payload.copyOfRange(14, 18).contentEquals(gw)) gwMac = pkt.payload.copyOfRange(8, 14)
                gwMac != null
            }
            if (gwMac != null) break
        }
        val gm = gwMac ?: throw JoinException(JoinException.Kind.NO_IP, loc("Ağ geçidine ulaşılamadı", "Gateway unreachable"))
        return DhcpResult(a.yiaddr, a.mask ?: byteArrayOf(-1, -1, -1, 0), gw, gm, a.dns)
    }
}
