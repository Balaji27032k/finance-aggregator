#!/bin/sh
# Writes the CA certificate passed as an environment variable to a PEM file for the JDBC driver, then starts the app.
set -eu

log() { printf '[entrypoint %s] %s\n' "$(date -u +%H:%M:%S)" "$*"; }
log "container started (PORT=${PORT:-unset}, memory limit: $(cat /sys/fs/cgroup/memory.max 2>/dev/null || echo unknown))"

: "${AIVEN_CA_PEM:?AIVEN_CA_PEM must contain the Aiven CA certificate (PEM)}"

# A fresh directory per start: a restarted container keeps its old files.
TLS_DIR="$(mktemp -d /tmp/tls.XXXXXX)"
# Dashboards often flatten the multi-line PEM into one line (or escape newlines), so rebuild a clean PEM from the base64 body.
CA_BODY="$(printf '%s' "$AIVEN_CA_PEM" \
  | sed -e 's/-----BEGIN CERTIFICATE-----//' -e 's/-----END CERTIFICATE-----//' -e 's/\\n//g' \
  | tr -d ' \r\n\t')"
{
  echo '-----BEGIN CERTIFICATE-----'
  printf '%s' "$CA_BODY" | fold -w 64
  echo
  echo '-----END CERTIFICATE-----'
} > "$TLS_DIR/ca.pem"

export DB_SSL_ROOT_CERT="$TLS_DIR/ca.pem"
# Hosting platforms give the port to listen on through PORT.
export SERVER_PORT="${PORT:-8080}"

log "CA certificate ready; starting the JVM (JAVA_OPTS=$JAVA_OPTS)"
# shellcheck disable=SC2086
exec java $JAVA_OPTS -jar /app/app.jar
