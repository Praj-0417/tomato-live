#!/usr/bin/env bash
# Nightly Postgres backup. Cron on the VM (as the deploy user):
#   15 2 * * * /opt/tomato/deploy/backup.sh >> /opt/tomato/backups/backup.log 2>&1
set -euo pipefail

APP_DIR=/opt/tomato
BACKUP_DIR="$APP_DIR/backups"
KEEP=7
mkdir -p "$BACKUP_DIR"

set -a
# shellcheck disable=SC1091
. "$APP_DIR/.env"
set +a

stamp=$(date -u +%Y%m%d-%H%M%S)
file="$BACKUP_DIR/tomato-$stamp.sql.gz"
docker compose -f "$APP_DIR/deploy/docker-compose.prod.yml" --env-file "$APP_DIR/.env" exec -T postgres \
  pg_dump -U "${POSTGRES_USER:-tomato}" -d "${POSTGRES_DB:-tomato}" --no-owner | gzip > "$file.tmp"
mv "$file.tmp" "$file"
echo "$(date -u +%FT%TZ) wrote $file ($(du -h "$file" | cut -f1))"

# keep only the newest $KEEP backups
ls -1t "$BACKUP_DIR"/tomato-*.sql.gz | tail -n +$((KEEP + 1)) | xargs -r rm -f
