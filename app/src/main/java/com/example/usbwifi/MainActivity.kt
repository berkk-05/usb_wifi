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
        Lang.init(this)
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
            .setTitle(loc("VPN izni", "VPN permission"))
            .setMessage(loc("USB Wi-Fi, telefonun internet trafiğini adaptöre yönlendirmek için Android'in VPN ", "USB Wi-Fi uses Android's VPN framework to route the phone's internet traffic ") +
                loc("altyapısını kullanır. Trafik telefondan başka bir yere gönderilmez.", "through the adapter. Traffic is not sent anywhere else."))
            .setPositiveButton(loc("Devam", "Continue")) { _, _ -> startActivityForResult(intent, REQ_VPN) }
            .setNegativeButton(loc("Şimdi değil", "Not now"), null)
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
            text = loc("USB adaptör · Linksys WUSB600N", "USB adapter · Linksys WUSB600N")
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
        onCard.addView(row(null, if (enabled) loc("Açık", "On") else loc("Kapalı", "Off"), null, titleBold = true, right = sw,
            onClick = { sw.isChecked = !sw.isChecked }))
        content.addCard(onCard)

        if (!enabled) {
            content.addView(TextView(this).apply {
                text = loc("Kullanılabilir ağları görmek için Wi-Fi'yi açın.", "Turn on Wi-Fi to see available networks.")
                textSize = 14f; setTextColor(SUB); setPadding(dp(22), dp(18), dp(22), 0)
            })
            return
        }

        if (st == Status.NO_ADAPTER || st == Status.STARTING) {
            content.addView(sectionHeader(if (st == Status.STARTING) loc("Adaptör hazırlanıyor…", "Preparing adapter…") else loc("Adaptör", "Adapter")))
            val c = card()
            c.addView(row(null,
                if (st == Status.STARTING) loc("Lütfen bekleyin", "Please wait") else loc("USB Wi-Fi adaptörünü takın", "Plug in the USB Wi-Fi adapter"),
                if (st == Status.STARTING) loc("Firmware yükleniyor ve radyo başlatılıyor", "Loading firmware and starting the radio")
                else loc("Takıldığında kayıtlı ağlara otomatik bağlanılır", "Connects to saved networks automatically when plugged in")))
            content.addCard(c)
        }

        if (WifiState.vpnPermissionNeeded) {
            val c = card()
            c.addView(row(null, loc("VPN izni gerekli", "VPN permission required"), loc("İnternetin adaptör üzerinden çalışması için dokunun", "Tap so internet can work through the adapter"),
                RED, onClick = { vpnAsked = false; askVpnIfNeeded() }))
            content.addCard(c)
        }

        // Mevcut ağ
        val cur = WifiState.currentSsid
        val active = cur != null && st in listOf(Status.CONNECTED, Status.CONNECTING, Status.OBTAINING_IP, Status.RECONNECTING)
        if (active) {
            content.addView(sectionHeader(loc("Mevcut ağ", "Current network")))
            val c = card()
            val sess = WifiLink.session
            val rssi = if (st == Status.CONNECTED && WifiLink.lastRssi > -128) WifiLink.lastRssi
                else WifiState.networksBySsid().firstOrNull { it.ssid == cur }?.rssi ?: -60
            val sub = when (st) {
                Status.CONNECTED -> if (WifiState.vpnPermissionNeeded) loc("Bağlandı · VPN izni bekleniyor", "Connected · waiting for VPN permission") else loc("Bağlandı", "Connected")
                Status.CONNECTING -> loc("Bağlanıyor…", "Connecting…")
                Status.OBTAINING_IP -> loc("IP adresi alınıyor…", "Getting IP address…")
                else -> loc("Yeniden bağlanıyor…", "Reconnecting…")
            }
            val gear = textButton("⚙") { showDetails(cur!!) }.apply { textSize = 22f; setTextColor(SUB) }
            c.addView(row(wifiIcon(rssi, sess?.open != true, ACCENT), cur!!, sub, ACCENT, titleBold = true, right = gear,
                onClick = { showDetails(cur) }))
            if (st == Status.CONNECTED && sess != null) {
                c.addView(TextView(this).apply {
                    text = "↓ %s   ↑ %s   ·   %s".format(speed(downKBs), speed(upKBs),
                        if (sess.ht) "Wi-Fi 4 (802.11n)" else "802.11g")
                    textSize = 12f; setTextColor(SUB); setPadding(dp(70), 0, dp(20), dp(10))
                })
                if (sess.open) {
                    c.addView(divider())
                    c.addView(row(null, loc("Giriş sayfasını aç", "Open sign-in page"),
                        loc("Kafe, otel gibi ağlarda internet için gerekebilir", "May be needed for internet in cafes, hotels etc."), onClick = { openSignInPage() }))
                }
            }
            content.addCard(c)
        }

        // Kullanılabilir ağlar
        val header = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        header.addView(sectionHeader(loc("Kullanılabilir ağlar", "Available networks")), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (WifiState.scanning) header.addView(TextView(this).apply {
            text = loc("Taranıyor…", "Scanning…"); textSize = 13f; setTextColor(SUB); setPadding(0, dp(18), dp(22), 0)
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
                sv?.authFailed == true -> loc("Kimlik doğrulama sorunu", "Authentication problem")
                sv != null -> if (sv.autoConnect) loc("Kaydedildi", "Saved") else loc("Kaydedildi · otomatik bağlanma kapalı", "Saved · auto-connect off")
                !n.supported && n.secured -> loc("${n.security} (desteklenmiyor)", "${n.security} (not supported)")
                else -> null
            }
            val subColor = if (err != null || sv?.authFailed == true) RED else SUB
            list.addView(row(wifiIcon(n.rssi, n.secured), n.ssid, sub, subColor,
                onClick = { onNetworkTap(n) },
                onLong = { onNetworkLong(n) }))
        }
        if (ordered.isEmpty()) {
            list.addView(row(null, if (WifiState.scanning || st == Status.STARTING) loc("Ağlar aranıyor…", "Searching for networks…") else loc("Ağ bulunamadı", "No networks found"), null))
        }
        list.addView(divider())
        list.addView(row(TextView(this).apply {
            text = "+"; textSize = 26f; setTextColor(SUB); gravity = Gravity.CENTER
        }, loc("Ağ ekle", "Add network"), null, onClick = { showAddNetwork() }))
        content.addCard(list)

        // Alt bağlantılar
        val more = card()
        more.addView(row(null, loc("Kayıtlı ağları yönet", "Manage saved networks"), loc("${saved.size} ağ", "${saved.size} network(s)"), onClick = { showSavedNetworks() }))
        more.addView(divider())
        more.addView(row(null, loc("Şimdi tara", "Scan now"), null, onClick = { service?.requestScan() }))
        more.addView(divider())
        more.addView(row(null, loc("VPN ve bağlantı türü", "VPN and connection type"), WifiState.vpnSourceInfo, onClick = { showVpnSettings() }))
        more.addView(divider())
        more.addView(row(null, loc("Gelişmiş", "Advanced"), loc("802.11n, Block Ack, tasarruf, bildirim", "802.11n, Block Ack, power saving, notification"), onClick = { showAdvanced() }))
        more.addView(divider())
        more.addView(row(null, loc("Günlük", "Log"), loc("Teknik ayrıntılar", "Technical details"), onClick = { showLog() }))
        more.addView(divider())
        more.addView(row(null, "Dil / Language", when (Lang.mode(this)) {
            "tr" -> "Türkçe"
            "en" -> "English"
            else -> loc("Otomatik (telefonun dili)", "Automatic (phone language)")
        }, onClick = { showLanguage() }))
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
                .setMessage(loc("Bu ağın güvenlik türü (${n.security}) henüz desteklenmiyor. Açık, WPA2-Kişisel ve WPA2-Kurumsal (PEAP) ağlar desteklenir.", "This network's security type (${n.security}) is not supported yet. Open, WPA2-Personal and WPA2-Enterprise (PEAP) networks are supported."))
                .setPositiveButton(loc("Tamam", "OK"), null).show()
            return
        }
        val sv = NetworkStore.get(this, n.ssid)
        if (n.isOpen) {
            when {
                sv == null -> showOpen(n)
                sv.open -> service?.connect(n, null)
                else -> AlertDialog.Builder(this).setTitle(n.ssid)       // şifreli kayıtlı, şimdi açık
                    .setMessage(loc("Bu ağı şifreli olarak kaydetmiştin ama şu an şifresiz görünüyor. Aynı adla açılmış sahte bir ağ olabilir, o yüzden bağlanılmadı.\n\nŞifreyi sen kaldırdıysan ağı unutup tekrar bağlan.",
                        "You saved this network with a password, but it is open now. It could be a fake network with the same name, so the app did not connect.\n\nIf you removed the password yourself, forget the network and connect again."))
                    .setPositiveButton(loc("Tamam", "OK"), null)
                    .setNegativeButton(loc("Ağı unut", "Forget network")) { _, _ -> confirmForget(n.ssid) }.show()
            }
            return
        }
        val err = WifiState.errors[n.ssid]
        val authErr = err == loc("Kimlik doğrulama sorunu", "Authentication problem") || err == loc("Kullanıcı adı veya şifre yanlış", "Wrong username or password") ||
            (err?.contains(loc("sertifika", "certificate"), ignoreCase = true) == true)
        if (sv != null && !sv.open && !sv.authFailed && !authErr && (!n.isEnterprise || sv.eap != null)) {
            service?.connect(n, null)
        } else if (n.isEnterprise) {
            showEnterprise(n)
        } else {
            showPassword(n)
        }
    }

    private fun onNetworkLong(n: ScanResult) {
        val sv = NetworkStore.get(this, n.ssid) ?: return
        val htNames = arrayOf(loc("genel ayar", "global setting"), loc("açık", "on"), loc("kapalı", "off"))
        val items = ArrayList<Pair<String, () -> Unit>>()
        items += loc("Bağlan", "Connect") to { onNetworkTap(n) }
        if (!n.isOpen) items += loc("Şifreyi değiştir", "Change password") to { if (n.isEnterprise) showEnterprise(n) else showPassword(n) }
        items += (if (sv.autoConnect) loc("Otomatik yeniden bağlanmayı kapat", "Turn off auto-reconnect") else loc("Otomatik yeniden bağlanmayı aç", "Turn on auto-reconnect")) to
            { service?.setAutoReconnect(n.ssid, !sv.autoConnect); Unit }
        items += "802.11n: ${htNames[sv.htMode.coerceIn(0, 2)]}" to { showHtMode(n.ssid, sv.htMode) }
        items += loc("Ağı unut", "Forget network") to { confirmForget(n.ssid) }
        AlertDialog.Builder(this).setTitle(n.ssid)
            .setItems(items.map { it.first as CharSequence }.toTypedArray()) { _, which -> items[which].second() }.show()
    }

    /** Bu ağ için 802.11n: bazı modemlerde 11n yavaş, bazılarında hızlı; ağ başına seçilir. */
    private fun showHtMode(ssid: String, current: Int) {
        val global = if (NetworkStore.flag(this, NetworkStore.OPT_HT)) loc("açık", "on") else loc("kapalı", "off")
        val opts = arrayOf<CharSequence>(loc("Genel ayarı kullan (şu an $global)", "Use global setting (currently $global)"), loc("Bu ağda açık", "On for this network"), loc("Bu ağda kapalı", "Off for this network"))
        AlertDialog.Builder(this).setTitle("802.11n · $ssid")
            .setSingleChoiceItems(opts, current.coerceIn(0, 2)) { d, which ->
                service?.setHtMode(ssid, which)
                d.dismiss()
            }
            .setNegativeButton(loc("İptal", "Cancel"), null)
            .show()
    }

    /** Dil seçimi: Otomatik (telefonun dili) / Türkçe / English */
    private fun showLanguage() {
        val modes = arrayOf("auto", "tr", "en")
        val names = arrayOf<CharSequence>(loc("Otomatik (telefonun dili)", "Automatic (phone language)"), "Türkçe", "English")
        AlertDialog.Builder(this).setTitle("Dil / Language")
            .setSingleChoiceItems(names, modes.indexOf(Lang.mode(this)).coerceAtLeast(0)) { d, which ->
                d.dismiss()
                if (modes[which] != Lang.mode(this)) {
                    Lang.setMode(this, modes[which])
                    service?.refreshNotification()
                    recreate()
                }
            }
            .setNegativeButton(loc("İptal", "Cancel"), null)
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

    /** Şifresiz ağ: uyarı göster, otomatik bağlanma varsayılan olarak kapalı. */
    private fun showOpen(n: ScanResult) {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(24), dp(8), dp(24), 0) }
        box.addView(TextView(this).apply {
            text = loc("Bu ağ şifresiz. HTTPS kullanmayan trafiğini yakındaki herkes görebilir.\n\nKafe, otel gibi yerlerde bağlandıktan sonra \"Giriş sayfasını aç\"a dokunman gerekebilir.",
                "This network has no password. Anyone nearby can see your traffic that isn't using HTTPS.\n\nIn cafes or hotels you may need to tap \"Open sign-in page\" after connecting.")
            textSize = 14f; setTextColor(TEXT)
        })
        val auto = CheckBox(this).apply { text = loc("Otomatik yeniden bağlan (önerilmez)", "Reconnect automatically (not recommended)"); isChecked = false }
        box.addView(auto)
        AlertDialog.Builder(this).setTitle(n.ssid).setView(box)
            .setPositiveButton(loc("Bağlan", "Connect")) { _, _ ->
                WifiState.errors.remove(n.ssid)
                service?.connectOpen(n, auto.isChecked)
            }
            .setNegativeButton(loc("İptal", "Cancel"), null)
            .show()
    }

    /** Kafe/otel giriş sayfası: HTTPS olmayan bir adres açılır ki ağ kendi sayfasına yönlendirebilsin. */
    private fun openSignInPage() {
        try { startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse("http://neverssl.com/"))) }
        catch (_: Exception) {
            AlertDialog.Builder(this).setMessage(loc("Tarayıcı bulunamadı", "No browser found")).setPositiveButton(loc("Tamam", "OK"), null).show()
        }
    }

    private fun showPassword(n: ScanResult) {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(24), dp(8), dp(24), 0) }
        WifiState.errors[n.ssid]?.let { e ->
            box.addView(TextView(this).apply { text = e; setTextColor(RED); textSize = 13f; setPadding(0, 0, 0, dp(8)) })
        }
        val pass = passwordField(loc("Şifre", "Password"))
        box.addView(pass)
        val show = CheckBox(this).apply { text = loc("Şifreyi göster", "Show password") }
        show.setOnCheckedChangeListener { _, on -> setPasswordVisible(pass, on) }
        box.addView(show)
        val auto = CheckBox(this).apply { text = loc("Otomatik yeniden bağlan", "Reconnect automatically"); isChecked = true }
        box.addView(auto)
        box.addView(TextView(this).apply {
            text = loc("Güvenlik: ${n.security} · ${if (n.is5GHz) "5 GHz" else "2.4 GHz"}", "Security: ${n.security} · ${if (n.is5GHz) "5 GHz" else "2.4 GHz"}")
            textSize = 12f; setTextColor(SUB); setPadding(0, dp(6), 0, 0)
        })
        AlertDialog.Builder(this)
            .setTitle(n.ssid)
            .setView(box)
            .setPositiveButton(loc("Bağlan", "Connect")) { _, _ ->
                val p = pass.text.toString()
                if (p.length !in 8..63) {
                    WifiState.errors[n.ssid] = loc("Şifre 8–63 karakter olmalı", "Password must be 8–63 characters")
                    WifiState.changed()
                } else {
                    WifiState.errors.remove(n.ssid)
                    service?.connect(n, p, auto.isChecked)
                }
            }
            .setNegativeButton(loc("İptal", "Cancel"), null)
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
        box.addView(label(loc("Kimlik (kullanıcı adı)", "Identity (username)")))
        val user = EditText(this).apply {
            hint = loc("ör. ogrenci_no veya ad@okul.edu.tr", "e.g. student_id or name@school.edu"); setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
            setText(old?.identity ?: "")
        }
        box.addView(user)
        box.addView(label(loc("Şifre", "Password")))
        val pass = passwordField(if (old != null) loc("Kayıtlı şifre için boş bırak", "Leave empty to keep saved password") else loc("Şifre", "Password"))
        box.addView(pass)
        val show = CheckBox(this).apply { text = loc("Şifreyi göster", "Show password") }
        show.setOnCheckedChangeListener { _, on -> setPasswordVisible(pass, on) }
        box.addView(show)
        box.addView(label(loc("Anonim kimlik (isteğe bağlı)", "Anonymous identity (optional)")))
        val anon = EditText(this).apply {
            hint = loc("boş bırakılabilir, ör. anonymous@okul.edu.tr", "can be left empty, e.g. anonymous@school.edu"); setSingleLine(true)
            setText(old?.anonIdentity ?: "")
        }
        box.addView(anon)
        val pin = CheckBox(this).apply {
            text = loc("Sunucu sertifikasını hatırla ve doğrula (önerilir)", "Remember and verify server certificate (recommended)"); isChecked = old?.pinCert ?: true
        }
        box.addView(pin)
        val certChanged = err?.contains(loc("sertifika", "certificate"), ignoreCase = true) == true
        val accept = CheckBox(this).apply { text = loc("Yeni sunucu sertifikasını kabul et", "Accept the new server certificate"); isChecked = false }
        if (certChanged) box.addView(accept)
        val auto = CheckBox(this).apply { text = loc("Otomatik yeniden bağlan", "Reconnect automatically"); isChecked = true }
        box.addView(auto)
        box.addView(TextView(this).apply {
            text = loc("Güvenlik: WPA2-Kurumsal · EAP: PEAP · Aşama 2: MSCHAPv2 · ${if (n.is5GHz) "5 GHz" else "2.4 GHz"}\n", "Security: WPA2-Enterprise · EAP: PEAP · Phase 2: MSCHAPv2 · ${if (n.is5GHz) "5 GHz" else "2.4 GHz"}\n") +
                loc("Sertifika ilk bağlantıda kaydedilir; sonra değişirse bağlanılmaz (sahte ağa karşı koruma).", "The certificate is saved on first connection; if it changes later, the app will not connect (protection against fake networks).")
            textSize = 12f; setTextColor(SUB); setPadding(0, dp(8), 0, 0)
        })
        AlertDialog.Builder(this)
            .setTitle(n.ssid)
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton(loc("Bağlan", "Connect")) { _, _ ->
                val u = user.text.toString().trim()
                val p = pass.text.toString().ifEmpty { old?.password ?: "" }
                if (u.isEmpty() || p.isEmpty()) {
                    WifiState.errors[n.ssid] = loc("Kullanıcı adı ve şifre gerekli", "Username and password required")
                    WifiState.changed()
                } else {
                    WifiState.errors.remove(n.ssid)
                    val cred = EapCredentials(u, p, anon.text.toString().trim(), null, pin.isChecked)
                    service?.connectEnterprise(n, cred, auto.isChecked, resetPin = certChanged && accept.isChecked)
                }
            }
            .setNegativeButton(loc("İptal", "Cancel"), null)
            .show()
    }

    private fun showAddNetwork() {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(24), dp(8), dp(24), 0) }
        val ssid = EditText(this).apply { hint = loc("Ağ adı (SSID)", "Network name (SSID)"); setSingleLine(true) }
        val pass = passwordField(loc("Şifre (WPA2-Kişisel)", "Password (WPA2-Personal)"))
        box.addView(ssid); box.addView(pass)
        box.addView(TextView(this).apply {
            text = loc("Gizli ağlar için de kullanılabilir.", "Also works for hidden networks."); textSize = 12f; setTextColor(SUB); setPadding(0, dp(6), 0, 0)
        })
        AlertDialog.Builder(this)
            .setTitle(loc("Ağ ekle", "Add network"))
            .setView(box)
            .setPositiveButton(loc("Kaydet", "Save")) { _, _ ->
                val s = ssid.text.toString().trim()
                val p = pass.text.toString()
                if (s.isNotEmpty() && p.length in 8..63) service?.connectHidden(s, p)
            }
            .setNegativeButton(loc("İptal", "Cancel"), null)
            .show()
    }

    private fun confirmForget(ssid: String) {
        AlertDialog.Builder(this)
            .setTitle(loc("Ağı unut", "Forget network"))
            .setMessage(loc("\"$ssid\" ve kayıtlı şifresi silinsin mi?", "Delete \"$ssid\" and its saved password?"))
            .setPositiveButton(loc("Unut", "Forget")) { _, _ -> service?.forget(ssid) ?: NetworkStore.forget(this, ssid); render() }
            .setNegativeButton(loc("İptal", "Cancel"), null)
            .show()
    }

    private fun showSavedNetworks() {
        val saved = NetworkStore.all(this)
        if (saved.isEmpty()) {
            AlertDialog.Builder(this).setTitle(loc("Kayıtlı ağlar", "Saved networks")).setMessage(loc("Kayıtlı ağ yok.", "No saved networks."))
                .setPositiveButton(loc("Tamam", "OK"), null).show()
            return
        }
        val items = saved.map { n ->
            n.ssid + (if (!n.autoConnect) loc("  (otomatik bağlanma kapalı)", "  (auto-connect off)") else "") +
                (if (n.authFailed) loc("  · kimlik doğrulama sorunu", "  · authentication problem") else "")
        }.toTypedArray<CharSequence>()
        AlertDialog.Builder(this)
            .setTitle(loc("Kayıtlı ağlar", "Saved networks"))
            .setItems(items) { _, which -> confirmForget(saved[which].ssid) }
            .setNegativeButton(loc("Kapat", "Close"), null)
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
        val quality = when (WifiIcon.levelFor(rssi)) { 4 -> loc("Çok iyi", "Excellent"); 3 -> loc("İyi", "Good"); 2 -> loc("Orta", "Fair"); 1 -> loc("Zayıf", "Weak"); else -> loc("Çok zayıf", "Very weak") }
        item(loc("Sinyal gücü", "Signal strength"), "$quality ($rssi dBm)")
        if (s != null && WifiState.status == Status.CONNECTED) {
            item(loc("Bağlantı hızı", "Link speed"), loc("Gönderim ${WifiLink.txRateDesc()} · alım ${WifiLink.rxRateDesc}", "Transmit ${WifiLink.txRateDesc()} · receive ${WifiLink.rxRateDesc}"))
            item(loc("Wi-Fi standardı", "Wi-Fi standard"), if (s.ht) "Wi-Fi 4 (802.11n${if (s.streams >= 2) ", 2x2" else ""})" else "802.11g")
            item(loc("Frekans", "Frequency"), (if (s.channel > 14) "5 GHz" else "2.4 GHz") + loc(" · kanal ${s.channel}", " · channel ${s.channel}"))
            item(loc("Güvenlik", "Security"), if (s.open) loc("Açık (şifresiz)", "Open (no password)") else r?.security ?: loc("WPA2-Kişisel", "WPA2-Personal"))
            item(loc("IP adresi", "IP address"), Net.ipToString(s.ip) + "/" + s.prefixLength())
            item(loc("Ağ geçidi", "Gateway"), Net.ipToString(s.gateway))
            item("DNS", s.dns.joinToString { Net.ipToString(it) }.ifEmpty { Net.ipToString(s.gateway) })
            item("Router (BSSID)", Ieee80211.macToString(s.bssid))
            item(loc("Veri", "Data"), "↓ %.1f MB  ↑ %.1f MB".format(WifiLink.rxBytes / 1048576.0, WifiLink.txBytes / 1048576.0) +
                if (WifiLink.reconnects > 0) loc("  · ${WifiLink.reconnects} kez yeniden bağlandı", "  · reconnected ${WifiLink.reconnects} time(s)") else "")
        } else if (r != null) {
            item(loc("Frekans", "Frequency"), (if (r.is5GHz) "5 GHz" else "2.4 GHz") + loc(" · kanal ${r.channel}", " · channel ${r.channel}"))
            item(loc("Güvenlik", "Security"), r.security)
        }
        item(loc("MAC adresi (adaptör)", "MAC address (adapter)"), WifiState.mac ?: "-")
        var autoBox: CheckBox? = null
        if (sv != null) {
            autoBox = CheckBox(this).apply { text = loc("Otomatik yeniden bağlan", "Reconnect automatically"); isChecked = sv.autoConnect; setPadding(0, dp(10), 0, 0) }
            box.addView(autoBox)
        }
        val sc = ScrollView(this).apply { addView(box) }
        val b = AlertDialog.Builder(this)
            .setTitle(ssid)
            .setView(sc)
            .setPositiveButton(loc("Kapat", "Close")) { _, _ ->
                autoBox?.let { if (it.isChecked != sv!!.autoConnect) service?.setAutoReconnect(ssid, it.isChecked) }
            }
        if (sv != null) b.setNegativeButton(loc("Unut", "Forget")) { _, _ -> confirmForget(ssid) }
        if (WifiState.currentSsid == ssid && WifiState.status != Status.IDLE)
            b.setNeutralButton(loc("Bağlantıyı kes", "Disconnect")) { _, _ -> service?.disconnect() }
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
        val ht = opt(NetworkStore.OPT_HT, loc("802.11n (Wi-Fi 4) — deneysel", "802.11n (Wi-Fi 4) — experimental"), loc("Kapalıyken 802.11g kullanılır (bu adaptörde şu an daha hızlı).", "When off, 802.11g is used (currently faster on this adapter)."))
        val ba = opt(NetworkStore.OPT_BLOCKACK, loc("Block Ack (paket kümeleme)", "Block Ack (packet aggregation)"), loc("Router'ın paketleri kümeleyerek göndermesine izin verir.", "Lets the router send packets in aggregated batches."))
        val bg = opt(NetworkStore.OPT_BGSCAN, loc("Bağlıyken tara", "Scan while connected"), loc("Ekran açıkken ve trafik azken diğer kanallara kısa süre bakar.", "Briefly checks other channels while the screen is on and traffic is low."))
        val ps = opt(NetworkStore.OPT_POWERSAVE, loc("Ekran kapalıyken tasarruf", "Power saving with screen off"), loc("Ekran kapanınca adaptör tek antene geçer ve komşu ağları dinlemez; daha az ısınır. Bildirimler gelmeye devam eder.", "When the screen is off, the adapter switches to one antenna and ignores nearby networks, so it runs cooler. Notifications still arrive."))
        val qn = opt(NetworkStore.OPT_QUIET_NOTIF, loc("Bildirimi gizle", "Hide notification"), loc("Bildirim simgesi durum çubuğundan kalkar, bildirim listenin en altına küçülür ve hız göstermez. Android arka planda çalışan uygulamalar için bildirimi zorunlu tuttuğu için tamamen kaldırılamaz.", "Removes the status bar icon and shrinks the notification to the bottom of the list without speed info. It can't be removed completely because Android requires a notification for apps running in the background."))
        AlertDialog.Builder(this)
            .setTitle(loc("Gelişmiş", "Advanced"))
            .setView(box)
            .setPositiveButton(loc("Kaydet", "Save")) { _, _ ->
                val changed = ht.isChecked != NetworkStore.flag(this, NetworkStore.OPT_HT) ||
                    ba.isChecked != NetworkStore.flag(this, NetworkStore.OPT_BLOCKACK)
                NetworkStore.setFlag(this, NetworkStore.OPT_HT, ht.isChecked)
                NetworkStore.setFlag(this, NetworkStore.OPT_BLOCKACK, ba.isChecked)
                NetworkStore.setFlag(this, NetworkStore.OPT_BGSCAN, bg.isChecked)
                NetworkStore.setFlag(this, NetworkStore.OPT_POWERSAVE, ps.isChecked)
                if (qn.isChecked != NetworkStore.flag(this, NetworkStore.OPT_QUIET_NOTIF)) {
                    NetworkStore.setFlag(this, NetworkStore.OPT_QUIET_NOTIF, qn.isChecked)
                    service?.refreshNotification()
                }
                if (changed && WifiState.status == Status.CONNECTED) service?.reconnectNow()
            }
            .setNegativeButton(loc("İptal", "Cancel"), null)
            .show()
    }

    /** Uygulamaların gördüğü ağ durumu (YouTube / Play Store sorunlarını teşhis için). */
    @Suppress("DEPRECATION")
    private fun networkDiagnosis(): String {
        val cm = getSystemService(CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return loc("ConnectivityManager yok", "No ConnectivityManager")
        val sb = StringBuilder()
        val n = cm.activeNetwork
        val c = n?.let { cm.getNetworkCapabilities(it) }
        if (c == null) {
            sb.append(loc("Etkin ağ: yok\n", "Active network: none\n"))
        } else {
            val tr = mutableListOf<String>()
            if (c.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) tr += "VPN"
            if (c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) tr += "Wi-Fi"
            if (c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) tr += loc("Mobil", "Cellular")
            if (c.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) tr += "Ethernet"
            fun yn(cap: Int) = if (c.hasCapability(cap)) loc("evet", "yes") else loc("HAYIR", "NO")
            sb.append(loc("Etkin ağ: ${tr.joinToString(" + ").ifEmpty { "?" }}\n", "Active network: ${tr.joinToString(" + ").ifEmpty { "?" }}\n"))
            sb.append(loc("İnternet: ${yn(NetworkCapabilities.NET_CAPABILITY_INTERNET)}\n", "Internet: ${yn(NetworkCapabilities.NET_CAPABILITY_INTERNET)}\n"))
            sb.append(loc("Doğrulandı: ${yn(NetworkCapabilities.NET_CAPABILITY_VALIDATED)}\n", "Validated: ${yn(NetworkCapabilities.NET_CAPABILITY_VALIDATED)}\n"))
            sb.append(loc("Sınırsız (ücretsiz): ${yn(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)}\n", "Unmetered: ${yn(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)}\n"))
        }
        sb.append(loc("Ücretli sayılıyor: ${if (cm.isActiveNetworkMetered) "evet" else "hayır"}\n", "Treated as metered: ${if (cm.isActiveNetworkMetered) "yes" else "no"}\n"))
        val info = cm.activeNetworkInfo
        sb.append(loc("Eski API (NetworkInfo): ", "Legacy API (NetworkInfo): ") +
            (info?.let { loc("${it.typeName}, ${if (it.isConnected) "bağlı" else "bağlı değil"}", "${it.typeName}, ${if (it.isConnected) "connected" else "not connected"}") } ?: loc("YOK", "NONE")))
        return sb.toString()
    }

    private fun showVpnSettings() {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(24), dp(8), dp(24), 0) }
        box.addView(TextView(this).apply {
            text = loc("Uygulamalara bildirilecek bağlantı türü. Trafik her durumda USB Wi-Fi'dan geçer; ", "The connection type reported to apps. Traffic always goes through USB Wi-Fi; ") +
                loc("bu seçim yalnızca sistemin ve uygulamaların bağlantıyı nasıl gördüğünü belirler.", "this only changes how the system and apps see the connection.")
            textSize = 13f; setTextColor(SUB); setPadding(0, 0, 0, dp(8))
        })
        val cur = NetworkStore.vpnSource(this)
        val opts = listOf(
            Triple(NetworkStore.SRC_AUTO, loc("Otomatik", "Automatic"), loc("Önerilen", "Recommended")),
            Triple(NetworkStore.SRC_CELL, loc("Mobil veri", "Mobile data"), if (WifiState.cellularAvailable) loc("Kullanılabilir", "Available") else loc("Şu an yok (SIM / mobil veri kapalı)", "Not available (no SIM / mobile data off)")),
            Triple(NetworkStore.SRC_WIFI, loc("Telefonun kendi Wi-Fi'ı", "Phone's built-in Wi-Fi"), if (WifiState.builtinWifiAvailable) loc("Kullanılabilir", "Available") else loc("Şu an yok", "Not available")))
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
            text = loc("Uyumluluk modu (YouTube / Play Store)", "Compatibility mode (YouTube / Play Store)")
            isChecked = NetworkStore.flag(this@MainActivity, NetworkStore.OPT_VPN_COMPAT)
            setPadding(0, dp(10), 0, 0)
        }
        box.addView(compat)
        box.addView(TextView(this).apply {
            text = loc("Telefonda başka ağ yokken bazı uygulamalar VPN'i görmez. Bu mod VPN'i onlara bağlı ağ olarak gösterir. Sorun çıkarsa kapat.", "With no other network on the phone, some apps don't see the VPN. This mode shows it to them as a connected network. Turn it off if it causes problems.")
            textSize = 12f; setTextColor(SUB); setPadding(dp(32), 0, 0, 0)
        })
        box.addView(TextView(this).apply {
            text = loc("Uygulamaların gördüğü durum", "What apps see"); textSize = 13f; setTextColor(SUB); setPadding(0, dp(14), 0, dp(2))
        })
        box.addView(TextView(this).apply {
            text = networkDiagnosis(); textSize = 12f; typeface = Typeface.MONOSPACE; setTextColor(TEXT)
            setTextIsSelectable(true)
        })
        box.addView(TextView(this).apply {
            text = loc("Play Store indirmeleri \"Bekleniyor\"da kalıyorsa: Play Store → Profil → Ayarlar → ", "If Play Store downloads stay \"Pending\": Play Store → Profile → Settings → ") +
                loc("Ağ tercihleri → Uygulama indirme tercihi → \"Herhangi bir ağ üzerinden\". ", "Network preferences → App download preference → \"Over any network\". ") +
                loc("Telefonda başka bir ağ yokken Android VPN'i ücretli bağlantı sayabilir.", "With no other network on the phone, Android may treat the VPN as metered.")
            textSize = 12f; setTextColor(SUB); setPadding(0, dp(12), 0, dp(8))
        })
        val sc = ScrollView(this).apply { addView(box) }
        AlertDialog.Builder(this)
            .setTitle(loc("VPN ve bağlantı türü", "VPN and connection type"))
            .setView(sc)
            .setPositiveButton(loc("Kaydet", "Save")) { _, _ ->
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
            .setNegativeButton(loc("Kapat", "Close"), null)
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
        AlertDialog.Builder(this).setTitle(loc("Günlük", "Log")).setView(sc).setPositiveButton(loc("Kapat", "Close"), null).show()
        sc.post { sc.fullScroll(ScrollView.FOCUS_DOWN) }
    }
}
