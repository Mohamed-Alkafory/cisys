#!/bin/sh
# podman-compose does not reliably reject an empty ${VAR:?}, so check here.
set -eu
cd "$(dirname "$0")"
for v in CISYS_DOMAIN DB_PASSWORD KEYCLOAK_ADMIN_CLIENT_SECRET KEYCLOAK_DB_PASSWORD \
    KC_BOOTSTRAP_ADMIN_USERNAME KC_BOOTSTRAP_ADMIN_PASSWORD CISYS_ADMIN_PASSWORD; do
  grep -Eq "^$v=.+" .env || { echo "deploy/.env: $v is not set" >&2; exit 1; }
done

status=0
podman-compose up -d || status=1

# podman-compose 1.0 exits 0 even when a container fails to start, so check each service.
running=
ids=$(podman-compose ps -q)
if [ -n "$ids" ]; then
  running=$(podman inspect -f '{{if .State.Running}}{{index .Config.Labels "com.docker.compose.service"}}{{end}}' $ids)
fi
for s in $(podman-compose config --services); do
  if ! printf '%s\n' "$running" | grep -qx "$s"; then
    echo "deploy: $s is not running; see 'podman-compose logs $s' in deploy/" >&2
    status=1
  fi
done
exit $status
