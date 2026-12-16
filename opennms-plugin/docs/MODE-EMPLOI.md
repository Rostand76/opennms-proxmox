# Mode d'emploi — plugin OpenNMS Proxmox VE (v0.1.1)

Ce guide installe le plugin `opennms-proxmox` sur OpenNMS Horizon 37 et le met en production,
étape par étape. Il a été écrit à partir du premier déploiement réel (pve01, Proxmox VE 8.4).

Pour le détail de tous les paramètres : [REFERENCE.md](REFERENCE.md) (en anglais).
En cas de problème : [DEPANNAGE.md](DEPANNAGE.md).

---

## 0. Ce que fait le plugin

- **Import automatique** des VM, conteneurs LXC et hyperviseurs Proxmox dans une requisition
  OpenNMS, planifié par Provisiond (`requisition://proxmox`), exécutable sur le Core ou sur un Minion.
- **Supervision de la santé du cluster** : API, quorum, HA, stockages, sauvegardes, réplication,
  Ceph, nœuds et ZFS, sans toucher à `poller-configuration.xml`.
- Le **token API** est rangé dans le coffre-fort d'OpenNMS (SCV), jamais en clair dans un fichier.

**Prérequis**

| Élément | Version / condition |
|---|---|
| OpenNMS | Horizon 37 (API d'intégration 2.0.1) |
| Java | 17 ou plus (celui d'OpenNMS) |
| Proxmox VE | 7, 8 ou 9 |
| Réseau | le Core (ou le Minion de la location) joint `https://<proxmox>:8006` |

---

## 1. Préparer Proxmox

Sur **un** nœud du cluster, en root :

```bash
./scripts/pve-create-token.sh
```

Le script crée l'utilisateur `opennms@pve`, le rôle `OpenNMS-Import` et le token `import`.
**Notez le secret affiché : il ne sera plus jamais montré.**

Si le rôle existe déjà (créé avant la v0.1.1), ajoutez le privilège du moniteur de stockage :

```bash
# Proxmox VE 7 / 8
pveum role modify OpenNMS-Import -privs "VM.Audit,Sys.Audit,Datastore.Audit,VM.Monitor"
# Proxmox VE 9
pveum role modify OpenNMS-Import -privs "VM.Audit,Sys.Audit,Datastore.Audit,VM.GuestAgent.Audit"
```

Taguez les VM à superviser et activez leur guest agent :

```bash
./scripts/pve-tag-vms.sh 107 114
```

Dans chaque VM : `apt install qemu-guest-agent` (ou `dnf install`), puis **Shutdown puis Start
depuis Proxmox** (un reboot depuis la VM ne suffit pas).

Test du token (guillemets **simples** obligatoires à cause du `!`) :

```bash
curl -sk -H 'Authorization: PVEAPIToken=opennms@pve!import=<SECRET>' \
  https://127.0.0.1:8006/api2/json/cluster/resources?type=vm | head -c 300
```

---

## 2. Récupérer le fichier `.kar`

- **CI GitHub** : onglet *Actions* → workflow « OpenNMS plugin (Java) » → artefact `opennms-proxmox-plugin`.

  ```bash
  gh run list --repo Rostand76/opennms-proxmox --branch plugin/v0.1.1 -L 5
  gh run download <ID> --repo Rostand76/opennms-proxmox -n opennms-proxmox-plugin
  ```
- **Compilation locale** (JDK 17+, Maven 3.9) : `cd opennms-plugin && mvn -B verify`.

Le fichier à utiliser est **`opennms-proxmox-plugin-0.1.1.kar`** (un seul fichier `.kar`).

---

## 3. Installer le plugin

Sur le **Core** :

```bash
cp opennms-proxmox-plugin-0.1.1.kar /opt/opennms/deploy/
echo "opennms-plugins-proxmox" > /opt/opennms/etc/featuresBoot.d/proxmox.boot
ssh -p 8101 admin@localhost
```

Dans le shell Karaf :

```
feature:install opennms-plugins-proxmox
feature:list | grep proxmox
```

Le journal doit contenir « Blueprint bundle cm.third.opennms.proxmox/0.1.1 has been started »
(`log:display | grep -i proxmox`).

Sur un **Minion** (site distant) : même chose avec `/opt/minion/deploy/`,
`/opt/minion/etc/featuresBoot.d/` et `ssh -p 8201 admin@localhost`.

---

## 4. Ranger le token dans le coffre (SCV)

Dans le shell Karaf du **Core** :

```
opennms:scv-set _oia_proxmox-dla "opennms@pve!import" <SECRET>
opennms:scv-list
```

> ⚠️ **Le préfixe `_oia_` est obligatoire.** OpenNMS ne laisse un plugin lire que les alias
> qui commencent par `_oia_` (pour qu'un plugin ne puisse pas lire les autres secrets).
> Partout ailleurs, on écrit l'alias **sans** le préfixe : `scv-alias=proxmox-dla`.

> ⚠️ Tapez bien `opennms:scv-set`. La commande `set` seule existe aussi dans Karaf : elle ne
> fait rien ici et n'affiche aucune erreur.

`scv-list` doit afficher `_oia_proxmox-dla`.

---

## 5. Régler les moniteurs

Créez `/opt/opennms/etc/cm.third.opennms.proxmox.cfg` **avant le premier import** :

```properties
# false si Proxmox utilise son certificat auto-signé (cas par défaut)
verifyTls = false
pollInterval = 300000
storageThreshold = 85
zfsThreshold = 85
backupWindowHours = 24
```

```bash
chown opennms: /opt/opennms/etc/cm.third.opennms.proxmox.cfg
```

> Le paramètre `verify-tls=false` de l'URL d'import ne concerne **que l'import**. Les moniteurs
> utilisent `verifyTls` de ce fichier. Sans lui, tous les services `Proxmox-*` tombent en
> erreur TLS sur un certificat auto-signé.

---

## 6. Tester sans rien importer

**Aperçu de la requisition** (`-x` = affichage XML, rien n'est importé) :

```
opennms:show-import -x proxmox foreign-source=Proxmox-DLA host=192.168.4.254 scv-alias=proxmox-dla verify-tls=false networks=192.168.4.0/24
```

Vous devez voir l'hyperviseur (`host-…`), éventuellement un nœud `cluster-…`, et les VM taguées.

**Test d'un moniteur** : les paramètres se mettent **après l'adresse IP**, en `clé=valeur`
(`-P` désigne un paquet de polling, pas un paramètre) :

```
opennms:poll -c cm.third.opennms.proxmox.ProxmoxMonitor 192.168.4.254 check=quorum 'token-id=opennms@pve!import' token-secret=<SECRET> verify-tls=false
opennms:poll -c cm.third.opennms.proxmox.ProxmoxMonitor 192.168.4.254 check=storage 'token-id=opennms@pve!import' token-secret=<SECRET> verify-tls=false
opennms:poll -c cm.third.opennms.proxmox.ProxmoxMonitor 192.168.4.254 check=node pve-node=pve01 'token-id=opennms@pve!import' token-secret=<SECRET> verify-tls=false
```

Valeurs de `check` : `api`, `quorum`, `ha`, `storage`, `backup`, `replication`, `ceph`, `node`, `zfs`.

---

## 7. Importer et planifier

**Import immédiat** (une fois) :

```
opennms:show-import -i proxmox foreign-source=Proxmox-DLA host=192.168.4.254 scv-alias=proxmox-dla verify-tls=false networks=192.168.4.0/24
```

**Synchronisation automatique** : ajoutez dans `/opt/opennms/etc/provisiond-configuration.xml`,
juste avant `</provisiond-configuration>` (les `&` s'écrivent `&amp;`, et `import-name` = `foreign-source`) :

```xml
<requisition-def import-name="Proxmox-DLA"
    import-url-resource="requisition://proxmox?foreign-source=Proxmox-DLA&amp;host=192.168.4.254&amp;scv-alias=proxmox-dla&amp;verify-tls=false&amp;networks=192.168.4.0/24">
    <cron-schedule>0 5 * * * ? *</cron-schedule>
</requisition-def>
```

```bash
/opt/opennms/bin/send-event.pl -p 'daemonName Provisiond' uei.opennms.org/internal/reloadDaemonConfig
```

Pour un site distant, ajoutez `&amp;location=<LOCATION>` : l'import et le polling passent alors
par le Minion de cette location.

---

## 8. Vérifier

```bash
cd /tmp
# Nœuds importés
sudo -u postgres psql opennms -c "select nodeid, nodelabel, foreignid from node where foreignsource='Proxmox-DLA' order by foreignid;"
# Services par nœud
sudo -u postgres psql opennms -c "select n.nodeid, sv.servicename, ifs.status from node n join ipinterface i on i.nodeid=n.nodeid join ifservices ifs on ifs.ipinterfaceid=i.id join service sv on sv.serviceid=ifs.serviceid where n.foreignsource='Proxmox-DLA' order by 1,2;"
# Pannes en cours
sudo -u postgres psql opennms -c "select n.nodelabel, sv.servicename, o.iflostservice from outages o join ifservices ifs on ifs.id=o.ifserviceid join service sv on sv.serviceid=ifs.serviceid join ipinterface i on i.id=ifs.ipinterfaceid join node n on n.nodeid=i.nodeid where n.foreignsource='Proxmox-DLA' and o.ifregainedservice is null;"
```

Test du polling réel (token lu dans le coffre via les métadonnées du nœud) :

```
opennms:poll -P proxmox -S Proxmox-Quorum -n <ID_DU_NOEUD> 192.168.4.254
```

---

## 9. Passer du script Python au plugin

Ne gérez jamais la même infrastructure avec les deux outils : les nœuds seraient en double.

1. Suspendre le script : `systemctl disable --now proxmox2opennms.timer` (ou supprimer
   `/etc/cron.d/proxmox2opennms`).
2. Importer avec le plugin (étapes 6 et 7).
3. Supprimer l'ancienne requisition dans **Admin → Manage Provisioning Requisitions** :
   *Delete Nodes*, *Synchronize*, puis *Delete Requisition*.

---

## 10. Mettre à jour le plugin

```
feature:uninstall opennms-plugins-proxmox
kar:list
kar:uninstall <nom de l'ancien kar affiché par kar:list>
```

```bash
cp opennms-proxmox-plugin-<nouvelle version>.kar /opt/opennms/deploy/
```

```
feature:install opennms-plugins-proxmox
```

Le coffre, le fichier `.cfg`, la requisition et les nœuds sont conservés.

## 11. Désinstaller

```
feature:uninstall opennms-plugins-proxmox
kar:uninstall <nom du kar>
```

Puis supprimer `proxmox.boot`, la `requisition-def` de `provisiond-configuration.xml` et, si
besoin, la requisition (étape 9.3). Supprimer le secret : `opennms:scv-delete _oia_proxmox-dla`.

## 12. Sécurité

- Le token est en **lecture seule** ; ne lui donnez jamais d'autre rôle.
- S'il a été affiché (terminal partagé, capture, historique Karaf), régénérez-le :

  ```bash
  pveum user token remove opennms@pve import && pveum user token add opennms@pve import --privsep 0
  ```

  puis `opennms:scv-set _oia_proxmox-dla "opennms@pve!import" <NOUVEAU_SECRET>`.
