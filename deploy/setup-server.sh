#!/usr/bin/env bash
# One-time server preparation for automated deploys. Safe to run more than once.
#   bash setup-server.sh
# - moves the running backend.jar into releases/ and points current.jar at it
# - makes the systemd service run current.jar
# - creates a deploy-only SSH key entry for GitHub Actions (public key passed as $1, optional)
set -euo pipefail

APP_DIR=/home/ubuntu/duemet
SERVICE_FILE=/etc/systemd/system/duemet.service

mkdir -p "$APP_DIR/releases" "$APP_DIR/backups" "$APP_DIR/incoming"

if [[ ! -L "$APP_DIR/current.jar" ]]; then
  if [[ -f "$APP_DIR/backend.jar" ]]; then
    mv "$APP_DIR/backend.jar" "$APP_DIR/releases/backend-initial.jar"
    ln -sfn "$APP_DIR/releases/backend-initial.jar" "$APP_DIR/current.jar"
    echo "moved backend.jar -> releases/backend-initial.jar"
  else
    echo "no backend.jar found; the first deploy will create current.jar"
  fi
fi

if grep -q "/backend.jar" "$SERVICE_FILE"; then
  sudo sed -i "s#$APP_DIR/backend.jar#$APP_DIR/current.jar#" "$SERVICE_FILE"
  sudo systemctl daemon-reload
  sudo systemctl restart duemet
  echo "service now runs current.jar"
fi

if [[ -n "${1:-}" ]]; then
  mkdir -p ~/.ssh && chmod 700 ~/.ssh
  touch ~/.ssh/authorized_keys && chmod 600 ~/.ssh/authorized_keys
  grep -qF "$1" ~/.ssh/authorized_keys || echo "$1" >> ~/.ssh/authorized_keys
  echo "deploy key added"
fi

echo "ok"
