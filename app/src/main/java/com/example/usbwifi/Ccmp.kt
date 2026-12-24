package com.example.usbwifi

import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/**
 * Yazılımla CCMP (AES-CCM) şifre çözme. Adaptör bir çerçeveyi donanımda çözemezse (örneğin bazı
 * erişim noktalarının grup anahtarıyla gönderdiği yayın paketleri) burada çözülür.
 * IEEE 802.11-2016 12.5.3.
 */
object Ccmp {
    /** Yazılım çözümü için anahtarlar: ikili anahtar (TK) ve anahtar no → grup anahtarı (GTK). */
    @Volatile var tk: ByteArray? = null
    val gtk = arrayOfNulls<ByteArray>(4)

    fun reset() { tk = null; for (i in gtk.indices) gtk[i] = null; remapped = null }

    /**
     * Bazı erişim noktaları (örn. Windows mobil etkin noktası) grup anahtarını bir numarayla verip
     * yayınları başka bir numarayla gönderiyor. Böyle bir çerçeve elimizdeki başka bir grup anahtarıyla
     * çözülürse, anahtar o numaraya da kopyalanır ve buraya yazılır; çağıran donanıma da yükler.
     */
    @Volatile var remapped: Pair<Int, ByteArray>? = null

    private fun dec(frame: ByteArray, key: ByteArray, hdr: Int): ByteArray? =
        decrypt(frame, key) ?: if (frame.size >= hdr + 20) decrypt(frame.copyOf(frame.size - 4), key) else null  // FCS ekliyse

    /** Korumalı çerçeveyi uygun anahtarla çözmeyi dener; başarılıysa çözülmüş çerçeveyi döndürür. */
    fun tryDecrypt(frame: ByteArray): ByteArray? {
        val hdr = headerLen(frame)
        if (frame.size < hdr + 8 + 8) return null
        val keyId = (frame[hdr + 3].toInt() ushr 6) and 3
        val multicast = (frame[4].toInt() and 1) != 0
        if (!multicast) return tk?.let { dec(frame, it, hdr) }
        gtk[keyId]?.let { k -> dec(frame, k, hdr)?.let { return it } }
        for (i in gtk.indices) {
            val k = gtk[i] ?: continue
            if (i == keyId) continue
            val out = dec(frame, k, hdr) ?: continue
            gtk[keyId] = k
            remapped = Pair(keyId, k)
            return out
        }
        return null
    }

    fun headerLen(f: ByteArray): Int {
        val fc0 = f[0].toInt() and 0xff; val fc1 = f[1].toInt() and 0xff
        var len = 24
        if ((fc1 and 0x03) == 0x03) len += 6
        val qos = ((fc0 ushr 2) and 3) == 2 && ((fc0 ushr 4) and 0x8) != 0
        if (qos) { len += 2; if ((fc1 and 0x80) != 0) len += 4 }
        return len
    }

    fun decrypt(f: ByteArray, key: ByteArray): ByteArray? {
        val hdr = headerLen(f)
        if (f.size < hdr + 16) return null
        val fc0 = f[0].toInt() and 0xff; val fc1 = f[1].toInt() and 0xff
        val qos = ((fc0 ushr 4) and 0x8) != 0
        val a4 = (fc1 and 0x03) == 0x03
        val ivOff = hdr
        val pn = byteArrayOf(f[ivOff + 7], f[ivOff + 6], f[ivOff + 5], f[ivOff + 4], f[ivOff + 1], f[ivOff])  // PN5..PN0
        val dataOff = hdr + 8
        val dataLen = f.size - dataOff - 8
        if (dataLen < 0) return null

        // AAD
        val aad = java.io.ByteArrayOutputStream()
        aad.write(if (qos) fc0 and 0x8f else fc0)                      // alt tür bitleri 4-6 maskeli (QoS)
        aad.write((fc1 and 0x47 and (if (qos) 0x7f else 0xff)) or 0x40) // retry/pwr/moredata sıfır, korumalı=1
        aad.write(f, 4, 18)                                             // A1 A2 A3
        aad.write(f[22].toInt() and 0x0f); aad.write(0)                 // SC: yalnızca parça numarası
        if (a4) aad.write(f, 24, 6)
        val tid: Int
        if (qos) {
            val qOff = if (a4) 30 else 24
            tid = f[qOff].toInt() and 0x0f
            aad.write(tid); aad.write(0)
        } else tid = 0
        val a = aad.toByteArray()

        val nonce = ByteArray(13)
        nonce[0] = tid.toByte()
        System.arraycopy(f, 10, nonce, 1, 6)                            // A2
        System.arraycopy(pn, 0, nonce, 7, 6)

        val aes = Cipher.getInstance("AES/ECB/NoPadding").apply { init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES")) }
        fun ctrBlock(i: Int): ByteArray {
            val b = ByteArray(16); b[0] = 0x01; System.arraycopy(nonce, 0, b, 1, 13)
            b[14] = (i ushr 8).toByte(); b[15] = i.toByte()
            return aes.doFinal(b)
        }
        // Şifre çöz (CTR, sayaç 1'den başlar)
        val plain = ByteArray(dataLen)
        var i = 0; var ctr = 1
        while (i < dataLen) {
            val s = ctrBlock(ctr++)
            for (j in 0 until minOf(16, dataLen - i)) plain[i + j] = (f[dataOff + i + j].toInt() xor s[j].toInt()).toByte()
            i += 16
        }
        // CBC-MAC
        val b0 = ByteArray(16); b0[0] = 0x59; System.arraycopy(nonce, 0, b0, 1, 13)
        b0[14] = (dataLen ushr 8).toByte(); b0[15] = dataLen.toByte()
        var x = aes.doFinal(b0)
        fun mac(block: ByteArray) { for (j in 0 until 16) x[j] = (x[j].toInt() xor block[j].toInt()).toByte(); x = aes.doFinal(x) }
        val aadBuf = ByteArray((2 + a.size + 15) / 16 * 16)          // uzunluk + AAD, 16'ya tamamlanmış
        aadBuf[0] = (a.size ushr 8).toByte(); aadBuf[1] = a.size.toByte(); System.arraycopy(a, 0, aadBuf, 2, a.size)
        var p = 0
        while (p < aadBuf.size) { mac(aadBuf.copyOfRange(p, p + 16)); p += 16 }
        p = 0
        while (p < dataLen) { val blk = ByteArray(16); System.arraycopy(plain, p, blk, 0, minOf(16, dataLen - p)); mac(blk); p += 16 }
        val s0 = ctrBlock(0)
        for (j in 0 until 8) {
            val rxMic = f[dataOff + dataLen + j].toInt() xor s0[j].toInt()
            if ((rxMic.toByte()) != x[j]) return null
        }
        // Çözülmüş çerçeve: başlık (korumalı biti temizlenmiş) + düz veri
        val out = ByteArray(hdr + dataLen)
        System.arraycopy(f, 0, out, 0, hdr)
        out[1] = (fc1 and 0x40.inv()).toByte()
        System.arraycopy(plain, 0, out, hdr, dataLen)
        return out
    }
}
