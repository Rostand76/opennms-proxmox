# opennms-proxmox — native OpenNMS plugin (v0.1.1)

Java plugin for OpenNMS Horizon 37 (OpenNMS Integration API 2.0.1):

- **`requisition://proxmox`**: automatic import of Proxmox VE virtual machines, LXC containers
  and hypervisor nodes, scheduled by Provisiond, running on the Core or on a Minion;
- **health monitors**: `Proxmox-API`, `-Quorum`, `-HA`, `-Storage`, `-Backup`, `-Replication`,
  `-Ceph`, `-Node`, `-ZFS`, shipped with their own poller package;
- the Proxmox API token is stored in the OpenNMS Secure Credentials Vault (SCV).

| Document | Language | Content |
|---|---|---|
| [docs/REFERENCE.md](docs/REFERENCE.md) | 🇬🇧 English | Installation, parameters, monitors, settings, limitations |
| [docs/MODE-EMPLOI.md](docs/MODE-EMPLOI.md) | 🇫🇷 French | Step-by-step installation and production rollout |
| [docs/DEPANNAGE.md](docs/DEPANNAGE.md) | 🇫🇷 French | Troubleshooting: symptoms, causes and fixes |

## Quick start

```bash
# Proxmox: read-only token + tag the guests to monitor
../scripts/pve-create-token.sh
../scripts/pve-tag-vms.sh 101 102

# OpenNMS Core
cp opennms-proxmox-plugin-0.1.1.kar /opt/opennms/deploy/
echo "verifyTls = false" > /opt/opennms/etc/cm.third.opennms.proxmox.cfg   # self-signed Proxmox certificate
ssh -p 8101 admin@localhost
```

```
feature:install opennms-plugins-proxmox
opennms:scv-set _oia_proxmox "opennms@pve!import" <TOKEN_SECRET>
opennms:show-import -x proxmox foreign-source=Proxmox host=<PVE_HOST> scv-alias=proxmox verify-tls=false
```

The SCV alias **must** start with `_oia_` (plugins can only read such aliases); elsewhere use it
without the prefix (`scv-alias=proxmox`). Then schedule the import in
`provisiond-configuration.xml`, see [docs/REFERENCE.md](docs/REFERENCE.md).

## Build

```bash
mvn -B verify
ls assembly/kar/target/opennms-proxmox-plugin-*.kar
```

CI (GitHub Actions and GitLab CI) builds the `.kar` on every push touching `opennms-plugin/`.

## Layout

```
plugin/           Java code (OSGi bundle) and tests
karaf-features/   Karaf feature "opennms-plugins-proxmox"
assembly/kar/     .kar archive to drop into $OPENNMS_HOME/deploy
docs/             plugin documentation
```

## License

MIT, see [../LICENSE](../LICENSE).
