#!/bin/sh
# Gateway entrypoint with optional Infisical secret injection.
#
# Default (no Infisical variables set): plain `java -jar`, exactly as before —
# existing Dokploy/compose deployments are unaffected.
#
# With machine-identity credentials present
# (INFISICAL_MACHINE_IDENTITY_CLIENT_ID + _CLIENT_SECRET), exchange them for a
# short-lived access token and run the gateway through `infisical run`, which
# injects the project's secrets (GATEWAY_MASTER_KEY, GATEWAY_ADMIN_TOKEN,
# DB_PASSWORD, ...) into the Java process environment. A pre-minted
# INFISICAL_TOKEN can be supplied instead of the client credentials.
# INFISICAL_DOMAIN defaults to the EU cloud instance; INFISICAL_ENV to prod.
set -eu

if command -v infisical >/dev/null 2>&1; then
  export INFISICAL_DISABLE_UPDATE_CHECK=true
  : "${INFISICAL_DOMAIN:=https://eu.infisical.com}"

  if [ -z "${INFISICAL_TOKEN:-}" ] \
      && [ -n "${INFISICAL_MACHINE_IDENTITY_CLIENT_ID:-}" ] \
      && [ -n "${INFISICAL_MACHINE_IDENTITY_CLIENT_SECRET:-}" ]; then
    INFISICAL_TOKEN="$(infisical login --method=universal-auth \
      --client-id="$INFISICAL_MACHINE_IDENTITY_CLIENT_ID" \
      --client-secret="$INFISICAL_MACHINE_IDENTITY_CLIENT_SECRET" \
      --silent --plain)"
    export INFISICAL_TOKEN
  fi

  if [ -n "${INFISICAL_TOKEN:-}" ]; then
    : "${INFISICAL_PROJECT_ID:?INFISICAL_PROJECT_ID is required when INFISICAL_TOKEN is set}"
    exec infisical run \
      --domain="$INFISICAL_DOMAIN" \
      --projectId="$INFISICAL_PROJECT_ID" \
      --env="${INFISICAL_ENV:-prod}" \
      -- java -jar /app/app.jar "$@"
  fi
fi

exec java -jar /app/app.jar "$@"
