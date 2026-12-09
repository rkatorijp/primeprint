package com.sukoon.autoprint

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.util.Base64
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.Toast
import java.io.File
import kotlin.concurrent.thread

/**
 * Stands in for Star's "PassPRNT" app. Delivery apps such as 出前館 print by opening
 *   starpassprnt://v1/print/nopreview?html=…&size=…&back=…
 * PassPRNT then prints on a Star printer only. With this app installed (and PassPRNT not), Android
 * hands that link to us instead: we draw the ticket (html / pdf / url) at the paper width and print
 * it as a picture on the shop's own LAN printers (SII, Epson …), then go back to the calling app
 * with passprnt_code=0 like PassPRNT does.
 */
class PassPrntActivity : Activity() {

    private var back: String? = null
    private var done = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handle(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        done = false
        handle(intent)
    }

    private fun handle(i: Intent?) {
        val uri = i?.data
        if (uri == null) { finish(); return }
        back = uri.getQueryParameter("back")
        if (!DeliveryLog.passprntOn(this)) { reply(-1, "DISABLED"); return }
        val width = paperDots(uri.getQueryParameter("size"))
        val html = uri.getQueryParameter("html")
        val pdf = uri.getQueryParameter("pdf")
        val url = uri.getQueryParameter("url")
        when {
            !pdf.isNullOrBlank() -> thread { finishWith(renderPdf(pdf, width)) }
            !html.isNullOrBlank() -> renderWeb(html, null, width)
            !url.isNullOrBlank() -> renderWeb(null, url, width)
            else -> reply(0, "SUCCESS")   // drawer / buzzer only: nothing to print
        }
    }

    /** PassPRNT "size": dots (120-832) or the old names 2 / 3 / 4 inch. */
    private fun paperDots(s: String?): Int {
        val v = (s ?: "").lowercase()
        v.toIntOrNull()?.let { if (it in 120..832) return it }
        return when {
            v.startsWith("2") -> 384
            v.startsWith("4") -> 832
            else -> if (Prefs.columns(this) == 32) 384 else 576
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun renderWeb(html: String?, url: String?, width: Int) {
        val density = resources.displayMetrics.density
        val wPx = (width * density).toInt()
        val wv = WebView(this)
        wv.settings.javaScriptEnabled = true
        wv.settings.loadWithOverviewMode = false
        wv.settings.useWideViewPort = false
        wv.setBackgroundColor(Color.WHITE)
        val host = FrameLayout(this)
        host.addView(wv, FrameLayout.LayoutParams(wPx, ViewGroup.LayoutParams.WRAP_CONTENT))
        host.alpha = 0.01f   // drawn, but practically invisible
        setContentView(host)
        var started = false
        wv.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView, u: String?) {
                if (started) return
                started = true
                Handler(Looper.getMainLooper()).postDelayed({ capture(wv, wPx, width) }, 600)
            }
        }
        if (html != null) wv.loadDataWithBaseURL("file:///android_asset/", html, "text/html", "UTF-8", null)
        else wv.loadUrl(url!!)
        Handler(Looper.getMainLooper()).postDelayed({ if (!started) { started = true; capture(wv, wPx, width) } }, 8000)
    }

    private fun capture(wv: WebView, wPx: Int, width: Int) {
        try {
            val hCss = wv.contentHeight
            val hPx = maxOf(1, (hCss * resources.displayMetrics.density).toInt())
            wv.measure(View.MeasureSpec.makeMeasureSpec(wPx, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(hPx, View.MeasureSpec.EXACTLY))
            wv.layout(0, 0, wPx, hPx)
            val big = Bitmap.createBitmap(wPx, hPx, Bitmap.Config.ARGB_8888)
            val cv = Canvas(big); cv.drawColor(Color.WHITE); wv.draw(cv)
            val h = maxOf(1, hPx * width / wPx)
            val bmp = if (wPx == width) big else Bitmap.createScaledBitmap(big, width, h, true)
            thread { finishWith(bmp) }
        } catch (e: Exception) {
            DeliveryLog.add(this, "出前館: 印刷データを読めませんでした (${e.javaClass.simpleName})")
            reply(-1, "FAILURE")
        }
    }

    private fun renderPdf(b64: String, width: Int): Bitmap? = try {
        val f = File(cacheDir, "passprnt.pdf")
        f.writeBytes(Base64.decode(b64, Base64.DEFAULT))
        val pfd = ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
        val r = PdfRenderer(pfd); val pg = r.openPage(0)
        val h = maxOf(1, pg.height * width / pg.width)
        val bmp = Bitmap.createBitmap(width, h, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(Color.WHITE)
        pg.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_PRINT)
        pg.close(); r.close(); pfd.close()
        bmp
    } catch (e: Exception) { null }

    private fun finishWith(bmp: Bitmap?) {
        if (bmp == null) {
            DeliveryLog.add(this, "出前館: 印刷データを読めませんでした")
            runOnUiThread { reply(-1, "FAILURE") }
            return
        }
        val res = DeliveryLog.printBitmapAll(this, bmp)
        DeliveryLog.add(this, "出前館: 伝票を印刷 ($res)")
        runOnUiThread {
            Toast.makeText(this, "Prime Auto Print: 出前館の伝票を印刷しました ($res)", Toast.LENGTH_SHORT).show()
            reply(if (res.startsWith("0/") || res.contains("未設定")) -1 else 0, if (res.startsWith("0/") || res.contains("未設定")) "FAILURE" else "SUCCESS")
        }
    }

    /** Back to the app that asked, the way PassPRNT does (passprnt_code / passprnt_message). */
    private fun reply(code: Int, msg: String) {
        if (done) return
        done = true
        val b = back
        if (!b.isNullOrBlank()) {
            try {
                val u = Uri.parse(b).buildUpon().appendQueryParameter("passprnt_code", code.toString())
                    .appendQueryParameter("passprnt_message", msg).build()
                startActivity(Intent(Intent.ACTION_VIEW, u).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (_: Exception) {}
        }
        finish()
    }
}
