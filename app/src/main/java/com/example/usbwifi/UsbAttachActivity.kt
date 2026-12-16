package com.example.usbwifi

import android.app.Activity
import android.os.Bundle

/**
 * Adaptör takılınca Android bu görünmez ekranı açar (USB_DEVICE_ATTACHED).
 * Yalnızca arka plan servisini başlatıp hemen kapanır; kullanıcı bir şey görmez.
 */
class UsbAttachActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WifiService.start(this)
        finish()
    }
}
