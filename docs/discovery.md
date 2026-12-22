# Proxmox cluster discovery (v1.1)

Version 1.1 of the script adds three discovery features. They are configured in
`/opt/opennms/etc/proxmox2opennms.ini` (see `etc/proxmox2opennms.ini.example`) and are **enabled by
default**: an existing configuration file does not need any new line.

## 1. Inventory report

Lists **every** VM and container of the cluster, with the import decision and its reason.
**Nothing is sent to OpenNMS and no file is modified.**

```bash
sudo -u opennms /opt/opennms/bin/proxmox2opennms.py -c /opt/opennms/etc/proxmox2opennms.ini --inventory
```

Example:

```
=== [DLA] Cluster C1 - API queried through 10.0.0.11
Nodes: pve1 (10.0.0.11, online), pve2 (10.0.0.12, OFFLINE)

VMID    NAME       TYPE   NODE    STATE     TAGS            AGENT       OS                   IP          DECISION
101     srv-db     qemu   pve1    running   opennms;prod    ok          Ubuntu 22.04.4 LTS   10.0.1.5    IMPORTED (guest-agent)
102     srv-app    qemu   pve1    running   opennms         disabled    Windows (win11)      10.0.2.7    IMPORTED (cloud-init)
103     no-tag     qemu   pve1    running                   ok                               10.0.3.33   - no 'opennms' tag
104     stopped    qemu   pve1    stopped   opennms         -                                            - stopped (only_running)

Total: 4 VMs/CTs, 2 imported, 2 skipped
- Running without the 'opennms' tag: 103  -> scripts/pve-tag-vms.sh 103
- Guest agent disabled: 102  -> qm set <vmid> --agent enabled=1, then Shutdown/Start from Proxmox
```

Running VMs are queried even when they will not be imported: you see their IP and agent state in
advance, and the report gives the command to tag them.

| `AGENT` column | Meaning | Action |
|---|---|---|
| `ok` | the agent answers | — |
| `disabled` | "QEMU Guest Agent" option unchecked in Proxmox | `qm set <vmid> --agent enabled=1`, then Shutdown/Start |
| `not responding` | option enabled but the agent is missing or stopped in the VM | install and start `qemu-guest-agent` |
| `insufficient rights` | the token lacks `VM.Monitor` (PVE 7/8) / `VM.GuestAgent.Audit` (PVE 9) | `scripts/pve-create-token.sh` |
| `n/a` | LXC container (no agent) | — |

Other formats, for a spreadsheet or automation:

```bash
proxmox2opennms.py -c <ini> --inventory --format csv  > inventory.csv   # ';' separator
proxmox2opennms.py -c <ini> --inventory --format json > inventory.json
proxmox2opennms.py -c <ini> --inventory --only DLA                       # a single cluster
```

## 2. Node discovery and automatic failover

On every sync the script reads the cluster nodes (`/cluster/status`) and remembers them in its state
file. If the node configured in `host` stops answering (shutdown, maintenance, outage), the next sync
automatically goes through another node of the cluster:

```
WARNING Proxmox: pve01 unreachable, failing over to 10.0.0.12
WARNING [Proxmox-DLA] configured node(s) pve01 unreachable: synced through 10.0.0.12
```

```ini
host           = pve01.example.local, pve02.example.local   ; several entry points are possible
discover_nodes = true                                         ; add the discovered nodes (default)
timeout        = 15                                           ; seconds before trying the next node
```

The inventory report does not write the state file: run one normal sync so the discovered nodes are
remembered.

Failover rules:

- **network error** (connection refused, timeout) → next node;
- **HTTP answer** (401 token rejected, 403 rights, 500…) → **no failover**: the node answered, the
  problem is not its availability;
- **certificate rejected** → no failover (same TLS configuration on every node).

⚠️ The discovered addresses come from `/cluster/status`, i.e. the **corosync** network. If corosync
uses a dedicated network the OpenNMS server cannot reach, list the management addresses of the nodes
yourself in `host`.

## 3. OS and service discovery

**Operating system** (`discover_os = true`)

| Source | Used for |
|---|---|
| guest agent (`get-osinfo`, `get-host-name`) | VMs with an agent: "Ubuntu 22.04.4 LTS", host name |
| OS type declared in Proxmox (`ostype`) | VMs without an agent: "Windows (win11)", "Linux (l26)" |
| container `ostype` / `hostname` | LXC containers: "Debian", "Alpine"… |

In OpenNMS: the **`operatingSystem`** asset, the **`Linux`** or **`Windows`** category
(`os_categories = true`) and the `requisition:pve-hostname` metadata. The categories let you filter
views, notifications and foreign source policies by OS family.

**Services declared with tags** (`service_tag_prefix = svc-`)

A Proxmox tag `svc-<name>` declares a service on the primary interface of the VM:

| Proxmox tag | OpenNMS service |
|---|---|
| `svc-http`, `svc-https`, `svc-ssh`, `svc-dns`, `svc-smtp`, `svc-ldap`, `svc-ntp` | HTTP, HTTPS, SSH, DNS, SMTP, LDAP, NTP |
| `svc-rdp` | MS-RDP |
| `svc-mysql`, `svc-mariadb` | MySQL |
| `svc-postgres`, `svc-postgresql` | PostgreSQL |
| `svc-oracle`, `svc-mssql`, `svc-redis` | Oracle, MSSQL, Redis |
| `svc-<other>` | `<OTHER>` in upper case |

```bash
qm set 101 --tags "opennms;prod;svc-http;svc-postgres"
```

`svc-…` tags do not become categories. A declared service is only polled if it exists in a package
of `poller-configuration.xml` (standard services do).

**What about open ports?** The guest agent can only list them by running commands inside the VM,
which needs far broader rights than read-only. That job stays with the OpenNMS **foreign source
detectors** (ICMP, SSH, HTTP, RDP…), which test the ports over the network with no access to the VM.
Tags are there to **force** an important service even when the detector does not find it
(non-standard port, scan not run yet).

## Stopped VMs

With `only_running = true` (default), a tagged VM that is stopped leaves the requisition, and OpenNMS
deletes the node and its history. For monitoring, `only_running = false` is usually better: the VM
stays in OpenNMS (with its last known IP) and shows as down.

## Proxmox privileges

No new privilege: `get-osinfo` and `get-host-name` use the same rights as reading the IPs through the
guest agent (`VM.Monitor` on PVE 7/8, `VM.GuestAgent.Audit` on PVE 9).
