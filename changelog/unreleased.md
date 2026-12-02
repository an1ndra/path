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

- Upstream failures no longer leak the provider's own error text to callers. An expired
  or revoked provider key now returns a gateway-owned `provider_auth_error`, and an
  unreachable provider returns a gateway-owned `upstream_network_error`, instead of
  echoing provider credentials, hostnames or the per-route failure list. A 400/422
  still carries the provider's reason, since it describes the caller's own body. The
  full cause is still logged; `GATEWAY_EXPOSE_UPSTREAM_DETAIL=true` restores the old
  passthrough everywhere.
