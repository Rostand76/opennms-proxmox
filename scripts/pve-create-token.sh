#!/usr/bin/env bash
# Run as root on ONE Proxmox VE node of the cluster.
# Creates the opennms@pve user, a read-only role matching the PVE version
# and an API token. The token secret is shown only once.
set -euo pipefail
USER_ID="${USER_ID:-opennms@pve}"
ROLE="${ROLE:-OpenNMS-Import}"
TOKEN="${TOKEN:-import}"

command -v pveum >/dev/null || { echo "pveum not found: run on a Proxmox VE node"; exit 1; }
MAJOR="$(pveversion | sed -E 's#^pve-manager/([0-9]+).*#\1#')"
if [ "$MAJOR" -ge 9 ]; then
  PRIVS="VM.Audit,Sys.Audit,Datastore.Audit,VM.GuestAgent.Audit"   # PVE 9: VM.Monitor was replaced
else
  PRIVS="VM.Audit,Sys.Audit,Datastore.Audit,VM.Monitor"   # PVE 7/8 (Datastore.Audit: storage monitor of the plugin)
fi
echo "Proxmox VE $MAJOR.x -> privileges: $PRIVS"

grep -q "\"userid\":\"$USER_ID\"" <<<"$(pveum user list --output-format json)" \
  || pveum user add "$USER_ID" --comment "Import OpenNMS (lecture seule)"
if grep -q "\"roleid\":\"$ROLE\"" <<<"$(pveum role list --output-format json)"; then
  pveum role modify "$ROLE" -privs "$PRIVS"
else
  pveum role add "$ROLE" -privs "$PRIVS"
fi
pveum acl modify / -user "$USER_ID" -role "$ROLE"

if grep -q "\"tokenid\":\"$TOKEN\"" <<<"$(pveum user token list "$USER_ID" --output-format json)"; then
  echo "Token $USER_ID!$TOKEN already exists. To regenerate it:"
  echo "  pveum user token remove $USER_ID $TOKEN && $0"
  exit 0
fi
echo
echo "=== Token created: copy token_id and token_secret into proxmox2opennms.ini ==="
pveum user token add "$USER_ID" "$TOKEN" --privsep 0
echo
echo "Test (SINGLE quotes required because of the '!'):"
echo "  curl -sk -H 'Authorization: PVEAPIToken=$USER_ID!$TOKEN=<SECRET>' https://127.0.0.1:8006/api2/json/cluster/resources?type=vm | head -c 300"
