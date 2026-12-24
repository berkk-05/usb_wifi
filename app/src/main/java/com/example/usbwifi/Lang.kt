package com.example.usbwifi

import android.content.Context
import java.util.Locale

/**
 * Uygulama dili. Varsayılan: telefonun dili Türkçe ise Türkçe, değilse İngilizce.
 * Ayarlardan elle de seçilebilir.
 */
object Lang {
    private const val FILE = "usbwifi_lang"
    private const val KEY = "language"   // "auto" | "tr" | "en"

    @Volatile var english: Boolean = systemEnglish()
        private set

    private fun systemEnglish() = Locale.getDefault().language != "tr"

    fun mode(ctx: Context): String =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString(KEY, "auto") ?: "auto"

    fun init(ctx: Context) {
        english = when (mode(ctx)) {
            "tr" -> false
            "en" -> true
            else -> systemEnglish()
        }
    }

    fun setMode(ctx: Context, mode: String) {
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putString(KEY, mode).apply()
        init(ctx)
    }
}

/** Türkçe ve İngilizce metinden, seçili dile uygun olanı döndürür. */
fun loc(tr: String, en: String): String = if (Lang.english) en else tr
