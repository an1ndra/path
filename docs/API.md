# API reference

Ready-made clients: [Bruno](../bruno/README.md) (26 requests, `.bru` files) and the
[Postman collection](path.postman_collection.json). A machine-readable OpenAPI 3
document is served at `/v3/api-docs` (Swagger UI at
`/swagger-ui.html` when `GATEWAY_SWAGGER_UI=true`). Everything below is the same
contract in prose.

Base URL: `http://localhost:8080` (override with `PORT`).

Two auth schemes:

| Surface | Header | Secret |
|---|---|---|
| `/v1/**` | `Authorization: Bearer sk-gw-...` | client key from `/admin/keys` |
| `/admin/**` | `X-Admin-Token: ...` | `GATEWAY_ADMIN_TOKEN` |

All bodies are JSON. Streaming responses are `text/event-stream`.

A ready-to-import Postman collection lives in
[`path.postman_collection.json`](path.postman_collection.json) with
[`path.postman_environment.json`](path.postman_environment.json).

---

## Errors

Every failure uses the OpenAI envelope:

```json
{"error": {"message": "The model 'nope' does not exist.", "type": "invalid_request_error", "code": "model_not_found"}}
```

| Code | HTTP | Meaning |
|---|---|---|
| `invalid_api_key` | 401 | no `Authorization` header, unknown key, or disabled key — deliberately one code, so the response cannot be used to test whether a key exists |
| `invalid_admin_token` | 401 | bad `X-Admin-Token` |
| `forbidden` | 403 | admin API disabled (no token configured) |
| `model_not_found` | 404 | no enabled route for that model id |
| `route_not_found` / `provider_not_found` / `key_not_found` | 404 | unknown admin target |
| `invalid_request` / `invalid_json` | 400 | body validation |
| `insufficient_credits` | 402 | balance cannot cover the call |
| `rate_limit_exceeded` | 429 | per-key RPM limit (has `Retry-After`) |
| `provider_not_configured` | 502 | provider row has no credential |
| `provider_auth_error` | 502 | upstream rejected the gateway's key (expired, revoked or wrong) |
| `upstream_invalid_request` | 400 | upstream rejected the client's body |
| `upstream_timeout` | 504 | connect/read/idle timeout |
| `upstream_network_error` | 502 | the provider could not be reached |
| `upstream_error` | 502 | upstream 5xx or unmapped failure |
| `all_providers_failed` | 502 | every route in the chain failed |
| `circuit_open` | 503 | provider parked by the circuit breaker |
| `concurrency_limit_exceeded` | 429 | too many in-flight requests for this key |
| `payload_too_large` | 413 | request body above `GATEWAY_MAX_REQUEST_BYTES` |
| `unsupported_parameter` | 422 | parameter has no equivalent for this provider |
| `model_not_allowed` | 403 | key's `allowed_models` does not cover the model |
| `key_ip_not_allowed` | 403 | key's `allowed_ips` does not cover the caller's address |
| `idempotency_conflict` | 409 | same `Idempotency-Key`, different body |
| `idempotency_in_progress` | 409 | duplicate while the first attempt is running |
| `shutting_down` | 503 | instance is draining; retry elsewhere |
| `unsupported_endpoint` | 501 | endpoint not available for this provider type |
| `route_exists` / `provider_exists` | 409 | duplicate admin create |

Upstream failures are translated into the gateway's own message. The provider's raw
text is **not** returned by default for authentication, network, timeout and 5xx
failures: it can name the provider, echo part of a credential (some providers include
the key prefix in an auth error), or expose internal hostnames. A 400/422 is the
exception, because its text describes the caller's own body (`context length exceeded`,
`unsupported role`) and is useful; it is passed through unchanged. The full cause is
logged with the provider slug and remains visible through
`POST /admin/providers/{id}/probe`. Set `GATEWAY_EXPOSE_UPSTREAM_DETAIL=true` when
debugging an integration and you want the raw text plus the per-route failure list in
the response.

---

## Console auth

The console signs in with a username/password account or GitHub OAuth. Successful login
returns a session token; send it as `X-Admin-Session`. Sessions expire after
`GATEWAY_SESSION_TTL` (default 7 days) and are revoked by logout.

| Method | Path | Purpose |
|---|---|---|
| GET | `/admin/auth/status` | public: `setup_required`, `github_enabled` |
| POST | `/admin/auth/setup` | create the first owner; only while no users exist |
| POST | `/admin/auth/login` | `{username,password}` → `{session,user,scopes}` |
| GET | `/admin/auth/me` | the signed-in user and scopes |
| POST | `/admin/auth/logout` | revoke the current session |
| GET | `/admin/auth/github/start` | `{authorize_url}` for the GitHub redirect |
| GET | `/admin/auth/github/callback` | GitHub redirect target; ends at the console |
| GET/POST | `/admin/users` | list/create console users |
| PATCH/DELETE | `/admin/users/{id}` | role, password, email, enable/disable, delete |

`X-Admin-Token` remains supported for automation and bootstrap; the console itself uses
sessions. A `viewer` can read but not mutate; `admin` and `owner` can write.

## Public API

### `POST /v1/chat/completions`

OpenAI chat-completions body. The gateway adds three optional routing fields:

| Field | Type | Meaning |
|---|---|---|
| `models` | string[] | fallback model ids, tried after `model` |
| `provider.order` | string[] | provider slug preference, e.g. `["groq","openai"]` |
| `provider.allow_fallbacks` | bool | `false` pins the first route; upstream errors surface |

Everything the provider understands is forwarded untouched; `model` is rewritten to
the route's upstream id. Gateway-only fields are stripped before forwarding.

**System prompts**

Callers send their own prompt as a `system` or `developer` message in `messages`.
A gateway-wide default can also be set with `GET/PUT /admin/system-prompt`. When it is
enabled, Path inserts it as the first `system` message, ahead of the caller's messages:
caller prompts are kept, not replaced. Anthropic receives the combined text in its
top-level `system` field; Gemini receives it in `systemInstruction`. The injected text is
part of the request hash, cache key, moderation input and usage estimate, so editing the
prompt cannot replay an old cached answer under a new prompt.

```bash
curl -s http://localhost:8080/v1/chat/completions \
  -H "Authorization: Bearer $KEY" -H 'Content-Type: application/json' \
  -d '{"model":"gpt-4o-mini","messages":[
        {"role":"system","content":"Answer in one sentence."},
        {"role":"user","content":"What is a gateway?"}]}'

curl -s -X PUT http://localhost:8080/admin/system-prompt \
  -H "X-Admin-Token: $ADMIN" -H 'Content-Type: application/json' \
  -d '{"enabled":true,"text":"Always answer in British English."}'
```

`text` accepts up to 100,000 characters. Enabling with blank text returns 400; disabling
keeps the stored text. The console edits this same endpoint and reads the live limit from
`max_chars`. `translations` accepts `hi`, `bn`, `zh`, `ko` and `ja`; a request's
`Accept-Language` selects one, and an absent/blank translation falls back to `text`.
`GET /admin/system-prompt` returns the stored `translations` map.

**Non-streaming**

```bash
curl -s http://localhost:8080/v1/chat/completions \
  -H "Authorization: Bearer $KEY" -H 'Content-Type: application/json' \
  -d '{"model":"gpt-4o-mini","messages":[{"role":"user","content":"Say hi"}]}'
```

```json
{
  "id": "chatcmpl-...",
  "object": "chat.completion",
  "created": 1700000000,
  "model": "gpt-4o-mini",
  "choices": [{"index": 0, "message": {"role": "assistant", "content": "Hi"}, "finish_reason": "stop"}],
  "usage": {"prompt_tokens": 11, "completion_tokens": 7, "total_tokens": 18,
            "prompt_tokens_details": {"cached_tokens": 5}}
}
```

Response headers:

| Header | Example | Notes |
|---|---|---|
| `X-Gateway-Provider` | `groq` | provider that actually served it |
| `X-Gateway-Upstream-Model` | `llama-3.3-70b-versatile` | upstream id used |
| `X-Gateway-Cost-Usd` | `0.00000548` | 8-decimal itemised total |
| `X-Gateway-Latency-Ms` | `412` | end-to-end |
| `X-Idempotent-Replay` | `true` | present only when replaying a stored response |
| `X-Path-Cache` | `hit` / `miss` / `off` | response cache outcome for this call |

**Response cache**

Opt-in per route (`cache_enabled`, `cache_ttl_seconds`). A request qualifies when it
sets `temperature: 0` explicitly and uses no tools. A hit replays the stored body
(streams replay as the same SSE sequence), costs nothing, and counts as savings in
`/v1/usage`. Cache keys are scoped to the client key.

```bash
curl -s http://localhost:8080/v1/chat/completions \
  -H "Authorization: Bearer $KEY" -H 'Content-Type: application/json' \
  -d '{"model":"gpt-4o-mini","temperature":0,"messages":[{"role":"user","content":"Hi"}]}' \
  -D - | grep -i x-path-cache
```

**Idempotency**

Send an `Idempotency-Key` header (up to 255 characters) to make a request safe to retry:

```bash
curl -s http://localhost:8080/v1/chat/completions \
  -H "Authorization: Bearer $KEY" -H 'Content-Type: application/json' \
  -H "Idempotency-Key: 7f2c-orders-2026-11-17-001" \
  -d '{...}'
```

| Situation | Result |
|---|---|
| First request | runs normally, response stored for `GATEWAY_IDEMPOTENCY_TTL` |
| Repeat, same body | stored response replayed, `X-Idempotent-Replay: true`, no upstream call, no charge |
| Repeat, different body | `409 idempotency_conflict` |
| Repeat while first is still running | `409 idempotency_in_progress` |

Streaming responses are captured and replayed as the same SSE sequence. A response
larger than `GATEWAY_IDEMPOTENCY_MAX_BYTES` is not stored; a retry will call the
provider again.

**Streaming**

```bash
curl -N http://localhost:8080/v1/chat/completions \
  -H "Authorization: Bearer $KEY" -H 'Content-Type: application/json' \
  -d '{"model":"claude-3.5-haiku","stream":true,
       "stream_options":{"include_usage":true},
       "messages":[{"role":"user","content":"Say hi"}]}'
```

```
: open

data: {"id":"chatcmpl-...","object":"chat.completion.chunk","choices":[{"index":0,"delta":{"role":"assistant","content":""}}]}
data: {"id":"chatcmpl-...","object":"chat.completion.chunk","choices":[{"index":0,"delta":{"content":"Hi"}}]}
data: {"id":"chatcmpl-...","object":"chat.completion.chunk","choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}
data: {"id":"chatcmpl-...","object":"chat.completion.chunk","choices":[],"usage":{"prompt_tokens":19,"completion_tokens":7,"total_tokens":26}}
data: [DONE]
```

- `stream_options.include_usage` adds the usage-only chunk before `[DONE]`.
- A failure after the first chunk arrives as an error object then `[DONE]`; the HTTP
  status is already 200, so clients must inspect the payload.
- Fallback happens only before the first chunk.

**Tool calls** are passed through for OpenAI-shaped providers and translated to
`tool_use` / `tool_result` blocks for Anthropic.

**End-user attribution**

```json
{"model":"gpt-4o-mini","end_user":"customer-8821",
 "messages":[{"role":"user","content":"..."}]}
```

`end_user` is stored on the usage row and indexed with the key and timestamp, so a key
with `end_user_daily_limit_usd` can cap each of its customers separately and `/v1/usage`
can report `end_users[]` back to the caller. `user` is accepted as an alias because that
is the field OpenAI clients already send; `end_user` wins when both are present.
At most 128 characters.

### `POST /v1/tokens/count`

Free, authenticated, and bounded exactly like chat: the model allowlist, drain state,
concurrency limiter and RPM limiter all apply. Returns `prompt_tokens`, `estimated`
(true when the chars/4 heuristic was used rather than a real encoding) and a `fits` block
with the route's context window and your `max_output_tokens`. Tool definitions and
tool-result messages are counted, since that is where estimates are usually wrong.

### `POST /v1/embeddings`

OpenAI-shaped embeddings. Only `OPENAI`-type providers are supported; an Anthropic route
returns `501 unsupported_endpoint`.

```bash
curl -s http://localhost:8080/v1/embeddings \
  -H "Authorization: Bearer $KEY" -H 'Content-Type: application/json' \
  -d '{"model":"text-embedding-3-small","input":"hello"}'
```

Metered on input tokens only, with the same headers as chat.

### `GET /v1/models`

Public when `gateway.public-models=true` (default).

```json
{
  "object": "list",
  "data": [{
    "id": "auto-fast", "object": "model", "created": 1700000000, "owned_by": "openai",
    "context_length": 128000,
    "providers": ["openai", "groq"],
    "pricing": {"prompt_per_million": 0.15, "completion_per_million": 0.60},
    "routing": [
      {"provider": "openai", "upstream_model": "gpt-4o-mini", "priority": 1,
       "input_price_per_million": 0.15, "output_price_per_million": 0.60}
    ]
  }]
}
```

### `GET /v1/models/{id}`

One catalogue entry. Dots and slashes in the id are supported. 404 `model_not_found`
when unknown.

### `GET /v1/usage?window=24h`

Per-key totals for the window (`30s`, `15m`, `24h`, `7d`, `4w` or ISO-8601).

```json
{
  "object": "usage", "window": "PT24H", "requests": 18,
  "prompt_tokens": 213, "completion_tokens": 117, "total_tokens": 330,
  "cached_input_tokens": 69, "cache_hit_ratio": 0.3239,
  "cached_savings_usd": 0.0000195, "reasoning_tokens": 0,
  "cost_usd": 0.000378,
  "cost_breakdown": {"input": 0.0000858, "cached_input": 0.0000192,
                     "cache_write": 0.000012, "output": 0.0002622},
  "credit_limit_usd": null, "used_usd": 0.000378, "remaining_usd": null,
  "recent": [{"id": 42, "at": "...", "model": "gpt-4o-mini", "provider": "openai",
              "cached_input_tokens": 5, "ttft_ms": 12, "tokens_per_second": 61.5,
              "attempts": 1, "usage_estimated": false}]
}
```

### `GET /v1/credits`

```json
{"object":"credits","key_id":1,"key_name":"demo-local","currency":"USD",
 "credit_limit_usd":25.00,"used_usd":0.000378,"remaining_usd":24.999622,"unlimited":false}
```

---

## Admin API

All admin calls need `X-Admin-Token`. When `GATEWAY_ADMIN_TOKEN` is empty the whole
surface returns 403.

### Providers

| Method | Path | Purpose |
|---|---|---|
| GET | `/admin/providers` | list with credential source/hint |
| POST | `/admin/providers` | create |
| PATCH | `/admin/providers/{id}` | update |
| DELETE | `/admin/providers/{id}` | delete (cascades routes) |

```json
{
  "slug": "together",
  "display_name": "Together",
  "type": "OPENAI",
  "base_url": "https://api.together.xyz/v1",
  "api_key": "optional; omit to use GATEWAY_UPSTREAM_TOGETHER_KEY",
  "enabled": true
}
```

`type` is `OPENAI` (chat-completions) or `ANTHROPIC` (Messages API). Response adds
`credential_source` (`database` / `config` / `env`), `credential_configured`,
`credential_hint` (last 4 only), `route_count`.

### Routes

| Method | Path | Purpose |
|---|---|---|
| GET | `/admin/routes?model=` | list (all enabled, or one public id) |
| POST | `/admin/routes` | create |
| PATCH | `/admin/routes/{id}` | update |
| DELETE | `/admin/routes/{id}` | delete |

```json
{
  "public_model_id": "fast",
  "provider_id": 1,
  "upstream_model_id": "gpt-4o-mini",
  "input_price_per_million": 0.15,
  "cached_input_price_per_million": 0.075,
  "output_price_per_million": 0.60,
  "cache_write_price_per_million": null,
  "priority": 1,
  "context_length": 128000,
  "supports_streaming": true,
  "supports_tools": true,
  "enabled": true,
  "description": "cheap default"
}
```

Lower `priority` runs first. Cached/write prices fall back to the input price when
omitted.

### Client keys

| Method | Path | Purpose |
|---|---|---|
| GET | `/admin/keys` | list (masked) |
| POST | `/admin/keys` | create, returns the plaintext key **once** |
| PATCH | `/admin/keys/{id}` | rename, change limits, enable/disable |
| POST | `/admin/keys/{id}/revoke` | disable permanently |
| POST | `/admin/keys/{id}/topup` | `{"amount_usd": 10}` |

```json
{"name": "team-a", "credit_limit_usd": 25, "rpm_limit": 120}
```

```json
{"id": 4, "name": "team-a", "masked_key": "sk-gw-AbCd...Wxyz",
 "key": "sk-gw-...", "warning": "Store this key now. It is not shown again.",
 "credit_limit_usd": 25, "used_usd": 0, "rpm_limit": 120, "enabled": true}
```

### Model sync

`POST /admin/models/sync` — calls each provider's `/models`, filters non-chat ids,
upserts routes at priority 100. Known ids get prices from a built-in table; unknown
ids land at `0.00` and are flagged in `description`.

```json
{"created": 4, "updated": 0, "skipped_providers": ["groq: no credential"], "errors": []}
```

`GET /admin/providers/{id}/models` — the same list, read-only, for the console's
route picker. It writes nothing, so opening the Add model dialog cannot change the
catalogue. Every entry carries `routed` (a route already uses that upstream id) and
`chat` (`false` for embedding, image and audio ids the provider also lists).

```json
{"provider": "openai", "type": "openai", "count": 2,
 "models": [{"id": "gpt-4o-mini", "routed": true, "chat": true},
            {"id": "text-embedding-3-small", "routed": false, "chat": false}]}
```

`note` explains an empty or caveated list: Vertex publishes none, a provider with no
credential cannot be read, and Azure lists its model catalogue rather than deployment
names. A provider that refuses the listing answers `502 models_fetch_failed`, never
`401` — otherwise a wrong provider key would look like a signed-out console.

### MCP gateway

Path can front remote MCP servers as well as model providers. The admin connects a server
and holds its credential; clients reach it with their existing `sk-gw-...` key.

| Method | Path | Purpose |
|---|---|---|
| POST | `/mcp` | Aggregate endpoint: every server the key may use, tools namespaced `slug__tool` |
| POST | `/mcp/{slug}` | One server with its own tool names |
| GET | `/mcp` | `405`: no server-to-client stream (sampling, elicitation) |
| DELETE | `/mcp` | Session termination, a no-op |
| GET | `/admin/mcp/catalogue` | The catalogue templates (database-backed, seeded from the jar), with `installed` |
| POST/PATCH/DELETE | `/admin/mcp/catalogue[/{slug}]` | Add, edit or remove a template without a redeploy |
| GET/POST | `/admin/mcp/servers` | List, install (`{"catalogue_slug":"github","token":"…"}`) |
| PATCH/DELETE | `/admin/mcp/servers/{id}` | Edit, remove |
| POST | `/admin/mcp/servers/{id}/rotate` | Replace the stored token |
| POST | `/admin/mcp/servers/{id}/probe` | Initialise and list tools against the live server |
| POST | `/admin/mcp` | Path itself as an MCP server: admin tools (providers, routes, keys, MCP servers, stats) over JSON-RPC; write tools need the `write` scope |
| GET | `/admin/mcp/tools` | Every tool of every enabled server, with `exposed` |
| GET | `/admin/mcp/calls?server=&limit=&page=` | One row per `tools/call` |

Three allowlists decide visibility, all comma-separated with a trailing `*` wildcard and all
checked before any upstream call: `tool_allowlist` on the server, `allowed_mcp_servers` and
`allowed_mcp_tools` on the client key. Responses never echo a credential — only
`credential_hint` (the last four characters). See [MCP.md](MCP.md).

### Reporting

| Method | Path | Purpose |
|---|---|---|
| GET | `/admin/stats?window=24h` | totals, percentiles, cache, providers/models |
| GET | `/admin/stats?window=24h&bucket=1h` | the same, plus a bucketed time series |
| GET | `/admin/usage?window=24h&limit=100&page=0&keyId=&endUser=` | raw usage rows, paged; the response carries `total` and `has_more` |
| GET | `/admin/ip-rules` | IP allow/deny rules |
| POST | `/admin/ip-rules` | add a rule (`cidr`, `scope`, `action`, `note`, `expires_at`) |
| PATCH | `/admin/ip-rules/{id}` | enable or disable a rule |
| DELETE | `/admin/ip-rules/{id}` | delete a rule |
| GET | `/admin/ip-observations?limit=100` | addresses seen at `/admin` and `/v1`, with country and user agent |
| GET | `/admin/end-users?limit=200` | end-user spend, requests, tokens and last seen |
| POST | `/admin/end-users/block` | block an `end_user` (`end_user`, `reason`) |
| DELETE | `/admin/end-users/block?endUser=` | unblock an end user |
| GET | `/admin/audit?limit=100&page=0&action=` | admin writes, newest first |
| GET | `/admin/prompt-logs?limit=50&page=0&keyId=` | stored prompts when logging is on |
| POST | `/admin/digest/test?date=2026-11-19` | send yesterday's summary now and return its text |
| GET | `/admin/usage/export?from=2026-01-01&to=2026-02-01` | CSV for an explicit date slice (archive before a purge); `keyId`, `endUser` and `projectId` filter the query, not the result |

Usage rows now carry `client_ip` and `user_agent`, so a key can be tied to the
addresses that used it. A client key may also set `allowed_ips` (comma-separated
IPs/CIDRs); requests from any other address fail with 403 `key_ip_not_allowed`.
The console's Security page lists recent calls with key, IP, user agent and
request id.

```json
{
  "requests": 21, "total_tokens": 384, "cost_usd": 0.000393,
  "latency_ms": {"p50": 2, "p95": 44, "p99": 44},
  "ttft_ms": {"p50": 1, "p95": 5},
  "tokens_per_second": {"p50": 7000.0},
  "cache": {"prompt_tokens": 246, "cached_input_tokens": 84,
            "hit_ratio": 0.3415, "savings_usd": 0.00002061, "semantic_hits": 3},
  "fallback_requests": 3,
  "estimated_usage_requests": 0,
  "by_provider": {"openai": {"requests": 12, "cost_usd": 0.0002}},
  "by_model": [{"model": "gpt-4o-mini", "requests": 12, "tokens": 180, "cost_usd": 0.0002}]
}
```

`bucket` is optional and accepts `1m`, `5m`, `1h` or `1d`; anything else is a 400 that
names the accepted values. When present the response also carries:

```json
{
  "bucket": "1h",
  "series": [
    {"from": "2026-11-17T10:00:00Z", "requests": 412, "cost_usd": 0.71,
     "failures": 3, "p95_latency_ms": 812}
  ]
}
```

Every bucket in the window is present, zeroes included, and the window is clamped to at
most 500 points. The series is one query over `usage_records` for the whole window,
bucketed in Java (`AdminReportingService`), not one query per point; `p95_latency_ms`
covers successful calls only. Omitting `bucket` leaves the response exactly as before.

### Deleted records (recycle bin)

Every admin delete or revoke — provider, route, client key, admin token, project,
alias, IP rule, MCP server, MCP catalogue entry, admin user — first snapshots the
full record (providers include their routes; credentials stay ciphertext, client
keys are never stored in plaintext anywhere) and only then removes it, in the same
transaction. Mistakes from the console, the API, or an agent over the admin MCP
can be undone from the Trash page or these endpoints; purging is permanent.

| Endpoint | Purpose |
|---|---|
| `GET /admin/deleted?entity_type=&include_restored=false&limit=100` | List snapshots, newest first (payloads excluded) |
| `GET /admin/deleted/{id}` | One snapshot with its payload (credentials scrubbed) |
| `POST /admin/deleted/{id}/restore` | Recreate the record from its snapshot; `409` when a slug/name now clashes, a route’s provider is gone, or a key/token is not actually revoked |
| `DELETE /admin/deleted/{id}` | Purge the snapshot permanently (console/API only — agents cannot purge) |

Restored rows stay listed (with `restored_at`) when `include_restored=true` and
cannot be restored twice. The admin MCP mirrors the safe half of this surface:
`path__list_recycle_bin` (read) and `path__restore_deleted` (write, `confirm:true`).

### Backup database

Deleted-record payloads can live in a **separate database** instead of the primary
table, configured here (console: Configuration → Backup database). The primary
table always keeps the registry row; `storage` on each record says where its
payload is (`primary` or `backup`). If the backup database is unreachable at
capture time the snapshot falls back to the primary table and the delete still
proceeds — a backup outage must never block (or silently lose) a deletion.

| Endpoint | Purpose |
|---|---|
| `GET /admin/backup-db` | Current configuration (`configured`, `enabled`, host/db/user, `has_password` — never the password) |
| `PUT /admin/backup-db` | Save `{host, port, database, username, password, jdbc_url?, enabled}`; password is write-only (blank keeps, `"-"` clears) and AES-GCM encrypted at rest |
| `POST /admin/backup-db/test` | Validate a draft (or the stored) configuration and provision the archive table there; returns `{ok, latency_ms, message}` |

`jdbc_url` optionally overrides the composed `jdbc:postgresql://host:port/database`
URL (used by tests and non-Postgres backups).

### Off-site backups (S3 / R2)

Scheduled snapshots of the whole database — every table **except** `prompt_logs`
(user prompts at rest) and `response_cache_entries` (recreatable) — uploaded to
any S3-compatible bucket (AWS S3, Cloudflare R2, MinIO) on a cron schedule. Each
run uploads a zip (`manifest.json`, `dump.sql`, `tables.json`); restore is
`psql "$DATABASE_URL" -f dump.sql` against the extracted dump (destructive — it
replaces table contents — and recorded in `manifest.json`).

| Endpoint | Purpose |
|---|---|
| `GET /admin/backup/settings` | Bucket configuration (`configured`, schedule, retention; keys as `has_access_key`/`has_secret_key` only) |
| `PUT /admin/backup/settings` | Save `{endpoint, region, bucket, prefix, access_key, secret_key, schedule_cron, retention_days, enabled}`; keys write-only (blank keeps, `"-"` clears), encrypted at rest |
| `POST /admin/backup/settings/test` | Signed HEAD on the bucket with a draft (or the stored) configuration |
| `POST /admin/backup/run` | Run a backup now; `409` while one is already running |
| `GET /admin/backup/runs?limit=20` | Run history (`status`, object key, size, table/row counts, error) |
| `GET /admin/backup/runs/{id}/download` | Stream the run’s zip back through the gateway |

`schedule_cron` is a Spring cron expression (`second minute hour day month
weekday`, e.g. `0 0 3 * * *` for 03:00 nightly); blank means manual runs only.
`retention_days` deletes bucket objects older than that many days after each
successful run; blank keeps everything. There is no AWS SDK dependency — requests
are SigV4-signed REST calls built in `S3BackupService`.

### Crypto posture

`GET /admin/crypto-posture` — read-only inventory of the running JVM: enabled TLS
protocols, the key-exchange groups JSSE supports, whether any of them is a post-quantum
hybrid, and which PQC primitives (`ML-KEM`, `ML-DSA`) are installed. Read scope is
enough; it exposes no credential. See [CRYPTO.md](CRYPTO.md) for what each field means
and the current gaps.

```json
{
  "java_version": "21.0.13.1",
  "tls": {
    "enabled_protocols": ["TLSv1.3", "TLSv1.2"],
    "supported_named_groups": ["x25519", "secp256r1", "secp384r1", "secp521r1", "x448", "..."],
    "hybrid_key_exchange": false,
    "hybrid_groups": [],
    "tls12_enabled": true
  },
  "pqc": {"ml_kem": true, "ml_dsa": true, "kem_algorithms": ["ML-KEM", "ML-KEM-512", "..."]},
  "warnings": ["JSSE offers no post-quantum key exchange: every outbound TLS connection uses classical ECDHE. ..."],
  "reference": "docs/CRYPTO.md"
}
```

---

### Gemini extensions

On a route whose provider type is `GEMINI` or `VERTEX`, the chat body accepts two
Gemini-native fields in addition to the OpenAI shape:

```json
{"model": "gemini-2.5-pro",
 "messages": [{"role": "user", "content": "..."}],
 "thinkingConfig": {"thinkingBudget": 2048, "includeThoughts": true},
 "safetySettings": [{"category": "HARM_CATEGORY_HATE_SPEECH",
                     "threshold": "BLOCK_ONLY_HIGH"}]}
```

`reasoning_effort` (`minimal`, `low`, `medium`, `high`) is accepted as a shortcut for a
thinking budget. Thinking tokens are returned in `usage.completion_tokens` (and broken out
as `completion_tokens_details.reasoning_tokens`) because Gemini bills them as output. A
blocked request returns 400 `content_blocked` with the safety category; a parameter the
adapter cannot honour returns 422 `unsupported_parameter`.

## Metering fields

Each usage row records:

| Field | Meaning |
|---|---|
| `prompt_tokens` | total prompt, including cache read and cache write |
| `completion_tokens` | output tokens, including reasoning |
| `cached_input_tokens` | subset of prompt served from cache |
| `cache_write_tokens` | Anthropic cache writes (subset of prompt) |
| `reasoning_tokens` | reasoning/thinking tokens |
| `input_cost_usd`, `cached_input_cost_usd`, `cache_write_cost_usd`, `output_cost_usd` | itemised |
| `cost_usd` | total, 8 decimals |
| `cached_savings_usd` | what cached tokens would have cost at the input rate |
| `cache_tier` | `exact` or `semantic` when a cache served the call, null otherwise; how `/admin/stats` counts semantic hits |
| `ttft_ms` | time to first streamed token |
| `tokens_per_second` | generation throughput (post-TTFT window) |
| `upstream_request_id` | provider request id, for support |
| `finish_reason` | `stop`, `length`, `tool_calls`, ... |
| `attempts` | 1 = first route worked; >1 = fallback happened |
| `fallback_from` | provider that failed first |
| `usage_estimated` | counts were inferred, not reported |

Billing rule: `billableInput = prompt_tokens − cached_input_tokens − cache_write_tokens`.
