# Troubleshooting

Always start with:

```bash
sudo -u opennms /opt/opennms/bin/proxmox2opennms.py -c /opt/opennms/etc/proxmox2opennms.ini --inventory
```

The `DECISION` column tells why each VM is (or is not) imported. For the full XML:
`--dry-run -v`, then read the summary line `VMs/CTs seen=… imported=… skipped(tag)=… skipped(state)=… no IP=…`.

| Symptom | Cause | Fix |
|---|---|---|
| Connection error or timeout | The OpenNMS server cannot reach `host:8006` | Firewall or routing; test: `curl -k https://<host>:8006` |
| HTTP 401 from Proxmox | Wrong `token_id` or `token_secret` | Recreate the token (`scripts/pve-create-token.sh`) |
| `seen=0` | The token lacks `VM.Audit` on `/` | `pveum acl modify / -user opennms@pve -role OpenNMS-Import` |
| High `skipped(tag)` | The VMs are not tagged | `scripts/pve-tag-vms.sh <vmid…>`, or leave `require_tag` empty |
| High `skipped(state)` | The VMs are stopped | Start them, or `only_running = false` (stopped VMs then stay in OpenNMS and show as down) |
| `no usable IP`, API answers `No QEMU guest agent configured` | Agent option disabled on the VM | `qm set <vmid> --agent enabled=1`, then Shutdown/Start from Proxmox |
| `no usable IP`, HTTP 500 on `agent/network-get-interfaces` | Agent not installed or not running in the VM | `apt/dnf install qemu-guest-agent`, `systemctl enable --now qemu-guest-agent` |
| Only `('lo', '127.0.0.1')` in the candidates | The agent answered before the network was up, or the interface went down | Check `ip -br a` in the VM, then `systemctl restart qemu-guest-agent` (the last known IP is kept meanwhile) |
| `IP outside the allowed networks` | The VM IPs are not in `networks` | Adjust `networks` |
| `invalid privilege 'VM.GuestAgent.Audit'` | Proxmox VE 7/8 | Use `VM.Monitor` (`pve-create-token.sh` picks the right one) |
| `-bash: !import=…: event not found` | The `!` of the token inside double quotes in bash | Use **single** quotes |
| `push blocked` (`max_removal_pct`) | Sudden drop of the node count | Check the tags and VMs, then run again with `--force` if this is intended |
| HTTP 401 or 403 from OpenNMS | Wrong account or roles | Roles `ROLE_REST` + `ROLE_PROVISION`; test: `curl -u provision-proxmox http://127.0.0.1:8980/opennms/rest/requisitions/count` |
| WS-Man or default detectors on the nodes | Foreign source missing | `proxmox2opennms.py -c <ini> --init-foreign-source`, then sync again |

## Discovery (v1.1)

| Symptom | Cause | Fix |
|---|---|---|
| `AGENT = disabled` | "QEMU Guest Agent" option unchecked | `qm set <vmid> --agent enabled=1`, then Shutdown/Start |
| `AGENT = not responding` | Agent missing or stopped in the VM | `apt/dnf install qemu-guest-agent`, `systemctl enable --now qemu-guest-agent` |
| `AGENT = insufficient rights` | Missing `VM.Monitor` (PVE 7/8) / `VM.GuestAgent.Audit` (PVE 9) | `scripts/pve-create-token.sh` |
| `failing over to <ip>` in the logs | The node configured in `host` does not answer | Expected during maintenance; otherwise check the node |
| `no reachable Proxmox node` | Every known node is unreachable (or the corosync network is not routed) | Check the network; list the management IPs of the nodes in `host` |
| Empty OS for a VM | Agent inactive and no `ostype` declared | Enable the agent, or set the OS type in Proxmox |
| `svc-…` service declared but never polled | The service is missing from `poller-configuration.xml` | Add it to a poller package |

## Checking OpenNMS

```bash
# Nodes in the database
sudo -u postgres psql opennms -c "select nodeid,nodelabel,foreignid,location from node where foreignsource='Proxmox-DLA';"

# Result of the last imports (recent Horizon: parameters live in event_parameters)
sudo -u postgres psql opennms -c "select e.eventtime, e.eventuei, p.name, left(p.value,200)
  from events e left join event_parameters p on p.eventid=e.eventid
  where e.eventuei like '%importer%' order by e.eventtime desc limit 12;"
```

By default `provisiond.log` only logs from the WARN level: adding a node does not show up there.
Check the database instead.

## Why `file` mode is no longer recommended

v0.x declared a `file://` `requisition-def` in `provisiond-configuration.xml`. In testing, Provisiond
imported the file with `NodeCount: 1` while it contained 2 nodes, whereas the same XML went through
the REST API correctly. `rest` is therefore the default mode, and `install.sh` removes the old
`requisition-def` automatically.
