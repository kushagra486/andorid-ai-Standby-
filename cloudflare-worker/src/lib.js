// Pure helpers shared by the Worker and its tests (no Cloudflare APIs here).

export const VERSION = "2.0.0";

/** Mirror of the Android allowlist (app/src/main/java/com/nova/actions/Actions.kt). */
export const ACTIONS = {
  SHOW_SCREEN: { screen: ["pet", "clock", "dual", "dashboard", "photos", "music", "assistant"] },
  PET_SLEEP: {},
  PET_WAKE: {},
  NIGHT_MODE: { mode: ["on", "off", "auto"] },
  SET_TIMER: { minutes: "number", label: "text" },
  CANCEL_TIMERS: {},
  ADD_REMINDER: { text: "text", in_minutes: "number", at: "hhmm" },
  MEDIA: { command: ["play", "pause", "toggle", "next", "previous"] },
  SPOTIFY_PLAY: { query: "text", kind: ["playlist", "artist", "album", "track", "any"] },
  SPOTIFY_TRANSFER: { device: "text" },
  SET_VOLUME: { level: "percent" },
  SET_BRIGHTNESS: { level: "percent" },
  SMART_HOME: { device: "text", command: ["on", "off", "toggle"] },
  OPEN_SETTINGS: {},
};

const URL_LIKE = /(:\/\/|www\.|\.(com|net|org|io|in)\b|<|>|\{|\}|`|;|\$\()/i;

/** Returns a cleaned action or null. Never throws. */
export function validateAction(a) {
  if (!a || typeof a !== "object") return null;
  const type = String(a.type || "").toUpperCase();
  const spec = ACTIONS[type];
  if (!spec) return null;
  const args = a.args && typeof a.args === "object" && !Array.isArray(a.args) ? a.args : {};
  const out = {};
  for (const [k, v] of Object.entries(args)) {
    const rule = spec[k];
    if (rule === undefined) return null;
    if (typeof v !== "string" && typeof v !== "number") return null;
    const s = String(v).trim();
    if (s.length > 80 || URL_LIKE.test(s)) return null;
    if (Array.isArray(rule)) { if (!rule.includes(s.toLowerCase())) return null; out[k] = s.toLowerCase(); continue; }
    if (rule === "number") { const n = Number(s); if (!isFinite(n) || n <= 0 || n > 43200) return null; out[k] = n; continue; }
    if (rule === "percent") { const n = Number(s); if (!Number.isInteger(n) || n < 0 || n > 100) return null; out[k] = n; continue; }
    if (rule === "hhmm") { if (!/^([01]?\d|2[0-3]):[0-5]\d$/.test(s)) return null; out[k] = s; continue; }
    if (!s) return null;
    out[k] = s;
  }
  return { type, args: out };
}

/** Pull the first JSON object out of model text (models sometimes wrap it in prose/fences). */
export function parseModelJson(text) {
  if (typeof text !== "string") return null;
  const cleaned = text.replace(/```(?:json)?/g, "");
  const start = cleaned.indexOf("{");
  const end = cleaned.lastIndexOf("}");
  if (start < 0 || end <= start) return null;
  try { return JSON.parse(cleaned.slice(start, end + 1)); } catch { return null; }
}

/** Shape the final response: short reply text + validated action (or null). */
export function shapeReply(modelObj, fallbackText) {
  const reply = typeof modelObj?.reply === "string" ? modelObj.reply.slice(0, 600) : (fallbackText || "").slice(0, 600);
  const action = modelObj?.action ? validateAction(modelObj.action) : null;
  return { reply: reply || "Sorry, I don't have an answer for that.", action };
}

/** Validate the request body from the phone. Returns {text, context} or an error string. */
export function validateRequest(body) {
  if (!body || typeof body !== "object") return "body must be JSON";
  if (typeof body.text !== "string") return "text is required";
  const text = body.text.trim();
  if (!text || text.length > 500) return "text must be 1-500 characters";
  const context = {};
  if (body.context && typeof body.context === "object") {
    for (const [k, v] of Object.entries(body.context).slice(0, 6)) {
      if (typeof v === "string" && v.length <= 120) context[k] = v;
    }
  }
  return { text, context };
}

/** Constant-time string comparison for the access token. */
export function safeEqual(a, b) {
  if (typeof a !== "string" || typeof b !== "string" || a.length === 0) return false;
  let diff = a.length ^ b.length;
  for (let i = 0; i < Math.max(a.length, b.length); i++) diff |= (a.charCodeAt(i) || 0) ^ (b.charCodeAt(i) || 0);
  return diff === 0;
}

export const SYSTEM_PROMPT = `You are NØVA, a small friendly robot desk companion living on an Android phone.
Answer in at most 2 short sentences (it may be spoken aloud). Be warm and concise.
You may propose ONE action from this allowlist when the user clearly asks for it:
${Object.entries(ACTIONS).map(([t, a]) => `- ${t}(${Object.keys(a).join(", ")})`).join("\n")}
Never invent other actions, never include links or code.
Respond ONLY with JSON: {"reply": "<text>", "action": null | {"type": "<TYPE>", "args": {...}}}`;


// ---------------------------------------------------------------- AI router

/** Kinds of question; each has its own provider order. */
export const TASKS = {
  command: "Phone command",
  quick: "Quick answer",
  code: "Code",
  reasoning: "Reasoning",
  writing: "Writing",
  general: "General",
};

export const PROVIDER_NAMES = {
  groq: "Groq",
  openrouter: "OpenRouter",
  nvidia: "NVIDIA NIM",
  gemini: "Google Gemini",
  "workers-ai": "Cloudflare Workers AI",
};

/** Best first. Providers without a key are skipped; Workers AI is the built-in last resort. */
export const PREFER = {
  command: ["groq", "workers-ai", "nvidia", "gemini", "openrouter"],     // short JSON, fastest first
  quick: ["groq", "workers-ai", "gemini", "nvidia", "openrouter"],
  code: ["nvidia", "openrouter", "groq", "gemini", "workers-ai"],
  reasoning: ["openrouter", "nvidia", "gemini", "groq", "workers-ai"],
  writing: ["gemini", "openrouter", "nvidia", "groq", "workers-ai"],
  general: ["groq", "nvidia", "gemini", "openrouter", "workers-ai"],
};

const RULES = [
  ["command", /\b(timer|remind|alarm|play|pause|skip|next song|volume|brightness|night mode|turn (on|off)|lamp|light|spotify|show (the )?(clock|music|photos|dashboard))\b/],
  ["code", /\b(code|script|python|javascript|kotlin|java|bash|function|regex|bug|compile|sql|json|api|debug|error message)\b/],
  ["reasoning", /\b(why|explain|compare|analy[sz]e|pros and cons|plan|strategy|step by step|calculate|difference between|should i)\b/],
  ["writing", /\b(write|draft|email|letter|poem|story|summari[sz]e|rewrite|translate|caption)\b/],
];

/** {task, why} for a question. Pure. */
export function classifyTask(text) {
  const t = String(text || "").toLowerCase();
  for (const [task, re] of RULES) {
    const m = t.match(re);
    if (m) return { task, why: `mentions "${m[0]}"` };
  }
  if (t.split(/\s+/).filter(Boolean).length <= 8) return { task: "quick", why: "short question" };
  return { task: "general", why: "no special topic" };
}

/**
 * Provider order for this question. `usable(p)` says whether a provider has its key;
 * `forced` (the AI_PROVIDER var) goes first when usable. Pure.
 */
export function planRoute(text, usable, forced) {
  const { task, why } = classifyTask(text);
  let order = PREFER[task].filter(usable);
  if (forced && usable(forced)) order = [forced, ...order.filter((p) => p !== forced)];
  return { task, task_label: TASKS[task], why, order };
}
