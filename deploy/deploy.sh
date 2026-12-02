#!/usr/bin/env bash
# Server-side release switch for the Duemet backend. Run by GitHub Actions (or by hand):
#
#   bash deploy.sh /path/to/uploaded.jar <release-id>
#
# 1. backs up the live database
# 2. stores the jar as releases/backend-<release-id>.jar
# 3. points current.jar at it and restarts the service
# 4. waits for /actuator/health to report UP
# 5. if it never does, points current.jar back at the previous release and restarts (rollback)
# Keeps the last 5 releases and the last 14 pre-deploy backups.
set -euo pipefail

NEW_JAR="${1:?usage: deploy.sh <jar> <release-id>}"
RELEASE_ID="${2:?usage: deploy.sh <jar> <release-id>}"

APP_DIR="${APP_DIR:-/home/ubuntu/duemet}"
SERVICE="${SERVICE:-duemet}"
DB_NAME="${DB_NAME:-duemet}"
HEALTH_URL="${HEALTH_URL:-http://localhost:8090/actuator/health}"
HEALTH_TIMEOUT="${HEALTH_TIMEOUT:-150}"
KEEP_RELEASES=5
KEEP_BACKUPS=14

RELEASES="$APP_DIR/releases"
BACKUPS="$APP_DIR/backups"
CURRENT="$APP_DIR/current.jar"
TARGET="$RELEASES/backend-$RELEASE_ID.jar"

log() { echo "[deploy $(date +%H:%M:%S)] $*"; }

wait_healthy() {
  local waited=0
  while (( waited < HEALTH_TIMEOUT )); do
    if curl -fsS --max-time 3 "$HEALTH_URL" 2>/dev/null | grep -q '"status":"UP"'; then
      return 0
    fi
    sleep 5
    waited=$((waited + 5))
  done
  return 1
}

mkdir -p "$RELEASES" "$BACKUPS"
[[ -s "$NEW_JAR" ]] || { log "jar $NEW_JAR is missing or empty"; exit 1; }

PREVIOUS=""
if [[ -L "$CURRENT" ]]; then
  PREVIOUS="$(readlink -f "$CURRENT")"
fi

log "backing up database $DB_NAME"
BACKUP_FILE="$BACKUPS/pre-deploy-$(date +%Y%m%d-%H%M%S)-$RELEASE_ID.sql.gz"
sudo -u postgres pg_dump "$DB_NAME" | gzip > "$BACKUP_FILE"
log "backup: $BACKUP_FILE ($(du -h "$BACKUP_FILE" | cut -f1))"

mv -f "$NEW_JAR" "$TARGET"
ln -sfn "$TARGET" "$CURRENT"
log "switching to $(basename "$TARGET") (previous: ${PREVIOUS:+$(basename "$PREVIOUS")})"
sudo systemctl restart "$SERVICE"

if wait_healthy; then
  log "healthy - release $RELEASE_ID is live"
else
  log "NOT healthy after ${HEALTH_TIMEOUT}s; last log lines:"
  sudo journalctl -u "$SERVICE" -n 40 --no-pager || true
  if [[ -n "$PREVIOUS" && -f "$PREVIOUS" && "$PREVIOUS" != "$TARGET" ]]; then
    log "rolling back to $(basename "$PREVIOUS")"
    ln -sfn "$PREVIOUS" "$CURRENT"
    sudo systemctl restart "$SERVICE"
    if wait_healthy; then
      log "rollback healthy. Note: database migrations from the failed release are NOT undone;"
      log "if needed restore $BACKUP_FILE"
    else
      log "rollback ALSO unhealthy - check the server now"
    fi
  else
    log "no previous release to roll back to"
  fi
  exit 1
fi

# housekeeping: keep the newest releases (never the live one) and backups
ls -1t "$RELEASES"/backend-*.jar 2>/dev/null | tail -n +$((KEEP_RELEASES + 1)) | while read -r old; do
  [[ "$(readlink -f "$CURRENT")" == "$old" ]] || rm -f "$old"
done
ls -1t "$BACKUPS"/pre-deploy-*.sql.gz 2>/dev/null | tail -n +$((KEEP_BACKUPS + 1)) | xargs -r rm -f
log "done"
