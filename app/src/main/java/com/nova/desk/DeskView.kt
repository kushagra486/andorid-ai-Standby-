package com.nova.desk

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.text.TextUtils
import android.text.TextPaint
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import com.nova.ai.AiClient
import com.nova.ai.AiRouter
import com.nova.ai.Callee
import com.nova.ai.RouteEntry
import com.nova.core.DataHub
import com.nova.home.PiDeckLink
import com.nova.integrations.Alarms
import com.nova.storage.Prefs
import com.nova.voice.MicStream
import com.nova.ui.ColorRole
import com.nova.ui.Look
import com.nova.ui.Theme
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.roundToInt

/** What the Desk asks the activity to show (dialogs and calls live there). */
interface DeskHost {
    fun info(title: String, message: String)
    fun confirm(title: String, message: String, yes: String, onYes: () -> Unit)
    fun call(who: Callee)
    fun openPiSettings()
}

/**
 * Work desk (Desk family). Variation 0 is the quick-access panel: the Raspberry Pi's live status
 * (JARVIS OS), quick settings that act on the Pi (RAM boost, storage clean-up, crash log, live
 * data, AI mode, routing), call buttons for NØVA and JARVIS and a focus timer. Variation 1 is the
 * AI Router: which models each side can use, which question went where, and who is answering now.
 * Every Pi action goes through the phone bridge, which refuses them unless phone control is on in
 * PiDeck; clean-up only offers the Pi's safe items and always asks first.
 */
class DeskView(context: Context, private val host: DeskHost) : View(context) {

    var variation = 0
        set(value) { field = value; refresh(); invalidate() }

    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val tp = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val tiles = LinkedHashMap<String, RectF>()
    private val piCard = RectF()
    private var running = false
    private var busy = ""                       // the tile whose action is running
    private var lastPoll = 0L
    private val listener: () -> Unit = { postInvalidate() }

    private val tick = object : Runnable {
        override fun run() {
            if (!running) return
            val every = if (variation == 0) 5_000L else 10_000L
            if ((Prefs.deskLive || variation == 1) && System.currentTimeMillis() - lastPoll >= every) refresh()
            invalidate()
            postDelayed(this, 1_000L)
        }
    }

    init { contentDescription = "Work desk: Raspberry Pi status, quick settings and AI router" }

    fun resume() {
        if (running) return
        running = true
        AiRouter.listeners.add(listener); DataHub.addListener(listener)
        if (AiClient.configured) AiClient.models()
        refresh(); post(tick)
    }

    fun pause() {
        running = false; removeCallbacks(tick)
        AiRouter.listeners.remove(listener); DataHub.removeListener(listener)
    }

    private fun refresh() {
        if (!PiDeckLink.configured) return
        lastPoll = System.currentTimeMillis()
        PiDeckLink.status { invalidate() }
    }

    // ---- Drawing ------------------------------------------------------------------------

    override fun onDraw(c: Canvas) {
        c.drawColor(Look.c(ColorRole.BACKGROUND))
        tiles.clear()
        if (variation == 0) drawDesk(c) else drawRouter(c)
    }

    private fun drawDesk(c: Canvas) {
        val w = width.toFloat(); val h = height.toFloat(); val pad = h * 0.04f
        val d = PiDeckLink.dashboard

        // Pi live card.
        piCard.set(pad, pad, w * 0.42f, h * 0.74f)
        card(c, piCard)
        var y = piCard.top + h * 0.075f
        text(c, "Raspberry Pi · JARVIS OS", piCard.left + pad, y, h * 0.04f, ColorRole.TEXT, Theme.medium)
        y += h * 0.05f
        val sub = when {
            !PiDeckLink.configured -> "Not linked — tap to set up PiDeck"
            PiDeckLink.dashboardError.isNotBlank() -> PiDeckLink.dashboardError
            d == null -> "Connecting…"
            else -> "Updated ${((System.currentTimeMillis() - d.at) / 1000).coerceAtLeast(0)} s ago" + if (Prefs.deskLive) " · live" else ""
        }
        text(c, sub, piCard.left + pad, y, h * 0.03f, if (PiDeckLink.dashboardError.isNotBlank()) ColorRole.WARNING else ColorRole.TEXT_2, Theme.regular, piCard.width() - 2 * pad)
        if (d != null) {
            val cw = (piCard.width() - 2 * pad) / 4
            val stats = listOf(
                "CPU" to d.cpu?.let { "${it.roundToInt()}%" }, "RAM" to d.memory?.let { "${it.roundToInt()}%" },
                "Temp" to d.tempC?.let { "${it.roundToInt()}°" }, "Disk" to d.disk?.let { "${it.roundToInt()}%" },
            )
            stats.forEachIndexed { i, (label, v) ->
                val x = piCard.left + pad + cw * i
                val hot = (label == "Temp" && (d.tempC ?: 0.0) >= 75) || (label != "Temp" && (v?.trimEnd('%')?.toDoubleOrNull() ?: 0.0) >= 90)
                text(c, v ?: "–", x, y + h * 0.11f, h * 0.075f, if (hot) ColorRole.WARNING else ColorRole.ACCENT, Theme.light)
                text(c, label, x, y + h * 0.15f, h * 0.028f, ColorRole.TEXT_2, Theme.regular)
            }
            // Live CPU / memory sparkline.
            val spark = RectF(piCard.left + pad, y + h * 0.19f, piCard.right - pad, y + h * 0.33f)
            sparkline(c, spark, PiDeckLink.cpuHistory.toList(), ColorRole.ACCENT)
            sparkline(c, spark, PiDeckLink.memHistory.toList(), ColorRole.ACCENT_2)
            var ly = spark.bottom + h * 0.05f
            val lines = mutableListOf<String>()
            d.availableMb?.let { lines += "$it MB free" + (d.swap?.let { s -> " · swap ${s.roundToInt()}%" } ?: "") + (d.freeGb?.let { g -> " · disk $g GB free" } ?: "") }
            if (d.throttled) lines += "⚠ Under-voltage now — check the power supply"
            lines += d.alerts.take(1).map { "⚠ $it" }
            if (lines.size < 3) lines += d.housekeeping.take(3 - lines.size)
            for (l in lines.take(3)) {
                if (ly > piCard.bottom - h * 0.02f) break
                text(c, l, piCard.left + pad, ly, h * 0.028f, if (l.startsWith("⚠")) ColorRole.WARNING else ColorRole.TEXT_2, Theme.regular, piCard.width() - 2 * pad)
                ly += h * 0.042f
            }
        }

        // Quick settings.
        val locked = d != null && !d.control
        val gx = w * 0.45f; val gw = w - gx - pad; val gh = h * 0.7f
        val tw = (gw - pad * 2) / 3; val th = (gh - pad * 2) / 3
        val crash = (d?.crashCount ?: 0) + if (Prefs.lastCrash.isNotBlank()) 1 else 0
        val defs = listOf(
            Triple("ram", "⚡ RAM boost", d?.availableMb?.let { "$it MB free" } ?: "Free the AI model's memory"),
            Triple("clean", "🧹 Clean storage", d?.cleanable?.takeIf { it.isNotBlank() }?.let { "$it can go" } ?: "Preview, then confirm"),
            Triple("live", "📈 Live data", if (Prefs.deskLive) "On · every 5 s" else "Paused · tap card to refresh"),
            Triple("crash", "🩺 Crash log", if (crash == 0) "All healthy" else "$crash issue${if (crash == 1) "" else "s"}" + (d?.logErrors?.takeIf { it > 0 }?.let { " · $it log errors" } ?: "")),
            Triple("mode", "🧠 AI mode", d?.aiMode?.takeIf { it.isNotBlank() }?.let { modeLabel(it) } ?: "auto · cloud · local"),
            Triple("routing", "🧭 Routing", d?.routing?.let { if (it == "chain") "Fixed order" else "By task" } ?: "By task or fixed order"),
            Triple("pimic", "🎙 Pi mic", if (Prefs.pideckMic) MicStream.describe() else "Off · tap to use this phone"),
        )
        defs.forEachIndexed { i, (id, title, detail) ->
            val col = i % 3; val row = i / 3
            val r = RectF(gx + col * (tw + pad), pad + row * (th + pad), gx + col * (tw + pad) + tw, pad + row * (th + pad) + th)
            tiles[id] = r
            val piAction = id != "live"
            val on = (id == "live" && Prefs.deskLive) || (id == "crash" && crash > 0) || (id == "pimic" && Prefs.pideckMic)
            card(c, r, if (id == "crash" && crash > 0) ColorRole.WARNING else if (on) ColorRole.ACCENT else null)
            text(c, title, r.left + pad * 0.7f, r.top + th * 0.4f, h * 0.036f, ColorRole.TEXT, Theme.medium, r.width() - pad * 1.4f)
            val det = when {
                busy == id -> "Working…"
                piAction && !PiDeckLink.configured -> "Link the Pi first"
                piAction && locked && id != "crash" && id != "pimic" -> "🔒 Turn on phone control in PiDeck"
                else -> detail
            }
            text(c, det, r.left + pad * 0.7f, r.top + th * 0.68f, h * 0.028f, ColorRole.TEXT_2, Theme.regular, r.width() - pad * 1.4f)
        }

        // Bottom bar: calls, focus timer, who is answering.
        val by = h * 0.8f; val bh = h * 0.15f; val bw = (w - pad * 5) / 4
        val defsB = listOf("callNova" to "📞 Call NØVA", "callJarvis" to "📞 Call JARVIS", "focus" to focusLabel(), "router" to "🧭 AI Router ›")
        defsB.forEachIndexed { i, (id, label) ->
            val r = RectF(pad + i * (bw + pad), by, pad + i * (bw + pad) + bw, by + bh)
            tiles[id] = r
            p.color = Look.c(if (i < 2) ColorRole.ACCENT else ColorRole.TILE)
            c.drawRoundRect(r, bh / 2, bh / 2, p)
            tp.textAlign = Paint.Align.CENTER; tp.typeface = Theme.medium; tp.textSize = h * 0.04f
            tp.color = if (i < 2) Theme.onColor(Look.c(ColorRole.ACCENT)) else Look.c(ColorRole.ACCENT)
            c.drawText(label, r.centerX(), r.centerY() + h * 0.014f, tp)
        }
        AiRouter.current()?.let { cur ->
            text(c, "Answering now: ${cur.source.label} → ${cur.who()}", piCard.left, h * 0.78f, h * 0.028f, ColorRole.ACCENT_2, Theme.medium, w - 2 * pad)
        }
    }

    private fun drawRouter(c: Canvas) {
        val w = width.toFloat(); val h = height.toFloat(); val pad = h * 0.04f
        text(c, "AI Router", pad, pad + h * 0.05f, h * 0.055f, ColorRole.TEXT, Theme.medium)
        val cur = AiRouter.current()
        text(c, cur?.let { "Now answering: ${it.source.label} → ${it.who()} · ${it.task.ifBlank { "…" }}" } ?: "Nothing being answered right now",
            pad, pad + h * 0.11f, h * 0.032f, if (cur != null) ColorRole.ACCENT else ColorRole.TEXT_2, Theme.regular, w - 2 * pad)

        // Models (left).
        val left = RectF(pad, h * 0.2f, w * 0.38f, h - pad)
        card(c, left)
        var y = left.top + h * 0.06f
        val ip = pad * 0.6f
        for ((side, list, empty) in listOf(
            Triple(Callee.NOVA, AiRouter.novaModels, if (AiClient.configured) "Loading the Worker's models…" else "Cloud AI is off (Settings → Cloud AI)"),
            Triple(Callee.JARVIS, AiRouter.jarvisModels, if (PiDeckLink.configured) "Update PiDeck to list its models" else "Pi not linked"),
        )) {
            text(c, "${side.label} models", left.left + ip, y, h * 0.034f, ColorRole.TEXT, Theme.medium); y += h * 0.045f
            if (list.isEmpty()) { text(c, empty, left.left + ip, y, h * 0.026f, ColorRole.TEXT_2, Theme.regular, left.width() - 2 * ip); y += h * 0.05f }
            for (m in list) {
                if (y > left.bottom - h * 0.03f) break
                p.color = Look.c(if (m.ready) ColorRole.ACCENT else ColorRole.TILE_BORDER)
                c.drawCircle(left.left + ip + h * 0.008f, y - h * 0.009f, h * 0.008f, p)
                val answering = cur != null && cur.source == side && cur.provider.equals(m.name, true)
                text(c, m.name + (if (m.bestFor.isNotEmpty()) " · " + m.bestFor.joinToString(", ") else ""), left.left + ip + h * 0.025f, y,
                    h * 0.027f, if (answering) ColorRole.ACCENT else if (m.ready) ColorRole.TEXT else ColorRole.TEXT_2, if (answering) Theme.medium else Theme.regular,
                    left.width() - 2 * ip - h * 0.025f)
                y += h * 0.04f
            }
            y += h * 0.03f
        }

        // Route log (right).
        val right = RectF(w * 0.4f, h * 0.2f, w - pad, h - pad)
        card(c, right)
        y = right.top + h * 0.06f
        text(c, "Which question went to which model", right.left + ip, y, h * 0.034f, ColorRole.TEXT, Theme.medium); y += h * 0.05f
        val routes = AiRouter.routes()
        if (routes.isEmpty()) text(c, "Ask NØVA or JARVIS something and it shows up here.", right.left + ip, y, h * 0.028f, ColorRole.TEXT_2, Theme.regular, right.width() - 2 * ip)
        for (r in routes) {
            if (y > right.bottom - h * 0.05f) break
            y = routeRow(c, r, right.left + ip, y, right.width() - 2 * ip, h)
        }
        // Back to the desk (left of the settings gear).
        val bx = w - h * 0.17f
        tiles["back"] = RectF(bx - h * 0.2f, pad * 0.5f, bx + h * 0.02f, h * 0.15f)
        tp.textAlign = Paint.Align.RIGHT; tp.textSize = h * 0.036f; tp.color = Look.c(ColorRole.ACCENT); tp.typeface = Theme.medium
        c.drawText("‹ Desk", bx, pad + h * 0.05f, tp)
        tp.textAlign = Paint.Align.LEFT
    }

    private fun routeRow(c: Canvas, r: RouteEntry, x: Float, y0: Float, width: Float, h: Float): Float {
        var y = y0
        val mark = when (r.status) { "answering", "planning" -> "●"; "waiting" -> "⏸"; "failed" -> "✕"; else -> "✓" }
        val ms = r.ms?.let { " · ${"%.1f".format(it / 1000.0)} s" } ?: ""
        text(c, "$mark ${r.source.label} · ${r.task.ifBlank { "…" }} → ${r.who()}$ms", x, y, h * 0.028f,
            when { r.active -> ColorRole.ACCENT; r.status == "failed" -> ColorRole.WARNING; else -> ColorRole.TEXT }, Theme.medium, width)
        y += h * 0.038f
        text(c, "“${r.question}”" + if (r.skipped.isNotEmpty()) "  (skipped ${r.skipped.size})" else "", x, y, h * 0.025f, ColorRole.TEXT_2, Theme.regular, width)
        return y + h * 0.05f
    }

    private fun card(c: Canvas, r: RectF, edge: ColorRole? = null) {
        p.style = Paint.Style.FILL; p.color = Look.c(ColorRole.TILE)
        val rad = height * 0.035f
        c.drawRoundRect(r, rad, rad, p)
        if (edge != null) {
            p.style = Paint.Style.STROKE; p.strokeWidth = height * 0.006f; p.color = Look.c(edge)
            c.drawRoundRect(r, rad, rad, p); p.style = Paint.Style.FILL
        }
    }

    private fun text(c: Canvas, s: String, x: Float, y: Float, size: Float, role: ColorRole, face: android.graphics.Typeface, maxW: Float = 0f) {
        tp.textAlign = Paint.Align.LEFT; tp.textSize = size; tp.typeface = face; tp.color = Look.c(role)
        val t = if (maxW > 0) TextUtils.ellipsize(s, tp, maxW, TextUtils.TruncateAt.END).toString() else s
        c.drawText(t, x, y, tp)
    }

    private fun sparkline(c: Canvas, r: RectF, values: List<Float>, role: ColorRole) {
        if (values.size < 2) return
        p.color = Look.c(ColorRole.TILE_BORDER); p.strokeWidth = height * 0.002f
        c.drawLine(r.left, r.bottom, r.right, r.bottom, p)
        val path = Path()
        values.forEachIndexed { i, v ->
            val x = r.left + r.width() * i / (values.size - 1)
            val yy = r.bottom - r.height() * (v.coerceIn(0f, 100f) / 100f)
            if (i == 0) path.moveTo(x, yy) else path.lineTo(x, yy)
        }
        p.style = Paint.Style.STROKE; p.strokeWidth = height * 0.006f; p.strokeCap = Paint.Cap.ROUND; p.color = Look.c(role)
        c.drawPath(path, p); p.style = Paint.Style.FILL
    }

    private fun focusLabel(): String {
        val now = System.currentTimeMillis()
        val t = DataHub.timers.filter { it.endsAt > now }.minByOrNull { it.endsAt } ?: return "⏱ Focus 25"
        val s = (t.endsAt - now) / 1000
        return "⏱ ${s / 60}:${"%02d".format(s % 60)}"
    }

    // ---- Actions ------------------------------------------------------------------------

    private fun tap(id: String) {
        when (id) {
            "callNova" -> host.call(Callee.NOVA)
            "callJarvis" -> host.call(Callee.JARVIS)
            "router" -> variation = 1
            "back" -> variation = 0
            "focus" -> focus()
            "live" -> { Prefs.deskLive = !Prefs.deskLive; if (Prefs.deskLive) refresh() }
            "crash" -> host.info("Crash log", crashLog())
            "pimic" -> if (!PiDeckLink.configured || context.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED) host.openPiSettings()
                else { Prefs.pideckMic = !Prefs.pideckMic; MicStream.sync(context) }
            else -> piAction(id)
        }
        invalidate()
    }

    private fun focus() {
        val now = System.currentTimeMillis()
        val t = DataHub.timers.filter { it.endsAt > now }.minByOrNull { it.endsAt }
        if (t == null) Alarms.startTimer(context, 25.0)
        else host.confirm("Focus timer", "Stop the timer with ${(t.endsAt - now) / 60_000 + 1} min left?", "Stop") { Alarms.cancelTimer(context, t.id) }
    }

    private fun piAction(id: String) {
        if (!PiDeckLink.configured) { host.openPiSettings(); return }
        val d = PiDeckLink.dashboard
        if (d != null && !d.control) {
            host.info("Phone control is off", "To use RAM boost, clean-up and AI mode from this phone, turn on “Let the phone control this Pi” in PiDeck → Phone on the Raspberry Pi.\n\nStatus and crash log work without it.")
            return
        }
        if (busy.isNotBlank()) return
        when (id) {
            "ram" -> run("ram", "ram_boost") { o ->
                val top = o.optJSONArray("top")?.let { a -> (0 until minOf(a.length(), 4)).joinToString("\n") { i -> a.optJSONObject(i).let { "• ${it.optString("name")}: ${it.optInt("mb")} MB" } } }.orEmpty()
                val unloaded = o.optJSONArray("unloaded")?.let { a -> (0 until a.length()).joinToString(", ") { a.optString(it) } }.orEmpty()
                host.info("RAM boost", "Freed ${o.optInt("freed_mb")} MB · ${o.optInt("available_mb")} MB free now." +
                    (if (unloaded.isNotBlank()) "\nUnloaded the local AI model: $unloaded." else "\nNo local AI model was loaded.") +
                    (if (top.isNotBlank()) "\n\nBiggest apps:\n$top\n\n${o.optString("note")}" else ""))
            }
            "clean" -> run("clean", "clean_preview") { o ->
                val items = o.optJSONArray("items") ?: JSONArray()
                if (items.length() == 0) { host.info("Clean storage", "Nothing safe to clean right now."); return@run }
                val list = (0 until items.length()).map { items.optJSONObject(it) }
                host.confirm("Clean storage (${o.optString("total")})",
                    list.joinToString("\n") { "• ${it.optString("title")} — ${it.optString("size")}" } + "\n\nOnly trash, caches and other safe items. Clean them on the Pi?",
                    "Clean") {
                    run("clean", "clean", JSONObject().put("ids", JSONArray(list.map { it.optString("id") }))) { r ->
                        val errs = r.optJSONArray("errors")?.let { a -> (0 until a.length()).joinToString("\n") { a.optString(it) } }.orEmpty()
                        host.info("Clean storage", "Freed ${r.optString("freed")}." + if (errs.isNotBlank()) "\n\n$errs" else "")
                    }
                }
            }
            "mode" -> {
                val next = when (d?.aiMode) { "auto" -> "cloud"; "cloud" -> "local"; else -> "auto" }
                run("mode", "ai_mode", JSONObject().put("mode", next)) { refresh() }
            }
            "routing" -> {
                val next = if (d?.routing == "chain") "task" else "chain"
                run("routing", "ai_mode", JSONObject().put("routing", next)) { refresh() }
            }
        }
    }

    private fun run(tile: String, action: String, args: JSONObject = JSONObject(), ok: (JSONObject) -> Unit) {
        busy = tile; invalidate()
        PiDeckLink.control(action, args) { r ->
            busy = ""; invalidate()
            r.onSuccess(ok).onFailure { host.info("PiDeck", it.message ?: "Failed") }
        }
    }

    private fun crashLog(): String {
        val d = PiDeckLink.dashboard
        val out = StringBuilder()
        if (d == null) out.append(if (PiDeckLink.configured) "No word from the Pi yet. ${PiDeckLink.dashboardError}" else "The Pi isn't linked.")
        else {
            out.append("Raspberry Pi\n")
            if (d.failedServices.isEmpty() && d.unhealthyContainers.isEmpty()) out.append("• No failed services or containers\n")
            d.failedServices.forEach { out.append("• Service failed: $it\n") }
            d.unhealthyContainers.forEach { out.append("• Container unhealthy: $it\n") }
            if (d.logErrors > 0) out.append("• ${d.logErrors} errors in the system log today\n")
            d.alerts.forEach { out.append("• $it\n") }
        }
        out.append("\nThis phone\n")
        out.append(if (Prefs.lastCrash.isBlank()) "• NØVA hasn't crashed" else "• Last crash: ${Prefs.lastCrash.take(400)}")
        return out.toString()
    }

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true
        override fun onSingleTapUp(e: MotionEvent): Boolean {
            tiles.entries.firstOrNull { it.value.contains(e.x, e.y) }?.let { tap(it.key); return true }
            if (variation == 0 && piCard.contains(e.x, e.y)) { if (PiDeckLink.configured) refresh() else host.openPiSettings(); invalidate(); return true }
            return false
        }
    })

    override fun onTouchEvent(event: MotionEvent) = gestures.onTouchEvent(event)

    companion object { private fun modeLabel(m: String) = when (m) { "cloud" -> "Cloud only"; "local" -> "Local only"; else -> "Auto · local backup" } }
}
