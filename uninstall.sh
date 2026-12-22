#!/usr/bin/env bash
# Uninstalls proxmox2opennms. Nodes already imported stay in OpenNMS.
#   sudo ./uninstall.sh           removes script + schedule (keeps the configuration)
#   sudo ./uninstall.sh --purge   also removes the configuration and the state files
# To remove the nodes as well, delete the requisition in
#   Admin > Manage Provisioning Requisitions (Delete Nodes, Synchronize, then Delete Requisition)
set -euo pipefail
OPENNMS_HOME="${OPENNMS_HOME:-/opt/opennms}"
[ "$(id -u)" -eq 0 ] || { echo "Run as root"; exit 1; }
if command -v systemctl >/dev/null; then
  systemctl disable --now proxmox2opennms.timer >/dev/null 2>&1 || true
  rm -f /etc/systemd/system/proxmox2opennms.service /etc/systemd/system/proxmox2opennms.timer
  systemctl daemon-reload 2>/dev/null || true
fi
rm -f /etc/cron.d/proxmox2opennms "$OPENNMS_HOME/bin/proxmox2opennms.py"
if [ "${1:-}" = "--purge" ]; then
  rm -f "$OPENNMS_HOME/etc/proxmox2opennms.ini" "$OPENNMS_HOME/etc/proxmox2opennms.ini.example" \
        "$OPENNMS_HOME"/etc/.proxmox2opennms-*.state.json
fi
echo "proxmox2opennms uninstalled."
