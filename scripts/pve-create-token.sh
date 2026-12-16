#!/usr/bin/env bash
# A lancer en root sur UN noeud Proxmox VE du cluster.
# Cree l'utilisateur opennms@pve, un role en lecture seule adapte a la version de PVE
# et un token API. Le secret du token n'est affiche qu'une seule fois.
set -euo pipefail
USER_ID="${USER_ID:-opennms@pve}"
ROLE="${ROLE:-OpenNMS-Import}"
TOKEN="${TOKEN:-import}"

command -v pveum >/dev/null || { echo "pveum introuvable : lancer sur un noeud Proxmox VE"; exit 1; }
MAJOR="$(pveversion | sed -E 's#^pve-manager/([0-9]+).*#\1#')"
if [ "$MAJOR" -ge 9 ]; then
  PRIVS="VM.Audit,Sys.Audit,Datastore.Audit,VM.GuestAgent.Audit"   # PVE 9 : VM.Monitor a ete remplace
else
  PRIVS="VM.Audit,Sys.Audit,Datastore.Audit,VM.Monitor"            # PVE 7/8 (Datastore.Audit : moniteur de stockage du plugin)
fi
echo "Proxmox VE $MAJOR.x -> privileges : $PRIVS"

grep -q "\"userid\":\"$USER_ID\"" <<<"$(pveum user list --output-format json)" \
  || pveum user add "$USER_ID" --comment "Import OpenNMS (lecture seule)"
if grep -q "\"roleid\":\"$ROLE\"" <<<"$(pveum role list --output-format json)"; then
  pveum role modify "$ROLE" -privs "$PRIVS"
else
  pveum role add "$ROLE" -privs "$PRIVS"
fi
pveum acl modify / -user "$USER_ID" -role "$ROLE"

if grep -q "\"tokenid\":\"$TOKEN\"" <<<"$(pveum user token list "$USER_ID" --output-format json)"; then
  echo "Le token $USER_ID!$TOKEN existe deja. Pour le regenerer :"
  echo "  pveum user token remove $USER_ID $TOKEN && $0"
  exit 0
fi
echo
echo "=== Token cree : copiez token_id et token_secret dans proxmox2opennms.ini ==="
pveum user token add "$USER_ID" "$TOKEN" --privsep 0
echo
echo "Test (guillemets SIMPLES obligatoires a cause du '!') :"
echo "  curl -sk -H 'Authorization: PVEAPIToken=$USER_ID!$TOKEN=<SECRET>' https://127.0.0.1:8006/api2/json/cluster/resources?type=vm | head -c 300"
