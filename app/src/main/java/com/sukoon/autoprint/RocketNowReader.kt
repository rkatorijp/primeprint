package com.sukoon.autoprint

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.util.Calendar
import kotlin.concurrent.thread

/**
 * Reads the Rocket Now store app's order screen (with the staff's permission, through Android's
 * accessibility setting) and prints each new order once on the shop's LAN printers.
 *
 * The order screen shows lines like:
 *   0JMPF7 · Order time : 01:13 PM · [カトラリーX] · Menu Quantity Amount · Cheese Naan 1 ¥500 … · Order amount ¥1,350
 * An order is printed once per order code, and only when its order time is recent (so opening an old
 * order from the "Completed" tab does not print it again).
 */
class RocketNowReader : AccessibilityService() {

    private var lastSig = ""
    private var lastAt = 0L

    override fun onAccessibilityEvent(e: AccessibilityEvent?) {
        val pkg = e?.packageName?.toString() ?: return
        val rocket = isRocket(pkg)
        val demae = !rocket && isDemae(pkg)
        if (!rocket && !demae) return
        if (rocket && !DeliveryLog.rocketOn(this)) return
        if (demae && !DeliveryLog.demaeOn(this)) return
        val now = System.currentTimeMillis()
        if (now - lastAt < 700) return
        lastAt = now
        val root = rootInActiveWindow ?: return
        val lines = ArrayList<String>()
        collect(root, lines, 0)
        if (lines.isEmpty()) return
        val sig = lines.joinToString("|")
        if (sig == lastSig) return
        lastSig = sig
        Prefs.get(this).edit()
            .putString(DeliveryLog.KEY_ROCKET_DUMP, "[$pkg]\n" + lines.joinToString("\n"))
            .putString(DeliveryLog.KEY_ROCKET_PKG, pkg).apply()
        val order = (if (rocket) parse(lines) else parseDemae(lines)) ?: return
        val key = (if (rocket) "R:" else "D:") + order.code
        if (DeliveryLog.rocketDone(this, key)) return
        if (rocket && !recent(order.time)) return
        if (demae && !recentAny(lines)) return
        DeliveryLog.rocketMark(this, key)
        val text = order.ticket()
        val label = if (rocket) "Rocket Now" else "出前館"
        thread {
            val res = DeliveryLog.printTextAll(this, text)
            if (res.startsWith("0/") || res.contains("未設定")) DeliveryLog.rocketForget(this, key)
            DeliveryLog.add(this, "$label #${order.code}: 印刷 ($res)")
        }
    }

    private fun isDemae(pkg: String): Boolean {
        val p = pkg.lowercase()
        return p.contains("demae") && !p.startsWith("com.sukoon")
    }

    /** 出前館: some time on the screen (order / delivery time) is from 90 min ago to 3 h ahead. */
    private fun recentAny(lines: List<String>): Boolean {
        val times = lines.flatMap { l -> Regex("(\\d{1,2}):(\\d{2})").findAll(l).map { it.value }.toList() }
        if (times.isEmpty()) return true
        val now = Calendar.getInstance()
        val nowMin = now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE)
        return times.any { t ->
            val (h, m) = t.split(":").map { it.toInt() }
            if (h > 23 || m > 59) false else {
                var d = (h * 60 + m) - nowMin
                if (d < -12 * 60) d += 24 * 60
                d in -90..180
            }
        }
    }

    override fun onInterrupt() {}

    private fun isRocket(pkg: String): Boolean {
        val p = pkg.lowercase()
        return p.contains("rocket") && !p.startsWith("com.sukoon")
    }

    private fun collect(n: AccessibilityNodeInfo?, out: MutableList<String>, depth: Int) {
        if (n == null || depth > 40 || out.size > 400) return
        val t = (n.text ?: n.contentDescription)?.toString()?.trim()
        if (!t.isNullOrEmpty()) out.add(t.replace("\n", " "))
        for (i in 0 until n.childCount) collect(n.getChild(i), out, depth + 1)
    }

    data class Item(val name: String, val qty: String, val amount: String)

    data class Order(val code: String, val time: String, val items: List<Item>, val total: String, val notes: List<String>, val count: String, val raw: List<String> = emptyList(), val title: String = "Rocket Now") {
        fun ticket(): String {
            val sb = StringBuilder()
            if (raw.isNotEmpty()) {
                sb.append("======= $title =======\n")
                raw.forEach { sb.append(it).append('\n') }
                sb.append("\n")
                return sb.toString()
            }
            sb.append("====== Rocket Now ======\n")
            sb.append("注文番号  #$code\n")
            if (time.isNotBlank()) sb.append("注文時間  $time\n")
            if (count.isNotBlank()) sb.append("お客様の注文回数  $count\n")
            sb.append("------------------------\n")
            for (it in items) sb.append("${it.qty} x ${it.name}   ${it.amount}\n")
            sb.append("------------------------\n")
            if (total.isNotBlank()) sb.append("合計  $total\n")
            if (notes.isNotEmpty()) { sb.append("\n【備考】\n"); notes.forEach { sb.append(it).append('\n') } }
            sb.append("\n")
            return sb.toString()
        }
    }

    companion object {
        private val CODE = Regex("^[0-9A-Z]{5,8}$")
        private val TIME = Regex("(\\d{1,2}:\\d{2}\\s*(AM|PM|am|pm)?)")
        private val MONEY = Regex("^[¥￥]\\s?[0-9,]+$")
        private val QTY = Regex("^[x×]?\\s?\\d{1,3}$")


        private val SKIP = setOf("印刷", "再印刷", "受付", "受付する", "キャンセル", "閉じる", "戻る", "詳細", "OK", "調理完了", "準備完了", "配達員を呼ぶ", "電話", "メニュー", "ホーム", "注文", "履歴", "設定")

        /**
         * 出前館 store app: the order screen layout is not fixed here, so we print what is on the
         * order screen from the order number down to the total, line by line (buttons left out).
         * Needs an order-number line (注文番号 / 注文ID / 受付番号 / No.) and a total (合計 / ¥).
         */
        fun parseDemae(lines: List<String>): Order? {
            val iNo = lines.indexOfFirst { l -> listOf("注文番号", "注文ID", "注文No", "受付番号", "オーダー番号").any { l.contains(it) } }
            if (iNo < 0) return null
            val codeRe = Regex("([0-9A-Za-z][0-9A-Za-z-]{3,})")
            val code = codeRe.find(lines[iNo].substringAfter("番号").substringAfter("ID").substringAfter("No"))?.value
                ?: lines.getOrNull(iNo + 1)?.let { codeRe.find(it)?.value } ?: return null
            var iEnd = -1
            for (i in iNo until lines.size) {
                if (lines[i].contains("合計") || lines[i].contains("お支払い金額") || lines[i].contains("請求金額")) {
                    iEnd = if (Regex("[¥￥][0-9,]+|[0-9,]+円").containsMatchIn(lines[i])) i else minOf(i + 1, lines.size - 1)
                    break
                }
            }
            if (iEnd < 0) return null
            val start = maxOf(0, iNo - 3)
            val raw = lines.subList(start, iEnd + 1).filter { it !in SKIP && it.length < 120 }.take(80)
            return Order(code, "", emptyList(), "", emptyList(), "", raw, "出前館")
        }

        /** Pulls the order out of the screen text; null when this screen is not an order detail. */
        fun parse(lines: List<String>): Order? {
            val iTotal = lines.indexOfFirst { it.lowercase().startsWith("order amount") || it.contains("注文金額") }
            if (iTotal < 0) return null
            val code = lines.firstOrNull { CODE.matches(it) && it.any { c -> c.isLetter() } && it.any { c -> c.isDigit() } }
                ?: lines.firstNotNullOfOrNull { l -> Regex("#\\s?([0-9A-Z]{5,8})").find(l)?.groupValues?.get(1) }
                ?: return null
            val timeLine = lines.indexOfFirst { it.lowercase().contains("order time") || it.contains("注文時間") }
            var time = ""
            if (timeLine >= 0) {
                time = TIME.find(lines[timeLine])?.value
                    ?: lines.getOrNull(timeLine + 1)?.let { TIME.find(it)?.value } ?: ""
            }
            val cntLine = lines.indexOfFirst { it.lowercase().contains("orders placed by the customer") }
            var count = ""
            if (cntLine >= 0) count = Regex("(\\d+)\\s*$").find(lines[cntLine])?.groupValues?.get(1)
                ?: lines.getOrNull(cntLine + 1)?.takeIf { it.trim().all { c -> c.isDigit() } } ?: ""
            var total = Regex("[¥￥]\\s?[0-9,]+").find(lines[iTotal])?.value ?: ""
            if (total.isBlank()) total = lines.getOrNull(iTotal + 1)?.takeIf { MONEY.matches(it) } ?: ""

            // Items: after the "Menu / Quantity / Amount" header (or after the time line), before "Order amount".
            val iHead = lines.indexOfFirst { it.equals("Amount", true) || it.equals("金額", true) }
            val start = if (iHead in 0 until iTotal) iHead + 1 else maxOf(timeLine, cntLine) + 1
            val items = ArrayList<Item>()
            val notes = ArrayList<String>()
            var i = start
            val body = lines.subList(minOf(start, iTotal), iTotal)
            while (i < iTotal) {
                val l = lines[i]
                val q = lines.getOrNull(i + 1) ?: ""
                val a = lines.getOrNull(i + 2) ?: ""
                if (i + 2 < iTotal + 1 && QTY.matches(q) && MONEY.matches(a)) {
                    items.add(Item(l, q.filter { it.isDigit() }, a)); i += 3; continue
                }
                // "Cheese Naan 1 ¥500" in one line
                val m = Regex("^(.+?)\\s+[x×]?(\\d{1,3})\\s+([¥￥]\\s?[0-9,]+)$").find(l)
                if (m != null) { items.add(Item(m.groupValues[1], m.groupValues[2], m.groupValues[3])); i++; continue }
                i++
            }
            // Notes: bracketed text or lines with cutlery/request words in the order detail (from the order time down).
            // The order list on the left also has "[4 menus] ¥3,120 …" cards; those are not notes.
            val iNotes = if (timeLine in 0 until iTotal) maxOf(0, timeLine - 2) else 0
            for (l in lines.subList(iNotes, iTotal)) {
                if (Regex("^\\[\\d+\\s*(menus?|品|点)\\]", RegexOption.IGNORE_CASE).containsMatchIn(l)) continue
                if (l.startsWith("[") || l.startsWith("【") || l.contains("カトラリー") || l.lowercase().contains("note") && l.length > 5) {
                    if (!notes.contains(l)) notes.add(l)
                }
            }
            if (items.isEmpty() && body.isEmpty()) return null
            return Order(code, time, items, total, notes, count)
        }
    }

    /** true when "01:13 PM" (or "13:13") is within the last 45 minutes. Unknown time counts as recent. */
    private fun recent(t: String): Boolean {
        val m = Regex("(\\d{1,2}):(\\d{2})\\s*(AM|PM|am|pm)?").find(t) ?: return true
        var h = m.groupValues[1].toInt(); val min = m.groupValues[2].toInt()
        val ap = m.groupValues[3].uppercase()
        if (ap == "PM" && h < 12) h += 12
        if (ap == "AM" && h == 12) h = 0
        val now = Calendar.getInstance()
        val nowMin = now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE)
        var diff = nowMin - (h * 60 + min)
        if (diff < -60) diff += 24 * 60
        return diff in -10..45
    }
}
