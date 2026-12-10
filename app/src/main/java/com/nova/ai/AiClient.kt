package com.nova.ai

import android.os.Handler
import android.os.Looper
import com.nova.actions.ActionValidator
import com.nova.actions.Reply
import com.nova.integrations.HttpException
import com.nova.integrations.Net
import com.nova.storage.Prefs
import org.json.JSONObject
import java.util.UUID

/**
 * Client for the NØVA Cloudflare Worker (cloudflare-worker/). The provider key never touches
 * the phone: the app only holds the Worker URL and a per-owner access token it was given.
 * Requests carry minimal text; responses are untrusted and every proposed action goes
 * through [ActionValidator] before anything happens.
 */
object AiClient {
    private val main = Handler(Looper.getMainLooper())

    val configured: Boolean get() = Prefs.aiEnabled && baseUrl(Prefs.aiEndpoint).startsWith("https://") && Prefs.aiToken.isNotBlank()

    /**
     * Normalise whatever was typed into "Worker URL" to just scheme + host (pure, unit-tested):
     * adds https:// if missing, drops spaces, any path such as /v1/health or /v1/chat, query
     * and trailing slashes, and lower-cases the host. Paths there were causing HTTP 404s.
     */
    fun baseUrl(raw: String): String {
        var s = raw.trim().replace(" ", "")
        if (s.isEmpty()) return ""
        if (!s.contains("://")) s = "https://$s"
        val scheme = s.substringBefore("://").lowercase()
        val host = s.substringAfter("://").substringBefore('/').substringBefore('?').substringBefore('#').lowercase()
        return "$scheme://$host"
    }

    val installId: String
        get() = Prefs.raw.getString("installId", null) ?: UUID.randomUUID().toString().also { Prefs.raw.edit().putString("installId", it).apply() }

    /** Parse + validate a Worker response (pure, unit-tested). Invalid actions are dropped, never executed. */
    fun parse(body: String): Pair<Reply, String?> {
        val o = JSONObject(body)
        val text = o.optString("reply", "").take(600)
        val actionJson = o.optJSONObject("action")
        if (actionJson == null) return Reply(text, null, handledLocally = false) to null
        val v = ActionValidator.validate(actionJson)
        return if (v.isSuccess) Reply(text, v.getOrNull(), handledLocally = false) to null
        else Reply(text.ifBlank { "I can't do that." }, null, handledLocally = false) to ("Rejected action: " + v.exceptionOrNull()?.message)
    }

    private fun headers() = mapOf(
        "Authorization" to "Bearer ${Prefs.aiToken}",
        "X-Nova-Install" to installId,
        "Content-Type" to "application/json",
    )

    /**
     * Ask the Worker. The question is logged in [AiRouter]: first the Worker's plan (which model
     * it will ask, from POST /v1/route — no AI call), then the model that actually answered.
     */
    fun chat(text: String, context: Map<String, String>, done: (Result<Pair<Reply, String?>>) -> Unit) {
        val url = baseUrl(Prefs.aiEndpoint) + "/v1/chat"
        val body = JSONObject().apply {
            put("text", text.take(500))
            put("context", JSONObject(context))
        }.toString()
        val rid = AiRouter.begin(Callee.NOVA, text)
        plan(text) { AiRouter.planned(rid, it) }
        Net.bg.execute {
            var raw = ""
            val r = runCatching {
                raw = Net.request("POST", url, body, headers(), timeoutMs = 20_000)
                parse(raw)
            }.recoverCatching { e ->
                if (e is HttpException) raw = e.body
                throw Exception(describe(e))
            }
            main.post {
                AiRouter.answered(rid, AiRouter.parseWorkerRoute(raw), r.isSuccess, r.exceptionOrNull()?.message ?: "")
                done(r)
            }
        }
    }

    /** Which model the Worker would pick for [text] (POST /v1/route). Null on any error. */
    fun plan(text: String, done: (RouteEntry?) -> Unit) {
        val body = JSONObject().put("text", text.take(500)).put("context", JSONObject()).toString()
        Net.bg.execute {
            val plan = runCatching { AiRouter.parsePlan(Net.request("POST", baseUrl(Prefs.aiEndpoint) + "/v1/route", body, headers(), timeoutMs = 6_000)) }.getOrNull()
            main.post { done(plan) }
        }
    }

    /** The Worker's model list (GET /v1/models), stored in [AiRouter]. */
    fun models(done: ((Result<List<ModelInfo>>) -> Unit)? = null) {
        if (!configured) { done?.invoke(Result.failure(Exception("Cloud AI is off"))); return }
        Net.bg.execute {
            val r = runCatching { AiRouter.parseWorkerModels(Net.get(baseUrl(Prefs.aiEndpoint) + "/v1/models", headers(), timeoutMs = 8_000)) }
                .recoverCatching { throw Exception(describe(it)) }
            main.post { r.onSuccess { AiRouter.setModels(Callee.NOVA, it) }; done?.invoke(r) }
        }
    }

    fun health(done: (String) -> Unit) {
        Net.bg.execute {
            val msg = runCatching {
                val o = JSONObject(Net.get(baseUrl(Prefs.aiEndpoint) + "/v1/health"))
                if (!o.optBoolean("ok")) throw org.json.JSONException("not a NØVA Worker")
                "OK · ${o.optString("provider")} · ${o.optString("version")}"
            }.getOrElse { describe(it) + "\n\nAddress used: " + baseUrl(Prefs.aiEndpoint) }
            main.post { done(msg) }
        }
    }

    fun describe(e: Throwable): String = when (e) {
        is HttpException -> when (e.code) {
            401, 403 -> "Cloud AI rejected the access token — it must match NOVA_ACCESS_TOKEN exactly"
            404 -> "Cloud AI address not found — check the Worker URL spelling in Settings → Cloud AI (it ends in .workers.dev)"
            429 -> "Cloud AI limit reached — local commands still work"
            in 500..599 -> "Cloud AI is having trouble (${e.code})"
            else -> "Cloud AI error ${e.code}"
        }
        is java.net.UnknownHostException -> "Can't find that address — check the Worker URL, or the internet connection"
        is java.net.ConnectException -> "No internet — local commands still work"
        is java.net.SocketTimeoutException -> "Cloud AI timed out"
        is javax.net.ssl.SSLException, is java.security.cert.CertificateException ->
            "Secure connection failed — check the phone's date & time are correct"
        is org.json.JSONException -> "Cloud AI sent a malformed reply"
        else -> e.message ?: "Cloud AI error"
    }
}
