package com.nova.ai

import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AiRouterTest {
    @Before fun reset() = AiRouter.clear()

    @Test fun `worker chat route names the model that answered and what was skipped`() {
        val r = AiRouter.parseWorkerRoute("""{"reply":"hi","route":{"task":"code","task_label":"Code","why":"mentions python","provider":"nvidia",
            "name":"NVIDIA NIM","model":"qwen/qwen2.5-coder-32b-instruct","ms":1234,"skipped":[{"provider":"groq","name":"Groq","reason":"429"}]}}""", now = 5)!!
        assertEquals("Code", r.task); assertEquals("NVIDIA NIM", r.provider); assertEquals("qwen/qwen2.5-coder-32b-instruct", r.model)
        assertEquals(1234L, r.ms); assertEquals(listOf("Groq: 429"), r.skipped)
        assertNull(AiRouter.parseWorkerRoute("""{"reply":"old worker"}"""))
    }

    @Test fun `plan picks the first provider in order`() {
        val p = AiRouter.parsePlan("""{"task":"quick","task_label":"Quick","why":"short","order":[{"provider":"groq","name":"Groq","model":"m1"},{"provider":"ai","name":"Workers AI","model":"m2"}]}""")!!
        assertEquals("Groq", p.provider); assertEquals("m1", p.model); assertEquals("Quick", p.task)
        assertNull(AiRouter.parsePlan("""{"order":[]}"""))
    }

    @Test fun `a NOVA route goes planning, answering, answered and stops being current`() {
        val id = AiRouter.begin(Callee.NOVA, "write a haiku", now = 1_000)
        assertEquals("planning", AiRouter.current(now = 1_500)!!.status)
        AiRouter.planned(id, AiRouter.parsePlan("""{"task":"writing","task_label":"Writing","order":[{"name":"Gemini","model":"g"}]}"""))
        assertEquals("Gemini · g", AiRouter.current(now = 1_500)!!.who())
        AiRouter.answered(id, AiRouter.parseWorkerRoute("""{"route":{"task_label":"Writing","name":"OpenRouter","model":"o","ms":9}}"""), ok = true)
        assertNull(AiRouter.current(now = 1_500))
        assertEquals("OpenRouter", AiRouter.routes().first().provider)
    }

    @Test fun `stale active routes are not current`() {
        AiRouter.begin(Callee.NOVA, "hello", now = 0)
        assertNull(AiRouter.current(now = 10 * 60_000))
    }

    @Test fun `pi routes replace the JARVIS side and keep NOVA routes`() {
        AiRouter.begin(Callee.NOVA, "nova q", now = 100)
        val routes = AiRouter.parsePiRoutes(JSONArray("""[{"id":7,"question":"disk?","task":"system","task_label":"System","backend":"gemini",
            "model":"gemini-2.5-flash","status":"answered","ms":800,"started":200.5,"skipped":[{"backend":"groq","reason":"limit"}]}]"""))
        assertEquals("pi-7", routes[0].id); assertEquals(200_500L, routes[0].at); assertEquals(listOf("groq: limit"), routes[0].skipped)
        AiRouter.mergeJarvis(routes); AiRouter.mergeJarvis(routes)
        assertEquals(2, AiRouter.routes().size)
        assertEquals(Callee.JARVIS, AiRouter.routes().first().source)
    }

    @Test fun `model lists parse readiness and best uses`() {
        val m = AiRouter.parseWorkerModels("""{"providers":[{"id":"nvidia","name":"NVIDIA NIM","ready":true,"model":"meta/llama","best_for":["Code"]},{"id":"groq","name":"Groq","ready":false,"model":"x","best_for":[]}]}""")
        assertEquals(2, m.size); assertTrue(m[0].ready); assertEquals(listOf("Code"), m[0].bestFor)
        assertEquals(emptyList<ModelInfo>(), AiRouter.parseWorkerModels("not json"))
        assertEquals("NVIDIA NIM", AiRouter.parsePiModels(JSONArray("""[{"id":"nvidia","name":"NVIDIA NIM","ready":true}]"""))[0].name)
    }
}
