# Path

[![CI](https://github.com/an1ndra/path/actions/workflows/ci.yml/badge.svg)](https://github.com/an1ndra/path/actions/workflows/ci.yml)
[![Release](https://github.com/an1ndra/path/actions/workflows/release.yml/badge.svg)](https://github.com/an1ndra/path/actions/workflows/release.yml)
[![License: GPL v3](https://img.shields.io/badge/License-GPLv3-blue.svg)](https://www.gnu.org/licenses/gpl-3.0)

**The LLM gateway for teams that run Java.** A provider-agnostic gateway — one HTTP
surface in front of OpenAI, Anthropic, Groq, Google Gemini and anything
OpenAI-compatible — with model routing, automatic fallback, per-key credits and
cache-aware token metering. Spring Boot 3.5, Java 21, one process to operate.

New here? [Why Path](docs/WHY-PATH.md) compares it honestly with LiteLLM, Portkey and
OpenRouter, including where it loses.

Clients speak the OpenAI chat-completions shape because that is what most SDKs already
implement. The gateway translates to each provider's native protocol, so adding or
swapping a provider never changes client code.

```mermaid
flowchart LR
    C["OpenAI SDK / curl"] --> A["AuthFilter<br/>keys · RPM"]
    A --> G["CreditGuard<br/>balance"]
    G --> R["RouteResolver<br/>model → chain"]
    R --> O["OpenAI"]
    R --> N["Anthropic"]
    R --> X["Groq · vLLM · Together"]
    O -.-> U["UsageService<br/>tokens · cache · cost"]
    N -.-> U
    X -.-> U
```

## What it does

- **One surface, many providers** — OpenAI, Anthropic, Groq, Google Gemini and any
  OpenAI-compatible endpoint, including streaming and tool calls.
- **Routing and fallback** — a model id maps to an ordered chain; 429/5xx/timeouts fall
  through, with capability aliases (`cheap`, `fast`, `long-context`) and weighted canary
  splits.
- **Keys, budgets and limits** — `sk-gw-...` keys with lifetime/daily/monthly budgets,
  per-key model allowlists, RPM and in-flight caps; projects and scoped admin tokens for
  teams.
- **MCP gateway** — connect remote MCP servers (GitHub, GitLab, Cloudflare, Sentry,
  Linear) once and hold their tokens server-side; clients use one `sk-gw-...` key, with
  per-key tool allowlists and a call log. See [MCP.md](docs/MCP.md).
- **Cache-aware metering** — prompt, completion, cached and reasoning tokens, itemised
  cost, TTFT and throughput per call.
- **Operable** — Flyway migrations, health/readiness, Prometheus metrics, tracing,
  structured logs, an admin audit trail and an OpenAPI spec.

## Screenshots

The console that ships alongside the gateway ([an1ndra/path-admin](https://github.com/an1ndra/path-admin)),
shown against example data.

**Dashboard** — requests, spend, cache hit rate, latency percentiles, per-provider circuits
and recent failures for the selected window.

<img src="docs/screenshots/dashboard.webp" alt="Path dashboard: requests, spend, cache, latency, providers and recent failures" width="100%">

**Routes** — every public model id mapped to an upstream provider and price, with its
cache and state, so fallback chains are visible in one table.

<img src="docs/screenshots/routes.webp" alt="Path routes: public model to provider mapping with prices and state" width="100%">

**Usage** — every stored request, filterable by key, end user and window, priced per call
and exportable as CSV.

<img src="docs/screenshots/usage.webp" alt="Path usage: stored requests with tokens, cost, latency and status" width="100%">

**Security** — recent calls with the key, client address and user agent that made them, so
a key can be traced to the machines using it.

<img src="docs/screenshots/security.webp" alt="Path security: recent calls with key, client IP, user agent and request id" width="100%">

## Install on Kubernetes

```bash
helm install path deploy/helm/path --namespace path --create-namespace \
  --set existingSecret=path-credentials
```

The chart refuses to render when `terminationGracePeriodSeconds` is not above
`GATEWAY_DRAIN_TIMEOUT`, because that combination truncates live SSE streams on a
rolling update. See [deploy/helm/path/README.md](deploy/helm/path/README.md) for the rest.

## Quick start

```bash
export OPENAI_API_KEY=sk-...            # any subset works
export ANTHROPIC_API_KEY=sk-ant-...
export GROQ_API_KEY=gsk_...
export GATEWAY_ADMIN_TOKEN=pick-something-long

./mvnw -pl path-gateway spring-boot:run
```

First boot does **not** create providers or routes: a real deployment configures its own,
so the console starts empty instead of showing a catalogue nobody owns. For a 60-second
tour against example providers and routes, start with `GATEWAY_SEED_DEFAULTS=true`; it
only fills an empty database, and anything you delete stays deleted.

To also mint a demo key (off by default, never in the `prod` profile), add
`GATEWAY_BOOTSTRAP_DEMO_KEY=true`; it is printed once in the log:

```
Created demo API key (no credit limit): sk-gw-...
```

```bash
KEY=sk-gw-...

curl -s http://localhost:8080/v1/chat/completions \
  -H "Authorization: Bearer $KEY" -H 'Content-Type: application/json' \
  -d '{"model":"auto-fast","messages":[{"role":"user","content":"Say hi"}]}'
```

`auto-fast` is one of the example routes, so the call above needs `GATEWAY_SEED_DEFAULTS=true`
on that boot. With real providers, use the model ids you created in the console.

Any OpenAI SDK works — point `base_url` at `http://localhost:8080/v1`:

```python
from openai import OpenAI
client = OpenAI(base_url="http://localhost:8080/v1", api_key="sk-gw-...")
print(client.chat.completions.create(
    model="cheap",
    messages=[{"role": "user", "content": "hello"}],
).choices[0].message.content)
```

## Documentation

| Document | Contents |
|---|---|
| [Spring AI adapter](docs/SPRING-AI.md) | `path-spring-ai`: ChatModel and EmbeddingModel over the gateway |
| [API reference](docs/API.md) | Every endpoint, request/response shapes, error codes, idempotency, cache, embeddings |
| [Architecture](docs/ARCHITECTURE.md) | Request flow, providers, routing, what is metered |
| [Configuration](docs/CONFIGURATION.md) | Every environment variable, timeouts, credentials, Postgres |
| [Operations](docs/OPERATIONS.md) | Admin API, metrics, tracing, migrations, alerts, load testing |
| [MCP gateway](docs/MCP.md) | Remote MCP servers, credential control, allowlists, limits |
| [Limits](docs/LIMITS.md) | Design decisions and known gaps |
| [Testing](docs/TESTING.md) | Unit tests, the 99-check smoke suite, the mock upstream |
| [Why Path](docs/WHY-PATH.md) | Honest comparison and a 60-second demo |
| [SSO and 2FA](docs/SSO.md) | Google/GitHub/enterprise SSO, passkeys and 2FA via an authenticating proxy |
| [Admin UI](docs/ADMIN-UI.md) | The web console lives in `an1ndra/path-admin`; auth, hosting and CORS |
| [Deploy on Dokploy](deploy/dokploy/README.md) | Two apps, compose or plain application, health checks, CORS |
| [Publishing](docs/PUBLISHING.md) | Maven Central setup, signing and the release profile |
| [Roadmap](docs/ROADMAP.md) | Delivered work and the open stories |
| [Changelog](CHANGELOG.md) | Release notes, also used as the GitHub release body |
| [Security policy](SECURITY.md) | How to report a vulnerability and what CI checks |
| [AGENTS.md](AGENTS.md) | Contributor conventions and gotchas |
| [Postman](docs/path.postman_collection.json) | 26 requests over the public and admin surfaces |
| [Bruno](bruno/README.md) | the same 26 requests as git-friendly `.bru` files |

## License

GNU General Public License v3.0 — see [LICENSE](LICENSE). Copyright (C) 2026 Anindra.
