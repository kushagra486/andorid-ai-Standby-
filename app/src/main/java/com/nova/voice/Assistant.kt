package com.nova.voice

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.nova.actions.Action
import com.nova.actions.IntentRouter
import com.nova.actions.Reply
import com.nova.ai.AiClient
import com.nova.ai.AiRouter
import com.nova.ai.Callee
import com.nova.home.JarvisReply
import com.nova.home.PiDeckLink
import com.nova.pet.Expression
import com.nova.pet.PetBrain
import com.nova.storage.Prefs

/**
 * The assistant flow (spec §1.1): wake → listen → interpret → (confirm) → act → react → idle.
 * Two assistants share the phone's microphone:
 *  - NØVA: routine commands are understood locally; anything else goes to the Cloudflare Worker,
 *    whose AI router picks a model per kind of question.
 *  - JARVIS: everything goes to PiDeck on the Raspberry Pi (phone bridge `ask`). JARVIS's own
 *    approvals still apply: anything risky comes back as a confirmation here.
 * A *call* keeps the microphone going between answers until you say "bye" or "hang up".
 * Pet expressions mirror every step (Listening, Thinking, Happy, Confused, Error).
 */
class Assistant(
    private val context: Context,
    private val voice: VoiceInput,
    private val speaker: Speaker,
    private val brain: () -> PetBrain,
    private val facts: (String) -> String,
    private val execute: (Action) -> Result<String>,
) {
    enum class State { IDLE, LISTENING, THINKING, CONFIRM }

    data class Turn(val you: String, val nova: String, val who: String = Callee.NOVA.label)

    var state = State.IDLE
        private set
    var partial = ""
        private set
    var level = 0f
        private set
    var status = "Tap the microphone and speak"
        private set
    var pending: Action? = null
        private set
    var pendingText = ""
        private set
    /** Approvals JARVIS is waiting for: id → what it wants to do. */
    var jarvisPending: List<Pair<String, String>> = emptyList()
        private set
    /** Who answers: NØVA (cloud) or JARVIS (the Pi). */
    var callee = Callee.NOVA
        private set
    /** True during a call: the microphone opens again after each answer. */
    var inCall = false
        private set
    var callStarted = 0L
        private set
    private var silentMisses = 0
    val history = ArrayList<Turn>()
    var onChange: (() -> Unit)? = null
    var onListeningChanged: ((Boolean) -> Unit)? = null
    var onNeedPermission: (() -> Unit)? = null
    private val main = Handler(Looper.getMainLooper())

    init { speaker.onDone = { nextInCall() } }

    private fun now() = SystemClock.uptimeMillis()
    private fun changed() = onChange?.invoke()

    /** Switch who answers without starting a call. */
    fun use(c: Callee) { callee = c; status = "${c.label} is listening when you tap the microphone"; changed() }

    /** Start a call: listen, answer, listen again, until "bye" or [hangUp]. */
    fun call(c: Callee) {
        if (c == Callee.JARVIS && !PiDeckLink.configured) {
            status = "Link the Raspberry Pi first: Settings → PiDeck."; brain().react(Expression.CONFUSED, now()); changed(); return
        }
        callee = c; inCall = true; silentMisses = 0; callStarted = System.currentTimeMillis()
        status = "On a call with ${c.label} — say “bye” to hang up"
        changed()
        if (state != State.LISTENING) listen()
    }

    fun hangUp(say: String = "") {
        val was = inCall
        inCall = false
        if (state == State.LISTENING) { voice.cancel(); stopListening(); state = State.IDLE }
        if (was) {
            status = "Call with ${callee.label} ended"
            if (say.isNotBlank()) speaker.speak(say)
        }
        changed()
    }

    private fun nextInCall() {
        if (!inCall || state != State.IDLE || !Prefs.callAutoListen) return
        main.postDelayed({ if (inCall && state == State.IDLE) listen() }, 250)
    }

    /** Speak, and in a call carry on listening when the speech ends (or right away if silent). */
    private fun say(text: String) { if (!speaker.speak(text)) nextInCall() }

    fun listen() {
        if (state == State.LISTENING) { if (inCall) hangUp() else cancel(); return }
        if (!voice.hasPermission()) { onNeedPermission?.invoke(); return }
        speaker.stop()
        state = State.LISTENING; partial = ""; status = if (inCall) "${callee.label} is listening…" else "Listening…"
        brain().touch(now()); brain().setActivity(Expression.LISTENING); brain().react(Expression.SURPRISED, now(), holdMs = 500)
        onListeningChanged?.invoke(true)
        changed()
        voice.start(object : VoiceInput.Callback {
            override fun onReady() { changed() }
            override fun onLevel(rms: Float) { level = rms; changed() }
            override fun onPartial(text: String) { partial = text; changed() }
            override fun onFinal(text: String) { stopListening(); silentMisses = 0; handle(text) }
            override fun onError(message: String, code: Int) {
                stopListening()
                state = State.IDLE; status = message
                if (code == -2) { onNeedPermission?.invoke(); inCall = false }
                val silent = code == 7 || code == 6
                if (inCall && silent) {
                    silentMisses++
                    if (silentMisses < 3) { status = "Still here — say something, or “bye”"; changed(); main.postDelayed({ if (inCall && state == State.IDLE) listen() }, 300); return }
                    hangUp(); status = "Call ended — nobody said anything"
                } else if (inCall) inCall = false
                brain().react(if (silent) Expression.CONFUSED else Expression.ERROR, now(), audible = !silent)
                changed()
            }
        })
    }

    private fun stopListening() {
        brain().setActivity(null)
        onListeningChanged?.invoke(false)
    }

    fun cancel() {
        voice.cancel(); speaker.stop()
        stopListening()
        inCall = false
        state = State.IDLE; pending = null; jarvisPending = emptyList(); status = "Cancelled"; partial = ""
        changed()
    }

    /** Handle typed or recognised text. */
    fun handle(text: String) {
        partial = text
        if (inCall && isHangUp(text)) {
            history.add(0, Turn(text, "Bye!", callee.label)); trim()
            hangUp("Bye!"); return
        }
        switchTo(text)?.let { c ->
            if (c == Callee.JARVIS && !PiDeckLink.configured) { finishText(text, "Link the Raspberry Pi first: Settings, PiDeck."); return }
            callee = c; finishText(text, "${c.label} here."); return
        }
        if (callee == Callee.JARVIS) { askJarvis(text); return }
        val local = IntentRouter.route(text, facts)
        if (local != null) { respond(text, local); return }
        if (AiClient.configured) {
            state = State.THINKING; status = "Thinking…"
            brain().setActivity(Expression.THINKING)
            changed()
            AiClient.chat(text, mapOf("time" to facts("time"), "screen" to "assistant")) { r ->
                brain().setActivity(null)
                r.onSuccess { (reply, rejected) ->
                    respond(text, reply)
                    if (rejected != null) { status = rejected; changed() }
                }.onFailure { e -> failed(text, e.message ?: "Cloud AI error") }
            }
        } else {
            state = State.IDLE
            status = "I don't know that one yet. Turn on Cloud AI in Settings for general questions."
            history.add(0, Turn(text, "Hmm?")); trim()
            brain().react(Expression.CONFUSED, now())
            changed(); nextInCall()
        }
    }

    private fun failed(you: String, message: String) {
        state = State.IDLE; status = message
        history.add(0, Turn(you, message, callee.label)); trim()
        brain().error(message, now()); changed()
        say(message)
    }

    // ---- JARVIS (the Raspberry Pi) ------------------------------------------------------

    private fun askJarvis(text: String) {
        state = State.THINKING; status = "Asking JARVIS on the Pi…"
        brain().setActivity(Expression.THINKING)
        val rid = AiRouter.begin(Callee.JARVIS, text)
        changed()
        PiDeckLink.ask(text) { r -> jarvisReplied(text, rid, r) }
    }

    private fun jarvisReplied(you: String, rid: String, r: Result<JarvisReply>) {
        brain().setActivity(null)
        r.onSuccess { j ->
            AiRouter.answered(rid, null, true)
            AiRouter.update(rid) { it.copy(provider = j.backend, model = j.model, task = j.task, status = if (j.pending.isEmpty()) "answered" else "waiting") }
            if (j.pending.isNotEmpty()) {
                state = State.CONFIRM; jarvisPending = j.pending; partial = you
                pendingText = (if (j.text.isNotBlank()) j.text + "\n" else "") +
                    "JARVIS wants to: " + j.pending.joinToString("; ") { it.second } + ". Allow?"
                status = "JARVIS is waiting for your approval"
                brain().react(Expression.CURIOUS, now())
                speaker.speak("JARVIS wants to " + j.pending.joinToString(", and ") { it.second } + ". Allow?")
                changed(); return
            }
            val answer = j.text.ifBlank { j.notices.lastOrNull().orEmpty() }.ifBlank { "Done." }
            finishText(you, answer)
        }.onFailure { e -> AiRouter.answered(rid, null, false, e.message ?: ""); failed(you, e.message ?: "JARVIS didn't answer") }
    }

    private fun finishText(you: String, answer: String) {
        state = State.IDLE; status = answer.take(200)
        history.add(0, Turn(you, answer, callee.label)); trim()
        brain().react(Expression.HAPPY, now(), audible = false)
        changed(); say(answer)
    }

    // ---- NØVA replies ---------------------------------------------------------------------

    private fun respond(you: String, reply: Reply) {
        val action = reply.action
        if (action != null && action.needsConfirmation) {
            state = State.CONFIRM; pending = action
            pendingText = reply.text.ifBlank { "Do it?" }
            status = "Waiting for your confirmation"
            brain().react(Expression.CURIOUS, now())
            speaker.speak(pendingText)
            changed()
            return
        }
        finish(you, reply.text, action)
    }

    fun confirm(yes: Boolean) {
        if (jarvisPending.isNotEmpty()) {
            val ids = jarvisPending.associate { it.first to yes }
            jarvisPending = emptyList()
            state = State.THINKING; status = if (yes) "Telling JARVIS to go ahead…" else "Telling JARVIS no…"
            changed()
            val rid = AiRouter.begin(Callee.JARVIS, if (yes) "Approved: $partial" else "Declined: $partial")
            PiDeckLink.approve(ids) { r -> jarvisReplied(partial, rid, r) }
            return
        }
        val a = pending ?: return
        pending = null
        if (!yes) { state = State.IDLE; status = "Okay, I won't."; history.add(0, Turn(partial, "Cancelled")); trim(); changed(); nextInCall(); return }
        finish(partial, "", a)
    }

    private fun finish(you: String, text: String, action: Action?) {
        var answer = text
        if (action != null) {
            execute(action).onSuccess { msg ->
                if (answer.isBlank()) answer = msg
                brain().react(Expression.HAPPY, now())
            }.onFailure { e ->
                answer = e.message ?: "That didn't work"
                brain().error(answer, now())
            }
        } else {
            brain().react(Expression.HAPPY, now(), audible = false)
        }
        state = State.IDLE
        status = answer.ifBlank { "Done" }
        history.add(0, Turn(you, answer.ifBlank { "Done." })); trim()
        changed()
        say(answer)
    }

    private fun trim() { while (history.size > 6) history.removeAt(history.lastIndex) }

    companion object {
        private val HANG_UP = Regex("^(ok(ay)?[, ]+)?(bye|bye bye|goodbye|good bye|hang up|end( the)? call|that'?s all|stop listening)[.! ]*$")
        private val SWITCH = Regex("^(switch|talk|go|change) (over )?to (nova|jarvis)[.! ]*$")

        /** True when [text] ends a call (pure, unit-tested). */
        fun isHangUp(text: String): Boolean = HANG_UP.matches(text.trim().lowercase())

        /** "Switch to JARVIS" / "talk to NØVA" → who to talk to (pure, unit-tested). */
        fun switchTo(text: String): Callee? = SWITCH.find(text.trim().lowercase().replace("ø", "o"))?.groupValues?.get(3)?.let {
            if (it == "jarvis") Callee.JARVIS else Callee.NOVA
        }
    }
}
