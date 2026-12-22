# Changelog

## Unreleased
- Whole project in English: script messages, inventory report, logs, docs (`docs/discovery.md`, `docs/troubleshooting.md`), shell scripts, systemd units. French readers keep `README.fr.md` and `etc/proxmox2opennms.ini.example.fr`.
- `publier.sh` renamed `publish.sh`.
- Foreign source policy renamed `No-discovered-IPs` (run `--init-foreign-source` again to push it).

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
