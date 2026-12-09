package com.sukoon.autoprint

import android.content.Context
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Settings and a short history for the delivery-app printing (出前館 via the PassPRNT stand-in,
 * Rocket Now via the screen reader). The history is shown in the app so staff can see that an
 * order was printed, and which printer failed.
 */
object DeliveryLog {
    const val KEY_PASSPRNT_ON = "passprnt_on"
    const val KEY_ROCKET_ON = "rocket_on"
    const val KEY_DEMAE_ON = "demae_read_on"
    private const val KEY_LOG = "delivery_log"
    private const val KEY_ROCKET_DONE = "rocket_done"
    const val KEY_ROCKET_DUMP = "rocket_dump"
    const val KEY_ROCKET_PKG = "rocket_pkg"

    fun passprntOn(c: Context) = Prefs.get(c).getBoolean(KEY_PASSPRNT_ON, false)
    fun demaeOn(c: Context) = Prefs.get(c).getBoolean(KEY_DEMAE_ON, true)
    fun rocketOn(c: Context) = Prefs.get(c).getBoolean(KEY_ROCKET_ON, true)

    fun add(c: Context, line: String) {
        val p = Prefs.get(c)
        val t = SimpleDateFormat("MM/dd HH:mm", Locale.JAPAN).format(Date())
        val old = (p.getString(KEY_LOG, "") ?: "").split("\n").filter { it.isNotBlank() }
        val list = (listOf("$t  $line") + old).take(30)
        p.edit().putString(KEY_LOG, list.joinToString("\n")).apply()
    }

    fun text(c: Context): String = Prefs.get(c).getString(KEY_LOG, "") ?: ""

    /** Rocket Now order codes already printed (so a re-opened order is not printed twice). */
    fun rocketDone(c: Context, code: String): Boolean =
        (Prefs.get(c).getString(KEY_ROCKET_DONE, "") ?: "").split(",").contains(code)

    fun rocketMark(c: Context, code: String) {
        val p = Prefs.get(c)
        val old = (p.getString(KEY_ROCKET_DONE, "") ?: "").split(",").filter { it.isNotBlank() && it != code }
        p.edit().putString(KEY_ROCKET_DONE, (listOf(code) + old).take(300).joinToString(",")).apply()
    }

    fun rocketForget(c: Context, code: String) {
        val p = Prefs.get(c)
        val old = (p.getString(KEY_ROCKET_DONE, "") ?: "").split(",").filter { it.isNotBlank() && it != code }
        p.edit().putString(KEY_ROCKET_DONE, old.joinToString(",")).apply()
    }

    /** Sends text to every enabled printer; returns "2/2" style result. */
    fun printTextAll(c: Context, text: String): String {
        val ps = Prefs.loadPrinters(c).filter { it.enabled && it.isUsable }
        if (ps.isEmpty()) return "プリンター未設定"
        val body = PrinterHelper.wrap(text, Prefs.columns(c))
        val ok = ps.count { PrinterHelper.printText(it.ip, it.port, body, Prefs.charset(c)) }
        return "$ok/${ps.size}台"
    }

    fun printBitmapAll(c: Context, bmp: android.graphics.Bitmap): String {
        val ps = Prefs.loadPrinters(c).filter { it.enabled && it.isUsable }
        if (ps.isEmpty()) return "プリンター未設定"
        val ok = ps.count { PrinterHelper.printBitmap(it.ip, it.port, bmp) }
        return "$ok/${ps.size}台"
    }
}
