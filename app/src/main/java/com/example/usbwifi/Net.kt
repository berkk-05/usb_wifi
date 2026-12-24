package com.example.usbwifi

/** IPv4 / UDP / DHCP / ARP / ICMP paket yardımcıları ve 802.11 veri çerçevesi sarmalama. */
object Net {

    const val ETH_IPV4 = 0x0800
    const val ETH_ARP = 0x0806

    // ---------------- 802.11 veri çerçevesi ----------------

    /** ToDS veri çerçevesi (Protected bayrağı ile): addr1 = BSSID, addr2 = biz, addr3 = hedef MAC. */
    fun dataFrame(sa: ByteArray, bssid: ByteArray, da: ByteArray, ethertype: Int,
                  payload: ByteArray, channel: Int, protected: Boolean = true, qos: Boolean = false): ByteArray {
        // QoS verisi (subtype 8) 2 baytlık QoS denetimi ekler: TID 0 (best effort), normal ACK
        val h = ByteArray(if (qos) 26 else 24)
        h[0] = if (qos) 0x88.toByte() else 0x08
        h[1] = (0x01 or if (protected) 0x40 else 0).toByte()   // ToDS (+ Protected)
        val d = if (channel <= 14) 314 else 44
        h[2] = d.toByte(); h[3] = (d ushr 8).toByte()
        System.arraycopy(bssid, 0, h, 4, 6)
        System.arraycopy(sa, 0, h, 10, 6)
        System.arraycopy(da, 0, h, 16, 6)
        val llc = byteArrayOf(0xaa.toByte(), 0xaa.toByte(), 0x03, 0, 0, 0,
            (ethertype ushr 8).toByte(), ethertype.toByte())
        return h + llc + payload
    }

    class EthPacket(val src: ByteArray, val dst: ByteArray, val ethertype: Int, val payload: ByteArray)

    /** FromDS veri çerçevesinden (şifresi çözülmüş) Ethernet benzeri paketi çıkarır. */
    fun parseDataFrame(d: ByteArray): EthPacket? = parseDataFrames(d).firstOrNull()

    /**
     * FromDS veri çerçevesinden paketleri çıkarır. Bazı erişim noktaları (özellikle bilgisayarların
     * "mobil etkin nokta"sı) 802.11n'de çerçeveye HT Control alanı ekler ya da birden fazla paketi
     * tek çerçevede (A-MSDU) gönderir; ikisi de desteklenir.
     */
    fun parseDataFrames(d: ByteArray): List<EthPacket> {
        if (d.size < 24 + 8 || Ieee80211.frameType(d) != 2) return emptyList()
        val fc1 = d[1].toInt() and 0xff
        if ((fc1 and 0x03) != 0x02) return emptyList()           // yalnızca FromDS
        val subtype = Ieee80211.frameSubtype(d)
        if ((subtype and 0x4) != 0) return emptyList()            // null-data vb.
        val qos = (subtype and 0x8) != 0
        var hdr = if (qos) 26 else 24
        if (qos && (fc1 and 0x80) != 0) hdr += 4                 // +HTC: 4 baytlık HT Control alanı
        val amsdu = qos && (d[24].toInt() and 0x80) != 0          // QoS Control bit 7: A-MSDU
        if (!amsdu) {
            if (d.size < hdr + 8) return emptyList()
            if ((d[hdr].toInt() and 0xff) != 0xaa || (d[hdr + 1].toInt() and 0xff) != 0xaa) return emptyList()
            val type = ((d[hdr + 6].toInt() and 0xff) shl 8) or (d[hdr + 7].toInt() and 0xff)
            return listOf(EthPacket(d.copyOfRange(16, 22), d.copyOfRange(4, 10), type, d.copyOfRange(hdr + 8, d.size)))
        }
        // A-MSDU alt çerçeveleri: DA(6) SA(6) uzunluk(2) + LLC/SNAP + veri, 4 bayta hizalı
        val out = ArrayList<EthPacket>(2)
        var p = hdr
        while (p + 14 + 8 <= d.size) {
            val len = ((d[p + 12].toInt() and 0xff) shl 8) or (d[p + 13].toInt() and 0xff)
            val body = p + 14
            if (len < 8 || body + len > d.size) break
            if ((d[body].toInt() and 0xff) == 0xaa && (d[body + 1].toInt() and 0xff) == 0xaa) {
                val type = ((d[body + 6].toInt() and 0xff) shl 8) or (d[body + 7].toInt() and 0xff)
                out += EthPacket(d.copyOfRange(p + 6, p + 12), d.copyOfRange(p, p + 6), type, d.copyOfRange(body + 8, body + len))
            }
            p += (14 + len + 3) and 3.inv()
        }
        return out
    }

    // ---------------- IPv4 / UDP / ICMP ----------------

    fun checksum(b: ByteArray, off: Int, len: Int, initial: Long = 0): Int {
        var sum = initial
        var i = off
        while (i + 1 < off + len) {
            sum += ((b[i].toInt() and 0xff) shl 8) or (b[i + 1].toInt() and 0xff)
            i += 2
        }
        if (i < off + len) sum += (b[i].toInt() and 0xff) shl 8
        while ((sum ushr 16) != 0L) sum = (sum and 0xffff) + (sum ushr 16)
        return (sum.inv() and 0xffff).toInt()
    }

    private var ipId = 1

    fun ipv4(src: ByteArray, dst: ByteArray, proto: Int, payload: ByteArray, ttl: Int = 64): ByteArray {
        val p = ByteArray(20 + payload.size)
        p[0] = 0x45
        val total = p.size
        p[2] = (total ushr 8).toByte(); p[3] = total.toByte()
        val id = ipId++
        p[4] = (id ushr 8).toByte(); p[5] = id.toByte()
        p[8] = ttl.toByte(); p[9] = proto.toByte()
        System.arraycopy(src, 0, p, 12, 4)
        System.arraycopy(dst, 0, p, 16, 4)
        val cs = checksum(p, 0, 20)
        p[10] = (cs ushr 8).toByte(); p[11] = cs.toByte()
        System.arraycopy(payload, 0, p, 20, payload.size)
        // UDP sağlama toplamı: IPv4'te isteğe bağlı ama bazı sunucular (örn. Windows "mobil etkin nokta"
        // DHCP'si) sağlama toplamı 0 olan paketleri yok sayabiliyor; o yüzden her zaman hesaplanır.
        if (proto == 17 && payload.size >= 8 && payload[6].toInt() == 0 && payload[7].toInt() == 0) {
            val ulen = payload.size.toLong()
            var pseudo = 17L + ulen
            for (i in 0 until 4 step 2) {
                pseudo += ((src[i].toInt() and 0xff) shl 8) or (src[i + 1].toInt() and 0xff)
                pseudo += ((dst[i].toInt() and 0xff) shl 8) or (dst[i + 1].toInt() and 0xff)
            }
            var cs = checksum(p, 20, payload.size, pseudo)
            if (cs == 0) cs = 0xffff
            p[26] = (cs ushr 8).toByte(); p[27] = cs.toByte()
        }
        return p
    }

    fun udp(srcPort: Int, dstPort: Int, data: ByteArray): ByteArray {
        val u = ByteArray(8 + data.size)
        u[0] = (srcPort ushr 8).toByte(); u[1] = srcPort.toByte()
        u[2] = (dstPort ushr 8).toByte(); u[3] = dstPort.toByte()
        u[4] = (u.size ushr 8).toByte(); u[5] = u.size.toByte()
        System.arraycopy(data, 0, u, 8, data.size)   // UDP sağlama toplamı 0 (IPv4'te isteğe bağlı)
        return u
    }

    fun icmpEcho(id: Int, seq: Int, data: ByteArray): ByteArray {
        val p = ByteArray(8 + data.size)
        p[0] = 8
        p[4] = (id ushr 8).toByte(); p[5] = id.toByte()
        p[6] = (seq ushr 8).toByte(); p[7] = seq.toByte()
        System.arraycopy(data, 0, p, 8, data.size)
        val cs = checksum(p, 0, p.size)
        p[2] = (cs ushr 8).toByte(); p[3] = cs.toByte()
        return p
    }

    fun ipToString(b: ByteArray, off: Int = 0) = (off until off + 4).joinToString(".") { (b[it].toInt() and 0xff).toString() }

    // ---------------- ARP ----------------

    fun arpRequest(myMac: ByteArray, myIp: ByteArray, targetIp: ByteArray): ByteArray =
        byteArrayOf(0, 1, 8, 0, 6, 4, 0, 1) + myMac + myIp + ByteArray(6) + targetIp

    fun arpReply(myMac: ByteArray, myIp: ByteArray, toMac: ByteArray, toIp: ByteArray): ByteArray =
        byteArrayOf(0, 1, 8, 0, 6, 4, 0, 2) + myMac + myIp + toMac + toIp

    // ---------------- DHCP ----------------

    class DhcpInfo(val type: Int, val yiaddr: ByteArray, val serverId: ByteArray?, val mask: ByteArray?,
                   val router: ByteArray?, val dns: List<ByteArray>, val lease: Long)

    fun dhcpPacket(mac: ByteArray, xid: Int, msgType: Int, broadcast: Boolean,
                   requestedIp: ByteArray? = null, serverId: ByteArray? = null): ByteArray {
        val p = ByteArray(240)
        p[0] = 1; p[1] = 1; p[2] = 6
        p[4] = (xid ushr 24).toByte(); p[5] = (xid ushr 16).toByte(); p[6] = (xid ushr 8).toByte(); p[7] = xid.toByte()
        if (broadcast) p[10] = 0x80.toByte()
        System.arraycopy(mac, 0, p, 28, 6)
        p[236] = 99; p[237] = 130.toByte(); p[238] = 83; p[239] = 99     // magic cookie
        var opts = byteArrayOf(53, 1, msgType.toByte())
        opts += byteArrayOf(61, 7, 1) + mac
        if (requestedIp != null) opts += byteArrayOf(50, 4) + requestedIp
        if (serverId != null) opts += byteArrayOf(54, 4) + serverId
        opts += byteArrayOf(55, 4, 1, 3, 6, 51)
        opts += "android-usbwifi".toByteArray().let { byteArrayOf(12, it.size.toByte()) + it }
        opts += byteArrayOf(0xff.toByte())
        var pkt = p + opts
        if (pkt.size < 300) pkt += ByteArray(300 - pkt.size)
        return pkt
    }

    /** Ethernet yükündeki IPv4/UDP/DHCP cevabını çözer (xid eşleşmeli). */
    fun parseDhcpReply(ip: ByteArray, xid: Int): DhcpInfo? {
        if (ip.size < 20 + 8 + 240 || (ip[0].toInt() and 0xf0) != 0x40 || ip[9].toInt() != 17) return null
        val ihl = (ip[0].toInt() and 0x0f) * 4
        val sport = ((ip[ihl].toInt() and 0xff) shl 8) or (ip[ihl + 1].toInt() and 0xff)
        val dport = ((ip[ihl + 2].toInt() and 0xff) shl 8) or (ip[ihl + 3].toInt() and 0xff)
        if (sport != 67 || dport != 68) return null
        val d = ip.copyOfRange(ihl + 8, ip.size)
        if (d.size < 240 || d[0].toInt() != 2) return null
        val rx = ((d[4].toInt() and 0xff) shl 24) or ((d[5].toInt() and 0xff) shl 16) or
                ((d[6].toInt() and 0xff) shl 8) or (d[7].toInt() and 0xff)
        if (rx != xid) return null
        var type = 0; var sid: ByteArray? = null; var mask: ByteArray? = null; var router: ByteArray? = null
        val dns = ArrayList<ByteArray>(); var lease = 0L
        var p = 240
        while (p < d.size) {
            val code = d[p].toInt() and 0xff
            if (code == 255) break
            if (code == 0) { p++; continue }
            if (p + 1 >= d.size) break
            val len = d[p + 1].toInt() and 0xff
            if (p + 2 + len > d.size) break
            val v = d.copyOfRange(p + 2, p + 2 + len)
            when (code) {
                53 -> type = v[0].toInt()
                54 -> sid = v.copyOf(4)
                1 -> mask = v.copyOf(4)
                3 -> router = v.copyOf(4)
                6 -> for (k in 0 until len / 4) dns.add(v.copyOfRange(k * 4, k * 4 + 4))
                51 -> lease = v.fold(0L) { acc, b -> (acc shl 8) or (b.toLong() and 0xff) }
            }
            p += 2 + len
        }
        return DhcpInfo(type, d.copyOfRange(16, 20), sid, mask, router, dns, lease)
    }
}
