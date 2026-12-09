package com.nova.ai

import org.json.JSONArray
import org.json.JSONObject

/** Who answers a question: NØVA (the Cloudflare Worker) or JARVIS (PiDeck on the Raspberry Pi). */
enum class Callee(val label: String) { NOVA("NØVA"), JARVIS("JARVIS") }

/** One question and the model that answered it (or is answering it now). */
data class RouteEntry(
    val id: String,
    val source: Callee,
    val question: String,
    val task: String,
    val why: String,
    val provider: String,
    val model: String,
    val status: String,          // "planning", "answering", "waiting", "answered", "failed"
    val ms: Long?,
    val at: Long,
    val skipped: List<String> = emptyList(),
) {
    val active: Boolean get() = status == "planning" || status == "answering" || status == "waiting"
    fun who(): String = listOf(provider, model).filter { it.isNotBlank() }.joinToString(" · ").ifBlank { "choosing a model…" }
}

/** One model the router can send questions to. */
data class ModelInfo(val source: Callee, val id: String, val name: String, val ready: Boolean, val model: String, val bestFor: List<String>)

/**
 * The AI router trace shown on the Desk → AI Router page: which question went to which model, which
 * model is answering right now, and the models each side (NØVA's Worker, JARVIS on the Pi) can use.
 * NØVA routes are recorded here as the Worker answers; JARVIS routes come from the Pi's dashboard.
 * The parsers are pure (unit-tested); state changes happen on the main thread.
 */
object AiRouter {
    const val MAX = 30
    private val log = ArrayList<RouteEntry>()
    private var seq = 0
    var novaModels: List<ModelInfo> = emptyList(); private set
    var jarvisModels: List<ModelInfo> = emptyList(); private set
    var listeners = ArrayList<() -> Unit>()

    private fun changed() = listeners.toList().forEach { it() }

    fun routes(): List<RouteEntry> = log.toList()

    /** The question being answered right now, newest first, ignoring stale entries. */
    fun current(now: Long = System.currentTimeMillis()): RouteEntry? =
        log.firstOrNull { it.active && now - it.at < 120_000 }

    fun clear() { log.clear(); changed() }

    /** Start a NØVA route before the Worker has said which model it picked. Returns its id. */
    fun begin(source: Callee, question: String, now: Long = System.currentTimeMillis()): String {
        val id = "${source.name.lowercase()}-${++seq}"
        put(RouteEntry(id, source, question.trim().take(140), "", "", "", "", "planning", null, now))
        return id
    }

    fun update(id: String, f: (RouteEntry) -> RouteEntry) {
        val i = log.indexOfFirst { it.id == id }
        if (i >= 0) { log[i] = f(log[i]); changed() }
    }

    /** Put the Worker's plan (POST /v1/route) on a route that hasn't been answered yet. */
    fun planned(id: String, plan: RouteEntry?) {
        if (plan == null) return
        update(id) { if (it.status != "planning") it else it.copy(task = plan.task, why = plan.why, provider = plan.provider, model = plan.model, status = "answering") }
    }

    fun answered(id: String, route: RouteEntry?, ok: Boolean, error: String = "") = update(id) {
        if (route != null) it.copy(task = route.task.ifBlank { it.task }, why = route.why.ifBlank { it.why },
            provider = route.provider, model = route.model, status = if (ok) "answered" else "failed", ms = route.ms, skipped = route.skipped)
        else it.copy(status = if (ok) "answered" else "failed", why = if (ok) it.why else error.take(120))
    }

    /** Replace the JARVIS side with what the Pi reported (newest first). */
    fun mergeJarvis(routes: List<RouteEntry>) {
        // The Pi's own log replaces it; the phone's placeholder for a finished call goes too.
        log.removeAll { it.source == Callee.JARVIS && (it.id.startsWith("pi-") || (!it.active && routes.isNotEmpty())) }
        log.addAll(routes)
        log.sortByDescending { it.at }
        while (log.size > MAX) log.removeAt(log.lastIndex)
        changed()
    }

    fun setModels(source: Callee, models: List<ModelInfo>) {
        if (source == Callee.NOVA) novaModels = models else jarvisModels = models
        changed()
    }

    private fun put(e: RouteEntry) {
        log.add(0, e)
        while (log.size > MAX) log.removeAt(log.lastIndex)
        changed()
    }

    // ---- Parsers (pure) -----------------------------------------------------------------

    /** The `route` object of a Worker /v1/chat reply. */
    fun parseWorkerRoute(body: String, now: Long = System.currentTimeMillis()): RouteEntry? {
        val r = runCatching { JSONObject(body).optJSONObject("route") }.getOrNull() ?: return null
        val skipped = r.optJSONArray("skipped")?.let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it) }.map { s ->
            "${s.optString("name", s.optString("provider"))}: ${s.optString("reason").take(60)}" } } ?: emptyList()
        return RouteEntry("", Callee.NOVA, "", r.optString("task_label", r.optString("task")), r.optString("why"),
            r.optString("name", r.optString("provider")), r.optString("model"), "answered",
            if (r.has("ms")) r.optLong("ms") else null, now, skipped)
    }

    /** The Worker's /v1/route plan: the first provider in `order` is the one that will be asked. */
    fun parsePlan(body: String, now: Long = System.currentTimeMillis()): RouteEntry? {
        val o = runCatching { JSONObject(body) }.getOrNull() ?: return null
        val first = o.optJSONArray("order")?.optJSONObject(0) ?: return null
        return RouteEntry("", Callee.NOVA, "", o.optString("task_label", o.optString("task")), o.optString("why"),
            first.optString("name", first.optString("provider")), first.optString("model"), "answering", null, now)
    }

    /** The Worker's /v1/models list. */
    fun parseWorkerModels(body: String): List<ModelInfo> {
        val a = runCatching { JSONObject(body).optJSONArray("providers") }.getOrNull() ?: return emptyList()
        return (0 until a.length()).mapNotNull { a.optJSONObject(it) }.map { p ->
            ModelInfo(Callee.NOVA, p.optString("id"), p.optString("name", p.optString("id")), p.optBoolean("ready"),
                p.optString("model"), strings(p.optJSONArray("best_for")))
        }
    }

    /** The `ai.routes` list in the Pi's dashboard (PiDeck's router log). */
    fun parsePiRoutes(routes: JSONArray?): List<RouteEntry> {
        if (routes == null) return emptyList()
        return (0 until routes.length()).mapNotNull { routes.optJSONObject(it) }.map { r ->
            val skipped = r.optJSONArray("skipped")?.let { s -> (0 until s.length()).mapNotNull { s.optJSONObject(it) }.map { x ->
                "${x.optString("backend")}: ${x.optString("reason").take(60)}" } } ?: emptyList()
            RouteEntry("pi-" + r.optString("id"), Callee.JARVIS, r.optString("question"), r.optString("task_label", r.optString("task")),
                r.optString("why"), r.optString("backend"), r.optString("model").let { if (it == "null") "" else it },
                r.optString("status", "answered"), if (r.has("ms") && !r.isNull("ms")) r.optLong("ms") else null,
                (r.optDouble("started", 0.0) * 1000).toLong(), skipped)
        }
    }

    /** The Pi's /api/ai/routes model list, when the dashboard carries one. */
    fun parsePiModels(models: JSONArray?): List<ModelInfo> {
        if (models == null) return emptyList()
        return (0 until models.length()).mapNotNull { models.optJSONObject(it) }.map { m ->
            ModelInfo(Callee.JARVIS, m.optString("id"), m.optString("name", m.optString("id")), m.optBoolean("ready"),
                m.optString("model"), strings(m.optJSONArray("best_for")))
        }
    }

    private fun strings(a: JSONArray?) = if (a == null) emptyList() else (0 until a.length()).map { a.optString(it) }.filter { it.isNotBlank() }
}
