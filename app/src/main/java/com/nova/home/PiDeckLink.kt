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
