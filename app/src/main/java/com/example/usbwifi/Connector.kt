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
        val conn = um.openDevice(dev) ?: throw Exception("openDevice başarısız")
        val intf = dev.getInterface(0)
        try {
            if (!conn.claimInterface(intf, true)) throw Exception("claimInterface başarısız")
            val eps = (0 until intf.endpointCount).map { intf.getEndpoint(it) }
            val epIn = eps.first { it.direction == UsbConstants.USB_DIR_IN && it.type == UsbConstants.USB_ENDPOINT_XFER_BULK }
            // Linux: ilk bulk OUT endpoint'i AC_VO kuyruğuna (yönetim çerçeveleri) atanır
            val epOut = eps.first { it.direction == UsbConstants.USB_DIR_OUT && it.type == UsbConstants.USB_ENDPOINT_XFER_BULK }
            val hw = Rt2800Usb(conn) { log(it) }
            hw.waitCsrReady()
            val fw = ctx.assets.open("rt2870.bin").use { it.readBytes() }
            hw.checkFirmware(fw)?.let { throw Exception("Firmware geçersiz: $it") }
            hw.loadFirmware(fw)
            val ee = hw.readEeprom()
            val radio = Rt3572(hw, conn, epIn, epOut, ee) { log(it) }
            radio.enableRadio()
            WifiState.mac = radio.mac.joinToString(":") { "%02X".format(it.toInt() and 0xff) }
            log("✅ Adaptör hazır (MAC ${WifiState.mac})")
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

    class JoinResult(val ptk: Wpa2.Ptk, val ht: Boolean, val sgi: Boolean, val streams: Int)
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
            if (isCancelled()) throw JoinException(JoinException.Kind.CANCELLED, "İptal edildi")
            radio.transmit(frame, ack = true, pid = 0)
            val end = System.currentTimeMillis() + waitMs
            while (System.currentTimeMillis() < end) {
                for (f in radio.receive(30)) if (f.data.size >= 24 && match(f.data)) return f.data
            }
        }
        return null
    }

    /** Authentication + association + WPA2 4'lü el sıkışma + anahtarları donanıma yükleme. */
    fun join(radio: Rt3572, t: ScanResult, pmk: ByteArray): JoinResult {
        val me = radio.mac
        val bssid = t.bssid
        val rsn = t.rsn ?: throw JoinException(JoinException.Kind.REJECTED, "Desteklenmeyen güvenlik")
        log("— Bağlanılıyor: \"${t.ssid}\" kanal ${t.channel} (${Ieee80211.describeRsn(rsn)}) —")
        radio.setChannel(t.channel)
        radio.receive(5)

        // 1) Authentication (Open System)
        val auth = sendAndWait(radio, Ieee80211.authRequest(me, bssid, t.channel), 4, 300) {
            isMgmtFrom(it, 11, me, bssid)
        } ?: throw JoinException(JoinException.Kind.TIMEOUT, "Router cevap vermedi")
        val authStatus = le16(auth, 28)
        if (authStatus != 0) throw JoinException(JoinException.Kind.REJECTED, "Kimlik doğrulama reddedildi ($authStatus)")

        // 2) Association (router 802.11n + WMM destekliyorsa HT olarak)
        val wantHt = t.htCap != null && t.wmm && NetworkStore.flag(ctx, NetworkStore.OPT_HT)
        val assoc = sendAndWait(radio, Ieee80211.assocRequest(me, bssid, t.ssid, t.channel, rsn, wantHt, wantHt), 4, 300) {
            isMgmtFrom(it, 1, me, bssid)
        } ?: throw JoinException(JoinException.Kind.TIMEOUT, "İlişkilendirme cevabı gelmedi")
        val assocStatus = le16(assoc, 26)
        if (assocStatus != 0) throw JoinException(JoinException.Kind.REJECTED, "Router bağlantıyı reddetti ($assocStatus)")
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
        log("  İlişkilendirildi (AID=${le16(assoc, 28) and 0x3fff}, " +
            (if (htOn) "802.11n, $streams akış${if (sgi) ", SGI" else ""}" else "802.11g") + ")")
        radio.setBssid(bssid)
        radio.addStation(bssid, radio.apWcid)

        // 3) 4'lü el sıkışma
        val snonce = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val staRsn = Ieee80211.staRsnElement(rsn)
        var ptk: Wpa2.Ptk? = null
        var msg1: Wpa2.KeyFrame? = null
        var msg3: Wpa2.KeyFrame? = null
        val t0 = System.currentTimeMillis()
        while (msg3 == null && System.currentTimeMillis() - t0 < 6000) {
            if (isCancelled()) throw JoinException(JoinException.Kind.CANCELLED, "İptal edildi")
            for (f in radio.receive(50)) {
                val d = f.data
                if (isDeauthFor(d, me, bssid)) {
                    if (msg1 != null) throw JoinException(JoinException.Kind.WRONG_PASSWORD, "Şifre yanlış olabilir")
                    throw JoinException(JoinException.Kind.REJECTED, "Router bağlantıyı kesti (${le16(d, 24)})")
                }
                val k = Wpa2.extractEapol(d, me)?.let { Wpa2.KeyFrame.parse(it) } ?: continue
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
            if (msg1 != null) throw JoinException(JoinException.Kind.WRONG_PASSWORD, "Şifre yanlış")
            throw JoinException(JoinException.Kind.TIMEOUT, "Router el sıkışmayı başlatmadı")
        }
        val p = ptk!!
        if (!msg3.verifyMic(p.kck)) {
            radio.transmit(Ieee80211.deauth(me, bssid), ack = true, pid = 0)
            throw JoinException(JoinException.Kind.WRONG_PASSWORD, "Şifre yanlış")
        }
        var gtk: Pair<Int, ByteArray>? = null
        if (msg3.isEncrypted) Wpa2.aesUnwrap(p.kek, msg3.keyData)?.let { gtk = Wpa2.extractGtk(it) }

        val m4 = Wpa2.buildKeyFrame(msg3.version, 0x030a, msg3.replayCounter, ByteArray(32), ByteArray(0), p.kck)
        radio.transmit(Wpa2.eapolDataFrame(me, bssid, m4, t.channel), ack = true, pid = 0)
        radio.installPairwiseKey(p.tk)
        gtk?.let { (id, g) -> radio.installGroupKey(id, g) }
        log("  WPA2 el sıkışması tamam")

        // 3/4 tekrar gelirse 4/4'ü yeniden gönder; router atarsa hata
        val end = System.currentTimeMillis() + 500
        while (System.currentTimeMillis() < end) {
            for (f in radio.receive(50)) {
                val d = f.data
                if (isDeauthFor(d, me, bssid)) throw JoinException(JoinException.Kind.REJECTED, "Router bağlantıyı kesti")
                val k = Wpa2.extractEapol(d, me)?.let { Wpa2.KeyFrame.parse(it) }
                if (k != null && k.hasInstall && k.hasMic) {
                    val m4b = Wpa2.buildKeyFrame(k.version, 0x030a, k.replayCounter, ByteArray(32), ByteArray(0), p.kck)
                    radio.transmit(Wpa2.eapolDataFrame(me, bssid, m4b, t.channel), ack = true, pid = 0)
                }
            }
        }
        return JoinResult(p, htOn, sgi, streams)
    }

    // ---------------- DHCP + ARP ----------------

    private fun pump(radio: Rt3572, me: ByteArray, bssid: ByteArray, channel: Int, myIp: ByteArray?, ms: Int,
                     handler: (Net.EthPacket) -> Boolean): Boolean {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) {
            if (isCancelled()) throw JoinException(JoinException.Kind.CANCELLED, "İptal edildi")
            for (f in radio.receive(30)) {
                val d = f.data
                if (isDeauthFor(d, me, bssid)) throw JoinException(JoinException.Kind.REJECTED, "Router bağlantıyı kesti")
                if (d.size < 24 || Ieee80211.frameType(d) != 2) continue
                val pkt = Net.parseDataFrame(d) ?: continue
                if (pkt.ethertype == Net.ETH_ARP && myIp != null && pkt.payload.size >= 28 &&
                    pkt.payload[7].toInt() == 1 && pkt.payload.copyOfRange(24, 28).contentEquals(myIp)) {
                    val reply = Net.arpReply(me, myIp, pkt.payload.copyOfRange(8, 14), pkt.payload.copyOfRange(14, 18))
                    radio.transmit(Net.dataFrame(me, bssid, pkt.src, Net.ETH_ARP, reply, channel), true, 0, radio.apWcid)
                }
                if (handler(pkt)) return true
            }
        }
        return false
    }

    fun dhcp(radio: Rt3572, bssid: ByteArray, channel: Int): DhcpResult {
        val me = radio.mac
        val zero = ByteArray(4)
        val bcastIp = byteArrayOf(-1, -1, -1, -1)
        val xid = SecureRandom().nextInt()
        fun send(da: ByteArray, ethertype: Int, payload: ByteArray) =
            radio.transmit(Net.dataFrame(me, bssid, da, ethertype, payload, channel), true, 0, radio.apWcid)

        var offer: Net.DhcpInfo? = null
        for (attempt in 1..4) {
            send(Ieee80211.BROADCAST, Net.ETH_IPV4,
                Net.ipv4(zero, bcastIp, 17, Net.udp(68, 67, Net.dhcpPacket(me, xid, 1, attempt % 2 == 0))))
            pump(radio, me, bssid, channel, null, 1500) { pkt ->
                if (pkt.ethertype == Net.ETH_IPV4) Net.parseDhcpReply(pkt.payload, xid)?.takeIf { it.type == 2 }?.let { offer = it }
                offer != null
            }
            if (offer != null) break
        }
        val o = offer ?: throw JoinException(JoinException.Kind.NO_IP, "IP adresi alınamadı")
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
        val a = ack ?: throw JoinException(JoinException.Kind.NO_IP, "IP adresi alınamadı")
        if (a.type == 6) throw JoinException(JoinException.Kind.NO_IP, "DHCP sunucusu isteği reddetti")
        val gw = a.router ?: throw JoinException(JoinException.Kind.NO_IP, "Ağ geçidi bilgisi yok")
        log("  IP ${Net.ipToString(a.yiaddr)}, ağ geçidi ${Net.ipToString(gw)}")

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
        val gm = gwMac ?: throw JoinException(JoinException.Kind.NO_IP, "Ağ geçidine ulaşılamadı")
        return DhcpResult(a.yiaddr, a.mask ?: byteArrayOf(-1, -1, -1, 0), gw, gm, a.dns)
    }
}
