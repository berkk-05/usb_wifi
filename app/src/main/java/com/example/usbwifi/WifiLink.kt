package com.example.usbwifi

import android.os.ParcelFileDescriptor
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap

/**
 * Kurulmuş Wi-Fi oturumu ile VPN (tun) arayüzü arasındaki köprü.
 * Adaptörün (USB bağlantısının) sahibi WifiService'tir; burası yalnızca paket taşır.
 *
 *  - VPN katmanı (bridging): tun açık olduğu sürece çalışır.
 *  - Bağlantı katmanı (linkUp): Wi-Fi oturumu. Koparsa onLinkLost ile servise haber verilir.
 */
object WifiLink {

    /** Tek bir Wi-Fi oturumu (ilişkilendirme + anahtarlar + IP). */
    class Session(
        val radio: Rt3572,
        val me: ByteArray,
        val bssid: ByteArray,
        /** null: şifresiz (açık) ağ */
        val ptk: Wpa2.Ptk?,
        val ssid: String,
        val channel: Int,
        val ip: ByteArray,
        val mask: ByteArray,
        val gateway: ByteArray,
        val gatewayMac: ByteArray,
        val dns: List<ByteArray>,
        val ht: Boolean = false,
        val sgi: Boolean = false,
        val streams: Int = 1
    ) {
        val open get() = ptk == null
        fun prefixLength(): Int = mask.fold(0) { acc, b -> acc + Integer.bitCount(b.toInt() and 0xff) }
    }

    @Volatile var session: Session? = null
        private set
    @Volatile var linkUp = false
        private set
    @Volatile var bridging = false
        private set
    /** VPN'in kurulduğu IP (yeniden bağlanınca IP değişirse VPN yeniden kurulmalı). */
    @Volatile var vpnIp: ByteArray? = null
        private set

    /** Bağlantı koptuğunda çağrılır (sebep, USB kopması mı). */
    var onLinkLost: ((String, Boolean) -> Unit)? = null
    /** Bağlıyken alınan beacon / probe response çerçeveleri (arka plan tarama için). */
    var beaconSink: ((Rt3572.RxFrame, Int) -> Unit)? = null
    /** Arka plan tarama sırasında ev kanalının dışındayız: giden paketler bekletilmez, bırakılır. */
    @Volatile var offChannel = false
    @Volatile var scanChannel = 0

    // ---- İstatistikler ----
    @Volatile var txPackets = 0L
    @Volatile var rxPackets = 0L
    @Volatile var txBytes = 0L
    @Volatile var rxBytes = 0L
    @Volatile var txErrors = 0L
    @Volatile var reconnects = 0
    @Volatile var lastRssi = -128
    /** Donanım yerine yazılımla şifresi çözülen çerçeve sayısı (teşhis için) */
    @Volatile var swDecrypted = 0L

    private fun log(s: String) = WifiState.log(s)

    // ---- Hız kontrolü (802.11n) ----
    private val HT_RATES = doubleArrayOf(6.5, 13.0, 19.5, 26.0, 39.0, 52.0, 58.5, 65.0,
        13.0, 26.0, 39.0, 52.0, 78.0, 104.0, 117.0, 130.0)
    private var ladder = intArrayOf(0, 1, 2, 3, 4, 5, 6, 7)
    @Volatile private var rateIdx = 0
    private var upStreak = 0
    @Volatile var rxRateDesc = "-"

    fun txRateMbps(): Int {
        val s = session ?: return 0
        if (!s.ht) return 54
        return (HT_RATES[ladder[rateIdx]] * if (s.sgi) 10.0 / 9.0 else 1.0).toInt()
    }

    fun txRateDesc(): String {
        val s = session ?: return "-"
        if (!s.ht) return "54 Mbps"
        return "${txRateMbps()} Mbps (MCS${ladder[rateIdx]})"
    }

    fun resetStats() {
        txPackets = 0; rxPackets = 0; txBytes = 0; rxBytes = 0; txErrors = 0; reconnects = 0
    }

    /** Block Ack kabul edilsin mi (ayar). */
    @Volatile var allowBlockAck = true

    /**
     * A-MPDU sıralama tamponu (mac80211'deki gibi): Block Ack oturumu olan TID'lerde
     * çerçeveleri sıra numarasına göre dizer. Eksik çerçeve 100 ms içinde gelmezse atlanır.
     * Bu olmadan yeniden gönderilen çerçeveler sırasız gelir, TCP bunu kayıp sanıp yavaşlar.
     */
    private class Reorder(var head: Int) {
        val slots = arrayOfNulls<ByteArray>(64)
        var count = 0
        var oldest = 0L

        fun add(sn: Int, f: ByteArray, out: MutableList<ByteArray>) {
            var diff = (sn - head) and 0xfff
            if (diff >= 2048) return                       // eski / tekrar: at
            if (diff >= 64) {                              // pencerenin ötesi: pencereyi kaydır
                val newHead = (sn - 63) and 0xfff
                while (head != newHead) pop(out)
                diff = (sn - head) and 0xfff
            }
            val i = sn and 63
            if (slots[i] == null) {
                slots[i] = f
                if (count++ == 0) oldest = System.currentTimeMillis()
            }
            release(out)
        }

        private fun pop(out: MutableList<ByteArray>) {
            val i = head and 63
            slots[i]?.let { out += it; slots[i] = null; count-- }
            head = (head + 1) and 0xfff
        }

        private fun release(out: MutableList<ByteArray>) {
            var moved = false
            while (slots[head and 63] != null) { pop(out); moved = true }
            if (moved) oldest = if (count > 0) System.currentTimeMillis() else 0L
        }

        fun timeout(out: MutableList<ByteArray>) {
            if (count == 0 || System.currentTimeMillis() - oldest < 100) return
            while (slots[head and 63] == null) head = (head + 1) and 0xfff   // boşluğu atla
            release(out)
        }
    }
    private val reorder = arrayOfNulls<Reorder>(16)

    private val arp = ConcurrentHashMap<String, ByteArray>()
    private var tun: ParcelFileDescriptor? = null
    private var tunOut: FileOutputStream? = null
    @Volatile private var generation = 0
    @Volatile private var lastTx = System.currentTimeMillis()
    @Volatile private var consecutiveTxErrors = 0

    private fun key(ip: ByteArray, off: Int = 0) = Net.ipToString(ip, off)

    // ---------------- Oturum yönetimi ----------------

    /** Yeni (veya yeniden kurulmuş) Wi-Fi oturumunu bağlar. */
    @Synchronized
    fun attach(s: Session) {
        session = s
        arp.clear()
        arp[key(s.gateway)] = s.gatewayMac
        consecutiveTxErrors = 0
        ladder = if (s.streams >= 2) intArrayOf(0, 1, 2, 3, 4, 11, 12, 13, 14, 15) else intArrayOf(0, 1, 2, 3, 4, 5, 6, 7)
        rateIdx = ladder.size - 2          // en yüksek hızın bir altından başla
        upStreak = 0
        offChannel = false
        for (i in reorder.indices) reorder[i] = null
        linkUp = true
        // Köprü iş parçacıkları VPN olmasa da çalışır (sağlık kontrolü, anahtar yenileme, deauth algılama)
        startLinkThreads(s, ++generation)
    }

    /** VPN tun hazır olduğunda çağrılır. */
    @Synchronized
    fun startBridge(tunFd: ParcelFileDescriptor) {
        val s = session ?: return
        try { tun?.close() } catch (_: Exception) {}
        tun = tunFd
        tunOut = FileOutputStream(tunFd.fileDescriptor)
        bridging = true
        vpnIp = s.ip
        Thread({ tunToRadio(FileInputStream(tunFd.fileDescriptor), tunFd) }, "tun->wifi").start()
        log(loc("🔌 VPN köprüsü başladı", "🔌 VPN bridge started"))
    }

    private fun startLinkThreads(s: Session, gen: Int) {
        Thread({ radioToTun(s, gen) }, "wifi->tun").start()
        Thread({ housekeeping(s, gen) }, "wifi-bakim").start()
    }

    /** Oturum koptu (köprü iş parçacıkları durur, VPN açık kalır). Servise haber verilir. */
    fun linkLost(reason: String, usbDetached: Boolean = false) {
        val s: Session
        synchronized(this) {
            if (!linkUp) return
            linkUp = false
            generation++
            s = session ?: return
        }
        log(loc("⚠️ Bağlantı koptu: $reason", "⚠️ Connection lost: $reason"))
        if (!usbDetached) {
            try { s.radio.transmit(Ieee80211.deauth(s.me, s.bssid), ack = true, pid = 0) } catch (_: Exception) {}
        }
        onLinkLost?.invoke(reason, usbDetached)
    }

    /** Oturumu kullanıcı isteğiyle bitirir (deauth gönderir); VPN'e dokunmaz. */
    @Synchronized
    fun endSession() {
        val s = session
        if (linkUp && s != null) {
            linkUp = false
            generation++
            try { s.radio.transmit(Ieee80211.deauth(s.me, s.bssid), ack = true, pid = 0) } catch (_: Exception) {}
        }
        session = null
    }

    /** VPN tun'unu kapatır (telefon mobil veriye döner). */
    @Synchronized
    fun closeTun() {
        bridging = false
        try { tun?.close() } catch (_: Exception) {}
        tun = null
        tunOut = null
        vpnIp = null
        // Oturum iş parçacıkları (sağlık kontrolü, deauth algılama) çalışmaya devam eder;
        // tun yokken gelen paketler bırakılır.
    }

    // ---------------- Gönderme: tun → Wi-Fi ----------------

    private fun sendEth(s: Session, da: ByteArray, ethertype: Int, payload: ByteArray): Boolean {
        val frame = Net.dataFrame(s.me, s.bssid, da, ethertype, payload, s.channel,
            protected = !s.open, qos = s.ht)
        val wcid = if (s.open) -1 else s.radio.apWcid
        val ok = if (s.ht) {
            s.radio.transmit(frame, ack = true, pid = 0, encryptWcid = wcid,
                htMcs = ladder[rateIdx].let { if (s.radio.lowPower && it > 7) it - 8 else it }, shortGi = s.sgi)
        } else {
            s.radio.transmit(frame, ack = true, pid = 0, encryptWcid = wcid, fastRate = true)
        }
        lastTx = System.currentTimeMillis()
        if (ok) consecutiveTxErrors = 0 else { txErrors++; consecutiveTxErrors++ }
        return ok
    }

    private fun sameSubnet(s: Session, dst: ByteArray, off: Int): Boolean {
        for (i in 0 until 4)
            if ((dst[off + i].toInt() and s.mask[i].toInt()) != (s.ip[i].toInt() and s.mask[i].toInt())) return false
        return true
    }

    private fun tunToRadio(input: FileInputStream, myTun: ParcelFileDescriptor) {
        val buf = ByteArray(2048)
        val bcast = Ieee80211.BROADCAST
        while (bridging && tun === myTun) {
            val n = try { input.read(buf) } catch (e: Exception) { break }
            if (n <= 0) { if (n < 0) break else continue }
            val s = session
            if (!linkUp || s == null || offChannel) continue                  // kopuk / kanal dışı: bırak
            if ((buf[0].toInt() and 0xf0) != 0x40 || n < 20) continue         // yalnızca IPv4
            val pkt = buf.copyOf(n)
            val dstMac: ByteArray? = when {
                pkt[16] == 0xff.toByte() && pkt[17] == 0xff.toByte() && pkt[18] == 0xff.toByte() && pkt[19] == 0xff.toByte() -> bcast
                (pkt[16].toInt() and 0xf0) == 0xe0 -> byteArrayOf(0x01, 0x00, 0x5e,
                    (pkt[17].toInt() and 0x7f).toByte(), pkt[18], pkt[19])
                sameSubnet(s, pkt, 16) -> arp[key(pkt, 16)] ?: run {
                    sendEth(s, bcast, Net.ETH_ARP, Net.arpRequest(s.me, s.ip, pkt.copyOfRange(16, 20)))
                    null
                }
                else -> s.gatewayMac
            }
            if (dstMac == null) continue
            if (sendEth(s, dstMac, Net.ETH_IPV4, pkt)) { txPackets++; txBytes += n }
            if (consecutiveTxErrors >= 30) linkLost(loc("adaptör paket göndermiyor", "adapter is not sending packets"))
        }
    }

    // ---------------- Alma: Wi-Fi → tun ----------------

    private fun radioToTun(s: Session, gen: Int) {
        val ready = ArrayList<ByteArray>()
        while (linkUp && generation == gen) {
            // Sıralama tamponunda bekleyen varsa kısa bekle ki zaman aşımı zamanında işlensin
            val waiting = reorder.any { it != null && it.count > 0 }
            val frames = try { s.radio.receive(if (waiting) 20 else 100) } catch (e: Exception) { emptyList() }
            for (f in frames) {
                var d = f.data
                if (d.size < 24) continue
                if (Ieee80211.frameType(d) == 0) { handleMgmt(s, f); if (!linkUp) return; continue }
                if (Ieee80211.frameType(d) != 2) continue
                // Donanımın çözemediği korumalı çerçeve (örn. grup anahtarıyla şifreli yayın): yazılımla çöz
                if ((d[1].toInt() and 0x40) != 0 && !f.decrypted) {
                    val sw = Ccmp.tryDecrypt(d)
                    Ccmp.remapped?.let { (id, k) ->
                        Ccmp.remapped = null
                        try { s.radio.installGroupKey(id, k) } catch (_: Exception) {}
                        log(loc("🔑 Grup anahtarı no $id olarak da yüklendi", "🔑 Group key also installed as index $id"))
                    }
                    d = sw ?: continue
                    swDecrypted++
                }
                rxRateDesc = when (f.phyMode) {
                    2, 3 -> "MCS${f.mcs}" + if (f.shortGi) " SGI" else ""
                    1 -> "OFDM"
                    else -> "CCK"
                }
                val subtype = Ieee80211.frameSubtype(d)
                val unicast = (d[4].toInt() and 1) == 0
                if ((subtype and 0x8) != 0 && unicast && d.size >= 26) {
                    val tid = d[24].toInt() and 0xf
                    val r = reorder[tid]
                    if (r != null) {
                        val sn = (((d[22].toInt() and 0xff) or ((d[23].toInt() and 0xff) shl 8)) ushr 4) and 0xfff
                        ready.clear()
                        r.add(sn, d, ready)
                        for (x in ready) deliverData(s, x)
                        continue
                    }
                }
                deliverData(s, d)
            }
            // Zaman aşımına uğrayan boşlukları atla
            for (r in reorder) if (r != null && r.count > 0) {
                ready.clear(); r.timeout(ready); for (x in ready) deliverData(s, x)
            }
        }
    }

    private fun handleMgmt(s: Session, f: Rt3572.RxFrame) {
        val d = f.data
        val st = Ieee80211.frameSubtype(d)
        if (st == 8 || st == 5) {
            beaconSink?.invoke(f, if (offChannel) scanChannel else s.channel)
            if (st == 8 && Ieee80211.addr3(d).contentEquals(s.bssid)) lastRssi = f.rssi
            return
        }
        if (!Ieee80211.addr1(d).contentEquals(s.me) || !Ieee80211.addr2(d).contentEquals(s.bssid)) return
        if (st == 12 || st == 10) {
            val reason = (d[24].toInt() and 0xff) or ((d[25].toInt() and 0xff) shl 8)
            linkLost(loc("router bağlantıyı kesti (sebep=$reason)", "router disconnected (reason=$reason)"))
            return
        }
        if (st == 13 && d.size >= 24 + 9 && d[24].toInt() == 3) {
            when (d[25].toInt()) {
                0 -> {  // ADDBA isteği
                    val req = d.copyOfRange(24, d.size)
                    val param = (req[3].toInt() and 0xff) or ((req[4].toInt() and 0xff) shl 8)
                    val tid = (param ushr 2) and 0xf
                    val ssn = if (req.size >= 9) (((req[7].toInt() and 0xff) or ((req[8].toInt() and 0xff) shl 8)) ushr 4) and 0xfff else 0
                    val accept = allowBlockAck
                    s.radio.transmit(Ieee80211.addbaResponse(s.me, s.bssid, req, s.channel, accept), ack = true, pid = 0)
                    if (accept) reorder[tid] = Reorder(ssn)
                    log(if (accept) loc("📦 Block Ack kabul edildi (TID $tid)", "📦 Block Ack accepted (TID $tid)") else loc("Block Ack reddedildi (ayar kapalı)", "Block Ack declined (setting off)"))
                }
                2 -> {  // DELBA: oturum bitti
                    val param = (d[26].toInt() and 0xff) or ((d[27].toInt() and 0xff) shl 8)
                    reorder[(param ushr 12) and 0xf] = null
                }
            }
        }
    }

    private fun deliverData(s: Session, d: ByteArray) {
        val eapol = Wpa2.extractEapol(d, s.me)
        if (eapol != null) { handleEapol(s, eapol); return }
        for (pkt in Net.parseDataFrames(d)) {
            if (pkt.src.contentEquals(s.me)) continue
            when (pkt.ethertype) {
                Net.ETH_ARP -> handleArp(s, pkt)
                Net.ETH_IPV4 -> {
                    val out = tunOut ?: return
                    try { out.write(pkt.payload) } catch (_: Exception) { return }
                    rxPackets++; rxBytes += pkt.payload.size
                }
            }
        }
    }

    private fun handleArp(s: Session, pkt: Net.EthPacket) {
        val p = pkt.payload
        if (p.size < 28) return
        val senderMac = p.copyOfRange(8, 14)
        val senderIp = p.copyOfRange(14, 18)
        arp[key(senderIp)] = senderMac
        if (p[7].toInt() == 1 && p.copyOfRange(24, 28).contentEquals(s.ip)) {
            sendEth(s, senderMac, Net.ETH_ARP, Net.arpReply(s.me, s.ip, senderMac, senderIp))
        }
    }

    /** Grup anahtarı el sıkışması (router periyodik olarak GTK yeniler). */
    private fun handleEapol(s: Session, eapol: ByteArray) {
        val ptk = s.ptk ?: return
        val k = Wpa2.KeyFrame.parse(eapol) ?: return
        if (k.isPairwise || !k.hasAck || !k.hasMic) return
        if (!k.verifyMic(ptk.kck)) { log(loc("⚠️ Grup anahtarı mesajının MIC'i hatalı", "⚠️ Bad MIC on group key message")); return }
        val kd = Wpa2.aesUnwrap(ptk.kek, k.keyData) ?: return
        val (id, gtk) = Wpa2.extractGtk(kd) ?: return
        Ccmp.gtk[id] = gtk
        try { s.radio.installGroupKey(id, gtk) } catch (e: Exception) { log(loc("GTK yüklenemedi: ${e.message}", "Could not install GTK: ${e.message}")); return }
        val reply = Wpa2.buildKeyFrame(k.version, 0x0302, k.replayCounter, ByteArray(32), ByteArray(0), ptk.kck)
        s.radio.transmit(Wpa2.eapolDataFrame(s.me, s.bssid, reply, s.channel).also { it[1] = 0x41 },
            ack = true, pid = 0, encryptWcid = s.radio.apWcid)
        log(loc("🔑 Grup anahtarı yenilendi (id=$id)", "🔑 Group key renewed (id=$id)"))
    }

    /** Null-data çerçevesi; pm=true → router'a "uyuyorum, paketleri beklet" der. */
    fun sendNull(pm: Boolean) {
        val s = session ?: return
        val h = ByteArray(24)
        h[0] = 0x48; h[1] = (0x01 or if (pm) 0x10 else 0).toByte()
        System.arraycopy(s.bssid, 0, h, 4, 6); System.arraycopy(s.me, 0, h, 10, 6); System.arraycopy(s.bssid, 0, h, 16, 6)
        try { s.radio.transmit(h, ack = true, pid = 0) } catch (_: Exception) {}
        lastTx = System.currentTimeMillis()
    }

    /**
     * 802.11n SM Power Save eylem çerçevesi: router'a tek akış (MCS 0-7) kullanmasını söyler.
     * Tasarruf modunda tek alıcı zinciri açık olduğundan gerekir.
     */
    fun sendSmPowerSave(enabled: Boolean) {
        val s = session ?: return
        if (!s.ht) return
        val f = ByteArray(24 + 3)
        f[0] = 0xd0.toByte()                       // yönetim / action
        System.arraycopy(s.bssid, 0, f, 4, 6); System.arraycopy(s.me, 0, f, 10, 6); System.arraycopy(s.bssid, 0, f, 16, 6)
        f[24] = 7                                  // kategori: HT
        f[25] = 1                                  // SM Power Save
        f[26] = if (enabled) 0x01 else 0x00        // bit0 etkin, bit1=0 → statik
        try { s.radio.transmit(f, ack = true, pid = 0) } catch (_: Exception) {}
    }

    // ---------------- Hız kontrolü ----------------

    private fun adaptRate(c: IntArray) {
        val success = c[0]; val retry = c[1]; val fail = c[2]
        val total = success + fail
        if (total < 10) return
        val retryRatio = retry.toDouble() / maxOf(success, 1)
        val failRatio = fail.toDouble() / total
        if ((failRatio > 0.10 || retryRatio > 1.0) && rateIdx > 0) {
            rateIdx--; upStreak = 0
        } else if (retryRatio < 0.3 && failRatio < 0.02) {
            if (++upStreak >= 3 && rateIdx < ladder.size - 1) { rateIdx++; upStreak = 0 }
        } else {
            upStreak = 0
        }
    }

    // ---------------- Bakım: sağlık kontrolü + canlı tutma ----------------

    private var arpTick = 0

    private fun housekeeping(s: Session, gen: Int) {
        var failures = 0
        while (linkUp && generation == gen) {
            try { Thread.sleep(1000) } catch (_: InterruptedException) { break }
            if (!linkUp || generation != gen) break
            if (offChannel) continue
            var counters: IntArray? = null
            val alive = try { s.radio.readTxStatus(); counters = s.radio.readTxCounters(); true } catch (e: Exception) { false }
            if (!alive) {
                if (++failures >= 3) { linkLost(loc("adaptör cevap vermiyor", "adapter not responding")); return }
                continue
            }
            failures = 0
            counters?.let { if (s.ht) adaptRate(it) }
            if (System.currentTimeMillis() - lastTx > 15000) sendNull(false)
            // Ağ geçidine düzenli ARP: geçit bizim MAC adresimizi tazeler. Bazı erişim noktalarının
            // (Windows mobil etkin nokta) yayınlarını çözemediğimiz için onların ARP sorularına cevap veremeyebiliriz.
            if (++arpTick >= 30) { arpTick = 0; sendEth(s, Ieee80211.BROADCAST, Net.ETH_ARP, Net.arpRequest(s.me, s.ip, s.gateway)) }
        }
    }
}
