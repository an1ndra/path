# MCP gateway

Path can front remote [MCP](https://modelcontextprotocol.io) servers the way it fronts model
providers: the administrator connects a server and holds its credential, and every client
uses the same `sk-gw-...` key it already has for chat. A vendor token never reaches a user's
machine.

```
client ──sk-gw-...──▶ POST /mcp ──▶ github   (admin's PAT, AWS-GCM at rest)
                                 ├─▶ linear   (admin's API key)
                                 └─▶ sentry   (admin's auth token)
```

## Endpoints

| Endpoint | Purpose |
|---|---|
| `POST /mcp` | Aggregate: every server the key may use, tools namespaced `slug__tool` |
| `POST /mcp/{slug}` | One server, with its own tool names — for clients that want a single vendor |
| `GET /mcp` | `405`: this gateway does not open the server-to-client stream (see Limits) |
| `DELETE /mcp` | `200`: session termination, a no-op since Path keeps no per-client session |

Authentication is the same `Authorization: Bearer sk-gw-...` as `/v1`, with the same RPM
limiter, per-key IP allowlist and IP rules.

```bash
curl -s https://gateway.example.com/mcp \
  -H "Authorization: Bearer sk-gw-..." -H 'Content-Type: application/json' \
  -d '{"jsonrpc":"2.0","id":1,"method":"tools/list"}'
```

### Client setup

```bash
# Claude Code
claude mcp add --transport http path https://gateway.example.com/mcp \
  --header "Authorization: Bearer sk-gw-..."

# OpenCode (opencode.jsonc)
{"mcp": {"path": {"type": "remote", "url": "https://gateway.example.com/mcp",
                  "headers": {"Authorization": "Bearer sk-gw-..."}}}}
```

## Admin

The console's MCP page lists the shipped catalogue — GitHub, GitLab, Cloudflare
observability, bindings and the unified Cloudflare API server, Sentry, Linear, Notion,
Stripe, Vercel, Neon, Firecrawl, Exa, Tavily, Context7, Supabase, PostHog, Atlassian
(Rovo), Parallel Search, Slack, Airtable, Apify, Terraform (HCP), n8n, Hugging
Face, GitBook, Pinecone Assistant, Dovetail, Fireflies, Eraser, Mixpanel,
Statsig, PagerDuty, Datadog, New Relic, FullStory, Postman, Raindrop.io,
Discord Docs, Intercom, Monday.com, Wrike, Coda, Resend, RentCast, Twilio Docs,
Squish, Sazabi, WarpSearch, Statable, SocialAPIs, Rumoro, Apollo GraphOS,
OpenRouter, PlanetScale, Netlify, Geoapify, HasData, MDN, Monte Carlo,
GTmetrix, MrScraper, Live Web Data, Mage, incident.io, Instatus, 100www,
2Captcha, 2extract, 500Toolbox, A2Z Tools, AceRDP, Accsly VPS, 1lookup.dev,
3GPP Scout, 99tests, ADITUS, aft.page, AgentiSend, Agent Cost Hub, Africa
Compliance Data, Aether Layer EU VAT, ADV MCP, Agent Bayes, Aevia LCA
Modeler, AgentGlass, AgentRender, AI SENSE, AIssue, AISend, AIS Trail, Alf,
Allscreenshots, Aldena, ALPNAI, AMZ Downloader, Anam, Ankra, AnswerLine, AI
Website Security, AIVane, AgentStack, Aient Security Advisories, AI Compute
Radar, AI Deprecations, AIPayGen, AirGallery, AI Rate Card, anylocale,
ApiBanana, Apexly, apipick, API Stable, API Status Check, APIVerve, apiwatch,
APIzone, APKCube, ApyHub EU, Aperiodic, Arkham, ArtifactDeploy, AssemblyAI,
AW3 Host, Audioscrape, Audexum, Assembli, Astro Agents, AutoPay by Synairo,
BitBusca, Bitquery, Bitview, Blooio, Bootify, Bot-Hosting.net, BounceLayer
Email Verification, BoxCompute, Boring API, Bot403, Bowmark, brapi, Blinkbox,
Baizhi Agent Toolkit, Baizhi Cloud Browser, Bastrio, Beamfar Website
Monitoring, BeatAPI, BenchLeader, Betterloop, Betterlytics, Bewary,
bharatlas, Bastion Helix Agent Lens, Buddy, Browser Use, Browser.lol,
Burrowbox, Brod, BRONTIR Research, breachedvia, Briefpanel, BugOtter,
BuddyGeo, CadParam, Bugsly, Capgo, Calotype, CaptureKit, CardScope Link
Preview, Cekura, CertLocker, Cheap GPUs, CheckLeaked, checkmymcp, CheckRSS,
Carbon Forge, chorus.host, Extension Downloader, CLAIM (AgentHuddle),
CleanFetch, CleanMail, ClearedToShip ShipCheck, ClearBounce, ClevSec, Claude
API Pricing, ClariLayer, Clonvo, CloudSwap, CloudHike, CloudBrowser.ai,
Cloudbrowser.tv, Cobalt, Compare AI Cost, Compute Screener, ComputeFirst,
Condux, CloudQuell, CloudFix, CompatLab, CodexGuild, Context.dev, Cronitor,
CRA-Switch, CookieCanary, Cooper Email, ConvertFileFast, Convertlyft,
ContioReach Docs, Contismo, CronDoctor, CookieRisk Quickscan, CrispStats,
CrawlCheck, Cuddler Platform API, CVE Intelligence by Casco, CSV File Tools,
DC5 WHOIS, CVE Ledger, CVE Risk Check, CyberScore, DataMask, Cuelark Tools,
Cuelark Data, ctxstore, Crustdata, DemiSignal, DNS Super, DocQuery, Docs...,
Do0p, Distributed Risk, Detent, DialogBrain, Didit, Dev Facts Check,
Docspout, DeepScout, DomainCanary, Dot — AI Data Analyst, DrawSQL,
DroidDesk MCP, Dynamic Document API, Easy Email Verification, Earnstile,
Dotmira, DOKIVO Document Tools, Elma, EggAPI, ET Ducky, Etherscan, EQVPS,
Ephemeral, Enoki, EmpirioLabs, Enrichr Web Capture, Emailit, EInvoiceEngine, Eikino, EventSend,
everydata.io, EveryInfra, Excession Labs CVE intelligence, EZLogs, EzStat,
Faable — Deploy & Auth, fal (documentation MCP), FastAF, Fastero, FastGPU,
ExtensionDash, Evidence (evidence.so), EuroVDC, FASHN and Everything Fonts
— with an Install
button. Installing asks only for the
token: the endpoint, transport and auth mode come from
`src/main/resources/mcp/catalogue/*.json`. "Add custom" takes a URL for anything not listed.

Leaving the token blank installs the server **disabled**: connect the whole catalogue first,
then paste each credential as it arrives (Rotate checks "enable this server" to turn it on).
An enabled server never installs without a credential — it would only fail every call.

Only hosted Streamable HTTP servers belong in the catalogue. A local stdio package has no
endpoint for a gateway to reach, and the legacy HTTP+SSE transport is refused below.

The catalogue is a database table (`mcp_catalogue`), seeded from the JSON files shipped in
the jar on first use. From then on the rows are the catalogue: an admin can add a template,
correct a vendor's endpoint, or remove one from the console's Catalogue panel (or
`POST`/`PATCH`/`DELETE /admin/mcp/catalogue`) without a redeploy. Seeding never overwrites a
row an admin has edited. Installing copies the template's fields onto the server, so editing
a template does not silently change a connected server.

```bash
A='X-Admin-Token: ...'

# what the jar ships
curl -s localhost:8080/admin/mcp/catalogue -H "$A"

# install one: the only field an admin types is the token
curl -s -X POST localhost:8080/admin/mcp/servers -H "$A" -H 'Content-Type: application/json' \
  -d '{"catalogue_slug":"github","token":"ghp_..."}'

# check the token actually works before handing it to anyone
curl -s -X POST localhost:8080/admin/mcp/servers/1/probe -H "$A"

# rotate: the only write that touches a credential
curl -s -X POST localhost:8080/admin/mcp/servers/1/rotate -H "$A" \
  -H 'Content-Type: application/json' -d '{"token":"ghp_new..."}'

curl -s localhost:8080/admin/mcp/tools -H "$A"          # every tool, exposed or not
curl -s localhost:8080/admin/mcp/calls?server=github -H "$A"
curl -s "localhost:8080/admin/mcp/stats?window=7d" -H "$A"   # totals, series, breakdowns
```

Every response carries `credential_hint` (`****abcd`), never the value. Writes are recorded
in `/admin/audit`, where the token field is masked by name.

### Who may use what

Two allowlists, both comma-separated with a trailing `*` wildcard, both checked **before**
any upstream call:

| Field | On | Example |
|---|---|---|
| `tool_allowlist` | the server | `list_*,get_*` — expose only the read tools to everyone |
| `allowed_mcp_servers` | the client key | `github,linear` |
| `allowed_mcp_tools` | the client key | `github__list_issues,linear__*` |

A tool is visible only if all three allow it. This is how you give a teammate GitHub
read-only tools without handing them a PAT, and keep `create_issue` for yourself.

## Security model

- **The token is server-side.** Clients see tool names and results; the credential is
  decrypted only for the duration of one upstream call.
- **URL rules:** `https` only, except `http` on loopback (for tests and sidecars). Link-local
  and metadata addresses are refused, and redirects are never followed — otherwise an
  admin-supplied URL would be an SSRF primitive.
- **Response cap:** 4 MiB by default per call (`max_response_bytes` per server, ceiling
  32 MiB), enforced while reading, not after.
- **Tool descriptions are untrusted** text a model will read. They are capped and namespaced;
  nothing in a description can change routing.
- **No server-initiated requests:** sampling, elicitation, progress and roots are refused with
  `-32601`. Relaying them would require session affinity across replicas.
- **Call log:** `mcp_calls` holds one row per `tools/call` — key, server, tool, latency, byte
  counts, error code. Kept apart from `usage_records` so MCP traffic never distorts token and
  spend reporting. `GET /admin/mcp/stats?window=24h|3d|7d|30d&server=` aggregates it into
  totals, a zero-filled bucketed series (hourly for a day, 3-hourly for days, daily for
  weeks), per-server rows and the top ten tools — the console's MCP charts read exactly that.

## Limits

- **Streamable HTTP only.** The legacy HTTP+SSE transport is recognised in the model and
  refused with `transport_unsupported`: it needs a long-lived GET stream and an endpoint
  discovery step that is not worth carrying for servers vendors have already migrated.
- **Static credentials.** Vendors that only offer OAuth (dynamic client registration, RFC
  8707 resource indicators) need a later release; the catalogue marks what accepts a token.
  Servers installed ahead of their token stay disabled until one is rotated in.
- **Tools only.** `resources/*` and `prompts/*` answer `-32601`.
- **Sessions are per process.** A second replica initialises its own upstream session. A
  server that forgets sessions is handled by re-initialising once on `404`.
- **No per-call billing.** MCP calls are metered in `mcp_calls`, not charged against key
  credits. A key's RPM and IP allowlist apply; concurrency does not.

## Path as an MCP server

Path also *is* an MCP server, at `POST /admin/mcp`, exposing its own administration as
tools so an operator's agent can inspect and configure the gateway over MCP instead of
curl. It sits behind the admin token/session (not a client key), so a leaked `sk-gw-…`
can never administer anything.

```bash
claude mcp add --transport http path-admin https://gateway.example.com/admin/mcp \
  --header "X-Admin-Token: ..."
# or with a console session: --header "X-Admin-Session: ..."
```

Read tools (`path__stats`, `path__usage`, `path__list_providers`, `path__list_routes`,
`path__list_keys`, `path__provider_models`, `path__probe_provider`,
`path__list_mcp_servers`, `path__list_mcp_catalogue`, `path__list_mcp_tools`,
`path__probe_mcp_server`) work for any admin token. Write tools additionally need the
`write` scope, are hidden from read-only tokens, and are audited like the REST calls:
creating/updating/deleting providers, routes and keys, topping up, installing/rotating/
deleting MCP servers, and syncing models. Deletes require `confirm: true`.
`path__create_key` returns the plaintext secret once, in that call's result only.

## Troubleshooting

| Symptom | Cause |
|---|---|
| `-32603 initialize_failed: … HTTP 401` | The stored token is wrong or expired — rotate it |
| `-32602 This key may not call tool …` | `allowed_mcp_tools` on the key |
| `-32603 tools_list_failed` | The probe in the console shows the same error with detail |
| `tools/list` omits a server | It is disabled, unreachable, or outside the key's `allowed_mcp_servers` |
| `transport_unsupported` | The vendor still advertises the SSE transport; use its Streamable HTTP path |
