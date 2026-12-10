// NØVA AI proxy — Cloudflare Worker.
// The phone sends minimal text; provider keys stay here as Worker secrets.
// Endpoints: GET /v1/health, GET /v1/models, POST /v1/route, POST /v1/chat.
// No prompt or reply content is logged.
import {
  VERSION, SYSTEM_PROMPT, PREFER, PROVIDER_NAMES, TASKS,
  parseModelJson, planRoute, safeEqual, shapeReply, validateRequest,
} from "./lib.js";

const json = (obj, status = 200) =>
  new Response(JSON.stringify(obj), { status, headers: { "content-type": "application/json; charset=utf-8", "cache-control": "no-store" } });

// OpenAI-compatible providers with free tiers. Model names change over time: override with
// the *_MODEL vars in wrangler.jsonc. `taskModels` picks a better model for one kind of question.
const OPENAI_COMPAT = {
  groq: {
    key: "GROQ_API_KEY", url: "https://api.groq.com/openai/v1/chat/completions",
    modelVar: "GROQ_MODEL", model: "openai/gpt-oss-20b", fallbacks: ["llama-3.1-8b-instant"],
  },
  openrouter: {
    key: "OPENROUTER_API_KEY", url: "https://openrouter.ai/api/v1/chat/completions",
    modelVar: "OPENROUTER_MODEL", model: "meta-llama/llama-3.3-70b-instruct:free", fallbacks: ["openrouter/free"],
    taskModels: { reasoning: "OPENROUTER_REASONING_MODEL" },
  },
  nvidia: {
    key: "NVIDIA_API_KEY", url: "https://integrate.api.nvidia.com/v1/chat/completions",
    modelVar: "NVIDIA_MODEL", model: "meta/llama-3.3-70b-instruct",
    taskModels: { code: "NVIDIA_CODE_MODEL" },
    taskDefaults: { code: "qwen/qwen2.5-coder-32b-instruct" },
  },
};

/** Whether a provider can be used with this Worker's secrets and bindings. */
export function usable(env, p) {
  return Boolean((p === "gemini" && env.GEMINI_API_KEY) || (OPENAI_COMPAT[p] && env[OPENAI_COMPAT[p].key]) || (p === "workers-ai" && env.AI));
}

/** For /v1/health: the provider a general question goes to first. */
export function provider(env) {
  const plan = planRoute("hello there, how are you doing today my good friend", (p) => usable(env, p), env.AI_PROVIDER);
  return plan.order[0] || "none";
}

/** The models a provider tries for a task, best first. */
export function modelsFor(env, name, task) {
  if (name === "gemini") return [env.GEMINI_MODEL || "gemini-2.5-flash"];
  if (name === "workers-ai") return [env.WORKERS_AI_MODEL || "@cf/meta/llama-3.1-8b-instruct"];
  const cfg = OPENAI_COMPAT[name];
  const forTask = cfg.taskModels?.[task] ? (env[cfg.taskModels[task]] || cfg.taskDefaults?.[task]) : null;
  return [...new Set([forTask, env[cfg.modelVar], cfg.model, ...(cfg.fallbacks || [])].filter(Boolean))];
}

async function askOpenAICompat(env, name, task, text, context) {
  const cfg = OPENAI_COMPAT[name];
  const headers = { "content-type": "application/json", authorization: `Bearer ${env[cfg.key]}` };
  if (name === "openrouter") { headers["HTTP-Referer"] = "https://github.com/nova-zenfone"; headers["X-Title"] = "NOVA"; }
  // The task's model, the configured one, then built-in defaults: models get retired or moved off free tiers.
  let last = null;
  for (const model of modelsFor(env, name, task)) {
    const body = {
      model,
      messages: [
        { role: "system", content: SYSTEM_PROMPT },
        { role: "user", content: `Context: ${JSON.stringify(context)}\nUser: ${text}` },
      ],
      max_tokens: 700,
      temperature: 0.6,
    };
    // Reasoning models: keep thinking short so the answer fits, and don't return the reasoning.
    if (/gpt-oss/.test(model)) { body.reasoning_effort = "low"; body.include_reasoning = false; }
    const res = await fetch(cfg.url, { method: "POST", headers, body: JSON.stringify(body) });
    if (res.status === 429) throw Object.assign(new Error("rate limit"), { status: 429, upstream: 429, model });
    if (res.status === 401 || res.status === 403) {
      throw Object.assign(new Error("key rejected"), { status: 502, upstream: res.status, model });   // another model won't help
    }
    if (!res.ok) { last = Object.assign(new Error(`HTTP ${res.status}`), { status: 502, upstream: res.status, model }); continue; }
    const data = await res.json();
    const content = data?.choices?.[0]?.message?.content || "";
    if (content.trim()) return { raw: content, model };
    last = Object.assign(new Error("empty reply"), { status: 502, upstream: 200, model });
  }
  throw last || Object.assign(new Error("no model"), { status: 502 });
}

async function askGemini(env, text, context) {
  const model = modelsFor(env, "gemini")[0];
  const url = `https://generativelanguage.googleapis.com/v1beta/models/${encodeURIComponent(model)}:generateContent`;
  const res = await fetch(url, {
    method: "POST",
    headers: { "content-type": "application/json", "x-goog-api-key": env.GEMINI_API_KEY },
    body: JSON.stringify({
      systemInstruction: { parts: [{ text: SYSTEM_PROMPT }] },
      contents: [{ role: "user", parts: [{ text: `Context: ${JSON.stringify(context)}\nUser: ${text}` }] }],
      generationConfig: { responseMimeType: "application/json", maxOutputTokens: 300, temperature: 0.6 },
    }),
  });
  if (res.status === 429) throw Object.assign(new Error("rate limit"), { status: 429, upstream: 429, model });
  if (!res.ok) throw Object.assign(new Error(`HTTP ${res.status}`), { status: 502, upstream: res.status, model });
  const data = await res.json();
  return { raw: data?.candidates?.[0]?.content?.parts?.map((p) => p.text || "").join("") || "", model };
}

async function askWorkersAI(env, text, context) {
  const model = modelsFor(env, "workers-ai")[0];
  const out = await env.AI.run(model, {
    messages: [
      { role: "system", content: SYSTEM_PROMPT },
      { role: "user", content: `Context: ${JSON.stringify(context)}\nUser: ${text}` },
    ],
    max_tokens: 300,
  });
  return { raw: typeof out?.response === "string" ? out.response : JSON.stringify(out?.response ?? ""), model };
}

function ask(env, name, task, text, context) {
  if (name === "gemini") return askGemini(env, text, context);
  if (name === "workers-ai") return askWorkersAI(env, text, context);
  return askOpenAICompat(env, name, task, text, context);
}

async function rateLimited(env, key) {
  if (!env.RATE_LIMITER) return false;           // binding optional (wrangler.jsonc)
  const { success } = await env.RATE_LIMITER.limit({ key });
  return !success;
}

/** Everything the phone's AI Router page lists. Names and models only, never keys. */
export function modelList(env) {
  return Object.keys(PROVIDER_NAMES).map((id) => ({
    id, name: PROVIDER_NAMES[id], ready: usable(env, id),
    model: modelsFor(env, id, "general")[0],
    best_for: Object.entries(PREFER).filter(([, order]) => order[0] === id).map(([t]) => TASKS[t]),
    task_models: OPENAI_COMPAT[id]?.taskModels
      ? Object.fromEntries(Object.keys(OPENAI_COMPAT[id].taskModels).map((t) => [TASKS[t], modelsFor(env, id, t)[0]]))
      : {},
  }));
}

export default {
  async fetch(request, env) {
    const url = new URL(request.url);

    if (url.pathname === "/v1/health" && request.method === "GET") {
      return json({ ok: true, version: VERSION, provider: provider(env) });   // provider name only, never keys
    }

    const routes = { "/v1/chat": "POST", "/v1/route": "POST", "/v1/models": "GET" };
    if (!routes[url.pathname]) return json({ error: "not found" }, 404);
    if (request.method !== routes[url.pathname]) return json({ error: "method not allowed" }, 405);

    // Rate limit by client IP first, so tokens can't be brute-forced by rotating headers.
    const ip = request.headers.get("cf-connecting-ip") || "unknown";
    if (await rateLimited(env, "ip:" + ip)) return json({ error: "rate limited" }, 429);

    // Authenticate: owner-issued access token (Worker secret NOVA_ACCESS_TOKEN).
    const auth = request.headers.get("authorization") || "";
    const token = auth.startsWith("Bearer ") ? auth.slice(7) : "";
    if (!env.NOVA_ACCESS_TOKEN || !safeEqual(token, env.NOVA_ACCESS_TOKEN)) return json({ error: "unauthorized" }, 401);

    if (url.pathname === "/v1/models") {
      return json({ version: VERSION, tasks: TASKS, providers: modelList(env) });
    }

    // Then per installation.
    const install = (request.headers.get("x-nova-install") || ip).slice(0, 64);
    if (await rateLimited(env, "install:" + install)) return json({ error: "rate limited" }, 429);

    if ((Number(request.headers.get("content-length")) || 0) > 4096) return json({ error: "too large" }, 413);
    let body;
    try { body = await request.json(); } catch { return json({ error: "invalid json" }, 400); }
    const req = validateRequest(body);
    if (typeof req === "string") return json({ error: req }, 400);

    const plan = planRoute(req.text, (p) => usable(env, p), env.AI_PROVIDER);
    const planned = plan.order.map((p) => ({ provider: p, name: PROVIDER_NAMES[p], model: modelsFor(env, p, plan.task)[0] }));
    if (url.pathname === "/v1/route") {
      // The plan only, no AI call: the phone shows "asking <model>" while /v1/chat runs.
      return json({ task: plan.task, task_label: plan.task_label, why: plan.why, order: planned });
    }
    if (!plan.order.length) return json({ error: "no AI provider configured" }, 503);

    const started = Date.now();
    const skipped = [];
    let answer = null;
    let lastError = null;
    for (const p of plan.order) {
      try {
        answer = { provider: p, ...(await ask(env, p, plan.task, req.text, req.context)) };
        break;
      } catch (e) {
        lastError = e;
        // No content is logged — only which provider failed and its HTTP status.
        console.log(JSON.stringify({ event: "provider_error", provider: p, upstream: e.upstream || null, model: e.model || null }));
        skipped.push({ provider: p, name: PROVIDER_NAMES[p], model: e.model || null, reason: e.message || "error" });
      }
    }
    if (!answer) {
      return json({ error: "provider error", provider: plan.order[0], upstream_status: lastError?.upstream || null, skipped },
        lastError?.status === 429 ? 429 : 502);
    }
    const parsed = parseModelJson(answer.raw);
    return json({
      ...shapeReply(parsed, parsed ? "" : answer.raw),
      route: {
        task: plan.task, task_label: plan.task_label, why: plan.why,
        provider: answer.provider, name: PROVIDER_NAMES[answer.provider], model: answer.model,
        ms: Date.now() - started, skipped,
      },
    });
  },
};
