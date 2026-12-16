# opennms-proxmox — plugin OpenNMS natif / native OpenNMS plugin (v0.1.1)

Plugin Java pour OpenNMS Horizon 37 (API d'intégration 2.0.1) :

- **`requisition://proxmox`** : import automatique des VM, conteneurs LXC et hyperviseurs Proxmox VE,
  planifié par Provisiond, exécutable sur le Core ou sur un Minion ;
- **moniteurs de santé** : `Proxmox-API`, `-Quorum`, `-HA`, `-Storage`, `-Backup`, `-Replication`,
  `-Ceph`, `-Node`, `-ZFS`, livrés avec leur paquet de polling ;
- token API stocké dans le coffre-fort d'OpenNMS (SCV).

| Document | Langue | Contenu |
|---|---|---|
| [docs/MODE-EMPLOI.md](docs/MODE-EMPLOI.md) | 🇫🇷 | Installation et mise en production pas à pas |
| [docs/DEPANNAGE.md](docs/DEPANNAGE.md) | 🇫🇷 | Symptômes, causes et solutions |
| [docs/REFERENCE.md](docs/REFERENCE.md) | 🇬🇧 | Parameters, monitors, settings, limitations |

## Construction / build

```bash
mvn -B verify
ls assembly/kar/target/opennms-proxmox-plugin-*.kar
```

La CI (GitHub Actions et GitLab CI) construit le `.kar` à chaque push dans `opennms-plugin/`.

## Structure

```
plugin/           code Java (bundle OSGi) et tests
karaf-features/   description de la feature Karaf « opennms-plugins-proxmox »
assembly/kar/     archive .kar à déposer dans $OPENNMS_HOME/deploy
docs/             documentation du plugin
```
