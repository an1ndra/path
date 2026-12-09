# Unreleased

Notes for the next release. Nothing is published from this file; copy it to
`vX.Y.Z.md` when cutting a release. See [README.md](README.md).

## Added

- **MCP gateway.** Remote MCP servers are connected in the admin API or the console from a
  shipped catalogue (GitHub, GitLab, Cloudflare observability and bindings, Sentry, Linear,
  Notion, Stripe, Vercel, Neon), and clients reach them through `POST /mcp` or
  `POST /mcp/{slug}` with their existing key. The vendor token is stored AES-GCM encrypted,
  only ever shown as a hint, and never leaves the server. Per-key `allowed_mcp_servers` /
  `allowed_mcp_tools` and a per-server tool allowlist are enforced before any upstream call;
  every tool call lands in `mcp_calls`. Streamable HTTP only, tools only, no OAuth to
  upstreams yet — see [docs/MCP.md](docs/MCP.md).

## Changed

- Nothing yet.

## Fixed

- Nothing yet.
