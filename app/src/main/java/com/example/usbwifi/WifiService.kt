package com.example.usbwifi

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.PowerManager
import com.example.usbwifi.WifiState.Status

/**
 * USB Wi-Fi'nin "beyni": ön planda çalışan VPN servisi.
 *  - Adaptör takılınca açılır, kayıtlı ağlara kendiliğinden bağlanır
 *  - Bağlantı koparsa (gevşek USB, router) yeniden bağlanır
 *  - Telefonun IPv4 trafiğini VPN arayüzü üzerinden adaptöre yönlendirir
 * Tüm adaptör işlemleri tek bir kontrol iş parçacığında sırayla yürütülür.
 */
class WifiService : VpnService() {

    companion object {
        const val ACTION_START = "com.example.usbwifi.START"
        const val ACTION_DISCONNECT = "com.example.usbwifi.DISCONNECT"
        const val ACTION_WIFI_OFF = "com.example.usbwifi.WIFI_OFF"
        const val ACTION_USB_PERMISSION = "com.example.usbwifi.SVC_USB_PERMISSION"
        const val CHANNEL_ID = "usbwifi"
        /** Gizli bildirim kanalı: durum çubuğunda simge yok, bildirim listesinin en altında küçük durur */
        const val CHANNEL_MIN = "usbwifi_min"
        const val NOTIF_ID = 1

        /** Adaptör çıkarıldıktan sonra VPN'in açık tutulacağı süre (gevşek kablo için). */
        const val DETACH_GRACE_MS = 20_000L
        /** Adaptör yokken servisin kapanmadan bekleyeceği süre. */
        const val NO_ADAPTER_STOP_MS = 60_000L

        @Volatile var instance: WifiService? = null
            private set

        fun start(ctx: Context) {
            val i = Intent(ctx, WifiService::class.java).setAction(ACTION_START)
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }
    }

    private lateinit var usbManager: UsbManager
    private lateinit var connector: Connector
    private lateinit var ctlThread: HandlerThread
    private lateinit var ctl: Handler
    private val main = Handler(Looper.getMainLooper())

    @Volatile private var adapter: Adapter? = null
    /** Artırıldığında süren bağlantı/tarama işlemleri iptal edilir. */
    @Volatile private var opGen = 0
    @Volatile private var uiVisible = 0
    @Volatile private var lastScan = 0L
    @Volatile private var permissionRequested = false

    /** Kullanıcının elle bağlantısını kestiği ağ (otomatik bağlanmada atlanır). */
    @Volatile private var userDisconnected: String? = null
    /** Bağlı olunan / yeniden bağlanılacak ağ. */
    @Volatile private var target: ScanResult? = null
    @Volatile private var targetPmk: ByteArray? = null
    @Volatile private var targetEap: EapCredentials? = null
    @Volatile private var reconnectAttempts = 0
    @Volatile private var detachedAt = 0L
    @Volatile private var noAdapterSince = 0L
    @Volatile private var lastTraffic = 0L
    // Ekran kapalı tasarruf modu
    private var screenOffSince = 0L
    // Router cevap vermediğinde adaptörü yeniden başlatma (söküp takmanın yazılım karşılığı)
    private var lastAdapterReset = 0L

    // ---- VPN alt ağı (uygulamalara bildirilen bağlantı türü) ----
    private var cm: ConnectivityManager? = null
    private val cellNets = java.util.concurrent.CopyOnWriteArrayList<Network>()
    private val wifiNets = java.util.concurrent.CopyOnWriteArrayList<Network>()
    private val cellCb = trackerFor(cellNets)
    private val wifiCb = trackerFor(wifiNets)
    private val vpnNets = java.util.concurrent.CopyOnWriteArrayList<Network>()
    private val vpnCb = trackerFor(vpnNets)

    private fun trackerFor(list: MutableList<Network>) = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            if (!list.contains(network)) list.add(network)
            main.post { applyUnderlying() }
        }
        override fun onLost(network: Network) {
            list.remove(network)
            main.post { applyUnderlying() }
        }
    }

    private fun registerTrackers() {
        val c = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        cm = c
        // Varsayılan istek NOT_VPN içerir: kendi VPN'imiz listeye girmez
        fun req(t: Int) = NetworkRequest.Builder()
            .addTransportType(t)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        try { c.registerNetworkCallback(req(NetworkCapabilities.TRANSPORT_CELLULAR), cellCb) } catch (e: Exception) { log(loc("Mobil veri izlenemiyor: ${e.message}", "Cannot monitor mobile data: ${e.message}")) }
        try { c.registerNetworkCallback(req(NetworkCapabilities.TRANSPORT_WIFI), wifiCb) } catch (e: Exception) { log(loc("Dahili Wi-Fi izlenemiyor: ${e.message}", "Cannot monitor built-in Wi-Fi: ${e.message}")) }
        // Kendi VPN ağımız (aynı anda yalnızca bir VPN çalışabilir)
        try {
            c.registerNetworkCallback(NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_VPN)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build(), vpnCb)
        } catch (e: Exception) { log(loc("VPN ağı izlenemiyor: ${e.message}", "Cannot monitor VPN network: ${e.message}")) }
    }

    private fun unregisterTrackers() {
        val c = cm ?: return
        try { c.unregisterNetworkCallback(cellCb) } catch (_: Exception) {}
        try { c.unregisterNetworkCallback(wifiCb) } catch (_: Exception) {}
        try { c.unregisterNetworkCallback(vpnCb) } catch (_: Exception) {}
    }

    /**
     * VPN'in "altındaki" ağ. null = sistem kendisi seçsin.
     * Seçilen kaynak telefonda yoksa null döner (otomatiğe düşer).
     */
    private fun underlyingNetworks(): Array<Network>? = baseUnderlying() ?: selfUnderlying()

    /** Seçilen gerçek ağ (mobil veri / dahili Wi-Fi); yoksa null. */
    private fun baseUnderlying(): Array<Network>? = when (NetworkStore.vpnSource(this)) {
        NetworkStore.SRC_CELL -> cellNets.firstOrNull()?.let { arrayOf(it) }
        NetworkStore.SRC_WIFI -> wifiNets.firstOrNull()?.let { arrayOf(it) }
        else -> null
    }

    /**
     * Uyumluluk modu: altta gerçek ağ yokken Android, eski getActiveNetworkInfo()
     * çağrısına null döner ve YouTube / indirme servisleri "internet yok" der.
     * VPN'in kendisini alt ağ olarak bildirince bu çağrı VPN'i "bağlı" döndürür.
     */
    private fun selfUnderlying(): Array<Network>? {
        if (!NetworkStore.flag(this, NetworkStore.OPT_VPN_COMPAT)) return null
        if (!WifiLink.bridging) return null
        return vpnNets.firstOrNull()?.let { arrayOf(it) }
    }

    private fun describeSource(): String {
        val src = NetworkStore.vpnSource(this)
        val u = underlyingNetworks()
        return when (src) {
            NetworkStore.SRC_CELL -> if (u != null) loc("Mobil veri", "Mobile data") else loc("Mobil veri (bulunamadı → otomatik)", "Mobile data (not found → automatic)")
            NetworkStore.SRC_WIFI -> if (u != null) loc("Dahili Wi-Fi", "Built-in Wi-Fi") else loc("Dahili Wi-Fi (bulunamadı → otomatik)", "Built-in Wi-Fi (not found → automatic)")
            else -> if (u != null) loc("Otomatik · uyumluluk modu", "Automatic · compatibility mode") else loc("Otomatik", "Automatic")
        }
    }

    /** Seçimi (ve ağ durumu değişikliklerini) çalışan VPN'e uygular. */
    private fun applyUnderlying() {
        WifiState.cellularAvailable = cellNets.isNotEmpty()
        WifiState.builtinWifiAvailable = wifiNets.isNotEmpty()
        WifiState.vpnSourceInfo = describeSource()
        if (WifiLink.bridging) {
            try { setUnderlyingNetworks(underlyingNetworks()) } catch (e: Exception) { log(loc("Alt ağ ayarlanamadı: ${e.message}", "Could not set underlying network: ${e.message}")) }
        }
        WifiState.changed()
    }

    /** Ekrandan: uyumluluk modunu aç/kapat. */
    fun setVpnCompat(on: Boolean) {
        NetworkStore.setFlag(this, NetworkStore.OPT_VPN_COMPAT, on)
        log(loc("VPN uyumluluk modu: ${if (on) "açık" else "kapalı"}", "VPN compatibility mode: ${if (on) "on" else "off"}"))
        main.post { applyUnderlying() }
    }

    /** Ekrandan: VPN kaynağını değiştir. */
    fun setVpnSource(src: String) {
        NetworkStore.setVpnSource(this, src)
        log(loc("VPN kaynağı: ${describeSource()}", "VPN source: ${describeSource()}"))
        main.post { applyUnderlying() }
    }

    private fun log(s: String) = WifiState.log(s)
    private fun set(s: Status, ssid: String? = WifiState.currentSsid) { WifiState.set(s, ssid); updateNotification() }

    // ---------------- Yaşam döngüsü ----------------

    override fun onCreate() {
        super.onCreate()
        Lang.init(this)
        instance = this
        usbManager = getSystemService(Context.USB_SERVICE) as UsbManager
        ctlThread = HandlerThread("wifi-kontrol").apply { start() }
        ctl = Handler(ctlThread.looper)
        connector = Connector(this) { false }
        NetworkStore.migrateLegacy(this)

        createChannel()
        try {
            startForeground(NOTIF_ID, buildNotification())
        } catch (e: Exception) {
            log(loc("Bildirim gösterilemedi: ${e.message}", "Could not show notification: ${e.message}"))
        }

        val f = IntentFilter(UsbManager.ACTION_USB_DEVICE_DETACHED).apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(ACTION_USB_PERMISSION)
        }
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(usbReceiver, f, Context.RECEIVER_EXPORTED)
        else registerReceiver(usbReceiver, f)

        WifiLink.onLinkLost = { reason, detached -> ctl.post { onLinkLost(reason, detached) } }
        WifiLink.beaconSink = { frame, ch -> connector.parseBeacon(frame.data, frame.rssi, ch) }
        WifiState.addListener(stateListener)
        registerTrackers()
        applyUnderlying()

        ctl.post { ensureAdapter() }
        ctl.postDelayed(tick, 1000)
        main.postDelayed(notifTick, 2000)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_DISCONNECT -> disconnect()
            ACTION_WIFI_OFF -> setEnabled(false)
            else -> ctl.post { ensureAdapter() }
        }
        return START_STICKY
    }

    override fun onRevoke() {
        log(loc("VPN izni kaldırıldı", "VPN permission revoked"))
        ctl.post { userDisconnect() }
    }

    override fun onDestroy() {
        instance = null
        WifiState.removeListener(stateListener)
        main.removeCallbacksAndMessages(null)
        try { unregisterReceiver(usbReceiver) } catch (_: Exception) {}
        unregisterTrackers()
        opGen++
        ctl.post {
            WifiLink.endSession()
            WifiLink.closeTun()
            closeAdapter()
        }
        ctlThread.quitSafely()
        if (WifiState.status != Status.OFF) WifiState.set(Status.NO_ADAPTER, null)
        super.onDestroy()
    }

    // ---------------- Ekranın çağırdığı komutlar ----------------

    fun setUiVisible(visible: Boolean) {
        uiVisible = if (visible) uiVisible + 1 else maxOf(0, uiVisible - 1)
        if (visible) requestScan()
    }

    fun requestScan() = ctl.post { scanNow(force = true) }

    /** Mevcut ağa yeniden bağlanır (ayar değişikliği sonrası). */
    /** 802.11n ağa özel ayarı (0 genel, 1 açık, 2 kapalı); bu ağa bağlıysak yeniden bağlanır. */
    fun setHtMode(ssid: String, mode: Int) {
        NetworkStore.update(this, ssid) { it.htMode = mode }
        if (WifiState.status == Status.CONNECTED && WifiState.currentSsid == ssid) reconnectNow()
    }

    fun reconnectNow() {
        val t = target ?: return
        connect(t, null)
    }

    fun setEnabled(on: Boolean) {
        NetworkStore.setWifiEnabled(this, on)
        opGen++
        ctl.post {
            if (on) {
                userDisconnected = null
                ensureAdapter()
            } else {
                userDisconnect()
                closeAdapter()
                WifiState.scan.clear()
                set(Status.OFF, null)
            }
        }
    }

    /** Kayıtlı ağa (veya şifre verilirse yeni ağa) bağlan. */
    fun connect(r: ScanResult, password: String?, autoReconnect: Boolean = true) {
        opGen++
        val gen = opGen
        ctl.post {
            if (gen != opGen) return@post
            val saved = NetworkStore.get(this, r.ssid)
            val pmk = if (password != null) {
                set(Status.CONNECTING, r.ssid)
                Wpa2.pmk(password, r.ssid)
            } else {
                saved?.pmk ?: run { log(loc("Kayıt bulunamadı: ${r.ssid}", "No saved entry: ${r.ssid}")); return@post }
            }
            userDisconnected = null
            doConnect(r, pmk, isNew = password != null, autoReconnect = autoReconnect, gen = gen,
                eap = if (password == null) saved?.eap else null)
        }
    }

    /** Şifresiz (açık) ağa bağlan. */
    fun connectOpen(r: ScanResult, autoReconnect: Boolean = false) {
        opGen++
        val gen = opGen
        ctl.post {
            if (gen != opGen) return@post
            userDisconnected = null
            doConnect(r, ByteArray(0), isNew = true, autoReconnect = autoReconnect, gen = gen)
        }
    }

    /** Kurumsal (WPA2-Enterprise, PEAP-MSCHAPv2) ağa bağlan. */
    fun connectEnterprise(r: ScanResult, cred: EapCredentials, autoReconnect: Boolean = true, resetPin: Boolean = false) {
        opGen++
        val gen = opGen
        ctl.post {
            if (gen != opGen) return@post
            set(Status.CONNECTING, r.ssid)
            userDisconnected = null
            // Aynı ağ için daha önce kaydedilmiş sertifika parmak izi korunur
            if (cred.certPin == null && !resetPin) cred.certPin = NetworkStore.get(this, r.ssid)?.eap?.certPin
            if (resetPin) log(loc("Sunucu sertifikası kaydı sıfırlandı; yeni sertifika kaydedilecek", "Saved server certificate cleared; the new one will be saved"))
            doConnect(r, ByteArray(0), isNew = true, autoReconnect = autoReconnect, gen = gen, eap = cred)
        }
    }

    /** Gizli ağ ekle: önce yönlendirilmiş probe ile bul, sonra bağlan. */
    fun connectHidden(ssid: String, password: String) {
        opGen++
        val gen = opGen
        ctl.post {
            val a = adapter ?: run { WifiState.errors[ssid] = loc("Adaptör hazır değil", "Adapter not ready"); WifiState.changed(); return@post }
            set(Status.CONNECTING, ssid)
            if (WifiLink.linkUp) endCurrent()
            val pmk = Wpa2.pmk(password, ssid)
            WifiState.scanning = true; WifiState.changed()
            connector.scan(a.radio, Connector.CHANNELS_24 + Connector.CHANNELS_5, 80, listOf(ssid))
            WifiState.scanning = false
            val r = WifiState.scan.values.filter { it.ssid == ssid && !it.isOpen }.maxByOrNull { it.rssi }
            if (r == null) {
                WifiState.errors[ssid] = loc("Ağ bulunamadı", "No networks found")
                set(Status.IDLE, null)
                return@post
            }
            doConnect(r, pmk, isNew = true, autoReconnect = true, gen = gen, hidden = true)
        }
    }

    fun disconnect() {
        opGen++
        ctl.post { userDisconnect() }
    }

    fun forget(ssid: String) {
        ctl.post {
            if (WifiState.currentSsid == ssid && WifiState.status != Status.IDLE) userDisconnect()
            NetworkStore.forget(this, ssid)
            WifiState.errors.remove(ssid)
            WifiState.changed()
        }
    }

    fun setAutoReconnect(ssid: String, on: Boolean) {
        NetworkStore.update(this, ssid) { it.autoConnect = on }
        WifiState.changed()
    }

    /** Ekran VPN iznini aldıktan sonra çağırır. */
    fun onVpnPermissionGranted() {
        WifiState.vpnPermissionNeeded = false
        ctl.post { if (WifiLink.linkUp && !WifiLink.bridging) establishVpn() }
    }

    // ---------------- Adaptör ----------------

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            @Suppress("DEPRECATION")
            val dev = intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)
            val ours = dev == null || (dev.vendorId == Connector.VID && dev.productId == Connector.PID)
            if (!ours) return
            when (intent.action) {
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    log(loc("🔌 Adaptör çıkarıldı", "🔌 Adapter unplugged"))
                    if (WifiLink.linkUp) WifiLink.linkLost(loc("adaptör çıkarıldı", "adapter unplugged"), usbDetached = true)
                    else ctl.post { closeAdapter(); if (WifiState.status != Status.OFF) set(Status.NO_ADAPTER) }
                }
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> ctl.postDelayed({ ensureAdapter() }, 500)
                ACTION_USB_PERMISSION -> { permissionRequested = false; ctl.post { ensureAdapter() } }
            }
        }
    }

    private fun closeAdapter() {
        adapter?.close()
        adapter = null
    }

    /** Adaptör takılı ve Wi-Fi açıksa adaptörü hazırlar. Kontrol iş parçacığında çalışır. */
    private fun ensureAdapter() {
        if (!NetworkStore.wifiEnabled(this)) { set(Status.OFF, null); return }
        if (adapter != null && !adapter!!.closed) return
        val dev = Connector.findDevice(usbManager)
        if (dev == null) {
            if (WifiState.status != Status.RECONNECTING) set(Status.NO_ADAPTER, null)
            if (noAdapterSince == 0L) noAdapterSince = System.currentTimeMillis()
            return
        }
        noAdapterSince = 0L
        if (!usbManager.hasPermission(dev)) {
            if (!permissionRequested) {
                permissionRequested = true
                val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
                usbManager.requestPermission(dev, PendingIntent.getBroadcast(this, 0,
                    Intent(ACTION_USB_PERMISSION).setPackage(packageName), flags))
                log(loc("USB izni isteniyor", "Requesting USB permission"))
            }
            return
        }
        if (WifiState.status != Status.RECONNECTING) set(Status.STARTING, null)
        adapter = try {
            connector.openAdapter(usbManager, dev)
        } catch (e: Exception) {
            log(loc("Adaptör açılamadı: ${e.message}", "Could not open adapter: ${e.message}"))
            null
        }
        if (adapter == null) { set(Status.NO_ADAPTER, null); return }
        if (WifiState.status == Status.RECONNECTING) {
            reconnect()
        } else {
            set(Status.IDLE, null)
            scanNow(force = true)
            autoConnect()
        }
    }

    // ---------------- Tarama ----------------

    /** Periyodik iş: tarama, otomatik bağlanma, zaman aşımları. */
    private val tick = object : Runnable {
        override fun run() {
            try {
                val now = System.currentTimeMillis()
                // Adaptör çıkarıldıysa ve geri gelmediyse VPN'i kapat (telefon mobil veriye döner)
                if (WifiState.status == Status.RECONNECTING && detachedAt > 0 && now - detachedAt > DETACH_GRACE_MS) {
                    log(loc("Adaptör geri takılmadı, VPN kapatılıyor", "Adapter not plugged back in, closing VPN"))
                    detachedAt = 0
                    WifiLink.endSession()
                    WifiLink.closeTun()
                    set(Status.NO_ADAPTER, null)
                }
                // Uzun süre adaptör yoksa servisi kapat (adaptör takılınca yeniden başlar)
                if (adapter == null && !WifiLink.bridging && WifiState.status != Status.RECONNECTING &&
                    noAdapterSince > 0 && now - noAdapterSince > NO_ADAPTER_STOP_MS && uiVisible == 0) {
                    log(loc("Adaptör yok, servis duruyor", "No adapter, stopping service"))
                    stopSelf()
                    return
                }
                if (adapter == null && WifiState.status != Status.OFF) ensureAdapter()
                updatePowerSave(now)
                when (WifiState.status) {
                    Status.IDLE -> {
                        val interval = if (uiVisible > 0) 10_000 else 30_000
                        val haveSaved = NetworkStore.all(this@WifiService).any { it.autoConnect && !it.authFailed }
                        if (now - lastScan > interval && (uiVisible > 0 || haveSaved)) {
                            scanNow(force = false)
                            autoConnect()
                        }
                    }
                    Status.CONNECTED -> {
                        // Yalnızca ekran açıkken, ayar açıksa ve trafik azken (internet kesintisi hissedilmesin)
                        val rx = WifiLink.rxBytes + WifiLink.txBytes
                        val busy = rx - lastTraffic > 100_000
                        lastTraffic = rx
                        if (uiVisible > 0 && !busy && now - lastScan > 45_000 &&
                            NetworkStore.flag(this@WifiService, NetworkStore.OPT_BGSCAN)) scanNow(force = false)
                    }
                    else -> {}
                }
            } catch (e: Exception) {
                log(loc("Kontrol hatası: ${e.message}", "Control error: ${e.message}"))
            }
            ctl.postDelayed(this, 2000)
        }
    }

    /**
     * Ekran 30 sn'den uzun süredir kapalıysa adaptörü tasarruf moduna alır (tek anten zinciri,
     * komşu ağların beacon'ları filtrelenir). Bağlantı korunur, bildirimler gelmeye devam eder.
     * Ekran açılınca hemen normale döner.
     */
    private fun updatePowerSave(now: Long) {
        val radio = adapter?.radio ?: return
        val interactive = (getSystemService(Context.POWER_SERVICE) as PowerManager).isInteractive
        if (interactive) screenOffSince = 0L else if (screenOffSince == 0L) screenOffSince = now
        val want = !interactive && now - screenOffSince > 30_000 &&
            WifiState.status == Status.CONNECTED && WifiLink.linkUp &&
            NetworkStore.flag(this, NetworkStore.OPT_POWERSAVE)
        if (want == radio.lowPower) return
        try {
            if (want) { WifiLink.sendSmPowerSave(true); radio.setPowerSave(true) }
            else { radio.setPowerSave(false); WifiLink.sendSmPowerSave(false) }
        } catch (e: Exception) {
            log(loc("Tasarruf modu değiştirilemedi: ${e.message}", "Could not change power saving: ${e.message}"))
        }
    }

    /** Adaptörü baştan başlatır (firmware yeniden yüklenir). En fazla dakikada bir. */
    private fun resetAdapterIfStuck(why: String): Boolean {
        val now = System.currentTimeMillis()
        if (now - lastAdapterReset < 60_000) return false
        lastAdapterReset = now
        log(loc("🔄 Adaptör yeniden başlatılıyor ($why)", "🔄 Restarting adapter ($why)"))
        closeAdapter()
        return true
    }

    private fun scanNow(force: Boolean) {
        val a = adapter ?: return
        if (!force && System.currentTimeMillis() - lastScan < 5000) return
        when (WifiState.status) {
            Status.IDLE -> {
                WifiState.scanning = true; WifiState.changed()
                val hidden = NetworkStore.all(this).filter { it.hidden }.map { it.ssid }
                connector.scan(a.radio, Connector.CHANNELS_24, 110, hidden)
                connector.scan(a.radio, Connector.CHANNELS_5, 90, hidden)
                WifiState.scanning = false
                lastScan = System.currentTimeMillis()
                WifiState.changed()
            }
            Status.CONNECTED -> backgroundScan(a)
            else -> {}
        }
    }

    /**
     * Bağlıyken tarama: router'a "uyuyorum" deyip (güç tasarrufu) diğer kanallara kısa süre bakar.
     * Router bu sırada bize gelen paketleri bekletir; dönüşte "uyandım" denir.
     */
    private fun backgroundScan(a: Adapter) {
        val s = WifiLink.session ?: return
        WifiState.scanning = true; WifiState.changed()
        try {
            WifiLink.sendNull(true)
            Thread.sleep(15)
            WifiLink.offChannel = true
            for (ch in Connector.CHANNELS_24 + Connector.CHANNELS_5) {
                if (ch == s.channel || !WifiLink.linkUp) continue
                WifiLink.scanChannel = ch
                a.radio.setChannel(ch)
                a.radio.transmit(Ieee80211.probeRequest(a.radio.mac, "", ch), ack = false, pid = 0)
                Thread.sleep(if (ch <= 14) 45 else 35)
            }
        } catch (e: Exception) {
            log(loc("Arka plan tarama hatası: ${e.message}", "Background scan error: ${e.message}"))
        } finally {
            try { a.radio.setChannel(s.channel) } catch (_: Exception) {}
            WifiLink.offChannel = false
            WifiLink.sendNull(false)
            WifiState.scanning = false
            lastScan = System.currentTimeMillis()
            WifiState.changed()
        }
    }

    // ---------------- Bağlanma ----------------

    /** Çevredeki en iyi kayıtlı ağa bağlanır. */
    private fun autoConnect() {
        if (WifiState.status != Status.IDLE || adapter == null) return
        val saved = NetworkStore.all(this).filter { it.autoConnect && !it.authFailed && it.ssid != userDisconnected }
        if (saved.isEmpty()) return
        val now = System.currentTimeMillis()
        val best = WifiState.scan.values
            .filter { r -> now - r.lastSeen < 60_000 && saved.any { it.matches(r) } && r.rssi > -88 }
            .maxByOrNull { it.rssi + if (it.is5GHz) 8 else 0 }   // benzer güçte 5 GHz'i tercih et
            ?: return
        val n = saved.first { it.ssid == best.ssid }
        log(loc("Otomatik bağlanılıyor: ${best.ssid}", "Auto-connecting: ${best.ssid}"))
        doConnect(best, n.pmk, isNew = false, autoReconnect = n.autoConnect, gen = opGen, eap = n.eap)
    }

    private fun endCurrent() {
        WifiLink.endSession()
        target = null
        targetPmk = null
        targetEap = null
    }

    private fun doConnect(r: ScanResult, pmk: ByteArray, isNew: Boolean, autoReconnect: Boolean,
                          gen: Int, hidden: Boolean = false, eap: EapCredentials? = null) {
        val a = adapter ?: run {
            WifiState.errors[r.ssid] = loc("Adaptör hazır değil", "Adapter not ready"); set(Status.NO_ADAPTER, null); return
        }
        if (WifiLink.linkUp) endCurrent()
        WifiState.errors.remove(r.ssid)
        set(Status.CONNECTING, r.ssid)
        val c = Connector(this) { gen != opGen }
        try {
            val j = c.join(a.radio, r, pmk, eap)
            if (eap != null && eap.pinCert && eap.certPin == null && j.eapCertPin != null) {
                eap.certPin = j.eapCertPin
                log(loc("Sunucu sertifikası bu ağ için kaydedildi", "Server certificate saved for this network"))
            }
            set(Status.OBTAINING_IP, r.ssid)
            val d = c.dhcp(a.radio, r.bssid, r.channel)
            val session = WifiLink.Session(a.radio, a.radio.mac, r.bssid, j.ptk, r.ssid, r.channel,
                d.ip, d.mask, d.gateway, d.gatewayMac, d.dns, j.ht, j.sgi, j.streams)
            if (!WifiLink.bridging) WifiLink.resetStats()
            WifiLink.allowBlockAck = NetworkStore.flag(this, NetworkStore.OPT_BLOCKACK)
            WifiLink.attach(session)
            target = r
            targetPmk = pmk
            targetEap = eap
            reconnectAttempts = 0
            detachedAt = 0
            // Kaydet / güncelle
            val existing = NetworkStore.get(this, r.ssid)
            if (isNew || existing == null) {
                NetworkStore.put(this, SavedNetwork(r.ssid, pmk, autoConnect = autoReconnect, hidden = hidden,
                    lastBssid = r.bssid, lastChannel = r.channel, lastConnected = System.currentTimeMillis(), eap = eap))
            } else {
                NetworkStore.update(this, r.ssid) {
                    it.authFailed = false; it.lastBssid = r.bssid; it.lastChannel = r.channel
                    it.lastConnected = System.currentTimeMillis()
                    if (eap != null) it.eap = eap
                }
            }
            establishVpn()
            set(Status.CONNECTED, r.ssid)
            log(loc("✅ Bağlandı: ${r.ssid} (${Net.ipToString(d.ip)})", "✅ Connected: ${r.ssid} (${Net.ipToString(d.ip)})"))
        } catch (e: JoinException) {
            log("❌ ${r.ssid}: ${e.message}")
            when (e.kind) {
                JoinException.Kind.CANCELLED -> {}
                JoinException.Kind.WRONG_PASSWORD -> {
                    WifiState.errors[r.ssid] = if (eap != null) loc("Kullanıcı adı veya şifre yanlış", "Wrong username or password") else loc("Kimlik doğrulama sorunu", "Authentication problem")
                    if (!isNew) NetworkStore.update(this, r.ssid) { it.authFailed = true }
                }
                JoinException.Kind.NO_IP -> WifiState.errors[r.ssid] = loc("IP adresi alınamadı", "Could not get an IP address")
                else -> WifiState.errors[r.ssid] = e.message ?: loc("Bağlanılamadı", "Could not connect")
            }
            if (gen == opGen) {
                set(Status.IDLE, null)
                // Router hiç cevap vermiyorsa sorun çoğu zaman adaptörün takılmasıdır:
                // söküp takmak yerine yazılımla baştan başlatıp bir kez daha dene.
                if ((e.kind == JoinException.Kind.TIMEOUT || e.kind == JoinException.Kind.NO_IP) &&
                    resetAdapterIfStuck(loc("router cevap vermedi", "router did not respond"))) ensureAdapter()
            }
        } catch (e: Exception) {
            log("❌ ${r.ssid}: ${e.message}")
            WifiState.errors[r.ssid] = loc("Bağlanılamadı", "Could not connect")
            // Adaptör hata verdiyse yeniden açılsın
            closeAdapter()
            set(Status.IDLE, null)
            ensureAdapter()
        }
    }

    private fun establishVpn() {
        val s = WifiLink.session ?: return
        if (WifiLink.bridging && WifiLink.vpnIp?.contentEquals(s.ip) == true) return   // aynı IP: VPN devam
        if (VpnService.prepare(this) != null) {
            WifiState.vpnPermissionNeeded = true
            log(loc("VPN izni gerekli — uygulamayı açın", "VPN permission required — open the app"))
            WifiState.changed()
            return
        }
        val b = Builder()
            .setSession("USB Wi-Fi")
            .setMtu(1500)
            .setBlocking(true)
            .addAddress(Net.ipToString(s.ip), s.prefixLength())
            .addRoute("0.0.0.0", 0)
        if (s.dns.isEmpty()) b.addDnsServer(Net.ipToString(s.gateway))
        s.dns.forEach { b.addDnsServer(Net.ipToString(it)) }
        // Android 10+: VPN'ler varsayılan olarak "ücretli (metered)" sayılır; Play Store
        // indirmeleri ve bazı uygulamalar bu yüzden bekler. Biz sınırsız Wi-Fi'ız.
        if (Build.VERSION.SDK_INT >= 29) b.setMetered(false)
        b.setUnderlyingNetworks(baseUnderlying())
        val tun = try { b.establish() } catch (e: Exception) { log(loc("VPN hatası: ${e.message}", "VPN error: ${e.message}")); null }
        if (tun == null) {
            WifiState.vpnPermissionNeeded = true
            WifiState.changed()
            return
        }
        WifiLink.startBridge(tun)
        main.post { applyUnderlying() }
        log(loc("VPN açıldı · kaynak: ${describeSource()}", "VPN up · source: ${describeSource()}"))
    }

    private fun userDisconnect() {
        val ssid = WifiState.currentSsid
        if (ssid != null && WifiState.status in listOf(Status.CONNECTED, Status.CONNECTING,
                Status.OBTAINING_IP, Status.RECONNECTING)) userDisconnected = ssid
        endCurrent()
        WifiLink.closeTun()
        detachedAt = 0
        if (WifiState.status != Status.OFF) set(if (adapter != null) Status.IDLE else Status.NO_ADAPTER, null)
    }

    // ---------------- Kopma ve yeniden bağlanma ----------------

    private fun onLinkLost(reason: String, detached: Boolean) {
        val t = target
        if (t == null || targetPmk == null) { set(Status.IDLE, null); return }
        WifiLink.reconnects++
        set(Status.RECONNECTING, t.ssid)
        // Adaptörü kapat: USB koptuysa zaten ölü, değilse temiz başlangıç için yeniden aç
        closeAdapter()
        if (detached) {
            detachedAt = System.currentTimeMillis()
            return   // adaptör takılınca ensureAdapter → reconnect
        }
        ensureAdapter()
    }

    private fun reconnect() {
        val t = target ?: run { set(Status.IDLE, null); return }
        val pmk = targetPmk ?: run { set(Status.IDLE, null); return }
        val a = adapter ?: return
        reconnectAttempts++
        val c = Connector(this) { false }
        try {
            val j = c.join(a.radio, t, pmk, targetEap)
            val d = c.dhcp(a.radio, t.bssid, t.channel)
            WifiLink.allowBlockAck = NetworkStore.flag(this, NetworkStore.OPT_BLOCKACK)
            WifiLink.attach(WifiLink.Session(a.radio, a.radio.mac, t.bssid, j.ptk, t.ssid, t.channel,
                d.ip, d.mask, d.gateway, d.gatewayMac, d.dns, j.ht, j.sgi, j.streams))
            detachedAt = 0
            reconnectAttempts = 0
            establishVpn()
            set(Status.CONNECTED, t.ssid)
            log(loc("✅ Yeniden bağlandı (#${WifiLink.reconnects})", "✅ Reconnected (#${WifiLink.reconnects})"))
        } catch (e: Exception) {
            log(loc("Yeniden bağlanma denemesi başarısız: ${e.message}", "Reconnect attempt failed: ${e.message}"))
            if (reconnectAttempts >= 6) {
                log(loc("Yeniden bağlanılamadı, VPN kapatılıyor", "Could not reconnect, closing VPN"))
                endCurrent()
                WifiLink.closeTun()
                set(Status.IDLE, null)
            } else {
                if (reconnectAttempts == 2 || reconnectAttempts == 4) {
                    lastAdapterReset = 0L
                    resetAdapterIfStuck(loc("yeniden bağlanılamıyor", "cannot reconnect"))
                    ctl.postDelayed({ if (WifiState.status == Status.RECONNECTING) ensureAdapter() }, 1000)
                    return
                }
                // Kanal değişmiş olabilir: kısa tarama yapıp hedefi güncelle
                try {
                    connector.scan(a.radio, Connector.CHANNELS_24 + Connector.CHANNELS_5, 70)
                    WifiState.scan.values.filter { it.ssid == t.ssid && it.supported && it.isOpen == (pmk.isEmpty() && targetEap == null) }.maxByOrNull { it.rssi }
                        ?.let { target = it }
                } catch (_: Exception) {}
                ctl.postDelayed({ if (WifiState.status == Status.RECONNECTING && adapter != null) reconnect() }, 2000)
            }
        }
    }

    // ---------------- Bildirim ----------------

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(NotificationChannel(CHANNEL_ID, loc("USB Wi-Fi bağlantısı", "USB Wi-Fi connection"),
                NotificationManager.IMPORTANCE_LOW))
            nm.createNotificationChannel(NotificationChannel(CHANNEL_MIN, loc("USB Wi-Fi (gizli)", "USB Wi-Fi (hidden)"),
                NotificationManager.IMPORTANCE_MIN).apply { setShowBadge(false) })
        }
    }

    private var lastRx = 0L
    private var lastTx = 0L
    private var downKBs = 0.0
    private var upKBs = 0.0

    private val notifTick = object : Runnable {
        override fun run() {
            val rx = WifiLink.rxBytes; val tx = WifiLink.txBytes
            downKBs = (rx - lastRx).coerceAtLeast(0) / 2048.0
            upKBs = (tx - lastTx).coerceAtLeast(0) / 2048.0
            lastRx = rx; lastTx = tx
            if (WifiState.status == Status.CONNECTED && !quietNotification()) updateNotification()
            main.postDelayed(this, 2000)
        }
    }

    private val stateListener: () -> Unit = { main.post { updateNotification() } }

    /** "Bildirimi gizle" açıksa: simgesiz, hız göstermeyen, en alta inen küçük bildirim. */
    private fun quietNotification() = NetworkStore.flag(this, NetworkStore.OPT_QUIET_NOTIF)

    private fun buildNotification(): Notification {
        val ssid = WifiState.currentSsid ?: ""
        val (title, text) = when (WifiState.status) {
            Status.CONNECTED -> loc("Bağlı: $ssid", "Connected: $ssid") to (if (WifiState.vpnPermissionNeeded) loc("VPN izni için dokunun", "Tap to grant VPN permission")
                else if (quietNotification()) "" else "↓ %.0f KB/s  ↑ %.0f KB/s".format(downKBs, upKBs))
            Status.CONNECTING -> loc("Bağlanıyor: $ssid", "Connecting: $ssid") to ""
            Status.OBTAINING_IP -> loc("IP adresi alınıyor: $ssid", "Getting IP address: $ssid") to ""
            Status.RECONNECTING -> loc("Yeniden bağlanıyor: $ssid", "Reconnecting: $ssid") to
                (if (adapter == null) loc("Adaptör bekleniyor", "Waiting for adapter") else "")
            Status.IDLE -> loc("Bağlı değil", "Not connected") to loc("Kullanılabilir ağlar için dokunun", "Tap for available networks")
            Status.STARTING -> loc("Adaptör hazırlanıyor", "Preparing adapter") to ""
            Status.OFF -> loc("Wi-Fi kapalı", "Wi-Fi off") to ""
            Status.NO_ADAPTER -> loc("Adaptör takılı değil", "Adapter not plugged in") to ""
        }
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE)
        @Suppress("DEPRECATION")
        val quiet = quietNotification()
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, if (quiet) CHANNEL_MIN else CHANNEL_ID)
            else Notification.Builder(this).setPriority(if (quiet) Notification.PRIORITY_MIN else Notification.PRIORITY_LOW)
        b.setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("USB Wi-Fi · $title")
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
        if (!quiet && WifiState.status in listOf(Status.CONNECTED, Status.CONNECTING, Status.OBTAINING_IP, Status.RECONNECTING)) {
            val stop = PendingIntent.getService(this, 1,
                Intent(this, WifiService::class.java).setAction(ACTION_DISCONNECT), PendingIntent.FLAG_IMMUTABLE)
            b.addAction(Notification.Action.Builder(null, loc("Bağlantıyı kes", "Disconnect"), stop).build())
        }
        return b.build()
    }

    /** Dil değişince bildirim ve kanal adını yeni dille yeniler. */
    fun refreshNotification() {
        createChannel()
        updateNotification()
    }

    private fun updateNotification() {
        try {
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).notify(NOTIF_ID, buildNotification())
        } catch (_: Exception) {}
    }
}
