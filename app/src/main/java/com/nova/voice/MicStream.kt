package com.nova.voice

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import com.nova.MainActivity
import com.nova.ai.Callee
import com.nova.home.PiDeckLink
import com.nova.storage.Prefs
import org.vosk.Model
import org.vosk.Recognizer
import java.io.IOException
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.abs

/**
 * This phone's microphone as the Raspberry Pi's microphone.
 *
 * Streams 16 kHz mono 16-bit audio to PiDeck's phone bridge (POST /phone/mic, chunked, same
 * key and home-network rules as the rest of the bridge). On the Pi it becomes the default
 * microphone, so the Pi's own "Hey Friday" and every app on the Pi hear this phone.
 *
 * Three names, one each: "Hey NØVA" is this phone's assistant, "Hey JARVIS" asks the Pi's AI and
 * answers on this phone, and "Hey Friday" is heard by the Pi, which answers on its own speakers.
 * Android lets one part of the app hold the microphone at a time, so while streaming this
 * service listens for "Hey NØVA" and "Hey JARVIS" itself (when the wake word is on) and the
 * separate wake-word service is stopped.
 * While touch-to-talk uses the microphone the Pi gets silence. Off by default.
 */
object MicStream {
    const val RATE = 16000
    const val FRAME = 1280                     // samples: 80 ms, the frame size PiDeck's listener uses

    var status = "Off"
        internal set
    var connected = false
        internal set
    var secondsSent = 0L
        internal set
    var level = 0
        internal set
    internal var paused = false

    /** Pure: wait before reconnecting after [failures] failures in a row (1 s, 2 s, 4 s … 30 s). */
    fun backoffMs(failures: Int): Long = (1000L shl (failures - 1).coerceIn(0, 5)).coerceAtMost(30_000L)

    /** Pure: loudest sample of a frame, 0…32767, sampled for speed. */
    fun peak(frame: ShortArray, count: Int = frame.size): Int {
        var m = 0; var i = 0
        while (i < count) { m = maxOf(m, abs(frame[i].toInt())); i += 8 }
        return m.coerceAtMost(32767)
    }

    /** Pure: should the phone be streaming its microphone to the Pi now? */
    fun wanted(enabled: Boolean, configured: Boolean, micAllowed: Boolean) = enabled && configured && micAllowed

    /** Start or stop the Pi microphone and the local wake word so exactly one of them holds the mic. */
    fun sync(context: Context) {
        val micAllowed = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (wanted(Prefs.pideckMic, PiDeckLink.configured, micAllowed)) {
            WakeWord.stop(context)
            val i = Intent(context, MicStreamService::class.java)
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(i) else context.startService(i)
        } else {
            context.stopService(Intent(context, MicStreamService::class.java))
            status = if (Prefs.pideckMic && !micAllowed) "Allow the microphone first" else "Off"
            if (Prefs.wakeWordEnabled) WakeWord.start(context) else WakeWord.stop(context)
        }
    }

    fun pause(p: Boolean) { paused = p }

    fun describe(): String = when {
        connected -> "Streaming to the Pi · ${secondsSent / 60} min ${secondsSent % 60} s" + if (paused) " · paused while you talk" else ""
        else -> status
    }
}

class MicStreamService : Service() {
    @Volatile private var running = true
    private var worker: Thread? = null
    private val main = Handler(Looper.getMainLooper())
    private var model: Model? = null
    private var lastWake = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Prefs.init(this)
        startInForeground()
        worker = Thread(::loop, "nova-pi-mic").also { it.start() }
    }

    private fun startInForeground() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(NotificationChannel("nova_pi_mic", "Pi microphone", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 2, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        @Suppress("DEPRECATION")
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, "nova_pi_mic") else Notification.Builder(this)
        val n = b.setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("This phone is your Raspberry Pi's microphone")
            .setContentText("Audio goes only to your Pi on the home network. Tap to open.")
            .setOngoing(true).setContentIntent(open).build()
        if (Build.VERSION.SDK_INT >= 29) startForeground(43, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE) else startForeground(43, n)
    }

    private fun loop() {
        val wake = loadWakeWord()
        var failures = 0
        while (running) {
            val sent = runCatching { stream(wake) }
            MicStream.connected = false
            if (!running) break
            failures = if (sent.getOrDefault(0L) > 5) 1 else failures + 1
            MicStream.status = "Reconnecting… (${sent.exceptionOrNull()?.message ?: "the Pi closed the stream"})"
            val until = SystemClock.elapsedRealtime() + MicStream.backoffMs(failures)
            while (running && SystemClock.elapsedRealtime() < until) Thread.sleep(200)
        }
        runCatching { wake?.close() }
        runCatching { model?.close() }
    }

    /** "Hey NØVA" on the same audio, when the wake word is on and its model is installed. */
    private fun loadWakeWord(): Recognizer? {
        if (!Prefs.wakeWordEnabled || !WakeWord.modelReady(this)) return null
        return runCatching {
            Model(WakeWord.modelDir(this).absolutePath).also { model = it }.let { Recognizer(it, MicStream.RATE.toFloat(), WakeWord.GRAMMAR) }
        }.getOrNull()
    }

    /** One connection: returns the seconds of audio sent before it ended. */
    private fun stream(wake: Recognizer?): Long {
        val url = PiDeckLink.endpoint(Prefs.pideckUrl, "/phone/mic")
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"; doOutput = true
            connectTimeout = 8_000; readTimeout = 15_000
            setChunkedStreamingMode(MicStream.FRAME * 2)
            setRequestProperty("Authorization", "Bearer ${Prefs.pideckKey}")
            setRequestProperty("Content-Type", "application/octet-stream")
            setRequestProperty("X-PiDeck-Device", (Prefs.pideckName.ifBlank { Build.MODEL ?: "Phone" }).take(40))
        }
        var rec: AudioRecord? = null
        var frames = 0L
        try {
            val out = conn.outputStream
            MicStream.connected = true; MicStream.status = "Streaming to the Pi"
            val pcm = ShortArray(MicStream.FRAME)
            val bytes = ByteArray(MicStream.FRAME * 2)
            val start = SystemClock.elapsedRealtime()
            while (running) {
                if (MicStream.paused) {
                    rec?.let { runCatching { it.stop(); it.release() } }; rec = null
                    pcm.fill(0)
                    // Silence at real-time pace keeps the Pi's stream open while touch-to-talk has the mic.
                    val due = start + (frames + 1) * 80
                    val wait = due - SystemClock.elapsedRealtime()
                    if (wait > 0) Thread.sleep(wait)
                } else {
                    val r = rec ?: openRecorder().also { rec = it }
                    var got = 0
                    while (got < pcm.size && running) {
                        val n = r.read(pcm, got, pcm.size - got)
                        if (n < 0) throw IOException("microphone read error $n")
                        got += n
                    }
                }
                send(out, pcm, bytes)
                frames++
                MicStream.secondsSent = frames * MicStream.FRAME / MicStream.RATE
                MicStream.level = MicStream.peak(pcm)
                if (wake != null && !MicStream.paused) checkWake(wake, bytes)
            }
            runCatching { out.close(); conn.responseCode }
        } finally {
            rec?.let { runCatching { it.stop(); it.release() } }
            conn.disconnect()
        }
        return frames * MicStream.FRAME / MicStream.RATE
    }

    private fun openRecorder(): AudioRecord {
        val min = AudioRecord.getMinBufferSize(MicStream.RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        @Suppress("MissingPermission")
        val r = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, MicStream.RATE, AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT, maxOf(min, MicStream.FRAME * 4))
        if (r.state != AudioRecord.STATE_INITIALIZED) { r.release(); throw IOException("microphone unavailable") }
        r.startRecording()
        return r
    }

    private fun send(out: OutputStream, pcm: ShortArray, bytes: ByteArray) {
        for (i in pcm.indices) {
            val s = pcm[i].toInt()
            bytes[i * 2] = (s and 0xff).toByte(); bytes[i * 2 + 1] = (s shr 8 and 0xff).toByte()
        }
        out.write(bytes); out.flush()
    }

    private fun checkWake(rec: Recognizer, bytes: ByteArray) {
        val final = rec.acceptWaveForm(bytes, bytes.size)
        val json = if (final) rec.result else rec.partialResult
        val now = SystemClock.elapsedRealtime()
        if (now - lastWake < 3_000) return
        // "Hey Friday" isn't in this grammar: the Pi hears it on this same audio and answers itself.
        val who = WakeWord.wakeTarget(json, !final, Prefs.wakeSensitivity) ?: return
        if (who == Callee.JARVIS && !Prefs.jarvisWake) return
        lastWake = now
        if (final.not()) rec.reset()
        main.post {
            val cb = WakeWord.onWake
            if (cb != null) cb(who) else startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra("wake", who.name))
        }
    }

    override fun onDestroy() {
        running = false
        MicStream.connected = false
        MicStream.status = "Off"
        super.onDestroy()
    }
}
