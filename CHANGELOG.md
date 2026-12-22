# Changelog

## Unreleased
- Whole project in English: script messages, inventory report, logs, docs (`docs/discovery.md`, `docs/troubleshooting.md`), shell scripts, systemd units. French readers keep `README.fr.md` and `etc/proxmox2opennms.ini.example.fr`.
- `publier.sh` renamed `publish.sh`.
- Foreign source policy renamed `No-discovered-IPs` (run `--init-foreign-source` again to push it).

## plugin 0.2.0 - 2026-12-22
Same discovery as the script v1.1.0, natively in OpenNMS.
- Failover between cluster nodes: `host` accepts a list; the hypervisors of the deployed requisition are added as entry points (`discover-nodes`); failover on network errors only (`timeout`). The monitors fail over too, through the new `requisition:pve-api-hosts` metadata.
- OS discovery (guest agent, then `ostype`): `operatingSystem` asset, `Linux`/`Windows` category, `pve-hostname` metadata (`discover-os`, `os-categories`). Hypervisors get `operatingSystem = Proxmox VE`.
- Services declared with Proxmox `svc-…` tags (`service-tag-prefix`); these tags are no longer turned into categories.
- `pve-agent` metadata (`ok`, `disabled`, `not responding`, `insufficient rights`).
- `proxmox:inventory` Karaf command (table, CSV, JSON): every VM/CT with the import decision and its reason.
- Documentation in English: `docs/USER-GUIDE.md`, `docs/TROUBLESHOOTING.md`, `docs/REFERENCE.md`.

## plugin 0.1.1 - 2026-12-16
Fixes from the first real test (Horizon 37, Proxmox VE 8.4).
- SCV: plugins only read aliases prefixed with `_oia_`; explicit error message with the command to type.
- Storage monitor: no visible storage = Down (missing `Datastore.Audit` privilege) instead of a false Up at 0 %.
- Build: a single `.kar` (`opennms-proxmox-plugin-x.y.z.kar`).
- CI: plugin workflow runs on branch pushes; Python 3.12/3.13 matrix on GitHub.
- Plugin documentation grouped in `opennms-plugin/docs/`.

## plugin 0.1.0 - 2026-12-16
- Native OpenNMS plugin (`opennms-plugin/`, OIA 2.0.1, Horizon 37): `requisition://proxmox` provider, runs on Minion, token read from the SCV.
- Safeguards in the plugin: an API error, an empty result or a sudden drop fail the import instead of deleting nodes; last known IP taken from the deployed requisition.
- Health monitors: Proxmox-API, -Quorum, -HA, -Storage, -Backup, -Replication, -Ceph, -Node, -ZFS, with their built-in poller package.
- `pve-create-token.sh`: `Datastore.Audit` privilege added (storage monitor).
- CI: `.kar` build on GitHub Actions and GitLab CI.

## 1.1.0 - 2026-12-21
- `--inventory` report (table, CSV, JSON): every VM/CT of the cluster, agent state, OS, IP, import decision and its reason, commands to fix. Nothing is sent or written.
- Cluster node discovery and automatic failover: `host` accepts a list; discovered nodes are remembered; failover on network errors only (`discover_nodes`, `timeout`).
- OS discovery (guest agent, then `ostype`): `operatingSystem` asset, `Linux`/`Windows` category, `pve-hostname` metadata (`discover_os`, `os_categories`).
- Services declared with Proxmox `svc-…` tags (`service_tag_prefix`).
- `pve-agent` and `pve-cluster` metadata on every node.
- English configuration template (French copy `etc/proxmox2opennms.ini.example.fr`) and `scripts/translate-ini-en.py` to translate the comments of an existing configuration without touching its values.

## 1.0.0 - 2026-12-16
- `rest` mode by default: the requisition is sent through the REST API, then imported.
- `max_removal_pct` safeguard (and `--force` option) against mass deletions.
- Last known IP kept when the agent no longer returns an address.
- `--init-foreign-source`: foreign source with suitable detectors and a policy that discards discovered IPs.
- systemd timer (cron as fallback), `install.sh --init`, `uninstall.sh`.
- `scripts/pve-create-token.sh`: read-only role matching PVE 7/8/9.
- `scripts/pve-tag-vms.sh`: tags without overwriting existing ones, guest agent enabled.
- Unit and integration tests, GitHub Actions and GitLab CI.

## 0.x
- First version: requisition generation and `file://` import by Provisiond.
