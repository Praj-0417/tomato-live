#!/usr/bin/env bash
# Runs ON the VM as root, sent by .github/workflows/deploy.yml through "az vm run-command".
# The workflow prepends IMAGE, TAG, GHCR_USER, GHCR_TOKEN (expires with the job) and BUNDLE
# (base64 tar.gz of deploy/, scripts/ and .env.example).
# Run-command does not report this script's exit code, so the last line is the success signal.
#
# If the new version does not become healthy, the version that was running before is started
# again, with its own compose file and Caddyfile, and the script exits 1.
set -euo pipefail
APP_DIR=/opt/tomato
cd "$APP_DIR"
owner=$(stat -c %U:%G .)

if [ ! -f .env ]; then
  echo "$APP_DIR/.env is missing: create it (docs/AZURE_HANDOFF.md section 3), then re-run"; exit 1
fi

DOCKER_CONFIG=$(mktemp -d); export DOCKER_CONFIG
trap 'rm -rf "$DOCKER_CONFIG"' EXIT
printf '%s' "$GHCR_TOKEN" | docker login ghcr.io -u "$GHCR_USER" --password-stdin >/dev/null 2>&1
docker pull -q "$IMAGE:$TAG"
docker tag "$IMAGE:$TAG" "tomato-app:$TAG"
docker rmi "$IMAGE:$TAG" >/dev/null

compose() { docker compose -f deploy/docker-compose.prod.yml --env-file .env "$@"; }

wait_healthy() { # up to 2 minutes; a normal start takes about 15 s
  local i
  for i in $(seq 1 24); do
    if compose exec -T app curl -fsS http://localhost:8080/actuator/health 2>/dev/null </dev/null | grep '"status":"UP"' >/dev/null; then
      echo "app is UP after about $((i * 5))s"; return 0
    fi
    sleep 5
  done
  return 1
}

# What is live now, to return to if this deploy fails. Empty on the first deploy.
# Tagged by image id, because redeploying the same commit reuses its tag for a new image.
PREVIOUS=""
running=$(docker ps -q --filter label=com.docker.compose.project=tomato \
  --filter label=com.docker.compose.service=app | head -n 1)
if [ -n "$running" ]; then
  PREVIOUS=$(docker inspect -f '{{.Config.Image}}' "$running")
  docker tag "$(docker inspect -f '{{.Image}}' "$running")" tomato-app:previous
fi
rm -rf .previous
if [ -n "$PREVIOUS" ]; then
  mkdir .previous
  cp -a deploy scripts .previous/
fi

restore_files() {
  [ -d .previous ] || return 0
  rm -rf deploy scripts
  mv .previous/deploy .previous/scripts .
  rmdir .previous
}

printf '%s' "$BUNDLE" | base64 -d | tar xzf - --no-same-owner
chown -R "$owner" deploy scripts .env.example

export APP_IMAGE="tomato-app:$TAG"
# A Caddyfile that does not parse would take the site down on restart, so check it first.
if ! compose run --rm --no-deps -T caddy caddy validate --config /etc/caddy/Caddyfile </dev/null >caddy.log 2>&1; then
  tail -n 5 caddy.log; rm -f caddy.log
  restore_files
  echo "the new Caddyfile is not valid; nothing was changed"; exit 1
fi
rm -f caddy.log

if ! compose --progress quiet up -d --no-build || ! wait_healthy; then
  echo "$TAG never became healthy"
  compose logs --tail=30 app || true
  if [ -z "$PREVIOUS" ]; then echo "there is no previous version to roll back to"; exit 1; fi
  restore_files
  docker tag tomato-app:previous "$PREVIOUS"
  export APP_IMAGE="$PREVIOUS"
  if compose --progress quiet up -d --no-build && wait_healthy; then
    [ "$APP_IMAGE" = "tomato-app:$TAG" ] || docker rmi "tomato-app:$TAG" >/dev/null || true
    echo "rolled back to $PREVIOUS"
  else
    echo "ROLLBACK FAILED: $PREVIOUS is not healthy either"
  fi
  exit 1
fi
rm -rf .previous
docker tag "tomato-app:$TAG" tomato-app:latest # what a manual "up -d" starts
# The Caddyfile is a single-file bind mount: restart to pick up a newly copied one.
compose --progress quiet restart caddy

# Keep this version, "previous" and the 2 next newest; drop older ones and dangling layers.
docker images tomato-app --format '{{.Tag}}' | grep -vxF -e latest -e previous -e "$TAG" | tail -n +3 \
  | sed 's/^/tomato-app:/' | xargs -r docker rmi >/dev/null || true
docker image prune -f >/dev/null
echo "DEPLOY_OK $TAG $(sed -n 's/^APP_DOMAIN=//p' .env)"
