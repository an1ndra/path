# Cryptographic inventory

Where Path uses cryptography, what breaks under a quantum adversary, and what is left to
do. This is the "inventory your cryptographic dependencies" step of the NSA advisory
[*Immediate Actions to Push Toward Post-Quantum*](https://media.defense.gov/2026/Dec/01/2004039413/-1/-1/0/CSA_Immediate_Actions_Push_Toward_PQC.PDF)
(2 Dec 2026), written for this codebase rather than for a national security system.

The advisory creates no obligation for a commercial gateway and states that the recent
disclosures are **not an immediate, widespread threat**. The part that applies here is
harvest-now-decrypt-later: prompts and completions in transit are worth recording today
if the key exchange can be broken later.

Maintainers: update this file when a JVM, proxy or provider changes, and re-read
`GET /admin/crypto-posture` (below) after any such bump.

## Summary

| Layer | Primitive | Quantum status |
|---|---|---|
| Provider keys, mail password, Vertex key at rest | AES-256-GCM (`SecretCipher`) | Safe. Grover halves the margin, 256-bit stays ~128-bit. |
| Admin passwords | PBKDF2-HMAC-SHA256, 210k iterations (`PasswordHasher`) | Safe. Symmetric. |
| Client keys and admin sessions at rest | SHA-256 hash of a high-entropy random secret (`ApiKeyService`, `AdminAuthService`) | Safe. No public-key operation. |
| OAuth state | HMAC-SHA256 (`GithubOAuthService`) | Safe. Symmetric. |
| Google service-account assertion (Vertex) | RSASSA-PKCS1-v1_5 / SHA-256, RS256 (`VertexTokenService`) | **Vulnerable signature**, but Google's key and contract. Not ours to change. |
| Outbound TLS to providers, webhooks, SMTP | TLS 1.3, ECDHE x25519 / P-256 | **Vulnerable key exchange.** JSSE on Java 21 cannot offer a hybrid group. |
| Inbound TLS (browser → gateway) | Terminated by Traefik or Cloudflare, never by the JVM | Depends on the edge. See below. |
| Console (`path-admin`) | Browser TLS; token in `sessionStorage`, in-memory cache | Depends on the edge. Chrome 131+, Firefox 132+ and Safari 26 already offer hybrid. |
| Postgres, Valkey | Plaintext on the container network in the shipped compose files | Not a PQC issue; a network-trust issue. |

### What is *not* vulnerable

Symmetric primitives (AES, SHA-2, HMAC, PBKDF2) are not broken by Shor's algorithm, only
weakened by Grover's quadratic speed-up. Do not "migrate" them: replacing AES-256-GCM or
PBKDF2-HMAC-SHA256 would be work with negative value. The migration is public-key only:
key establishment and signatures.

## Outbound TLS is the real gap

Verified on the JDK this project builds with (Temurin 21.0.13.1):

```
KEM algs                 = [ML-KEM-768, ML-KEM-1024, ML-KEM, ML-KEM-512, DHKEM]
default TLS named groups = [x25519, secp256r1, secp384r1, secp521r1, x448, ffdhe…]
-Djdk.tls.namedGroups=X25519MLKEM768
  -> IllegalArgumentException: contains no supported named groups
```

So ML-KEM is installed as a JCA primitive, but **JSSE has no hybrid key exchange**. Every
`java.net.http.HttpClient` call in `UpstreamClient` negotiates classical ECDHE. That is
the one finding in this document that matters: provider traffic is the sensitive traffic.

Hybrid TLS in JSSE arrives with JEP 527 (Java 27). It is the default there, so
`UpstreamClient` needs no code change once the build moves; the groups list becomes
`[X25519MLKEM768, …]` automatically. Do not hand-roll RFC 10024 in this repository, and
do not set `jdk.tls.namedGroups` to a group the JVM does not know: JSSE fails to
initialise and every outbound connection dies.

The provider side is usually ready: most LLM endpoints sit behind a CDN that already
offers hybrid key exchange (Cloudflare has on TLS 1.3 zones since 2022). A client that
cannot offer the group simply keeps using X25519.

## Inbound TLS

The JVM never terminates TLS; the proxy does. Nothing in `path-gateway` can add PQC to
that hop, so the posture is whatever the edge runs:

| Edge | Hybrid key exchange |
|---|---|
| Cloudflare in front (as in `deploy/dokploy/compose.yml`) | Yes, for every TLS 1.3 zone. Origin pull is a separate setting. |
| Traefik | 3.4.2+ (Go 1.24 defaults to `X25519MLKEM768`). Earlier builds fall back to classical. |
| nginx / nginx-ingress | Any build linked against OpenSSL 3.5+, which offers the group by default. |
| Kubernetes API server, kubelet | Go 1.24+, so hybrid by default; not on the request path. |

Verify the edge, not the code:

```bash
openssl s_client -connect path.example.com:443 -groups X25519MLKEM768 -brief </dev/null
# look for "Negotiated TLS1.3 group: X25519MLKEM768"
```

## Checking the running process

```bash
curl -s -H "X-Admin-Token: $GATEWAY_ADMIN_TOKEN" \
  https://path.example.com/admin/crypto-posture | jq
```

The endpoint is read-only and read scope is enough. Fields:

| Field | Meaning |
|---|---|
| `tls.enabled_protocols` | Protocols the default `SSLContext` enables (expected `TLSv1.3`, `TLSv1.2`). |
| `tls.supported_named_groups` | Key-exchange groups JSSE can use. No `…MLKEM…` entry means classical only. |
| `tls.hybrid_key_exchange` | True only when a hybrid group is in that list. |
| `tls.named_groups_property` | Present when `jdk.tls.namedGroups` overrides the defaults. |
| `pqc.ml_kem`, `pqc.ml_dsa` | Whether the JVM installs the NIST PQC primitives. |
| `warnings` | Actionable gaps, including the JEP 527 message on Java 21. |

## Plan

| Item | Status | Action |
|---|---|---|
| Inventory and live posture | Done | This file and `/admin/crypto-posture`. |
| Egress key exchange | **Open** | Blocked on a JVM with JEP 527 (Java 27) or a JSSE provider that implements RFC 10024. Re-check `tls.hybrid_key_exchange` after every JDK bump. |
| Edge key exchange | Deployment task | Confirm Traefik ≥ 3.4.2 or nginx + OpenSSL 3.5; test with `openssl s_client`. |
| PQ certificates and signatures | Wait | No publicly trusted CA issues them; Chrome is pursuing Merkle Tree Certificates. Nothing to implement. |
| Vertex JWT (RS256) | External | Google would have to accept and issue a PQ signature. |
| Release artifact signing | Optional | Not used today; if added, prefer ML-DSA-capable tooling. |
| Cryptographic agility | Covered | Ciphertexts carry a `v1:` prefix and the master key rotates (`/admin/rotate-master-key`), so an at-rest algorithm can change without a rewrite. |

## Re-verify after

- a JDK or Spring Boot major bump — expect `tls.hybrid_key_exchange` to flip to `true` on Java 27;
- a proxy upgrade — rerun the `openssl s_client` check;
- a new provider integration — confirm its endpoint supports TLS 1.3 and, where offered, the hybrid group;
- any change to `SecretCipher`, `PasswordHasher` or token hashing — update the summary table.
