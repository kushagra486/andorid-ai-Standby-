import test from "node:test";
import assert from "node:assert/strict";
import { validateAction, parseModelJson, shapeReply, validateRequest, safeEqual, classifyTask, planRoute } from "../src/lib.js";
import worker from "../src/index.js";

test("allowlisted actions pass and are normalised", () => {
  assert.deepEqual(validateAction({ type: "set_timer", args: { minutes: "5" } }), { type: "SET_TIMER", args: { minutes: 5 } });
  assert.deepEqual(validateAction({ type: "SHOW_SCREEN", args: { screen: "Dashboard" } }), { type: "SHOW_SCREEN", args: { screen: "dashboard" } });
});

test("unknown actions, extra args, links and bad ranges are rejected", () => {
  assert.equal(validateAction({ type: "RUN_SHELL", args: { cmd: "ls" } }), null);
  assert.equal(validateAction({ type: "SET_TIMER", args: { minutes: 5, x: 1 } }), null);
  assert.equal(validateAction({ type: "SPOTIFY_PLAY", args: { query: "https://evil.example" } }), null);
  assert.equal(validateAction({ type: "SET_VOLUME", args: { level: 101 } }), null);
  assert.equal(validateAction({ type: "ADD_REMINDER", args: { text: "x", at: "24:00" } }), null);
  assert.equal(validateAction({ type: "SET_TIMER", args: { minutes: { nested: 1 } } }), null);
  assert.equal(validateAction("SET_TIMER"), null);
});

test("model json is extracted from fenced or chatty output", () => {
  assert.deepEqual(parseModelJson('Sure!\n```json\n{"reply":"Hi","action":null}\n```'), { reply: "Hi", action: null });
  assert.equal(parseModelJson("no json here"), null);
  const shaped = shapeReply({ reply: "ok", action: { type: "DELETE_FILES" } });
  assert.equal(shaped.action, null);
});

test("request validation", () => {
  assert.equal(typeof validateRequest({}), "string");
  assert.equal(typeof validateRequest({ text: "" }), "string");
  assert.equal(typeof validateRequest({ text: "x".repeat(501) }), "string");
  assert.deepEqual(validateRequest({ text: " hi ", context: { time: "9:41", big: "x".repeat(500) } }), { text: "hi", context: { time: "9:41" } });
});

test("token comparison", () => {
  assert.ok(safeEqual("abc", "abc"));
  assert.ok(!safeEqual("abc", "abd"));
  assert.ok(!safeEqual("", ""));
  assert.ok(!safeEqual("abc", "abcd"));
});

const env = (extra = {}) => ({
  NOVA_ACCESS_TOKEN: "secret-token",
  AI: { run: async () => ({ response: '{"reply":"Timer started","action":{"type":"SET_TIMER","args":{"minutes":3}}}' }) },
  ...extra,
});
const chat = (headers, body) => new Request("https://nova.test/v1/chat", { method: "POST", headers: { "content-type": "application/json", ...headers }, body: JSON.stringify(body) });

test("health endpoint exposes no secrets", async () => {
  const r = await worker.fetch(new Request("https://nova.test/v1/health"), env({ GEMINI_API_KEY: "k" }));
  const j = await r.json();
  assert.equal(r.status, 200); assert.equal(j.provider, "gemini");
  assert.ok(!JSON.stringify(j).includes("secret-token") && !JSON.stringify(j).includes('"k"'));
});

test("chat requires the access token", async () => {
  assert.equal((await worker.fetch(chat({}, { text: "hi" }), env())).status, 401);
  assert.equal((await worker.fetch(chat({ authorization: "Bearer wrong" }, { text: "hi" }), env())).status, 401);
});

test("chat returns validated reply via Workers AI", async () => {
  const r = await worker.fetch(chat({ authorization: "Bearer secret-token" }, { text: "set a 3 minute timer" }), env());
  assert.equal(r.status, 200);
  const j = await r.json();
  assert.deepEqual({ reply: j.reply, action: j.action }, { reply: "Timer started", action: { type: "SET_TIMER", args: { minutes: 3 } } });
  assert.equal(j.route.provider, "workers-ai");
  assert.equal(j.route.task, "command");
});

test("rate limiting and bad input", async () => {
  const limited = env({ RATE_LIMITER: { limit: async () => ({ success: false }) } });
  assert.equal((await worker.fetch(chat({ authorization: "Bearer secret-token" }, { text: "hi" }), limited)).status, 429);
  assert.equal((await worker.fetch(chat({ authorization: "Bearer secret-token" }, { nope: 1 }), env())).status, 400);
});

test("provider failure is reported without content", async () => {
  const broken = env({ AI: { run: async () => { throw new Error("boom"); } } });
  const r = await worker.fetch(chat({ authorization: "Bearer secret-token" }, { text: "hi" }), broken);
  assert.equal(r.status, 502);
});

test("provider selection prefers keys, honours AI_PROVIDER, falls back to Workers AI", async () => {
  const { provider } = await import("../src/index.js");
  assert.equal(provider({ AI: {} }), "workers-ai");
  assert.equal(provider({ AI: {}, GROQ_API_KEY: "g" }), "groq");
  assert.equal(provider({ AI: {}, OPENROUTER_API_KEY: "o", NVIDIA_API_KEY: "n" }), "nvidia");
  assert.equal(provider({ AI: {}, GROQ_API_KEY: "g", AI_PROVIDER: "workers-ai" }), "workers-ai");
  assert.equal(provider({ AI: {}, AI_PROVIDER: "nvidia" }), "workers-ai");      // forced provider without key is ignored
  assert.equal(provider({}), "none");
});

test("OpenAI-compatible providers (Groq) are called with the key and validated", async () => {
  const realFetch = globalThis.fetch;
  let seen;
  globalThis.fetch = async (url, init) => {
    seen = { url, auth: init.headers.authorization, body: JSON.parse(init.body) };
    return new Response(JSON.stringify({ choices: [{ message: { content: '{"reply":"Hi!","action":{"type":"RUN_SHELL"}}' } }] }), { status: 200 });
  };
  try {
    const r = await worker.fetch(chat({ authorization: "Bearer secret-token" }, { text: "hello" }), env({ GROQ_API_KEY: "gk" }));
    assert.equal(r.status, 200);
    const j = await r.json();
    assert.deepEqual({ reply: j.reply, action: j.action }, { reply: "Hi!", action: null });
    assert.equal(j.route.model, "openai/gpt-oss-20b");
    assert.match(seen.url, /api\.groq\.com/);
    assert.equal(seen.auth, "Bearer gk");
    assert.equal(seen.body.model, "openai/gpt-oss-20b");
    assert.equal(seen.body.reasoning_effort, "low");
  } finally { globalThis.fetch = realFetch; }
});

test("unauthenticated requests are rate limited by IP before the token check", async () => {
  const keys = [];
  const limiter = env({ RATE_LIMITER: { limit: async ({ key }) => { keys.push(key); return { success: !key.startsWith("ip:") }; } } });
  const r = await worker.fetch(chat({ authorization: "Bearer wrong", "cf-connecting-ip": "1.2.3.4", "x-nova-install": "rotating" }, { text: "hi" }), limiter);
  assert.equal(r.status, 429);
  assert.deepEqual(keys, ["ip:1.2.3.4"]);
});


test("Groq model failure falls back to the next model, then to Workers AI", async () => {
  const realFetch = globalThis.fetch;
  const tried = [];
  globalThis.fetch = async (url, init) => {
    const body = JSON.parse(init.body); tried.push(body.model);
    if (body.model === "openai/gpt-oss-20b") return new Response('{"error":{"message":"model not available"}}', { status: 404 });
    return new Response(JSON.stringify({ choices: [{ message: { content: '{"reply":"From 8b","action":null}' } }] }), { status: 200 });
  };
  try {
    const r = await worker.fetch(chat({ authorization: "Bearer secret-token" }, { text: "hi" }), env({ GROQ_API_KEY: "gk" }));
    const j = await r.json();
    assert.deepEqual({ reply: j.reply, action: j.action }, { reply: "From 8b", action: null });
    assert.equal(j.route.model, "llama-3.1-8b-instant");
    assert.deepEqual(tried, ["openai/gpt-oss-20b", "llama-3.1-8b-instant"]);

    // Every Groq model failing → the built-in Workers AI answers instead of an error.
    globalThis.fetch = async () => new Response("{}", { status: 500 });
    const r2 = await worker.fetch(chat({ authorization: "Bearer secret-token" }, { text: "hi" }), env({ GROQ_API_KEY: "gk" }));
    assert.equal(r2.status, 200);
    const j2 = await r2.json();
    assert.equal(j2.reply, "Timer started");
    assert.equal(j2.route.provider, "workers-ai");
    assert.equal(j2.route.skipped[0].provider, "groq");

    // A rejected key is reported with the upstream status when there is no fallback.
    globalThis.fetch = async () => new Response("{}", { status: 401 });
    const noAi = env({ GROQ_API_KEY: "bad" }); delete noAi.AI;
    const r3 = await worker.fetch(chat({ authorization: "Bearer secret-token" }, { text: "hi" }), noAi);
    assert.equal(r3.status, 502);
    const j3 = await r3.json();
    assert.equal(j3.upstream_status, 401);
    assert.equal(j3.skipped[0].reason, "key rejected");
  } finally { globalThis.fetch = realFetch; }
});


test("questions are classified into tasks", () => {
  assert.equal(classifyTask("set a timer for 5 minutes").task, "command");
  assert.equal(classifyTask("write a python function that reverses a list").task, "code");
  assert.equal(classifyTask("explain why my plants keep dying even with regular watering").task, "reasoning");
  assert.equal(classifyTask("draft a polite email to my teacher asking for an extension please").task, "writing");
  assert.equal(classifyTask("capital of japan?").task, "quick");
  assert.equal(classifyTask("tell me something interesting about octopuses and their many arms").task, "general");
});

test("route plan orders providers for the task and skips missing keys", () => {
  const have = (...ps) => (p) => ps.includes(p);
  assert.deepEqual(planRoute("fix this kotlin bug", have("groq", "nvidia", "workers-ai")).order, ["nvidia", "groq", "workers-ai"]);
  assert.deepEqual(planRoute("what time is it in tokyo", have("groq", "nvidia", "workers-ai")).order, ["groq", "workers-ai", "nvidia"]);
  assert.deepEqual(planRoute("fix this kotlin bug", have("groq", "nvidia"), "groq").order, ["groq", "nvidia"]);
});

const authed = (path, method = "GET", body) => new Request(`https://nova.test${path}`, {
  method, headers: { authorization: "Bearer secret-token", "content-type": "application/json" }, body: body ? JSON.stringify(body) : undefined,
});

test("code questions go to NVIDIA NIM's coder model and the route says so", async () => {
  const realFetch = globalThis.fetch;
  const seen = [];
  globalThis.fetch = async (url, init) => {
    seen.push({ url, model: JSON.parse(init.body).model });
    return new Response(JSON.stringify({ choices: [{ message: { content: '{"reply":"Use reversed()","action":null}' } }] }), { status: 200 });
  };
  try {
    const e = env({ GROQ_API_KEY: "g", NVIDIA_API_KEY: "n" });
    const plan = await (await worker.fetch(authed("/v1/route", "POST", { text: "write a python function to reverse a list" }), e)).json();
    assert.equal(plan.task, "code");
    assert.deepEqual(plan.order.map((o) => o.provider), ["nvidia", "groq", "workers-ai"]);
    assert.equal(plan.order[0].model, "qwen/qwen2.5-coder-32b-instruct");
    assert.equal(seen.length, 0);                       // planning never calls a model

    const j = await (await worker.fetch(authed("/v1/chat", "POST", { text: "write a python function to reverse a list" }), e)).json();
    assert.match(seen[0].url, /integrate\.api\.nvidia\.com/);
    assert.equal(j.route.provider, "nvidia");
    assert.equal(j.route.model, "qwen/qwen2.5-coder-32b-instruct");
    assert.equal(j.route.task_label, "Code");
  } finally { globalThis.fetch = realFetch; }
});

test("a rate-limited provider is skipped and the next one answers", async () => {
  const realFetch = globalThis.fetch;
  globalThis.fetch = async (url) => /groq/.test(url)
    ? new Response("{}", { status: 429 })
    : new Response(JSON.stringify({ choices: [{ message: { content: '{"reply":"From NIM","action":null}' } }] }), { status: 200 });
  try {
    const e = env({ GROQ_API_KEY: "g", NVIDIA_API_KEY: "n" }); delete e.AI;
    const j = await (await worker.fetch(authed("/v1/chat", "POST", { text: "hello" }), e)).json();
    assert.equal(j.reply, "From NIM");
    assert.equal(j.route.skipped[0].reason, "rate limit");
  } finally { globalThis.fetch = realFetch; }
});

test("model list needs the token and shows no keys", async () => {
  assert.equal((await worker.fetch(new Request("https://nova.test/v1/models"), env())).status, 401);
  const j = await (await worker.fetch(authed("/v1/models"), env({ NVIDIA_API_KEY: "nvapi-secret" }))).json();
  const nim = j.providers.find((p) => p.id === "nvidia");
  assert.ok(nim.ready && nim.best_for.includes("Code"));
  assert.equal(nim.task_models.Code, "qwen/qwen2.5-coder-32b-instruct");
  assert.ok(!JSON.stringify(j).includes("nvapi-secret"));
  assert.equal(j.providers.find((p) => p.id === "groq").ready, false);
});
