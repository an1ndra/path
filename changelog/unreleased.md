# Unreleased

Notes for the next release. Nothing is published from this file; copy it to
`vX.Y.Z.md` when cutting a release. See [README.md](README.md).

## Added

- IP allow/deny rules for the console and the public API, enforced before
  authentication. Rules are CIDR-based, scoped to admin/api/all, can expire, and
  deny wins. An allow rule turns its scope into an allowlist (prefix `/0` is
  rejected so a rule cannot lock everything out).
- The console records the addresses it sees at `/admin` and `/v1` (IP, country
  from `CF-IPCountry`, user agent, first/last seen, request count) so an operator
  can block an address from the IP access page.
- Concise API endpoints under `/admin/ip-rules` and `/admin/ip-observations`.

## Changed

- Nothing yet.

## Fixed

- Nothing yet.
