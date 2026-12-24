package com.example.usbwifi

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.text.method.HideReturnsTransformationMethod
import android.text.method.PasswordTransformationMethod
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import com.example.usbwifi.WifiState.Status

/**
 * Samsung One UI Wi-Fi ayarlarına benzeyen ana ekran.
 * Tüm iş WifiService'te yapılır; bu ekran durumu gösterir ve komut verir.
 */
class MainActivity : Activity() {

    companion object {
        const val VID = Connector.VID
        const val PID = Connector.PID
        private const val REQ_VPN = 1

        // One UI renkleri
        const val BG = 0xFFF6F6F6.toInt()
        const val CARD = 0xFFFFFFFF.toInt()
        const val TEXT = 0xFF000000.toInt()
        const val SUB = 0xFF7C7C7C.toInt()
        const val ACCENT = 0xFF3E91FF.toInt()
        const val RED = 0xFFE5453B.toInt()
        const val DIVIDER = 0xFFEAEAEA.toInt()
    }

    private val ui = Handler(Looper.getMainLooper())
    private lateinit var content: LinearLayout
    private var renderPending = false
    private var vpnAsked = false

    private val listener: () -> Unit = {
        if (!renderPending) {
            renderPending = true
            ui.postDelayed({ renderPending = false; render() }, 250)
        }
    }

    private val service get() = WifiService.instance

    // ---------------- Yaşam döngüsü ----------------

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 21) window.statusBarColor = BG
        if (Build.VERSION.SDK_INT >= 23) window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
        content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(24))
        }
        val scroll = ScrollView(this).apply { setBackgroundColor(BG); addView(content) }
        setContentView(scroll)

        if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2)
        WifiService.start(this)
    }

    override fun onResume() {
        super.onResume()
        WifiState.addListener(listener)
        ui.post(refreshTick)
        ui.post(speedTick)
        ui.postDelayed({ service?.setUiVisible(true) }, 300)
        askVpnIfNeeded()
        render()
    }

    override fun onPause() {
        WifiState.removeListener(listener)
        ui.removeCallbacks(refreshTick)
        ui.removeCallbacks(speedTick)
        service?.setUiVisible(false)
        super.onPause()
    }

    /** Bağlıyken hız/sinyal bilgisini tazelemek için. */
    private val refreshTick = object : Runnable {
        override fun run() { render(); ui.postDelayed(this, 2000) }
    }

    private fun askVpnIfNeeded() {
        if (vpnAsked) return
        val intent = VpnService.prepare(this) ?: run { WifiState.vpnPermissionNeeded = false; return }
        vpnAsked = true
        AlertDialog.Builder(this)
            .setTitle("VPN izni")
            .setMessage("USB Wi-Fi, telefonun internet trafiğini adaptöre yönlendirmek için Android'in VPN " +
                "altyapısını kullanır. Trafik telefondan başka bir yere gönderilmez.")
            .setPositiveButton("Devam") { _, _ -> startActivityForResult(intent, REQ_VPN) }
            .setNegativeButton("Şimdi değil", null)
            .show()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_VPN && resultCode == RESULT_OK) service?.onVpnPermissionGranted()
    }

    // ---------------- Yardımcılar ----------------

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun card(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = GradientDrawable().apply { setColor(CARD); cornerRadius = dp(24).toFloat() }
        setPadding(0, dp(6), 0, dp(6))
    }

    private fun LinearLayout.addCard(c: View) {
        addView(c, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { topMargin = dp(12) })
    }

    private fun sectionHeader(text: String) = TextView(this).apply {
        this.text = text
        textSize = 14f
        setTextColor(SUB)
        setPadding(dp(22), dp(18), dp(22), dp(0))
    }

    private fun divider() = View(this).apply {
        setBackgroundColor(DIVIDER)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1).apply {
            leftMargin = dp(70); rightMargin = dp(20)
        }
    }

    /** Liste satırı: simge + başlık + alt satır + isteğe bağlı sağ görünüm. */
    private fun row(icon: View?, title: String, subtitle: String?, subColor: Int = SUB,
                    titleBold: Boolean = false, right: View? = null,
                    onClick: (() -> Unit)? = null, onLong: (() -> Unit)? = null): LinearLayout {
        val r = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), dp(14), dp(16), dp(14))
            if (onClick != null) setOnClickListener { onClick() }
            if (onLong != null) setOnLongClickListener { onLong(); true }
        }
        if (icon != null) r.addView(icon, LinearLayout.LayoutParams(dp(30), dp(30)).apply { rightMargin = dp(20) })
        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(TextView(this).apply {
            text = title; textSize = 17f; setTextColor(TEXT)
            if (titleBold) setTypeface(typeface, Typeface.BOLD)
        })
        if (!subtitle.isNullOrEmpty()) texts.addView(TextView(this).apply {
            text = subtitle; textSize = 13f; setTextColor(subColor)
        })
        r.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (right != null) r.addView(right)
        return r
    }

    private fun wifiIcon(rssi: Int, locked: Boolean, color: Int = TEXT) = WifiIcon(this).apply {
        level = WifiIcon.levelFor(rssi); this.locked = locked; this.color = color
    }

    private fun textButton(label: String, color: Int = ACCENT, onClick: () -> Unit) = TextView(this).apply {
        text = label; textSize = 15f; setTextColor(color); setTypeface(typeface, Typeface.BOLD)
        setPadding(dp(14), dp(10), dp(14), dp(10))
        setOnClickListener { onClick() }
    }

    // ---------------- Ekranı çiz ----------------

    private fun render() {
        content.removeAllViews()
        val st = WifiState.status
        val saved = NetworkStore.all(this)
        val enabled = NetworkStore.wifiEnabled(this)

        // Başlık (One UI: büyük başlık)
        content.addView(TextView(this).apply {
            text = "Wi-Fi"
            textSize = 34f
            setTextColor(TEXT)
            setPadding(dp(14), dp(56), dp(14), dp(4))
        })
        content.addView(TextView(this).apply {
            text = "USB adaptör · Linksys WUSB600N"
            textSize = 13f
            setTextColor(SUB)
            setPadding(dp(14), 0, dp(14), dp(12))
        })

        // Aç / kapat
        val sw = Switch(this).apply {
            isChecked = enabled
            setOnCheckedChangeListener { _, on -> service?.setEnabled(on) ?: run {
                NetworkStore.setWifiEnabled(this@MainActivity, on); WifiService.start(this@MainActivity) } }
        }
        val onCard = card()
        onCard.addView(row(null, if (enabled) "Açık" else "Kapalı", null, titleBold = true, right = sw,
            onClick = { sw.isChecked = !sw.isChecked }))
        content.addCard(onCard)

        if (!enabled) {
            content.addView(TextView(this).apply {
                text = "Kullanılabilir ağları görmek için Wi-Fi'yi açın."
                textSize = 14f; setTextColor(SUB); setPadding(dp(22), dp(18), dp(22), 0)
            })
            return
        }

        if (st == Status.NO_ADAPTER || st == Status.STARTING) {
            content.addView(sectionHeader(if (st == Status.STARTING) "Adaptör hazırlanıyor…" else "Adaptör"))
            val c = card()
            c.addView(row(null,
                if (st == Status.STARTING) "Lütfen bekleyin" else "USB Wi-Fi adaptörünü takın",
                if (st == Status.STARTING) "Firmware yükleniyor ve radyo başlatılıyor"
                else "Takıldığında kayıtlı ağlara otomatik bağlanılır"))
            content.addCard(c)
        }

        if (WifiState.vpnPermissionNeeded) {
            val c = card()
            c.addView(row(null, "VPN izni gerekli", "İnternetin adaptör üzerinden çalışması için dokunun",
                RED, onClick = { vpnAsked = false; askVpnIfNeeded() }))
            content.addCard(c)
        }

        // Mevcut ağ
        val cur = WifiState.currentSsid
        val active = cur != null && st in listOf(Status.CONNECTED, Status.CONNECTING, Status.OBTAINING_IP, Status.RECONNECTING)
        if (active) {
            content.addView(sectionHeader("Mevcut ağ"))
            val c = card()
            val sess = WifiLink.session
            val rssi = if (st == Status.CONNECTED && WifiLink.lastRssi > -128) WifiLink.lastRssi
                else WifiState.networksBySsid().firstOrNull { it.ssid == cur }?.rssi ?: -60
            val sub = when (st) {
                Status.CONNECTED -> if (WifiState.vpnPermissionNeeded) "Bağlandı · VPN izni bekleniyor" else "Bağlandı"
                Status.CONNECTING -> "Bağlanıyor…"
                Status.OBTAINING_IP -> "IP adresi alınıyor…"
                else -> "Yeniden bağlanıyor…"
            }
            val gear = textButton("⚙") { showDetails(cur!!) }.apply { textSize = 22f; setTextColor(SUB) }
            c.addView(row(wifiIcon(rssi, true, ACCENT), cur!!, sub, ACCENT, titleBold = true, right = gear,
                onClick = { showDetails(cur) }))
            if (st == Status.CONNECTED && sess != null) {
                c.addView(TextView(this).apply {
                    text = "↓ %s   ↑ %s   ·   %s".format(speed(downKBs), speed(upKBs),
                        if (sess.ht) "Wi-Fi 4 (802.11n)" else "802.11g")
                    textSize = 12f; setTextColor(SUB); setPadding(dp(70), 0, dp(20), dp(10))
                })
            }
            content.addCard(c)
        }

        // Kullanılabilir ağlar
        val header = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        header.addView(sectionHeader("Kullanılabilir ağlar"), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (WifiState.scanning) header.addView(TextView(this).apply {
            text = "Taranıyor…"; textSize = 13f; setTextColor(SUB); setPadding(0, dp(18), dp(22), 0)
        })
        content.addView(header)

        val list = card()
        val nets = WifiState.networksBySsid().filter { it.ssid != cur || !active }
        val savedNames = saved.map { it.ssid }.toSet()
        // Kayıtlı ağlar üstte, sonra sinyale göre
        val ordered = nets.sortedWith(compareByDescending<ScanResult> { it.ssid in savedNames }.thenByDescending { it.rssi })
        var first = true
        for (n in ordered) {
            if (!first) list.addView(divider())
            first = false
            val err = WifiState.errors[n.ssid]
            val sv = saved.firstOrNull { it.ssid == n.ssid }
            val sub = when {
                err != null -> err
                sv?.authFailed == true -> "Kimlik doğrulama sorunu"
                sv != null -> if (sv.autoConnect) "Kaydedildi" else "Kaydedildi · otomatik bağlanma kapalı"
                !n.supported && n.secured -> "${n.security} (desteklenmiyor)"
                else -> null
            }
            val subColor = if (err != null || sv?.authFailed == true) RED else SUB
            list.addView(row(wifiIcon(n.rssi, n.secured), n.ssid, sub, subColor,
                onClick = { onNetworkTap(n) },
                onLong = { onNetworkLong(n) }))
        }
        if (ordered.isEmpty()) {
            list.addView(row(null, if (WifiState.scanning || st == Status.STARTING) "Ağlar aranıyor…" else "Ağ bulunamadı", null))
        }
        list.addView(divider())
        list.addView(row(TextView(this).apply {
            text = "+"; textSize = 26f; setTextColor(SUB); gravity = Gravity.CENTER
        }, "Ağ ekle", null, onClick = { showAddNetwork() }))
        content.addCard(list)

        // Alt bağlantılar
        val more = card()
        more.addView(row(null, "Kayıtlı ağları yönet", "${saved.size} ağ", onClick = { showSavedNetworks() }))
        more.addView(divider())
        more.addView(row(null, "Şimdi tara", null, onClick = { service?.requestScan() }))
        more.addView(divider())
        more.addView(row(null, "VPN ve bağlantı türü", WifiState.vpnSourceInfo, onClick = { showVpnSettings() }))
        more.addView(divider())
        more.addView(row(null, "Gelişmiş", "802.11n, Block Ack, tasarruf modu", onClick = { showAdvanced() }))
        more.addView(divider())
        more.addView(row(null, "Günlük", "Teknik ayrıntılar", onClick = { showLog() }))
        content.addCard(more)
    }

    // ---------------- Hız göstergesi ----------------

    private var lastRx = 0L
    private var lastTx = 0L
    private var lastT = 0L
    private var downKBs = 0.0
    private var upKBs = 0.0

    private fun speed(kbs: Double) = if (kbs >= 1024) "%.1f MB/s".format(kbs / 1024) else "%.0f KB/s".format(kbs)

    private val speedTick = object : Runnable {
        override fun run() {
            val now = System.currentTimeMillis()
            val rx = WifiLink.rxBytes; val tx = WifiLink.txBytes
            if (lastT > 0) {
                val dt = (now - lastT).coerceAtLeast(1) / 1000.0
                downKBs = (rx - lastRx).coerceAtLeast(0) / 1024.0 / dt
                upKBs = (tx - lastTx).coerceAtLeast(0) / 1024.0 / dt
            }
            lastRx = rx; lastTx = tx; lastT = now
            ui.postDelayed(this, 2000)
        }
    }

    // ---------------- Etkileşimler ----------------

    private fun onNetworkTap(n: ScanResult) {
        if (!n.supported) {
            AlertDialog.Builder(this).setTitle(n.ssid)
                .setMessage(if (n.secured) "Bu ağın güvenlik türü (${n.security}) henüz desteklenmiyor. WPA2-Kişisel ve WPA2-Kurumsal (PEAP) ağlar desteklenir."
                    else "Açık (şifresiz) ağlar henüz desteklenmiyor.")
                .setPositiveButton("Tamam", null).show()
            return
        }
        val sv = NetworkStore.get(this, n.ssid)
        val err = WifiState.errors[n.ssid]
        val authErr = err == "Kimlik doğrulama sorunu" || err == "Kullanıcı adı veya şifre yanlış" ||
            (err?.contains("sertifika") == true)
        if (sv != null && !sv.authFailed && !authErr && (!n.isEnterprise || sv.eap != null)) {
            service?.connect(n, null)
        } else if (n.isEnterprise) {
            showEnterprise(n)
        } else {
            showPassword(n)
        }
    }

    private fun onNetworkLong(n: ScanResult) {
        val sv = NetworkStore.get(this, n.ssid) ?: return
        val htNames = arrayOf("genel ayar", "açık", "kapalı")
        val items = arrayOf<CharSequence>("Bağlan", "Şifreyi değiştir",
            if (sv.autoConnect) "Otomatik yeniden bağlanmayı kapat" else "Otomatik yeniden bağlanmayı aç",
            "802.11n: ${htNames[sv.htMode.coerceIn(0, 2)]}", "Ağı unut")
        AlertDialog.Builder(this).setTitle(n.ssid).setItems(items) { _, which ->
            when (which) {
                0 -> service?.connect(n, null)
                1 -> if (n.isEnterprise) showEnterprise(n) else showPassword(n)
                2 -> service?.setAutoReconnect(n.ssid, !sv.autoConnect)
                3 -> showHtMode(n.ssid, sv.htMode)
                4 -> confirmForget(n.ssid)
            }
        }.show()
    }

    /** Bu ağ için 802.11n: bazı modemlerde 11n yavaş, bazılarında hızlı; ağ başına seçilir. */
    private fun showHtMode(ssid: String, current: Int) {
        val global = if (NetworkStore.flag(this, NetworkStore.OPT_HT)) "açık" else "kapalı"
        val opts = arrayOf<CharSequence>("Genel ayarı kullan (şu an $global)", "Bu ağda açık", "Bu ağda kapalı")
        AlertDialog.Builder(this).setTitle("802.11n · $ssid")
            .setSingleChoiceItems(opts, current.coerceIn(0, 2)) { d, which ->
                service?.setHtMode(ssid, which)
                d.dismiss()
            }
            .setNegativeButton("İptal", null)
            .show()
    }

    private fun passwordField(hint: String) = EditText(this).apply {
        this.hint = hint
        // setSingleLine, şifre gizlemeyi (transformationMethod) sıfırladığı için önce çağrılmalı;
        // yoksa "Şifreyi göster" işaretli olmadığı hâlde şifre açık görünüyordu.
        setSingleLine(true)
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        transformationMethod = PasswordTransformationMethod.getInstance()
    }

    /** Şifreyi göster / gizle: klavye türü hep "şifre" kalır, sadece görünüm değişir. */
    private fun setPasswordVisible(pass: EditText, visible: Boolean) {
        val sel = pass.selectionEnd
        pass.transformationMethod =
            if (visible) HideReturnsTransformationMethod.getInstance() else PasswordTransformationMethod.getInstance()
        pass.setSelection(if (sel >= 0) sel else pass.text.length)
    }

    private fun showPassword(n: ScanResult) {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(24), dp(8), dp(24), 0) }
        WifiState.errors[n.ssid]?.let { e ->
            box.addView(TextView(this).apply { text = e; setTextColor(RED); textSize = 13f; setPadding(0, 0, 0, dp(8)) })
        }
        val pass = passwordField("Şifre")
        box.addView(pass)
        val show = CheckBox(this).apply { text = "Şifreyi göster" }
        show.setOnCheckedChangeListener { _, on -> setPasswordVisible(pass, on) }
        box.addView(show)
        val auto = CheckBox(this).apply { text = "Otomatik yeniden bağlan"; isChecked = true }
        box.addView(auto)
        box.addView(TextView(this).apply {
            text = "Güvenlik: ${n.security} · ${if (n.is5GHz) "5 GHz" else "2.4 GHz"}"
            textSize = 12f; setTextColor(SUB); setPadding(0, dp(6), 0, 0)
        })
        AlertDialog.Builder(this)
            .setTitle(n.ssid)
            .setView(box)
            .setPositiveButton("Bağlan") { _, _ ->
                val p = pass.text.toString()
                if (p.length !in 8..63) {
                    WifiState.errors[n.ssid] = "Şifre 8–63 karakter olmalı"
                    WifiState.changed()
                } else {
                    WifiState.errors.remove(n.ssid)
                    service?.connect(n, p, auto.isChecked)
                }
            }
            .setNegativeButton("İptal", null)
            .show()
    }

    /** Kurumsal ağ (WPA2-Enterprise): EAP yöntemi PEAP, aşama 2 MSCHAPv2. */
    private fun showEnterprise(n: ScanResult) {
        val old = NetworkStore.get(this, n.ssid)?.eap
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(24), dp(8), dp(24), 0) }
        val err = WifiState.errors[n.ssid]
        err?.let { e ->
            box.addView(TextView(this).apply { text = e; setTextColor(RED); textSize = 13f; setPadding(0, 0, 0, dp(8)) })
        }
        fun label(t: String) = TextView(this).apply { text = t; textSize = 12f; setTextColor(SUB); setPadding(0, dp(8), 0, 0) }
        box.addView(label("Kimlik (kullanıcı adı)"))
        val user = EditText(this).apply {
            hint = "ör. ogrenci_no veya ad@okul.edu.tr"; setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
            setText(old?.identity ?: "")
        }
        box.addView(user)
        box.addView(label("Şifre"))
        val pass = passwordField(if (old != null) "Kayıtlı şifre için boş bırak" else "Şifre")
        box.addView(pass)
        val show = CheckBox(this).apply { text = "Şifreyi göster" }
        show.setOnCheckedChangeListener { _, on -> setPasswordVisible(pass, on) }
        box.addView(show)
        box.addView(label("Anonim kimlik (isteğe bağlı)"))
        val anon = EditText(this).apply {
            hint = "boş bırakılabilir, ör. anonymous@okul.edu.tr"; setSingleLine(true)
            setText(old?.anonIdentity ?: "")
        }
        box.addView(anon)
        val pin = CheckBox(this).apply {
            text = "Sunucu sertifikasını hatırla ve doğrula (önerilir)"; isChecked = old?.pinCert ?: true
        }
        box.addView(pin)
        val certChanged = err?.contains("sertifika") == true
        val accept = CheckBox(this).apply { text = "Yeni sunucu sertifikasını kabul et"; isChecked = false }
        if (certChanged) box.addView(accept)
        val auto = CheckBox(this).apply { text = "Otomatik yeniden bağlan"; isChecked = true }
        box.addView(auto)
        box.addView(TextView(this).apply {
            text = "Güvenlik: WPA2-Kurumsal · EAP: PEAP · Aşama 2: MSCHAPv2 · ${if (n.is5GHz) "5 GHz" else "2.4 GHz"}\n" +
                "Sertifika ilk bağlantıda kaydedilir; sonra değişirse bağlanılmaz (sahte ağa karşı koruma)."
            textSize = 12f; setTextColor(SUB); setPadding(0, dp(8), 0, 0)
        })
        AlertDialog.Builder(this)
            .setTitle(n.ssid)
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Bağlan") { _, _ ->
                val u = user.text.toString().trim()
                val p = pass.text.toString().ifEmpty { old?.password ?: "" }
                if (u.isEmpty() || p.isEmpty()) {
                    WifiState.errors[n.ssid] = "Kullanıcı adı ve şifre gerekli"
                    WifiState.changed()
                } else {
                    WifiState.errors.remove(n.ssid)
                    val cred = EapCredentials(u, p, anon.text.toString().trim(), null, pin.isChecked)
                    service?.connectEnterprise(n, cred, auto.isChecked, resetPin = certChanged && accept.isChecked)
                }
            }
            .setNegativeButton("İptal", null)
            .show()
    }

    private fun showAddNetwork() {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(24), dp(8), dp(24), 0) }
        val ssid = EditText(this).apply { hint = "Ağ adı (SSID)"; setSingleLine(true) }
        val pass = passwordField("Şifre (WPA2-Kişisel)")
        box.addView(ssid); box.addView(pass)
        box.addView(TextView(this).apply {
            text = "Gizli ağlar için de kullanılabilir."; textSize = 12f; setTextColor(SUB); setPadding(0, dp(6), 0, 0)
        })
        AlertDialog.Builder(this)
            .setTitle("Ağ ekle")
            .setView(box)
            .setPositiveButton("Kaydet") { _, _ ->
                val s = ssid.text.toString().trim()
                val p = pass.text.toString()
                if (s.isNotEmpty() && p.length in 8..63) service?.connectHidden(s, p)
            }
            .setNegativeButton("İptal", null)
            .show()
    }

    private fun confirmForget(ssid: String) {
        AlertDialog.Builder(this)
            .setTitle("Ağı unut")
            .setMessage("\"$ssid\" ve kayıtlı şifresi silinsin mi?")
            .setPositiveButton("Unut") { _, _ -> service?.forget(ssid) ?: NetworkStore.forget(this, ssid); render() }
            .setNegativeButton("İptal", null)
            .show()
    }

    private fun showSavedNetworks() {
        val saved = NetworkStore.all(this)
        if (saved.isEmpty()) {
            AlertDialog.Builder(this).setTitle("Kayıtlı ağlar").setMessage("Kayıtlı ağ yok.")
                .setPositiveButton("Tamam", null).show()
            return
        }
        val items = saved.map { n ->
            n.ssid + (if (!n.autoConnect) "  (otomatik bağlanma kapalı)" else "") +
                (if (n.authFailed) "  · kimlik doğrulama sorunu" else "")
        }.toTypedArray<CharSequence>()
        AlertDialog.Builder(this)
            .setTitle("Kayıtlı ağlar")
            .setItems(items) { _, which -> confirmForget(saved[which].ssid) }
            .setNegativeButton("Kapat", null)
            .show()
    }

    private fun showDetails(ssid: String) {
        val s = WifiLink.session
        val r = WifiState.networksBySsid(10 * 60_000).firstOrNull { it.ssid == ssid }
        val sv = NetworkStore.get(this, ssid)
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(24), dp(8), dp(24), 0) }
        fun item(k: String, v: String) {
            box.addView(TextView(this).apply { text = k; textSize = 13f; setTextColor(SUB); setPadding(0, dp(8), 0, 0) })
            box.addView(TextView(this).apply { text = v; textSize = 16f; setTextColor(TEXT) })
        }
        val rssi = if (WifiLink.lastRssi > -128) WifiLink.lastRssi else r?.rssi ?: -128
        val quality = when (WifiIcon.levelFor(rssi)) { 4 -> "Çok iyi"; 3 -> "İyi"; 2 -> "Orta"; 1 -> "Zayıf"; else -> "Çok zayıf" }
        item("Sinyal gücü", "$quality ($rssi dBm)")
        if (s != null && WifiState.status == Status.CONNECTED) {
            item("Bağlantı hızı", "Gönderim ${WifiLink.txRateDesc()} · alım ${WifiLink.rxRateDesc}")
            item("Wi-Fi standardı", if (s.ht) "Wi-Fi 4 (802.11n${if (s.streams >= 2) ", 2x2" else ""})" else "802.11g")
            item("Frekans", (if (s.channel > 14) "5 GHz" else "2.4 GHz") + " · kanal ${s.channel}")
            item("Güvenlik", r?.security ?: "WPA2-Kişisel")
            item("IP adresi", Net.ipToString(s.ip) + "/" + s.prefixLength())
            item("Ağ geçidi", Net.ipToString(s.gateway))
            item("DNS", s.dns.joinToString { Net.ipToString(it) }.ifEmpty { Net.ipToString(s.gateway) })
            item("Router (BSSID)", Ieee80211.macToString(s.bssid))
            item("Veri", "↓ %.1f MB  ↑ %.1f MB".format(WifiLink.rxBytes / 1048576.0, WifiLink.txBytes / 1048576.0) +
                if (WifiLink.reconnects > 0) "  · ${WifiLink.reconnects} kez yeniden bağlandı" else "")
        } else if (r != null) {
            item("Frekans", (if (r.is5GHz) "5 GHz" else "2.4 GHz") + " · kanal ${r.channel}")
            item("Güvenlik", r.security)
        }
        item("MAC adresi (adaptör)", WifiState.mac ?: "-")
        var autoBox: CheckBox? = null
        if (sv != null) {
            autoBox = CheckBox(this).apply { text = "Otomatik yeniden bağlan"; isChecked = sv.autoConnect; setPadding(0, dp(10), 0, 0) }
            box.addView(autoBox)
        }
        val sc = ScrollView(this).apply { addView(box) }
        val b = AlertDialog.Builder(this)
            .setTitle(ssid)
            .setView(sc)
            .setPositiveButton("Kapat") { _, _ ->
                autoBox?.let { if (it.isChecked != sv!!.autoConnect) service?.setAutoReconnect(ssid, it.isChecked) }
            }
        if (sv != null) b.setNegativeButton("Unut") { _, _ -> confirmForget(ssid) }
        if (WifiState.currentSsid == ssid && WifiState.status != Status.IDLE)
            b.setNeutralButton("Bağlantıyı kes") { _, _ -> service?.disconnect() }
        b.show()
    }

    private fun showAdvanced() {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(24), dp(8), dp(24), 0) }
        fun opt(name: String, label: String, help: String): CheckBox {
            val cb = CheckBox(this).apply { text = label; isChecked = NetworkStore.flag(this@MainActivity, name) }
            box.addView(cb)
            box.addView(TextView(this).apply { text = help; textSize = 12f; setTextColor(SUB); setPadding(dp(32), 0, 0, dp(10)) })
            return cb
        }
        val ht = opt(NetworkStore.OPT_HT, "802.11n (Wi-Fi 4) — deneysel", "Kapalıyken 802.11g kullanılır (bu adaptörde şu an daha hızlı).")
        val ba = opt(NetworkStore.OPT_BLOCKACK, "Block Ack (paket kümeleme)", "Router'ın paketleri kümeleyerek göndermesine izin verir.")
        val bg = opt(NetworkStore.OPT_BGSCAN, "Bağlıyken tara", "Ekran açıkken ve trafik azken diğer kanallara kısa süre bakar.")
        val ps = opt(NetworkStore.OPT_POWERSAVE, "Ekran kapalıyken tasarruf", "Ekran kapanınca adaptör tek antene geçer ve komşu ağları dinlemez; daha az ısınır. Bildirimler gelmeye devam eder.")
        AlertDialog.Builder(this)
            .setTitle("Gelişmiş")
            .setView(box)
            .setPositiveButton("Kaydet") { _, _ ->
                val changed = ht.isChecked != NetworkStore.flag(this, NetworkStore.OPT_HT) ||
                    ba.isChecked != NetworkStore.flag(this, NetworkStore.OPT_BLOCKACK)
                NetworkStore.setFlag(this, NetworkStore.OPT_HT, ht.isChecked)
                NetworkStore.setFlag(this, NetworkStore.OPT_BLOCKACK, ba.isChecked)
                NetworkStore.setFlag(this, NetworkStore.OPT_BGSCAN, bg.isChecked)
                NetworkStore.setFlag(this, NetworkStore.OPT_POWERSAVE, ps.isChecked)
                if (changed && WifiState.status == Status.CONNECTED) service?.reconnectNow()
            }
            .setNegativeButton("İptal", null)
            .show()
    }

    /** Uygulamaların gördüğü ağ durumu (YouTube / Play Store sorunlarını teşhis için). */
    @Suppress("DEPRECATION")
    private fun networkDiagnosis(): String {
        val cm = getSystemService(CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return "ConnectivityManager yok"
        val sb = StringBuilder()
        val n = cm.activeNetwork
        val c = n?.let { cm.getNetworkCapabilities(it) }
        if (c == null) {
            sb.append("Etkin ağ: yok\n")
        } else {
            val tr = mutableListOf<String>()
            if (c.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) tr += "VPN"
            if (c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) tr += "Wi-Fi"
            if (c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) tr += "Mobil"
            if (c.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) tr += "Ethernet"
            fun yn(cap: Int) = if (c.hasCapability(cap)) "evet" else "HAYIR"
            sb.append("Etkin ağ: ${tr.joinToString(" + ").ifEmpty { "?" }}\n")
            sb.append("İnternet: ${yn(NetworkCapabilities.NET_CAPABILITY_INTERNET)}\n")
            sb.append("Doğrulandı: ${yn(NetworkCapabilities.NET_CAPABILITY_VALIDATED)}\n")
            sb.append("Sınırsız (ücretsiz): ${yn(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)}\n")
        }
        sb.append("Ücretli sayılıyor: ${if (cm.isActiveNetworkMetered) "evet" else "hayır"}\n")
        val info = cm.activeNetworkInfo
        sb.append("Eski API (NetworkInfo): " +
            (info?.let { "${it.typeName}, ${if (it.isConnected) "bağlı" else "bağlı değil"}" } ?: "YOK"))
        return sb.toString()
    }

    private fun showVpnSettings() {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(24), dp(8), dp(24), 0) }
        box.addView(TextView(this).apply {
            text = "Uygulamalara bildirilecek bağlantı türü. Trafik her durumda USB Wi-Fi'dan geçer; " +
                "bu seçim yalnızca sistemin ve uygulamaların bağlantıyı nasıl gördüğünü belirler."
            textSize = 13f; setTextColor(SUB); setPadding(0, 0, 0, dp(8))
        })
        val cur = NetworkStore.vpnSource(this)
        val opts = listOf(
            Triple(NetworkStore.SRC_AUTO, "Otomatik", "Önerilen"),
            Triple(NetworkStore.SRC_CELL, "Mobil veri", if (WifiState.cellularAvailable) "Kullanılabilir" else "Şu an yok (SIM / mobil veri kapalı)"),
            Triple(NetworkStore.SRC_WIFI, "Telefonun kendi Wi-Fi'ı", if (WifiState.builtinWifiAvailable) "Kullanılabilir" else "Şu an yok"))
        val group = RadioGroup(this).apply { orientation = LinearLayout.VERTICAL }
        val ids = HashMap<Int, String>()
        opts.forEachIndexed { i, (key, label, note) ->
            val rb = RadioButton(this).apply { id = 1000 + i; text = "$label — $note"; textSize = 15f }
            ids[rb.id] = key
            group.addView(rb)
            if (key == cur) group.check(rb.id)
        }
        box.addView(group)
        val compat = CheckBox(this).apply {
            text = "Uyumluluk modu (YouTube / Play Store)"
            isChecked = NetworkStore.flag(this@MainActivity, NetworkStore.OPT_VPN_COMPAT)
            setPadding(0, dp(10), 0, 0)
        }
        box.addView(compat)
        box.addView(TextView(this).apply {
            text = "Telefonda başka ağ yokken bazı uygulamalar VPN'i görmez. Bu mod VPN'i onlara bağlı ağ olarak gösterir. Sorun çıkarsa kapat."
            textSize = 12f; setTextColor(SUB); setPadding(dp(32), 0, 0, 0)
        })
        box.addView(TextView(this).apply {
            text = "Uygulamaların gördüğü durum"; textSize = 13f; setTextColor(SUB); setPadding(0, dp(14), 0, dp(2))
        })
        box.addView(TextView(this).apply {
            text = networkDiagnosis(); textSize = 12f; typeface = Typeface.MONOSPACE; setTextColor(TEXT)
            setTextIsSelectable(true)
        })
        box.addView(TextView(this).apply {
            text = "Play Store indirmeleri \"Bekleniyor\"da kalıyorsa: Play Store → Profil → Ayarlar → " +
                "Ağ tercihleri → Uygulama indirme tercihi → \"Herhangi bir ağ üzerinden\". " +
                "Telefonda başka bir ağ yokken Android VPN'i ücretli bağlantı sayabilir."
            textSize = 12f; setTextColor(SUB); setPadding(0, dp(12), 0, dp(8))
        })
        val sc = ScrollView(this).apply { addView(box) }
        AlertDialog.Builder(this)
            .setTitle("VPN ve bağlantı türü")
            .setView(sc)
            .setPositiveButton("Kaydet") { _, _ ->
                val sel = ids[group.checkedRadioButtonId] ?: NetworkStore.SRC_AUTO
                if (compat.isChecked != NetworkStore.flag(this, NetworkStore.OPT_VPN_COMPAT)) {
                    val svc = service
                    if (svc != null) svc.setVpnCompat(compat.isChecked)
                    else NetworkStore.setFlag(this, NetworkStore.OPT_VPN_COMPAT, compat.isChecked)
                }
                if (sel != cur) {
                    val svc = service
                    if (svc != null) svc.setVpnSource(sel) else NetworkStore.setVpnSource(this, sel)
                }
            }
            .setNegativeButton("Kapat", null)
            .show()
    }

    private fun showLog() {
        val tv = TextView(this).apply {
            text = WifiState.logText()
            textSize = 10f
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            setPadding(dp(16), dp(8), dp(16), dp(8))
        }
        val sc = ScrollView(this).apply { addView(tv) }
        AlertDialog.Builder(this).setTitle("Günlük").setView(sc).setPositiveButton("Kapat", null).show()
        sc.post { sc.fullScroll(ScrollView.FOCUS_DOWN) }
    }
}
