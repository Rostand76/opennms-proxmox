#!/usr/bin/env bash
# Run as root on a Proxmox VE node.
# Adds the "opennms" tag to the given VMs/CTs without removing their existing tags,
# and enables the QEMU Guest Agent option on the VMs.
# Usage: ./pve-tag-vms.sh 101 102 105      (TAG=other ./pve-tag-vms.sh ...)
set -euo pipefail
TAG="${TAG:-opennms}"
[ $# -gt 0 ] || { echo "Usage: $0 <vmid> [vmid...]"; exit 1; }
for id in "$@"; do
  if qm status "$id" >/dev/null 2>&1; then tool=qm; elif pct status "$id" >/dev/null 2>&1; then tool=pct
  else echo "$id: not found on this node"; continue; fi
  old="$($tool config "$id" | awk -F': ' '/^tags:/{print $2}')"
  if [[ ";${old//,/;};" == *";$TAG;"* ]]; then echo "$id: already tagged $TAG"
  else $tool set "$id" --tags "$(echo "${old:+$old;}$TAG" | tr ',' ';')"; echo "$id: tag $TAG added"; fi
  if [ "$tool" = qm ] && ! grep -qE '^agent: *(1|enabled=1)' <<<"$(qm config "$id")"; then
    qm set "$id" --agent enabled=1 >/dev/null
    echo "$id: guest agent enabled (install qemu-guest-agent in the VM, then Shutdown/Start from Proxmox)"
  fi
done
