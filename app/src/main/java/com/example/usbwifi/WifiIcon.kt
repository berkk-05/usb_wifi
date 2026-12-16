package com.example.usbwifi

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.View

/** One UI tarzı Wi-Fi simgesi: dolu yelpaze (0–4 seviye) + isteğe bağlı kilit. */
class WifiIcon(ctx: Context) : View(ctx) {

    var level = 4
        set(v) { field = v; invalidate() }
    var locked = false
        set(v) { field = v; invalidate() }
    var color = 0xFF202020.toInt()
        set(v) { field = v; invalidate() }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val oval = RectF()

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        val cx = w / 2f
        val cy = h * 0.86f
        val rMax = minOf(w * 0.62f, cy * 1.0f)

        // Arka plan yelpazesi (soluk)
        paint.style = Paint.Style.FILL
        paint.color = (color and 0x00ffffff) or 0x33000000
        oval.set(cx - rMax, cy - rMax, cx + rMax, cy + rMax)
        canvas.drawArc(oval, 225f, 90f, true, paint)

        // Sinyal seviyesi kadar dolu yelpaze
        if (level > 0) {
            val r = rMax * (0.25f + 0.75f * level.coerceIn(0, 4) / 4f)
            paint.color = color
            oval.set(cx - r, cy - r, cx + r, cy + r)
            canvas.drawArc(oval, 225f, 90f, true, paint)
        }

        // Kilit (sağ alt)
        if (locked) {
            val lw = w * 0.30f
            val lh = h * 0.24f
            val lx = w - lw - w * 0.02f
            val ly = h - lh - h * 0.02f
            paint.color = 0xFFFFFFFF.toInt()
            oval.set(lx - w * 0.05f, ly - h * 0.16f, lx + lw + w * 0.05f, ly + lh + h * 0.04f)
            canvas.drawRoundRect(oval, w * 0.06f, w * 0.06f, paint)
            paint.color = color
            oval.set(lx, ly, lx + lw, ly + lh)
            canvas.drawRoundRect(oval, w * 0.04f, w * 0.04f, paint)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = w * 0.045f
            oval.set(lx + lw * 0.22f, ly - lh * 0.55f, lx + lw * 0.78f, ly + lh * 0.45f)
            canvas.drawArc(oval, 180f, 180f, false, paint)
            paint.style = Paint.Style.FILL
        }
    }

    companion object {
        fun levelFor(rssi: Int) = when {
            rssi >= -55 -> 4
            rssi >= -66 -> 3
            rssi >= -75 -> 2
            rssi >= -85 -> 1
            else -> 0
        }
    }
}
