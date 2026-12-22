#!/usr/bin/env bash
# Runs ON the VM as root, sent by .github/workflows/deploy.yml through "az vm run-command".
# The workflow prepends IMAGE, TAG, GHCR_USER, GHCR_TOKEN (expires with the job) and BUNDLE
# (base64 tar.gz of deploy/, scripts/ and .env.example).
# Run-command does not report this script's exit code, so the last line is the success signal.
set -euo pipefail
APP_DIR=/opt/tomato
cd "$APP_DIR"
owner=$(stat -c %U:%G .)

printf '%s' "$BUNDLE" | base64 -d | tar xzf - --no-same-owner
chown -R "$owner" deploy scripts .env.example
if [ ! -f .env ]; then
  echo "$APP_DIR/.env is missing: create it (docs/AZURE_HANDOFF.md section 3), then re-run"; exit 1
fi

DOCKER_CONFIG=$(mktemp -d); export DOCKER_CONFIG
trap 'rm -rf "$DOCKER_CONFIG"' EXIT
printf '%s' "$GHCR_TOKEN" | docker login ghcr.io -u "$GHCR_USER" --password-stdin >/dev/null 2>&1
docker pull -q "$IMAGE:$TAG"
docker tag "$IMAGE:$TAG" "tomato-app:$TAG"
docker tag "$IMAGE:$TAG" tomato-app:latest
docker rmi "$IMAGE:$TAG" >/dev/null

export APP_IMAGE="tomato-app:$TAG"
compose() { docker compose -f deploy/docker-compose.prod.yml --env-file .env "$@"; }
compose --progress quiet up -d --no-build
for i in $(seq 1 60); do
  if compose exec -T app curl -fsS http://localhost:8080/actuator/health 2>/dev/null </dev/null | grep '"status":"UP"' >/dev/null; then
    echo "app is UP after about $((i * 5))s"; break
  fi
  if [ "$i" -eq 60 ]; then echo "app never became healthy"; compose logs --tail=30 app; exit 1; fi
  sleep 5
done
# The Caddyfile is a single-file bind mount: restart to pick up a newly copied one.
compose --progress quiet restart caddy

# Keep the 3 newest app images (rollback); drop older ones and dangling layers.
docker images tomato-app --format '{{.Tag}}' | grep -vx latest | tail -n +4 \
  | sed 's/^/tomato-app:/' | xargs -r docker rmi >/dev/null || true
docker image prune -f >/dev/null
echo "DEPLOY_OK $TAG $(sed -n 's/^APP_DOMAIN=//p' .env)"
