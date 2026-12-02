# Unreleased

Notes for the next release. Nothing is published from this file; copy it to
`vX.Y.Z.md` when cutting a release. See [README.md](README.md).

## Added

- Nothing yet.

## Changed

- The gateway-wide default system prompt now accepts up to 100,000 characters
  (was 16,000), enough for a full upstream prompt. Migration `V24` widens the
  column; the admin console reads the new limit from `max_chars`.

## Fixed

- `/admin/usage` now applies `keyId`, `endUser` and `window` in the query. A
  key-scoped request used to ignore the window, and an end-user filter ran after
  the row limit, so older matching rows disappeared. The CSV export had the same
  post-limit filter and could omit a key's rows on a busy gateway.
- `/admin/usage`, `/admin/audit` and `/admin/prompt-logs` accept `page`; usage
  returns `total` and `has_more` so the console can page instead of guessing.
- Upstream failures no longer leak the provider's own error text to callers. An expired
  or revoked provider key now returns a gateway-owned `provider_auth_error`, and an
  unreachable provider returns a gateway-owned `upstream_network_error`, instead of
  echoing provider credentials, hostnames or the per-route failure list. A 400/422
  still carries the provider's reason, since it describes the caller's own body. The
  full cause is still logged; `GATEWAY_EXPOSE_UPSTREAM_DETAIL=true` restores the old
  passthrough everywhere.
