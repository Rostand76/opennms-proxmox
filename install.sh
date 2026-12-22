#!/usr/bin/env bash
# Installs proxmox2opennms on an OpenNMS Horizon/Meridian server.
#
#   sudo ./install.sh              installs script + config + schedule (systemd timer, else cron)
#   sudo ./install.sh --init       same, then creates the foreign sources and runs a first sync
#   sudo ./install.sh --cron       use cron instead of the systemd timer
#
# Variables: OPENNMS_HOME (default /opt/opennms), OPENNMS_USER (default opennms)
set -euo pipefail
OPENNMS_HOME="${OPENNMS_HOME:-/opt/opennms}"
OPENNMS_USER="${OPENNMS_USER:-opennms}"
ETC="$OPENNMS_HOME/etc"
INI="$ETC/proxmox2opennms.ini"
BIN="$OPENNMS_HOME/bin/proxmox2opennms.py"
PROV="$ETC/provisiond-configuration.xml"
HERE="$(cd "$(dirname "$0")" && pwd)"
INIT=0; FORCE_CRON=0
for arg in "$@"; do
  case "$arg" in
    --init) INIT=1 ;;
    --cron) FORCE_CRON=1 ;;
    -h|--help) sed -n '2,9p' "$0"; exit 0 ;;
    *) echo "Unknown option: $arg"; exit 1 ;;
  esac
done

info() { printf '\033[1;34m==\033[0m %s\n' "$*"; }
warn() { printf '\033[1;33m!!\033[0m %s\n' "$*"; }

[ "$(id -u)" -eq 0 ] || { echo "Run as root"; exit 1; }
[ -d "$ETC" ] || { echo "Not found: $ETC (set OPENNMS_HOME)"; exit 1; }
id "$OPENNMS_USER" >/dev/null 2>&1 || { echo "User $OPENNMS_USER not found"; exit 1; }
python3 -c 'import sys; sys.exit(0 if sys.version_info >= (3, 6) else 1)' \
  || { echo "python3 >= 3.6 required"; exit 1; }

info "Script -> $BIN"
install -o root -g root -m 755 "$HERE/bin/proxmox2opennms.py" "$BIN"

info "Configuration -> $INI"
if [ -f "$INI" ]; then
  install -o "$OPENNMS_USER" -g "$OPENNMS_USER" -m 600 "$HERE/etc/proxmox2opennms.ini.example" "$INI.example"
  echo "   already exists: kept (new template: $INI.example)"
  if grep -qE '^\s*mode\s*=\s*file' "$INI"; then
    warn "mode = file in $INI: mode = rest is recommended (see README)"
  fi
else
  install -o "$OPENNMS_USER" -g "$OPENNMS_USER" -m 600 "$HERE/etc/proxmox2opennms.ini.example" "$INI"
  echo "   created from the template: TO BE COMPLETED (host, token, OpenNMS password)"
fi

# Migration: old file:// requisition-def added by v0.x
if [ -f "$PROV" ] && grep -q 'Import Proxmox VE (proxmox2opennms.py)' "$PROV"; then
  info "Removing the old file:// import from provisiond-configuration.xml"
  cp -p "$PROV" "$PROV.bak-$(date +%Y%m%d-%H%M%S)"
  sed -i '/<!-- Import Proxmox VE (proxmox2opennms.py) -->/,/<\/requisition-def>/d' "$PROV"
  "$OPENNMS_HOME/bin/send-event.pl" -p 'daemonName Provisiond' uei.opennms.org/internal/reloadDaemonConfig \
    || warn "Could not reload Provisiond: restart OpenNMS"
fi

LOG=/var/log/opennms/proxmox2opennms.log
if [ "$FORCE_CRON" -eq 0 ] && command -v systemctl >/dev/null && [ -d /run/systemd/system ]; then
  info "Schedule: systemd timer (hourly)"
  sed -e "s#/opt/opennms#$OPENNMS_HOME#g" -e "s#^User=.*#User=$OPENNMS_USER#" -e "s#^Group=.*#Group=$OPENNMS_USER#" \
    "$HERE/systemd/proxmox2opennms.service" > /etc/systemd/system/proxmox2opennms.service
  install -m 644 "$HERE/systemd/proxmox2opennms.timer" /etc/systemd/system/proxmox2opennms.timer
  rm -f /etc/cron.d/proxmox2opennms
  systemctl daemon-reload
  systemctl enable --now proxmox2opennms.timer
  echo "   logs: journalctl -u proxmox2opennms"
else
  info "Schedule: cron (hourly) -> $LOG"
  mkdir -p "$(dirname "$LOG")"; touch "$LOG"; chown "$OPENNMS_USER": "$LOG"
  echo "0 * * * * $OPENNMS_USER $BIN -c $INI >> $LOG 2>&1" > /etc/cron.d/proxmox2opennms
  chmod 644 /etc/cron.d/proxmox2opennms
fi

if [ "$INIT" -eq 1 ]; then
  if grep -qE 'CHANGER_MOI|CHANGE_ME|00000000-0000-0000-0000-000000000000' "$INI"; then
    warn "$INI still contains template values: --init skipped. Complete it, then run again."
    exit 1
  fi
  info "Foreign sources"
  sudo -u "$OPENNMS_USER" "$BIN" -c "$INI" --init-foreign-source
  info "Check (dry-run)"
  sudo -u "$OPENNMS_USER" "$BIN" -c "$INI" --dry-run -v 2>&1 | grep -vE '^\s*<|^\s*$' || true
  info "First sync"
  sudo -u "$OPENNMS_USER" "$BIN" -c "$INI" -v
fi

cat <<MSG

Installation complete.
  1. Complete $INI (host, token_id, token_secret, OpenNMS password, networks, location)
  2. Proxmox: scripts/pve-create-token.sh then scripts/pve-tag-vms.sh <vmid...>
  3. Test:    sudo -u $OPENNMS_USER $BIN -c $INI --dry-run -v
  4. Run:     sudo ./install.sh --init
MSG
