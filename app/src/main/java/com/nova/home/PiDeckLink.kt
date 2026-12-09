package com.nova.home

import android.os.Handler
import android.os.Looper
import com.nova.core.DataHub
import com.nova.integrations.Net
import com.nova.storage.Prefs
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/** What the Pi said about itself in its last reply. */
data class PiStatus(
    val name: String, val tempC: Double?, val cpu: Double?, val memory: Double?, val disk: Double?, val uptimeS: Long?,
    val at: Long,
)

/** The Pi's live dashboard (POST /phone/status), shown on the Desk page. */
data class PiDashboard(
    val cpu: Double?, val load1: Double?, val memory: Double?, val availableMb: Int?, val swap: Double?,
    val disk: Double?, val freeGb: Double?, val tempC: Double?, val throttled: Boolean,
    val alerts: List<String>, val control: Boolean, val housekeeping: List<String>, val cleanable: String,
    val failedServices: List<String>, val unhealthyContainers: List<String>, val logErrors: Int,
    val aiMode: String, val routing: String, val at: Long,
) {
    val crashCount: Int get() = failedServices.size + unhealthyContainers.size
}

/** What JARVIS answered (the `ask` and `approve` controls). */
data class JarvisReply(
    val text: String, val notices: List<String>, val backend: String, val model: String, val task: String,
    val pending: List<Pair<String, String>>,           // approval id → what JARVIS wants to do
)

/**
 * Optional link to PiDeck, the Raspberry Pi launcher. While NØVA is on screen it sends a status
 * snapshot (battery, Wi-Fi, music, weather, next event, timers, reminders, and — only if the
 * owner turns it on — notifications) to the Pi's phone bridge every minute:
 * `POST <address>` with `Authorization: Bearer <key>`. The Pi only displays it; nothing on the
 * phone can be changed from the Pi. The reply carries the Pi's temperature, CPU, memory and disk,
 * which NØVA shows in Settings → PiDeck and says when asked "how's the Pi?".
 * Same address rules as smart-home devices: https, or plain http on the home network only.
 */
object PiDeckLink {
    const val INTERVAL_MS = 60_000L
    private val main = Handler(Looper.getMainLooper())
    private var running = false

    var lastResult = "Not sent yet"; private set
    var lastSent = 0L; private set
    var pi: PiStatus? = null; private set
    var dashboard: PiDashboard? = null; internal set
    var dashboardError = ""; private set
    /** Live history of CPU and memory percentages for the Desk sparkline (newest last). */
    val cpuHistory = ArrayDeque<Float>()
    val memHistory = ArrayDeque<Float>()

    val configured: Boolean get() = Prefs.pideckEnabled && Prefs.pideckUrl.isNotBlank() && Prefs.pideckKey.isNotBlank()

    private val tick = object : Runnable {
        override fun run() {
            if (!running) return
            send()
            main.postDelayed(this, INTERVAL_MS)
        }
    }

    /** Called from onResume; safe to call repeatedly. */
    fun start() {
        if (running || !configured) return
        running = true
        main.postDelayed(tick, 3_000)
    }

    fun stop() { running = false; main.removeCallbacks(tick) }

    /** Restart after the settings change. */
    fun restart() { stop(); start() }

    fun send(done: ((Result<String>) -> Unit)? = null) {
        val url = Prefs.pideckUrl.trim()
        val key = Prefs.pideckKey.trim()
        val err = SmartHome.checkUrl(url) ?: if (key.length < 24) "Enter the key shown in PiDeck → Phone" else null
        if (err != null) { lastResult = err; done?.invoke(Result.failure(Exception(err))); return }
        val body = payload(Prefs.pideckName.ifBlank { android.os.Build.MODEL ?: "Phone" }, Prefs.pideckShareNotifications).toString()
        Net.bg.execute {
            val r = runCatching {
                val reply = Net.request("POST", url, body, mapOf("Authorization" to "Bearer $key"), timeoutMs = 8_000)
                parseReply(reply)?.let { pi = it }
                "Sent"
            }.recoverCatching { e ->
                throw Exception(when ((e as? com.nova.integrations.HttpException)?.code) {
                    401 -> "PiDeck refused the key. Copy it again from PiDeck → Phone."
                    403 -> "PiDeck only accepts phones on your home network."
                    429 -> "Too many updates; PiDeck asked to slow down."
                    else -> "Couldn't reach PiDeck (${e.message})"
                })
            }
            main.post {
                lastSent = System.currentTimeMillis()
                lastResult = r.fold({ it }, { it.message ?: "Failed" })
                DataHub.changed()
                done?.invoke(r)
            }
        }
    }

    /**
     * The address of another bridge endpoint (pure, unit-tested): the saved address ends in
     * /phone/push, so /phone/status lives next to it on the same host and port.
     */
    fun endpoint(pushUrl: String, path: String): String {
        val u = pushUrl.trim().trimEnd('/')
        if (u.isEmpty()) return ""
        val base = if (u.endsWith("/phone/push")) u.removeSuffix("/phone/push")
            else u.substringBefore("://") + "://" + u.substringAfter("://").substringBefore('/')
        return base + path
    }

    private fun post(path: String, body: JSONObject, timeoutMs: Int, done: (Result<JSONObject>) -> Unit) {
        val url = endpoint(Prefs.pideckUrl, path)
        val key = Prefs.pideckKey.trim()
        val err = SmartHome.checkUrl(url) ?: if (key.length < 24) "Enter the key shown in PiDeck → Phone" else null
        if (!Prefs.pideckEnabled) { done(Result.failure(Exception("Turn on PiDeck in Settings → PiDeck"))); return }
        if (err != null) { done(Result.failure(Exception(err))); return }
        body.put("device", Prefs.pideckName.ifBlank { android.os.Build.MODEL ?: "Phone" }.take(40))
        Net.bg.execute {
            val r = runCatching { JSONObject(Net.request("POST", url, body.toString(), mapOf("Authorization" to "Bearer $key"), timeoutMs = timeoutMs)) }
                .recoverCatching { e -> throw Exception(explain(e)) }
            main.post { done(r) }
        }
    }

    /** Turns bridge errors into a sentence (pure, unit-tested). */
    fun explain(e: Throwable): String {
        val h = e as? com.nova.integrations.HttpException
        val said = h?.body?.let { runCatching { JSONObject(it).optString("error") }.getOrNull() }.orEmpty()
        return when (h?.code) {
            401 -> "PiDeck refused the key. Copy it again from PiDeck → Phone."
            403 -> said.ifBlank { "PiDeck only accepts phones on your home network." }
            404 -> "This PiDeck is too old for the Desk. Update PiDeck on the Pi."
            429 -> "Too many requests; PiDeck asked to slow down."
            null -> "Couldn't reach PiDeck (${e.message})"
            else -> "PiDeck error ${h.code}" + if (said.isNotBlank()) ": $said" else ""
        }
    }

    /** Fetch the Pi's dashboard; also refreshes the JARVIS side of the AI router. */
    fun status(done: ((Result<PiDashboard>) -> Unit)? = null) {
        post("/phone/status", JSONObject(), 8_000) { r ->
            val d = r.mapCatching { o ->
                parseReply(o.toString())?.let { pi = it }
                val dash = o.optJSONObject("dashboard") ?: throw Exception("PiDeck sent no dashboard")
                com.nova.ai.AiRouter.mergeJarvis(com.nova.ai.AiRouter.parsePiRoutes(dash.optJSONObject("ai")?.optJSONArray("routes")))
                dash.optJSONObject("ai")?.optJSONArray("models")?.let { com.nova.ai.AiRouter.setModels(com.nova.ai.Callee.JARVIS, com.nova.ai.AiRouter.parsePiModels(it)) }
                parseDashboard(dash)
            }
            d.onSuccess { dash ->
                dashboard = dash; dashboardError = ""
                dash.cpu?.let { push(cpuHistory, it.toFloat()) }
                dash.memory?.let { push(memHistory, it.toFloat()) }
            }.onFailure { dashboardError = it.message ?: "Failed" }
            DataHub.changed()
            done?.invoke(d)
        }
    }

    private fun push(q: ArrayDeque<Float>, v: Float) { q.addLast(v); while (q.size > 60) q.removeFirst() }

    /**
     * Run one Desk control on the Pi: ram_boost, clean_preview, clean (ids), ai_mode (mode, routing),
     * ask (text) or approve (decisions). The Pi refuses all of them until "Let the phone control
     * this Pi" is on in PiDeck → Phone, and JARVIS still asks before anything risky.
     */
    fun control(action: String, args: JSONObject = JSONObject(), done: (Result<JSONObject>) -> Unit) {
        args.put("action", action)
        post("/phone/control", args, if (action == "ask" || action == "approve") 90_000 else 30_000) { r ->
            done(r.mapCatching { it.optJSONObject("result") ?: JSONObject() })
        }
    }

    /** Ask JARVIS; the question is logged in the AI router as a JARVIS route. */
    fun ask(text: String, done: (Result<JarvisReply>) -> Unit) =
        control("ask", JSONObject().put("text", text.take(1000))) { r -> done(r.mapCatching { parseJarvis(it) }); status() }

    fun approve(decisions: Map<String, Boolean>, done: (Result<JarvisReply>) -> Unit) =
        control("approve", JSONObject().put("decisions", JSONObject(decisions as Map<*, *>))) { r -> done(r.mapCatching { parseJarvis(it) }); status() }

    /** Pure (unit-tested). */
    fun parseDashboard(d: JSONObject, now: Long = System.currentTimeMillis()): PiDashboard {
        fun num(o: JSONObject?, k: String) = if (o != null && o.has(k) && !o.isNull(k)) o.optDouble(k).takeIf { !it.isNaN() } else null
        fun strings(a: JSONArray?) = if (a == null) emptyList() else (0 until a.length()).map { a.optString(it) }.filter { it.isNotBlank() }
        val mem = d.optJSONObject("memory"); val disk = d.optJSONObject("disk")
        val hk = d.optJSONObject("housekeeping"); val cr = d.optJSONObject("crashes"); val ai = d.optJSONObject("ai")
        val alerts = d.optJSONArray("alerts")?.let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it)?.optString("text") } } ?: emptyList()
        return PiDashboard(
            cpu = num(d, "cpu"), load1 = d.optJSONArray("load")?.optDouble(0)?.takeIf { !it.isNaN() },
            memory = num(mem, "percent"), availableMb = num(mem, "available_mb")?.toInt(), swap = num(mem, "swap_percent"),
            disk = num(disk, "percent"), freeGb = num(disk, "free_gb"), tempC = num(d, "temp_c"),
            throttled = d.optBoolean("throttled_now"), alerts = alerts.filter { it.isNotBlank() }, control = d.optBoolean("control"),
            housekeeping = strings(hk?.optJSONArray("lines")),
            cleanable = hk?.let { if (it.isNull("cleanable")) "" else it.optString("cleanable") }.orEmpty(),
            failedServices = strings(cr?.optJSONArray("failed_services")),
            unhealthyContainers = strings(cr?.optJSONArray("unhealthy_containers")),
            logErrors = cr?.optInt("log_errors") ?: 0,
            aiMode = ai?.optString("mode").orEmpty().let { if (it == "null") "" else it },
            routing = ai?.optString("routing").orEmpty(), at = now,
        )
    }

    /** Pure (unit-tested): the reply text, notices, the model that answered, and pending approvals. */
    fun parseJarvis(o: JSONObject): JarvisReply {
        val events = o.optJSONArray("events") ?: JSONArray()
        val said = ArrayList<String>(); val notices = ArrayList<String>()
        for (i in 0 until events.length()) {
            val e = events.optJSONObject(i) ?: continue
            when (e.optString("type")) {
                "assistant" -> e.optString("text").takeIf { it.isNotBlank() }?.let { said += it }
                "notice" -> e.optString("text").takeIf { it.isNotBlank() }?.let { notices += it }
            }
        }
        val pend = o.optJSONArray("pending")?.let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it) }.map { p ->
            p.optString("id") to p.optString("summary").ifBlank { p.optString("name") } } } ?: emptyList()
        fun s(k: String) = if (o.isNull(k)) "" else o.optString(k)
        return JarvisReply(said.lastOrNull().orEmpty(), notices, s("backend"), s("model"), s("task"), pend)
    }

    /** One spoken sentence about the dashboard. */
    fun describeDashboard(d: PiDashboard): String {
        val parts = mutableListOf<String>()
        d.cpu?.let { parts += "CPU ${it.roundToInt()} percent" }
        d.memory?.let { parts += "memory ${it.roundToInt()} percent" }
        d.tempC?.let { parts += "${it.roundToInt()} degrees" }
        if (d.crashCount > 0) parts += "${d.crashCount} thing${if (d.crashCount == 1) "" else "s"} crashed"
        return parts.joinToString(", ").ifBlank { "online" }
    }

    /** The snapshot sent to the Pi. Pure apart from reading DataHub (unit-tested). */
    fun payload(device: String, shareNotifications: Boolean, now: Long = System.currentTimeMillis()): JSONObject {
        val o = JSONObject().put("device", device.take(40))
        val b = DataHub.battery
        if (b.percent >= 0) o.put("battery", b.percent).put("charging", b.charging)

        val status = JSONObject()
        val w = DataHub.wifi
        status.put("Wi-Fi", when {
            w.connected -> w.name.ifBlank { "Connected" } + if (w.online) "" else " (no internet)"
            w.enabled -> "Not connected"
            else -> "Off"
        })
        val bt = DataHub.bluetooth
        if (bt.available) status.put("Bluetooth", when {
            bt.connectedName.isNotBlank() -> bt.connectedName
            bt.enabled -> "On"
            else -> "Off"
        })
        status.put("Audio", DataHub.audioRoute)
        DataHub.media?.let { m ->
            val what = listOf(m.title, m.artist).filter { it.isNotBlank() }.joinToString(" – ")
            status.put("Music", "${if (m.playing) "Playing" else "Paused"}: ${what.ifBlank { "unknown" }} (${m.app})")
        }
        DataHub.weather?.let { status.put("Weather", "${it.tempC.roundToInt()}° ${com.nova.integrations.Weather.describe(it.code)}, ${it.place}") }
        val fmt = SimpleDateFormat("EEE HH:mm", Locale.getDefault())
        DataHub.events.firstOrNull { it.end > now }?.let { status.put("Next event", "${it.title} · ${fmt.format(Date(it.start))}") }
        val timers = DataHub.timers.filter { it.endsAt > now }.sortedBy { it.endsAt }
        if (timers.isNotEmpty()) {
            val t = timers.first()
            status.put("Timers", "${timers.size} running, next ${t.label.ifBlank { "timer" }} in ${((t.endsAt - now) / 60_000).coerceAtLeast(0)} min")
        }
        DataHub.reminders.filter { !it.done && it.at > now }.minByOrNull { it.at }?.let { status.put("Reminder", "${it.text} · ${fmt.format(Date(it.at))}") }
        o.put("status", status)

        val apps = JSONArray()
        apps.put(JSONObject().put("name", "NØVA").put("detail", "On screen"))
        DataHub.media?.let { apps.put(JSONObject().put("name", it.app).put("detail", if (it.playing) "Playing music" else "Music paused")) }
        DataHub.notifications.groupBy { it.app }.entries.sortedByDescending { it.value.size }.take(15).forEach { (app, list) ->
            apps.put(JSONObject().put("name", app).put("detail", "${list.size} notification${if (list.size == 1) "" else "s"}"))
        }
        o.put("apps", apps)

        if (shareNotifications) {
            val notes = JSONArray()
            DataHub.notifications.sortedByDescending { it.time }.take(10).forEach {
                notes.put(JSONObject().put("app", it.app).put("title", it.title.take(120)).put("text", it.text.take(300)))
            }
            o.put("notifications", notes)
        }
        return o
    }

    /** Reads the Pi's numbers from the bridge's reply. Pure (unit-tested). */
    fun parseReply(body: String, now: Long = System.currentTimeMillis()): PiStatus? {
        val p = runCatching { JSONObject(body).optJSONObject("pi") }.getOrNull() ?: return null
        fun num(k: String) = if (p.has(k) && !p.isNull(k)) p.optDouble(k).takeIf { !it.isNaN() } else null
        if (p.length() == 0) return null
        return PiStatus(p.optString("name").take(40), num("temp_c"), num("cpu"), num("memory"), num("disk"),
            num("uptime_s")?.toLong(), now)
    }

    /** One spoken sentence about the Pi. */
    fun describePi(now: Long = System.currentTimeMillis()): String {
        if (!configured) return "I'm not linked to your Raspberry Pi. Set it up in Settings, PiDeck."
        val s = pi ?: return "I haven't heard from your Raspberry Pi yet. $lastResult."
        val parts = mutableListOf<String>()
        s.tempC?.let { parts += "${it.roundToInt()} degrees" }
        s.cpu?.let { parts += "CPU ${it.roundToInt()} percent" }
        s.memory?.let { parts += "memory ${it.roundToInt()} percent" }
        s.disk?.let { parts += "disk ${it.roundToInt()} percent full" }
        val age = (now - s.at) / 60_000
        val name = s.name.ifBlank { "Your Pi" }
        return "$name: ${parts.joinToString(", ").ifBlank { "online" }}." + if (age >= 3) " That was $age minutes ago." else ""
    }
}
