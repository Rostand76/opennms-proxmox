#!/usr/bin/env bash
# A lancer en root sur un noeud Proxmox VE.
# Ajoute le tag "opennms" aux VM/CT donnes sans effacer leurs tags existants,
# et active l'option QEMU Guest Agent sur les VM.
# Usage : ./pve-tag-vms.sh 101 102 105      (TAG=autre ./pve-tag-vms.sh ...)
set -euo pipefail
TAG="${TAG:-opennms}"
[ $# -gt 0 ] || { echo "Usage : $0 <vmid> [vmid...]"; exit 1; }
for id in "$@"; do
  if qm status "$id" >/dev/null 2>&1; then tool=qm; elif pct status "$id" >/dev/null 2>&1; then tool=pct
  else echo "$id : introuvable sur ce noeud"; continue; fi
  old="$($tool config "$id" | awk -F': ' '/^tags:/{print $2}')"
  if [[ ";${old//,/;};" == *";$TAG;"* ]]; then echo "$id : deja tague $TAG"
  else $tool set "$id" --tags "$(echo "${old:+$old;}$TAG" | tr ',' ';')"; echo "$id : tag $TAG ajoute"; fi
  if [ "$tool" = qm ] && ! grep -qE '^agent: *(1|enabled=1)' <<<"$(qm config "$id")"; then
    qm set "$id" --agent enabled=1 >/dev/null
    echo "$id : guest agent active (installer qemu-guest-agent dans la VM puis Shutdown/Start depuis Proxmox)"
  fi
done
