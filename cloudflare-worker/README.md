# NØVA AI Worker (Cloudflare)

Optional cloud brain for general questions. The phone sends a short text; this Worker calls an
AI model and returns `{"reply": "...", "action": null | {...}}`. Actions are validated here **and**
again on the phone against the same allowlist. Nothing in the APK or Git contains a provider key.

| Endpoint | Purpose |
|---|---|
| `GET /v1/health` | `{ok, version, provider}` — no secrets |
| `GET /v1/models` | token required: each provider, its model, whether it has a key, what it is best at |
| `POST /v1/route` | token required: how a question would be routed (task + provider order), without calling any model |
| `POST /v1/chat` | `Authorization: Bearer <NOVA_ACCESS_TOKEN>`, body `{"text": "...", "context": {...}}` → `{reply, action, route}` |

**AI router.** Each question is sorted into a task, and the providers you have keys for are tried
in the order best for that task. `route` in the reply names the task, the provider and model that
answered, how long it took and any provider skipped (rate limit, bad key, error). The NØVA app
shows this on its **AI Router** page.

| Task | Example | Provider order |
|---|---|---|
| Phone command | "set a 5 minute timer" | Groq → Workers AI → NVIDIA → Gemini → OpenRouter |
| Quick answer | "capital of Japan?" | Groq → Workers AI → Gemini → NVIDIA → OpenRouter |
| Code | "fix this Kotlin bug" | NVIDIA NIM (coder model) → OpenRouter → Groq → Gemini → Workers AI |
| Reasoning | "compare these two phones" | OpenRouter → NVIDIA → Gemini → Groq → Workers AI |
| Writing | "draft an email…" | Gemini → OpenRouter → NVIDIA → Groq → Workers AI |
| General | anything else | Groq → NVIDIA → Gemini → OpenRouter → Workers AI |

Set `AI_PROVIDER` to always try one provider first.

| Secret | Provider | Default model (change in `wrangler.jsonc` vars) | Free tier (check current limits) |
|---|---|---|---|
| `GROQ_API_KEY` | Groq — console.groq.com | `openai/gpt-oss-20b` → fallback `llama-3.1-8b-instant` | free, very fast, per-minute/day limits |
| `OPENROUTER_API_KEY` | OpenRouter — openrouter.ai | `meta-llama/llama-3.3-70b-instruct:free` → `openrouter/free` (`OPENROUTER_REASONING_MODEL` for reasoning) | `:free` models, low daily limit |
| `NVIDIA_API_KEY` | NVIDIA NIM — build.nvidia.com | `meta/llama-3.3-70b-instruct`; code: `qwen/qwen2.5-coder-32b-instruct` (`NVIDIA_CODE_MODEL`) | free developer access, about 40 requests/minute |
| `GEMINI_API_KEY` | Google Gemini | `gemini-2.5-flash` | free tier |
| *(none)* | **Workers AI** (built in) | `@cf/meta/llama-3.1-8b-instruct` | free daily allowance, no key |

Model names get retired or moved off free tiers over time. Within a provider the Worker tries the task's model, the configured model, then built-in fallbacks; then it moves to the next provider. Errors include the provider status (`upstream_status`) and the list of skipped providers.
**Limits:** 20 requests/minute per installation (rate-limiting binding), 500 characters per request.
**Privacy:** prompts and replies are never logged; only error status codes.

## Deploy from GitHub (recommended — nothing to install)

1. Cloudflare dashboard → **My Profile → API Tokens → Create Token → "Edit Cloudflare Workers"** template →
   Account resources: your account → Create → copy the token.
   (First time using Workers? Open **Workers & Pages** once so Cloudflare creates your `workers.dev` subdomain.)
2. GitHub repo → **Settings → Secrets and variables → Actions → New repository secret**:
   * `CLOUDFLARE_API_TOKEN` = the token from step 1
   * `NOVA_ACCESS_TOKEN` = any long random string (e.g. from a password generator) — keep it, the phone needs it
   * optional `GEMINI_API_KEY`
3. **Actions → Deploy AI Worker → Run workflow**. The run summary shows the Worker URL.
4. Phone: **Settings → Cloud AI** → Use Cloud AI, Worker URL, Access token (same as step 2) → Test connection.

## Or: Cloudflare's own Git integration (Workers Builds)

If you connected this repo in the Cloudflare dashboard, set **Worker → Settings → Build →
Root directory = `cloudflare-worker`** (deploy command `npx wrangler deploy`). The Worker name must stay
`andorid-ai-standby` (matches `wrangler.jsonc`). Add `NOVA_ACCESS_TOKEN` (and any AI key) under
**Settings → Variables and Secrets** as type *Secret*, or let the GitHub workflow set them.

## Deploy from your computer

```bash
cd cloudflare-worker
npx wrangler login                       # opens the browser
npx wrangler deploy                      # → https://andorid-ai-standby.<your-subdomain>.workers.dev
openssl rand -hex 24                     # make an access token
npx wrangler secret put NOVA_ACCESS_TOKEN   # paste it
npx wrangler secret put GEMINI_API_KEY      # optional: from aistudio.google.com/apikey
```

Then on the phone: **Settings → Cloud AI** → Worker URL + the same access token → *Test connection*.

## Test

```bash
npm test        # node --test, no network needed
```

Free tiers and quotas change; ₹0 is a target, not a guarantee. If the quota runs out the phone
says so and all local commands keep working.
