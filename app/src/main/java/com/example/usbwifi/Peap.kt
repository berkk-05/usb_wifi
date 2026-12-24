package com.example.usbwifi

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult
import javax.net.ssl.SSLException
import javax.net.ssl.X509TrustManager

/** Kurumsal ağ (WPA2-Enterprise, PEAP-MSCHAPv2) kimlik bilgileri. */
class EapCredentials(
    val identity: String,
    val password: String,
    val anonIdentity: String = "",
    /** Sunucu sertifikasının SHA-256 parmak izi; ilk başarılı bağlantıda kaydedilir. */
    var certPin: String? = null,
    /** false: sertifika hiç kontrol edilmez (güvensiz, yalnızca sorun giderme için) */
    val pinCert: Boolean = true
)

class EapAuthException(val wrongPassword: Boolean, msg: String) : Exception(msg)

/**
 * PEAPv0 / EAP-MSCHAPv2 istemcisi (802.1X destekçisi tarafı).
 * Bağlantıdan bağımsızdır: EAP paketlerini alır, yanıt paketlerini döndürür.
 * TLS tüneli için platformun SSLEngine'i kullanılır; MSK, TLS anahtar dışa aktarımıyla
 * ("client EAP encryption", RFC 5216/PEAPv0) alınır.
 */
class PeapClient(
    private val cred: EapCredentials,
    private val log: (String) -> Unit,
    private val exporter: (SSLEngine) -> ByteArray
) {
    var msk: ByteArray? = null; private set
    var serverCertSha256: String? = null; private set
    val done get() = msk != null

    private var lastId = -1
    private var lastResp: ByteArray? = null

    // TLS
    private var engine: SSLEngine? = null
    private val tlsIn = ByteArrayOutputStream()
    private var outQueue: ByteArray? = null
    private var outPos = 0
    private var tunnelUp = false
    private var certError: String? = null

    // Faz 2
    private var mschapFailed = false
    private var phase2Ok = false
    private var authChallenge = ByteArray(0)
    private var peerChallenge = ByteArray(0)
    private var ntResponse = ByteArray(0)

    companion object {
        const val EAP_REQUEST = 1; const val EAP_RESPONSE = 2; const val EAP_SUCCESS = 3; const val EAP_FAILURE = 4
        const val T_IDENTITY = 1; const val T_NOTIFICATION = 2; const val T_NAK = 3
        const val T_PEAP = 25; const val T_MSCHAPV2 = 26; const val T_TLV = 33
        private const val F_LEN = 0x80; private const val F_MORE = 0x40; private const val F_START = 0x20
        private const val MAX_FRAG = 1000
        private fun be16(b: ByteArray, o: Int) = ((b[o].toInt() and 0xff) shl 8) or (b[o + 1].toInt() and 0xff)
        private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    }

    /** Dış EAP paketini işler; gönderilecek EAP yanıtını döndürür (yoksa null). */
    fun handle(eap: ByteArray): ByteArray? {
        if (eap.size < 4) return null
        val code = eap[0].toInt() and 0xff
        val id = eap[1].toInt() and 0xff
        val len = minOf(be16(eap, 2), eap.size)
        when (code) {
            EAP_SUCCESS -> {
                if (!tunnelUp) throw EapAuthException(false, loc("Sunucu tünel kurulmadan başarı bildirdi", "Server reported success before the tunnel was set up"))
                if (!phase2Ok) log(loc("  Uyarı: iç doğrulama sonucu (TLV) gelmeden EAP-Success alındı", "  Warning: got EAP-Success before the inner result (TLV)"))
                msk = exporter(engine!!)
                log(loc("  EAP başarılı (MSK ${msk!!.size} bayt)", "  EAP success (MSK ${msk!!.size} bytes)"))
                return null
            }
            EAP_FAILURE -> throw EapAuthException(mschapFailed,
                if (mschapFailed) loc("Kullanıcı adı veya şifre yanlış", "Wrong username or password") else
                    certError ?: if (tunnelUp) loc("Sunucu girişi reddetti", "Server rejected the login") else loc("Sunucu kimlik doğrulamayı reddetti", "Server rejected authentication"))
            EAP_REQUEST -> {}
            else -> return null
        }
        if (len < 5) return null
        if (id == lastId && lastResp != null) return lastResp     // yeniden gönderim
        val type = eap[4].toInt() and 0xff
        val data = eap.copyOfRange(5, len)
        val resp = when (type) {
            T_IDENTITY -> {
                val outer = cred.anonIdentity.ifEmpty { cred.identity }
                log(loc("  EAP kimlik: $outer", "  EAP identity: $outer"))
                response(id, T_IDENTITY, outer.toByteArray(Charsets.UTF_8))
            }
            T_NOTIFICATION -> response(id, T_NOTIFICATION, ByteArray(0))
            T_PEAP -> peap(id, data)
            else -> {
                log(loc("  Sunucu EAP türü $type önerdi → PEAP istendi", "  Server proposed EAP type $type → requested PEAP"))
                response(id, T_NAK, byteArrayOf(T_PEAP.toByte()))
            }
        }
        lastId = id; lastResp = resp
        return resp
    }

    private fun response(id: Int, type: Int, data: ByteArray): ByteArray {
        val l = 5 + data.size
        return byteArrayOf(EAP_RESPONSE.toByte(), id.toByte(), (l ushr 8).toByte(), l.toByte(), type.toByte()) + data
    }

    // ---------------- PEAP katmanı (parçalama + TLS) ----------------

    private fun peapResp(id: Int, flags: Int, payload: ByteArray, total: Int = -1): ByteArray {
        val hdr = if (total >= 0) byteArrayOf((flags or F_LEN).toByte(),
            (total ushr 24).toByte(), (total ushr 16).toByte(), (total ushr 8).toByte(), total.toByte())
        else byteArrayOf(flags.toByte())
        return response(id, T_PEAP, hdr + payload)
    }

    private fun sendNextFragment(id: Int): ByteArray {
        val q = outQueue!!
        val remaining = q.size - outPos
        val n = minOf(remaining, MAX_FRAG)
        val chunk = q.copyOfRange(outPos, outPos + n)
        val first = outPos == 0
        outPos += n
        val more = outPos < q.size
        if (!more) outQueue = null
        val flags = if (more) F_MORE else 0
        return if (first && more) peapResp(id, flags, chunk, q.size) else peapResp(id, flags, chunk)
    }

    private fun peap(id: Int, data: ByteArray): ByteArray {
        if (data.isEmpty()) return peapResp(id, 0, ByteArray(0))
        val flags = data[0].toInt() and 0xff
        if ((flags and F_START) != 0) {
            log(loc("  PEAP başladı (sunucu sürümü ${flags and 7}), TLS el sıkışması…", "  PEAP started (server version ${flags and 7}), TLS handshake…"))
            startTls()
            outQueue = pump(ByteArray(0)); outPos = 0
            return sendNextFragment(id)
        }
        var p = 1
        if ((flags and F_LEN) != 0) p += 4
        val payload = if (p <= data.size) data.copyOfRange(p, data.size) else ByteArray(0)
        if (payload.isEmpty()) {
            // Sunucu parçamızı onayladı
            if (outQueue != null) return sendNextFragment(id)
            return peapResp(id, 0, ByteArray(0))
        }
        tlsIn.write(payload)
        if ((flags and F_MORE) != 0) return peapResp(id, 0, ByteArray(0))   // parça onayı
        val msg = tlsIn.toByteArray(); tlsIn.reset()
        val out = pump(msg)
        if (out.isNotEmpty()) { outQueue = out; outPos = 0; return sendNextFragment(id) }
        return peapResp(id, 0, ByteArray(0))
    }

    private inner class PinTrustManager : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            val leaf = chain?.firstOrNull() ?: throw CertificateException(loc("Sertifika yok", "No certificate"))
            val fp = hex(MessageDigest.getInstance("SHA-256").digest(leaf.encoded))
            serverCertSha256 = fp
            log(loc("  Sunucu sertifikası: ${leaf.subjectX500Principal.name}", "  Server certificate: ${leaf.subjectX500Principal.name}"))
            log(loc("    SHA-256 ${fp.take(16)}…  geçerlilik ${leaf.notAfter}", "    SHA-256 ${fp.take(16)}…  valid until ${leaf.notAfter}"))
            val pin = cred.certPin
            if (cred.pinCert && pin != null && !pin.equals(fp, ignoreCase = true)) {
                certError = loc("Sunucu sertifikası değişti (sahte ağ olabilir)", "Server certificate changed (could be a fake network)")
                throw CertificateException(certError)
            }
            if (cred.pinCert && pin == null) log(loc("    İlk bağlantı: sertifika kaydedilecek", "    First connection: certificate will be saved"))
        }
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    private fun startTls() {
        val ctx = SSLContext.getInstance("TLS")
        ctx.init(null, arrayOf(PinTrustManager()), SecureRandom())
        val e = ctx.createSSLEngine()
        e.useClientMode = true
        // PEAPv0 anahtar türetmesi TLS 1.2 ve öncesine göre tanımlı; TLS 1.3 kapalı
        val want = listOf("TLSv1.2", "TLSv1.1", "TLSv1")
        val prot = e.supportedProtocols.filter { it in want }
        if (prot.isNotEmpty()) e.enabledProtocols = prot.toTypedArray()
        e.beginHandshake()
        engine = e
        tunnelUp = false
    }

    /** TLS kaydı(ları) besler; gönderilecek TLS baytlarını döndürür. Tünel kurulduysa iç EAP'i işler. */
    private fun pump(input: ByteArray): ByteArray {
        val e = engine ?: return ByteArray(0)
        val out = ByteArrayOutputStream()
        val plain = ByteArrayOutputStream()
        val inBuf = ByteBuffer.wrap(input)
        var app = ByteBuffer.allocate(e.session.applicationBufferSize + 64)
        val net = ByteBuffer.allocate(e.session.packetBufferSize + 64)
        val empty = ByteBuffer.allocate(0)
        try {
            var guard = 0
            while (guard++ < 200) {
                val hs = e.handshakeStatus
                if (hs == SSLEngineResult.HandshakeStatus.NEED_TASK) {
                    while (true) { val t = e.delegatedTask ?: break; t.run() }
                    continue
                }
                if (hs == SSLEngineResult.HandshakeStatus.NEED_WRAP) {
                    net.clear()
                    val r = e.wrap(empty, net)
                    net.flip(); out.write(net.array(), 0, net.limit())
                    if (r.handshakeStatus == SSLEngineResult.HandshakeStatus.FINISHED) onTunnelUp()
                    if (r.status == SSLEngineResult.Status.CLOSED) break
                    continue
                }
                if (!inBuf.hasRemaining()) break
                app.clear()
                val r = e.unwrap(inBuf, app)
                if (r.status == SSLEngineResult.Status.BUFFER_OVERFLOW) {
                    app = ByteBuffer.allocate(app.capacity() * 2); continue
                }
                app.flip(); plain.write(app.array(), 0, app.limit())
                if (r.handshakeStatus == SSLEngineResult.HandshakeStatus.FINISHED) onTunnelUp()
                if (r.status == SSLEngineResult.Status.BUFFER_UNDERFLOW || r.status == SSLEngineResult.Status.CLOSED) break
                if (r.bytesConsumed() == 0 && r.bytesProduced() == 0 &&
                    e.handshakeStatus == SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING) break
            }
        } catch (ex: SSLException) {
            throw EapAuthException(false, certError ?: loc("TLS hatası: ${ex.message}", "TLS error: ${ex.message}"))
        }
        if (!tunnelUp && e.handshakeStatus == SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING && e.session.isValid &&
            e.session.protocol != "NONE") onTunnelUp()
        if (tunnelUp && plain.size() > 0) {
            val inner = phase2(plain.toByteArray())
            if (inner != null) out.write(wrapApp(inner))
        }
        return out.toByteArray()
    }

    private fun onTunnelUp() {
        if (tunnelUp) return
        tunnelUp = true
        val s = engine!!.session
        log(loc("  TLS tüneli kuruldu (${s.protocol}, ${s.cipherSuite})", "  TLS tunnel established (${s.protocol}, ${s.cipherSuite})"))
    }

    private fun wrapApp(data: ByteArray): ByteArray {
        val e = engine!!
        val out = ByteArrayOutputStream()
        val src = ByteBuffer.wrap(data)
        val net = ByteBuffer.allocate(e.session.packetBufferSize + 64)
        while (src.hasRemaining()) {
            net.clear()
            val r = e.wrap(src, net)
            net.flip(); out.write(net.array(), 0, net.limit())
            if (r.status != SSLEngineResult.Status.OK) break
        }
        return out.toByteArray()
    }

    // ---------------- Faz 2: tünel içi EAP (PEAPv0: başlıksız, TLV hariç) ----------------

    private fun phase2(p: ByteArray): ByteArray? {
        if (p.isEmpty()) return null
        val c0 = p[0].toInt() and 0xff
        val full = p.size >= 4 && c0 in 1..4 && be16(p, 2) == p.size && (p.size == 4 || c0 != EAP_REQUEST ||
            (p[4].toInt() and 0xff) == T_TLV)
        if (full && (c0 == EAP_SUCCESS || c0 == EAP_FAILURE)) {
            log(loc("  İç EAP ${if (c0 == EAP_SUCCESS) "başarı" else "başarısız"}", "  Inner EAP ${if (c0 == EAP_SUCCESS) "success" else "failure"}"))
            if (c0 == EAP_FAILURE) mschapFailed = true else phase2Ok = true
            return null
        }
        val id: Int; val type: Int; val data: ByteArray
        if (full) { id = p[1].toInt() and 0xff; type = p[4].toInt() and 0xff; data = p.copyOfRange(5, p.size) }
        else { id = 0; type = c0; data = p.copyOfRange(1, p.size) }

        fun reply(t: Int, d: ByteArray): ByteArray =
            if (full) response(id, t, d) else byteArrayOf(t.toByte()) + d

        return when (type) {
            T_IDENTITY -> { log(loc("  İç kimlik: ${cred.identity}", "  Inner identity: ${cred.identity}")); reply(T_IDENTITY, cred.identity.toByteArray(Charsets.UTF_8)) }
            T_MSCHAPV2 -> mschap(data)?.let { reply(T_MSCHAPV2, it) }
            T_TLV -> tlv(id, data)
            else -> { log(loc("  İç EAP türü $type desteklenmiyor → MSCHAPv2 istendi", "  Inner EAP type $type not supported → requested MSCHAPv2")); reply(T_NAK, byteArrayOf(T_MSCHAPV2.toByte())) }
        }
    }

    private fun mschap(d: ByteArray): ByteArray? {
        if (d.isEmpty()) return null
        when (d[0].toInt() and 0xff) {
            1 -> { // Challenge
                if (d.size < 5 + 16) return null
                val msId = d[1]
                authChallenge = d.copyOfRange(5, 21)
                peerChallenge = ByteArray(16).also { SecureRandom().nextBytes(it) }
                ntResponse = Mschapv2.ntResponse(authChallenge, peerChallenge, cred.identity, cred.password)
                val name = cred.identity.toByteArray(Charsets.UTF_8)
                val value = peerChallenge + ByteArray(8) + ntResponse + byteArrayOf(0)
                val msLen = 4 + 1 + value.size + name.size
                log(loc("  MSCHAPv2 yanıtı gönderiliyor", "  Sending MSCHAPv2 response"))
                return byteArrayOf(2, msId, (msLen ushr 8).toByte(), msLen.toByte(), value.size.toByte()) + value + name
            }
            3 -> { // Success
                val msg = String(d, minOf(4, d.size), maxOf(0, d.size - 4), Charsets.US_ASCII)
                val expected = Mschapv2.authenticatorResponse(cred.password, ntResponse, peerChallenge, authChallenge, cred.identity)
                val got = Regex("S=[0-9A-Fa-f]{40}").find(msg)?.value?.uppercase()?.replace("S=", "S=")
                if (got == null || !got.equals(expected, ignoreCase = true))
                    throw EapAuthException(false, loc("Sunucu kimliği doğrulanamadı (MSCHAPv2 yanıtı hatalı)", "Could not verify the server (bad MSCHAPv2 response)"))
                log(loc("  MSCHAPv2 başarılı, sunucu doğrulandı", "  MSCHAPv2 succeeded, server verified"))
                return byteArrayOf(3)
            }
            4 -> { // Failure
                val msg = String(d, minOf(4, d.size), maxOf(0, d.size - 4), Charsets.US_ASCII)
                log(loc("  MSCHAPv2 reddedildi: $msg", "  MSCHAPv2 rejected: $msg"))
                mschapFailed = true
                return byteArrayOf(4)
            }
        }
        return null
    }

    private fun tlv(id: Int, d: ByteArray): ByteArray {
        var p = 0
        var result = 0
        while (p + 4 <= d.size) {
            val t = be16(d, p) and 0x3fff
            val l = be16(d, p + 2)
            if (p + 4 + l > d.size) break
            when (t) {
                3 -> if (l >= 2) result = be16(d, p + 4)
                12 -> log(loc("  Uyarı: sunucu crypto-binding TLV istedi (desteklenmiyor, reddedilebilir)", "  Warning: server asked for crypto-binding TLV (not supported, may be rejected)"))
            }
            p += 4 + l
        }
        val ok = result == 1 && !mschapFailed
        if (ok) phase2Ok = true
        log(loc("  TLV sonucu: ${if (result == 1) "başarılı" else "başarısız ($result)"}", "  TLV result: ${if (result == 1) "success" else "failure ($result)"}"))
        val body = byteArrayOf(0x80.toByte(), 0x03, 0x00, 0x02, 0x00, (if (ok) 1 else 2).toByte())
        return response(id, T_TLV, body)
    }
}
