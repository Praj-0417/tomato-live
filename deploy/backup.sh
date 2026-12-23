#!/usr/bin/env bash
# Nightly Postgres backup. Cron on the VM, 21:30 UTC = 03:00 IST:
#   30 21 * * * /opt/tomato/deploy/backup.sh >> /opt/tomato/backups/backup.log 2>&1
set -euo pipefail

APP_DIR=/opt/tomato
BACKUP_DIR="$APP_DIR/backups"
KEEP=7
mkdir -p "$BACKUP_DIR"

# .env is in Docker's format, not shell (JAVA_OPTS has unquoted spaces), so never source it.
env_value() { sed -n "s/^$1=//p" "$APP_DIR/.env" | tail -n 1; }
POSTGRES_USER=$(env_value POSTGRES_USER)
POSTGRES_DB=$(env_value POSTGRES_DB)

stamp=$(date -u +%Y%m%d-%H%M%S)
file="$BACKUP_DIR/tomato-$stamp.sql.gz"
docker compose -f "$APP_DIR/deploy/docker-compose.prod.yml" --env-file "$APP_DIR/.env" exec -T postgres \
  pg_dump -U "${POSTGRES_USER:-tomato}" -d "${POSTGRES_DB:-tomato}" --no-owner | gzip > "$file.tmp"
mv "$file.tmp" "$file"
echo "$(date -u +%FT%TZ) wrote $file ($(du -h "$file" | cut -f1))"

# keep only the newest $KEEP backups
ls -1t "$BACKUP_DIR"/tomato-*.sql.gz | tail -n +$((KEEP + 1)) | xargs -r rm -f
