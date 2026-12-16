# Dépannage — plugin OpenNMS Proxmox VE

Chaque ligne correspond à un problème réellement rencontré lors du premier déploiement
(OpenNMS Horizon 37, Proxmox VE 8.4). Commencez toujours par :

```
log:display | grep -i proxmox
```

(le `grep` de Karaf n'accepte pas `-E` : faites une recherche par mot.)

## Coffre-fort (SCV) et token

| Symptôme | Cause | Solution |
|---|---|---|
| `No credentials for scv-alias 'proxmox-dla'` (v0.1.0 : `No credentials named 'proxmox-dla'`) alors que `scv-list` affiche `proxmox-dla` | Un plugin ne lit que les alias préfixés `_oia_` | `opennms:scv-set _oia_proxmox-dla "opennms@pve!import" <SECRET>` et garder `scv-alias=proxmox-dla` dans l'URL |
| L'alias n'apparaît pas dans `scv-list` après la commande | `set …` tapé au lieu de `opennms:scv-set …` : `set` est une commande interne de Karaf, sans erreur | Taper `opennms:scv-set` en entier |
| `Command not found: pennms:…` | Faute de frappe (le `o` d'`opennms`) | Retaper la commande |
| `-bash: !import=…: event not found` | Le `!` du token entre guillemets doubles dans bash | Guillemets **simples** : `'…opennms@pve!import=…'` |
| HTTP 401 dans les journaux | Secret erroné ou token supprimé | Vérifier avec `curl` (MODE-EMPLOI §1), puis `opennms:scv-set` à nouveau |

## Privilèges Proxmox

| Symptôme | Cause | Solution |
|---|---|---|
| `invalid privilege 'VM.GuestAgent.Audit'` à la création du rôle | Proxmox VE 7/8 : ce privilège n'existe qu'en 9 | Utiliser `VM.Monitor` (le script `pve-create-token.sh` choisit automatiquement) |
| `Proxmox-Storage` Down : « no storage visible to the API token » (v0.1.0 : Up à 0 %) | Le rôle n'a pas `Datastore.Audit` : Proxmox renvoie une liste vide | `pveum role modify OpenNMS-Import -privs "VM.Audit,Sys.Audit,Datastore.Audit,VM.Monitor"` |
| HTTP 403 `Permission check failed (/, Sys.Audit)` | ACL absente sur `/` | `pveum acl modify / -user opennms@pve -role OpenNMS-Import` |

## Import des VM

| Symptôme | Cause | Solution |
|---|---|---|
| VM absente de l'aperçu `show-import -x` | Pas de tag `opennms` | `scripts/pve-tag-vms.sh <vmid>` ou `require-tag=` vide |
| VM absente, elle est arrêtée | `only-running=true` par défaut | La démarrer ou `only-running=false` |
| VM absente, log « no usable IP », API `No QEMU guest agent configured` | Option agent désactivée | `qm set <vmid> --agent enabled=1` puis Shutdown/Start depuis Proxmox |
| Idem avec HTTP 500 sur `agent/network-get-interfaces` | Agent non installé ou arrêté dans la VM | `apt/dnf install qemu-guest-agent`, `systemctl enable --now qemu-guest-agent` |
| Seule l'IP `127.0.0.1` est vue (`lo`) | L'agent a répondu avant le réseau, ou l'interface est tombée | `ip -br a` dans la VM, `systemctl restart qemu-guest-agent` ; le plugin garde la dernière IP connue |
| IP visible mais VM ignorée | IP hors de `networks=` | Ajuster `networks=` |
| Import refusé : « returned 0 node » ou « more than 50% fewer » | Garde-fous (erreur API, tags retirés, mauvais cluster) | Vérifier les tags/VM ; si c'est voulu, un import avec `force=true` |
| Nœuds en double (mêmes IP) | Le script Python et le plugin gèrent les mêmes VM | MODE-EMPLOI §9 : un seul outil par infrastructure |
| `opennms:poll` affiche « several IP interface objects associated with the IP address » | Conséquence des doublons ci-dessus | Sans gravité ; disparaît une fois les doublons supprimés |

## Moniteurs

| Symptôme | Cause | Solution |
|---|---|---|
| Tous les `Proxmox-*` Down : « TLS error … Set verify-tls=false » | Certificat Proxmox auto-signé | `verifyTls = false` dans `/opt/opennms/etc/cm.third.opennms.proxmox.cfg` |
| `opennms:poll` affiche « Package: verify-tls=false » puis « Missing Proxmox API token » | `-P` désigne un **paquet** de polling, pas un paramètre | Paramètres après l'IP : `opennms:poll -c … 192.168.4.254 check=quorum 'token-id=…' token-secret=…` |
| `Proxmox-Node` / `Proxmox-ZFS` Down : « Missing parameter pve-node » | Nœud non importé par le plugin (pas de métadonnée `requisition:pve-node`) | Importer l'hyperviseur avec le plugin, ou passer `pve-node=<nom>` |
| `Proxmox-Storage` Down : « storage above 85% » | Alerte réelle (ex. `VM-DATA` à 93 %) | Libérer de la place (`pvesm status`, `pvesm list <stockage>`) ou relever `storageThreshold` |

## Installation et construction

| Symptôme | Cause | Solution |
|---|---|---|
| Deux fichiers `.kar` dans l'artefact CI (v0.1.0) | Ancienne configuration Maven | Utiliser uniquement `opennms-proxmox-plugin-*.kar` (`kar-*.kar` ne contient pas le plugin) ; corrigé en v0.1.1 |
| `feature:install` : feature introuvable | Le `.kar` n'a pas été lu dans `deploy/` | `kar:list` ; vérifier les droits du fichier, `log:display` |
| Le plugin n'est plus actif après redémarrage d'OpenNMS | Pas de fichier de démarrage | `echo opennms-plugins-proxmox > /opt/opennms/etc/featuresBoot.d/proxmox.boot` |
