# OpenNMS Proxmox VE plugin — reference (v0.1.1)

> 🇫🇷 Guide pas à pas : [MODE-EMPLOI.md](MODE-EMPLOI.md) · Dépannage : [DEPANNAGE.md](DEPANNAGE.md)

This plugin (`opennms-plugin/`) is a native OpenNMS plugin built on the official
**OpenNMS Integration API** (OIA 2.0.1, OpenNMS Horizon 37). It does what the Python script does,
inside OpenNMS, and adds cluster health monitoring:

| | Python script (`../bin/`) | Java plugin (`opennms-plugin/`) |
|---|---|---|
| Import VMs / LXC / nodes | ✅ cron / systemd timer | ✅ Provisiond schedule (`requisition://proxmox`) |
| Runs on a Minion (remote site) | ❌ | ✅ via the `location` parameter |
| API token storage | `.ini` file | OpenNMS Secure Credentials Vault (SCV) |
| Cluster health monitors | ❌ | ✅ quorum, HA, storage, backups, replication, Ceph, nodes, ZFS |

Use one or the other for a given requisition, not both.

## 1. Proxmox side

Create the read-only token with `../scripts/pve-create-token.sh`. The plugin's storage monitor
needs `Datastore.Audit` in addition to the privileges used by the import:

| Proxmox VE | Role privileges |
|---|---|
| 7.x / 8.x | `VM.Audit, Sys.Audit, Datastore.Audit, VM.Monitor` |
| 9.x | `VM.Audit, Sys.Audit, Datastore.Audit, VM.GuestAgent.Audit` |

Tag the guests to import with `opennms` (`../scripts/pve-tag-vms.sh`).

## 2. Build or download the KAR

Every push builds the KAR in CI (GitHub Actions artifact / GitLab job artifact), and tags
`plugin-vX.Y.Z` attach it to a GitHub release. To build locally (JDK 17+, Maven 3.9):

```bash
mvn -B verify          # from opennms-plugin/
ls assembly/kar/target/opennms-proxmox-plugin-*.kar
```

## 3. Install

On the **Core** (and on every **Minion** that will import or poll a remote cluster):

```bash
cp opennms-proxmox-plugin-0.1.1.kar /opt/opennms/deploy/        # Minion: /opt/minion/deploy/
ssh -p 8101 admin@localhost                                    # Minion: port 8201
```
```
feature:install opennms-plugins-proxmox
feature:list | grep proxmox
```

To start it automatically, add a line `opennms-plugins-proxmox` to
`/opt/opennms/etc/featuresBoot.d/proxmox.boot` (Minion: `/opt/minion/etc/featuresBoot.d/proxmox.boot`).

## 4. Store the token in the Secure Credentials Vault (Core)

In the Core Karaf shell — user name = token id, password = token secret.
**The alias must start with `_oia_`**: OpenNMS only lets plugins read SCV entries with this
prefix (and in lower case), so that a plugin cannot read the other credentials of the vault.

```
opennms:scv-set _oia_proxmox-dla "opennms@pve!import" 00000000-0000-0000-0000-000000000000
opennms:scv-get _oia_proxmox-dla
```

Everywhere else (`scv-alias=` parameter, node metadata), use the alias **without** the prefix:
`scv-alias=proxmox-dla`.

## 5. Test the import

```
opennms:show-import -x proxmox foreign-source=Proxmox-DLA host=10.0.0.10 scv-alias=proxmox-dla verify-tls=false
opennms:show-import -l DLA proxmox foreign-source=Proxmox-DLA host=10.0.0.10 scv-alias=proxmox-dla location=DLA
```

Test a monitor (parameters go **after** the host, as `key=value`; `-P` selects a poller package):

```
opennms:poll -c cm.third.opennms.proxmox.ProxmoxMonitor 10.0.0.10 check=quorum 'token-id=opennms@pve!import' token-secret=<SECRET> verify-tls=false
```

`-x` prints the requisition XML; the second form runs on a Minion of location `DLA`.
Nothing is imported until you add `-i`.

## 6. Schedule it in Provisiond

`/opt/opennms/etc/provisiond-configuration.xml` (escape `&` as `&amp;`; use the same name for
`import-name` and `foreign-source`):

```xml
<requisition-def import-name="Proxmox-DLA"
    import-url-resource="requisition://proxmox?foreign-source=Proxmox-DLA&amp;host=10.0.0.10&amp;scv-alias=proxmox-dla&amp;verify-tls=false&amp;networks=10.0.0.0/8">
    <cron-schedule>0 5 * * * ? *</cron-schedule>
</requisition-def>
```

Reload: `send-event.pl -p 'daemonName Provisiond' uei.opennms.org/internal/reloadDaemonConfig`.

### Requisition parameters

| Parameter | Default | Purpose |
|---|---|---|
| `foreign-source` | — (required) | requisition name |
| `host`, `port` | —, `8006` | Proxmox API endpoint (any cluster node) |
| `scv-alias` | `proxmox` | SCV credentials holding the API token |
| `token-id`, `token-secret` | — | explicit token (not recommended: stored in clear text) |
| `verify-tls` | `true` | `false` for self-signed Proxmox certificates |
| `location` | Default | Minion location (where the API is read **and** where nodes are polled) |
| `require-tag` | `opennms` | required tag (empty = all guests) |
| `only-running` | `true` | skip stopped guests |
| `include-lxc` | `true` | import LXC containers |
| `include-hosts` | `true` | import hypervisor nodes |
| `cluster-node` | `true` | add a `cluster-<name>` node carrying the cluster-wide services |
| `monitor-services` | `true` | add the Proxmox-* services to cluster/host interfaces |
| `ceph` | `false` | add the `Proxmox-Ceph` service |
| `networks` | all | comma-separated CIDRs allowed for the primary IP |
| `exclude-ifaces` | `lo,docker*,veth*,…` | interface globs to ignore |
| `all-ips` | `false` | keep every IP (first = primary) |
| `categories` | `Proxmox` | categories added to every node |
| `tags-as-categories` | `true` | Proxmox tags → categories |
| `label-suffix` | — | suffix for node labels (avoid collisions between clusters) |
| `max-removal-pct` | `50` | abort the import if the node count drops by more than X % |
| `allow-empty`, `force` | `false` | override the safeguards for one import |

Safeguards: an API error, an empty result or a sudden drop **fails the import**, so OpenNMS
keeps the existing nodes. A guest whose IP is temporarily unknown keeps the IP of the
deployed requisition.

## 7. Health monitors

The plugin ships its own poller package (`proxmox`); no change to `poller-configuration.xml`
is needed. The requisition adds these services:

| Service | On | Down when |
|---|---|---|
| `Proxmox-API` | cluster node | API unreachable or token rejected |
| `Proxmox-Quorum` | cluster node | quorum lost, or a node offline (`offline-node-down`) |
| `Proxmox-HA` | cluster node | HA resource in `error` / `fence` / `recovery`, HA quorum lost |
| `Proxmox-Storage` | cluster node | a storage ≥ `storage-threshold` % or not available, or no storage visible (missing `Datastore.Audit`) |
| `Proxmox-Backup` | cluster node | a `vzdump` job failed in the last `backup-window-hours` |
| `Proxmox-Replication` | cluster node | a replication job has failures |
| `Proxmox-Ceph` | cluster node (`ceph=true`) | `HEALTH_ERR` (or `HEALTH_WARN` with `ceph-warn-down=true`) |
| `Proxmox-Node` | each hypervisor | node API unreachable (reports CPU / RAM / uptime) |
| `Proxmox-ZFS` | each hypervisor | pool not `ONLINE` or ≥ `zfs-threshold` % |

On a standalone Proxmox (no cluster), the cluster-wide services go on the host node.
The token is read from the SCV alias recorded in the node metadata
(`requisition:pve-scv-alias`); nothing secret is written in the poller configuration.

Settings — `/opt/opennms/etc/cm.third.opennms.proxmox.cfg` (reloaded automatically).
**`verifyTls` applies to the monitors**; the `verify-tls` URL parameter only applies to the import.
With a self-signed Proxmox certificate, set `verifyTls = false` before the first import:

```properties
pollInterval = 300000
verifyTls = false
storageThreshold = 85
zfsThreshold = 85
backupWindowHours = 24
```

## Known limitations (v0.1.x)

- The OIA 2.0.1 requisition model has no `parent-foreign-id`, so VMs cannot yet be linked to
  their hypervisor for path-outage suppression. This would need an addition to the OIA.
- Poller properties (storage %, CPU, RAM…) are returned but not graphed yet.
- Proxmox Backup Server is not monitored yet.
