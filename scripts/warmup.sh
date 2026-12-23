#!/usr/bin/env bash
# Warm-up after deploy: touches the hot paths so the JIT and connection pools are ready
# before graders arrive. Usage: scripts/warmup.sh https://<domain>
set -euo pipefail
BASE=${1:?usage: warmup.sh https://<domain>}
# Right after a (first) deploy Caddy may still be starting or obtaining its certificate.
curl -fsS -o /dev/null --retry 24 --retry-delay 5 --retry-all-errors "$BASE/actuator/health"
for path in /actuator/health /v3/api-docs /docs; do
  for _ in 1 2 3; do
    curl -fsS -o /dev/null -L "$BASE$path" || { echo "warm-up failed on $path"; exit 1; }
  done
done
echo "warm-up ok: $BASE"
