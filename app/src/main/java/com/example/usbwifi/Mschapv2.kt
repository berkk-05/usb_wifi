package com.example.usbwifi

import java.security.MessageDigest

/**
 * MS-CHAPv2 (RFC 2759) ve ihtiyaç duyduğu MD4 / DES.
 * Android'in kripto sağlayıcıları MD4 ve tek DES'i garanti etmediği için burada saf Kotlin ile yazıldı.
 */
object Mschapv2 {

    // ---------------- MD4 (RFC 1320) ----------------

    fun md4(input: ByteArray): ByteArray {
        val ml = input.size.toLong() * 8
        val padLen = ((56 - (input.size + 1) % 64) + 64) % 64
        val msg = ByteArray(input.size + 1 + padLen + 8)
        System.arraycopy(input, 0, msg, 0, input.size)
        msg[input.size] = 0x80.toByte()
        for (i in 0 until 8) msg[msg.size - 8 + i] = (ml ushr (8 * i)).toByte()
        var a = 0x67452301; var b = 0xefcdab89.toInt(); var c = 0x98badcfe.toInt(); var d = 0x10325476
        val x = IntArray(16)
        fun f(x: Int, y: Int, z: Int) = (x and y) or (x.inv() and z)
        fun g(x: Int, y: Int, z: Int) = (x and y) or (x and z) or (y and z)
        fun h(x: Int, y: Int, z: Int) = x xor y xor z
        for (blk in 0 until msg.size / 64) {
            for (i in 0 until 16) {
                val o = blk * 64 + i * 4
                x[i] = (msg[o].toInt() and 0xff) or ((msg[o + 1].toInt() and 0xff) shl 8) or
                    ((msg[o + 2].toInt() and 0xff) shl 16) or ((msg[o + 3].toInt() and 0xff) shl 24)
            }
            val aa = a; val bb = b; val cc = c; val dd = d
            val r1 = intArrayOf(3, 7, 11, 19)
            for (i in 0 until 16) {
                val t = a + f(b, c, d) + x[i]
                a = d; d = c; c = b; b = Integer.rotateLeft(t, r1[i % 4])
            }
            val r2 = intArrayOf(3, 5, 9, 13); val o2 = intArrayOf(0, 4, 8, 12, 1, 5, 9, 13, 2, 6, 10, 14, 3, 7, 11, 15)
            for (i in 0 until 16) {
                val t = a + g(b, c, d) + x[o2[i]] + 0x5a827999
                a = d; d = c; c = b; b = Integer.rotateLeft(t, r2[i % 4])
            }
            val r3 = intArrayOf(3, 9, 11, 15); val o3 = intArrayOf(0, 8, 4, 12, 2, 10, 6, 14, 1, 9, 5, 13, 3, 11, 7, 15)
            for (i in 0 until 16) {
                val t = a + h(b, c, d) + x[o3[i]] + 0x6ed9eba1
                a = d; d = c; c = b; b = Integer.rotateLeft(t, r3[i % 4])
            }
            a += aa; b += bb; c += cc; d += dd
        }
        val out = ByteArray(16)
        for ((i, v) in intArrayOf(a, b, c, d).withIndex()) for (j in 0 until 4) out[i * 4 + j] = (v ushr (8 * j)).toByte()
        return out
    }

    // ---------------- DES (yalnızca şifreleme, ECB tek blok) ----------------

    private val IP = intArrayOf(58,50,42,34,26,18,10,2,60,52,44,36,28,20,12,4,62,54,46,38,30,22,14,6,64,56,48,40,32,24,16,8,
        57,49,41,33,25,17,9,1,59,51,43,35,27,19,11,3,61,53,45,37,29,21,13,5,63,55,47,39,31,23,15,7)
    private val FP = intArrayOf(40,8,48,16,56,24,64,32,39,7,47,15,55,23,63,31,38,6,46,14,54,22,62,30,37,5,45,13,53,21,61,29,
        36,4,44,12,52,20,60,28,35,3,43,11,51,19,59,27,34,2,42,10,50,18,58,26,33,1,41,9,49,17,57,25)
    private val E = intArrayOf(32,1,2,3,4,5,4,5,6,7,8,9,8,9,10,11,12,13,12,13,14,15,16,17,16,17,18,19,20,21,20,21,22,23,24,25,
        24,25,26,27,28,29,28,29,30,31,32,1)
    private val P = intArrayOf(16,7,20,21,29,12,28,17,1,15,23,26,5,18,31,10,2,8,24,14,32,27,3,9,19,13,30,6,22,11,4,25)
    private val PC1 = intArrayOf(57,49,41,33,25,17,9,1,58,50,42,34,26,18,10,2,59,51,43,35,27,19,11,3,60,52,44,36,
        63,55,47,39,31,23,15,7,62,54,46,38,30,22,14,6,61,53,45,37,29,21,13,5,28,20,12,4)
    private val PC2 = intArrayOf(14,17,11,24,1,5,3,28,15,6,21,10,23,19,12,4,26,8,16,7,27,20,13,2,41,52,31,37,47,55,30,40,
        51,45,33,48,44,49,39,56,34,53,46,42,50,36,29,32)
    private val SHIFTS = intArrayOf(1,1,2,2,2,2,2,2,1,2,2,2,2,2,2,1)
    private val SBOX = arrayOf(
        intArrayOf(14,4,13,1,2,15,11,8,3,10,6,12,5,9,0,7,0,15,7,4,14,2,13,1,10,6,12,11,9,5,3,8,4,1,14,8,13,6,2,11,15,12,9,7,3,10,5,0,15,12,8,2,4,9,1,7,5,11,3,14,10,0,6,13),
        intArrayOf(15,1,8,14,6,11,3,4,9,7,2,13,12,0,5,10,3,13,4,7,15,2,8,14,12,0,1,10,6,9,11,5,0,14,7,11,10,4,13,1,5,8,12,6,9,3,2,15,13,8,10,1,3,15,4,2,11,6,7,12,0,5,14,9),
        intArrayOf(10,0,9,14,6,3,15,5,1,13,12,7,11,4,2,8,13,7,0,9,3,4,6,10,2,8,5,14,12,11,15,1,13,6,4,9,8,15,3,0,11,1,2,12,5,10,14,7,1,10,13,0,6,9,8,7,4,15,14,3,11,5,2,12),
        intArrayOf(7,13,14,3,0,6,9,10,1,2,8,5,11,12,4,15,13,8,11,5,6,15,0,3,4,7,2,12,1,10,14,9,10,6,9,0,12,11,7,13,15,1,3,14,5,2,8,4,3,15,0,6,10,1,13,8,9,4,5,11,12,7,2,14),
        intArrayOf(2,12,4,1,7,10,11,6,8,5,3,15,13,0,14,9,14,11,2,12,4,7,13,1,5,0,15,10,3,9,8,6,4,2,1,11,10,13,7,8,15,9,12,5,6,3,0,14,11,8,12,7,1,14,2,13,6,15,0,9,10,4,5,3),
        intArrayOf(12,1,10,15,9,2,6,8,0,13,3,4,14,7,5,11,10,15,4,2,7,12,9,5,6,1,13,14,0,11,3,8,9,14,15,5,2,8,12,3,7,0,4,10,1,13,11,6,4,3,2,12,9,5,15,10,11,14,1,7,6,0,8,13),
        intArrayOf(4,11,2,14,15,0,8,13,3,12,9,7,5,10,6,1,13,0,11,7,4,9,1,10,14,3,5,12,2,15,8,6,1,4,11,13,12,3,7,14,10,15,6,8,0,5,9,2,6,11,13,8,1,4,10,7,9,5,0,15,14,2,3,12),
        intArrayOf(13,2,8,4,6,15,11,1,10,9,3,14,5,0,12,7,1,15,13,8,10,3,7,4,12,5,6,11,0,14,9,2,7,11,4,1,9,12,14,2,0,6,10,13,15,3,5,8,2,1,14,7,4,10,8,13,15,12,9,0,3,5,6,11))

    /** Bit dizisinden (1 tabanlı tablo) seçim: girdi `bits` bit uzunluğunda bir Long'un MSB'den sayılan bitleri. */
    private fun permute(v: Long, table: IntArray, inBits: Int): Long {
        var r = 0L
        for (t in table) r = (r shl 1) or ((v ushr (inBits - t)) and 1L)
        return r
    }

    fun desEncrypt(key8: ByteArray, block: ByteArray): ByteArray {
        var k = 0L; for (b in key8) k = (k shl 8) or (b.toLong() and 0xff)
        var m = 0L; for (b in block) m = (m shl 8) or (b.toLong() and 0xff)
        val cd = permute(k, PC1, 64)
        var c = (cd ushr 28) and 0xfffffff; var d = cd and 0xfffffff
        val sub = LongArray(16)
        for (i in 0 until 16) {
            repeat(SHIFTS[i]) {
                c = ((c shl 1) or (c ushr 27)) and 0xfffffff
                d = ((d shl 1) or (d ushr 27)) and 0xfffffff
            }
            sub[i] = permute((c shl 28) or d, PC2, 56)
        }
        val ip = permute(m, IP, 64)
        var l = (ip ushr 32) and 0xffffffffL; var r = ip and 0xffffffffL
        for (i in 0 until 16) {
            val e = permute(r, E, 32) xor sub[i]
            var s = 0L
            for (j in 0 until 8) {
                val six = ((e ushr (42 - 6 * j)) and 0x3f).toInt()
                val row = ((six and 0x20) ushr 4) or (six and 1)
                val col = (six ushr 1) and 0xf
                s = (s shl 4) or SBOX[j][row * 16 + col].toLong()
            }
            val f = permute(s, P, 32)
            val nr = l xor f
            l = r; r = nr
        }
        val out = permute((r shl 32) or l, FP, 64)
        return ByteArray(8) { (out ushr (56 - 8 * it)).toByte() }
    }

    /** 7 baytlık anahtarı DES'in 8 baytlık (parite bitli) biçimine genişletir. */
    private fun expandKey(k7: ByteArray): ByteArray {
        var v = 0L; for (b in k7) v = (v shl 8) or (b.toLong() and 0xff)
        return ByteArray(8) { i -> (((v ushr (49 - 7 * i)) and 0x7f) shl 1).toByte() }
    }

    // ---------------- MS-CHAPv2 ----------------

    private fun sha1(vararg parts: ByteArray): ByteArray {
        val md = MessageDigest.getInstance("SHA-1"); parts.forEach { md.update(it) }; return md.digest()
    }

    /** "ALAN\kullanıcı" biçimindeyse alan adını atar (RFC 2759 / Microsoft davranışı). */
    fun stripDomain(user: String): String = user.substringAfterLast('\\')

    fun challengeHash(peerChallenge: ByteArray, authChallenge: ByteArray, userName: String): ByteArray =
        sha1(peerChallenge, authChallenge, stripDomain(userName).toByteArray(Charsets.UTF_8)).copyOf(8)

    fun ntPasswordHash(password: String): ByteArray = md4(password.toByteArray(Charsets.UTF_16LE))

    fun challengeResponse(challenge: ByteArray, passwordHash: ByteArray): ByteArray {
        val z = passwordHash.copyOf(21)
        return desEncrypt(expandKey(z.copyOfRange(0, 7)), challenge) +
            desEncrypt(expandKey(z.copyOfRange(7, 14)), challenge) +
            desEncrypt(expandKey(z.copyOfRange(14, 21)), challenge)
    }

    fun ntResponse(authChallenge: ByteArray, peerChallenge: ByteArray, userName: String, password: String): ByteArray =
        challengeResponse(challengeHash(peerChallenge, authChallenge, userName), ntPasswordHash(password))

    private val MAGIC1 = "Magic server to client signing constant".toByteArray(Charsets.US_ASCII)
    private val MAGIC2 = "Pad to make it do more than one iteration".toByteArray(Charsets.US_ASCII)

    /** Sunucunun "S=..." yanıtında olması gereken 42 karakterlik değer. */
    fun authenticatorResponse(password: String, ntResponse: ByteArray, peerChallenge: ByteArray,
                              authChallenge: ByteArray, userName: String): String {
        val hashHash = md4(ntPasswordHash(password))
        val digest = sha1(hashHash, ntResponse, MAGIC1)
        val ch = challengeHash(peerChallenge, authChallenge, userName)
        val out = sha1(digest, ch, MAGIC2)
        return "S=" + out.joinToString("") { "%02X".format(it) }
    }
}
