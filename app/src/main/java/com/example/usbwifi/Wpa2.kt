package com.example.usbwifi

import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * WPA2-PSK (CCMP) 4'lü el sıkışması — IEEE 802.11i.
 * Yalnızca standart Java kripto (HMAC-SHA1, AES) kullanır.
 */
object Wpa2 {

    // ---------------- Kriptografik yapı taşları ----------------

    fun hmacSha1(key: ByteArray, vararg data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA1")
        mac.init(SecretKeySpec(key, "HmacSHA1"))
        for (d in data) mac.update(d)
        return mac.doFinal()
    }

    /** PMK = PBKDF2-HMAC-SHA1(parola, SSID, 4096, 32) */
    fun pmk(passphrase: String, ssid: String): ByteArray {
        val pass = passphrase.toByteArray(Charsets.UTF_8)
        val salt = ssid.toByteArray(Charsets.UTF_8)
        val out = ByteArray(32)
        var pos = 0
        var block = 1
        while (pos < 32) {
            var u = hmacSha1(pass, salt, byteArrayOf(0, 0, 0, block.toByte()))
            val t = u.copyOf()
            for (i in 1 until 4096) {
                u = hmacSha1(pass, u)
                for (k in t.indices) t[k] = (t[k].toInt() xor u[k].toInt()).toByte()
            }
            val n = minOf(t.size, 32 - pos)
            System.arraycopy(t, 0, out, pos, n)
            pos += n
            block++
        }
        return out
    }

    /** IEEE 802.11 PRF (HMAC-SHA1 tabanlı), bits uzunluğunda çıktı. */
    fun prf(key: ByteArray, label: String, data: ByteArray, bits: Int): ByteArray {
        val len = bits / 8
        val out = ByteArray(len)
        var pos = 0
        var i = 0
        val l = label.toByteArray(Charsets.US_ASCII)
        while (pos < len) {
            val h = hmacSha1(key, l, byteArrayOf(0), data, byteArrayOf(i.toByte()))
            val n = minOf(h.size, len - pos)
            System.arraycopy(h, 0, out, pos, n)
            pos += n
            i++
        }
        return out
    }

    private fun cmp(a: ByteArray, b: ByteArray): Int {
        for (i in a.indices) {
            val d = (a[i].toInt() and 0xff) - (b[i].toInt() and 0xff)
            if (d != 0) return d
        }
        return 0
    }

    class Ptk(val kck: ByteArray, val kek: ByteArray, val tk: ByteArray)

    /** PTK = PRF-384(PMK, "Pairwise key expansion", min(AA,SPA)|max(AA,SPA)|min(AN,SN)|max(AN,SN)) */
    fun ptk(pmk: ByteArray, aa: ByteArray, spa: ByteArray, anonce: ByteArray, snonce: ByteArray): Ptk {
        val macs = if (cmp(aa, spa) < 0) aa + spa else spa + aa
        val nonces = if (cmp(anonce, snonce) < 0) anonce + snonce else snonce + anonce
        val p = prf(pmk, "Pairwise key expansion", macs + nonces, 384)
        return Ptk(p.copyOfRange(0, 16), p.copyOfRange(16, 32), p.copyOfRange(32, 48))
    }

    /** RFC 3394 AES Key Unwrap. Bütünlük kontrolü başarısızsa null döner. */
    fun aesUnwrap(kek: ByteArray, data: ByteArray): ByteArray? {
        if (data.size % 8 != 0 || data.size < 24) return null
        val n = data.size / 8 - 1
        val aes = Cipher.getInstance("AES/ECB/NoPadding")
        aes.init(Cipher.DECRYPT_MODE, SecretKeySpec(kek, "AES"))
        val a = data.copyOfRange(0, 8)
        val r = Array(n) { data.copyOfRange(8 + it * 8, 16 + it * 8) }
        for (j in 5 downTo 0) {
            for (i in n downTo 1) {
                val t = (n * j + i).toLong()
                for (k in 0 until 8) a[7 - k] = (a[7 - k].toInt() xor ((t ushr (8 * k)).toInt() and 0xff)).toByte()
                val b = aes.doFinal(a + r[i - 1])
                System.arraycopy(b, 0, a, 0, 8)
                r[i - 1] = b.copyOfRange(8, 16)
            }
        }
        if (!a.all { it == 0xa6.toByte() }) return null
        return r.fold(ByteArray(0)) { acc, b -> acc + b }
    }

    // ---------------- EAPOL-Key çerçeveleri ----------------

    /** EAPOL-Key çerçevesinin çözülmüş hali (EAPOL başlığı dahil ham veriden). */
    class KeyFrame(val raw: ByteArray) {
        val version get() = raw[0].toInt() and 0xff
        val keyInfo get() = ((raw[5].toInt() and 0xff) shl 8) or (raw[6].toInt() and 0xff)
        val replayCounter get() = raw.copyOfRange(9, 17)
        val nonce get() = raw.copyOfRange(17, 49)
        val mic get() = raw.copyOfRange(81, 97)
        val keyDataLen get() = ((raw[97].toInt() and 0xff) shl 8) or (raw[98].toInt() and 0xff)
        val keyData get() = raw.copyOfRange(99, minOf(raw.size, 99 + keyDataLen))

        val isPairwise get() = (keyInfo and 0x0008) != 0
        val hasInstall get() = (keyInfo and 0x0040) != 0
        val hasAck get() = (keyInfo and 0x0080) != 0
        val hasMic get() = (keyInfo and 0x0100) != 0
        val isEncrypted get() = (keyInfo and 0x1000) != 0

        /** MIC'i doğrular (MIC alanı sıfırlanarak HMAC-SHA1(KCK) hesaplanır). */
        fun verifyMic(kck: ByteArray): Boolean {
            val copy = raw.copyOf()
            for (i in 81 until 97) copy[i] = 0
            val eapolLen = 4 + (((raw[2].toInt() and 0xff) shl 8) or (raw[3].toInt() and 0xff))
            val calc = hmacSha1(kck, copy.copyOf(minOf(eapolLen, copy.size))).copyOf(16)
            return calc.contentEquals(mic)
        }

        companion object {
            fun parse(eapol: ByteArray): KeyFrame? =
                if (eapol.size >= 99 && eapol[1].toInt() == 3) KeyFrame(eapol) else null
        }
    }

    /** EAPOL-Key çerçevesi oluşturur ve (kck verilirse) MIC'ini hesaplar. */
    fun buildKeyFrame(version: Int, keyInfo: Int, replayCounter: ByteArray, nonce: ByteArray,
                      keyData: ByteArray, kck: ByteArray?): ByteArray {
        val bodyLen = 95 + keyData.size
        val f = ByteArray(4 + bodyLen)
        f[0] = version.toByte()
        f[1] = 3                                   // EAPOL-Key
        f[2] = (bodyLen ushr 8).toByte(); f[3] = bodyLen.toByte()
        f[4] = 2                                   // RSN anahtar tanımlayıcısı
        f[5] = (keyInfo ushr 8).toByte(); f[6] = keyInfo.toByte()
        // key length (7-8) = 0
        System.arraycopy(replayCounter, 0, f, 9, 8)
        System.arraycopy(nonce, 0, f, 17, 32)
        // IV (49-64), RSC (65-72), ID (73-80), MIC (81-96) = 0
        f[97] = (keyData.size ushr 8).toByte(); f[98] = keyData.size.toByte()
        System.arraycopy(keyData, 0, f, 99, keyData.size)
        if (kck != null) {
            val mic = hmacSha1(kck, f).copyOf(16)
            System.arraycopy(mic, 0, f, 81, 16)
        }
        return f
    }

    /** Mesaj 3'ün şifreli anahtar verisinden GTK'yı çıkarır: (keyId, gtk) */
    fun extractGtk(keyData: ByteArray): Pair<Int, ByteArray>? {
        var p = 0
        while (p + 2 <= keyData.size) {
            val id = keyData[p].toInt() and 0xff
            val len = keyData[p + 1].toInt() and 0xff
            if (id == 0xdd && len == 0) break   // dolgu
            if (p + 2 + len > keyData.size) break
            if (id == 0xdd && len >= 6 &&
                keyData[p + 2].toInt() == 0x00 && keyData[p + 3].toInt() == 0x0f &&
                (keyData[p + 4].toInt() and 0xff) == 0xac && keyData[p + 5].toInt() == 1) {
                val keyId = keyData[p + 6].toInt() and 0x03
                return Pair(keyId, keyData.copyOfRange(p + 8, p + 2 + len))
            }
            p += 2 + len
        }
        return null
    }

    // ---------------- 802.11 veri çerçevesi (şifresiz EAPOL için) ----------------

    private val LLC_EAPOL = byteArrayOf(0xaa.toByte(), 0xaa.toByte(), 0x03, 0, 0, 0, 0x88.toByte(), 0x8e.toByte())

    /** ToDS veri çerçevesi: addr1 = BSSID, addr2 = biz, addr3 = BSSID (hedef router'ın kendisi). */
    fun eapolDataFrame(sa: ByteArray, bssid: ByteArray, eapol: ByteArray, channel: Int): ByteArray {
        val h = ByteArray(24)
        h[0] = 0x08            // type = data, subtype = 0
        h[1] = 0x01            // ToDS
        val d = if (channel <= 14) 314 else 44
        h[2] = d.toByte(); h[3] = (d ushr 8).toByte()
        System.arraycopy(bssid, 0, h, 4, 6)
        System.arraycopy(sa, 0, h, 10, 6)
        System.arraycopy(bssid, 0, h, 16, 6)
        return h + LLC_EAPOL + eapol
    }

    /** Alınan çerçeve bize gelen bir EAPOL ise EAPOL kısmını döndürür. */
    fun extractEapol(d: ByteArray, me: ByteArray): ByteArray? {
        if (d.size < 24 + 8 + 4) return null
        if (Ieee80211.frameType(d) != 2 || !Ieee80211.addr1(d).contentEquals(me)) return null
        val hdr = if ((Ieee80211.frameSubtype(d) and 0x8) != 0) 26 else 24
        if (d.size < hdr + 8) return null
        if ((d[hdr + 6].toInt() and 0xff) != 0x88 || (d[hdr + 7].toInt() and 0xff) != 0x8e) return null
        return d.copyOfRange(hdr + 8, d.size)
    }
}
