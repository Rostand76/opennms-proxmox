# User guide — OpenNMS Proxmox VE plugin (v0.2.0)

This guide installs the `opennms-proxmox` plugin on OpenNMS Horizon 37 and puts it into production,
step by step. It is based on the first real deployments (Proxmox VE 8.4, two-node cluster).

Every parameter is described in [REFERENCE.md](REFERENCE.md).
If something goes wrong: [TROUBLESHOOTING.md](TROUBLESHOOTING.md).

---

## 0. What the plugin does

- **Automatic import** of Proxmox VMs, LXC containers and hypervisors into an OpenNMS requisition,
  scheduled by Provisiond (`requisition://proxmox`), on the Core or on a Minion.
- **Cluster discovery**: every hypervisor of the cluster is an entry point. If the node you configured
  is down, the import and the monitors go through another node automatically.
- **OS and service discovery**: the OS reported by the guest agent (or declared in Proxmox) becomes the
  `operatingSystem` asset and a `Linux`/`Windows` category; Proxmox tags `svc-http`, `svc-ssh`…
  declare services.
- **Cluster health monitoring**: API, quorum, HA, storage, backups, replication, Ceph, nodes and ZFS,
  without editing `poller-configuration.xml`.
- **Inventory report** in the Karaf shell (`proxmox:inventory`): every VM with the import decision and
  its reason.
- The **API token** lives in the OpenNMS vault (SCV), never in clear text in a file.

**Requirements**

| Item | Version / condition |
|---|---|
| OpenNMS | Horizon 37 (Integration API 2.0.1) |
| Java | 17 or later (the one OpenNMS uses) |
| Proxmox VE | 7, 8 or 9 |
| Network | the Core (or the Minion of the location) reaches `https://<proxmox>:8006` on **every** node you want as an entry point |

---

## 1. Prepare Proxmox

On **one** node of the cluster, as root:

```bash
./scripts/pve-create-token.sh
```

The script creates the `opennms@pve` user, the `OpenNMS-Import` role and the `import` token.
**Write down the secret it prints: it is never shown again.**

If the role already exists (created before v0.1.1), add the privilege of the storage monitor:

```bash
# Proxmox VE 7 / 8
pveum role modify OpenNMS-Import -privs "VM.Audit,Sys.Audit,Datastore.Audit,VM.Monitor"
# Proxmox VE 9
pveum role modify OpenNMS-Import -privs "VM.Audit,Sys.Audit,Datastore.Audit,VM.GuestAgent.Audit"
```

The OS discovery of v0.2 needs no new privilege.

Tag the VMs to monitor and enable their guest agent:

```bash
./scripts/pve-tag-vms.sh 107 114
qm set 107 --tags "opennms;prod;svc-ssh;svc-https"     # optional: declare services
```

In each VM: `apt install qemu-guest-agent` (or `dnf install`), then **Shutdown and Start from Proxmox**
(a reboot from inside the VM is not enough).

Token test (**single** quotes required because of the `!`):

```bash
curl -sk -H 'Authorization: PVEAPIToken=opennms@pve!import=<SECRET>' \
  https://127.0.0.1:8006/api2/json/cluster/resources?type=vm | head -c 300
```

---

## 2. Get the `.kar` file

- **GitHub CI**: *Actions* tab → "OpenNMS plugin (Java)" workflow → `opennms-proxmox-plugin` artifact.

  ```bash
  gh run list --repo Rostand76/opennms-proxmox --branch feature/native-plugin -L 5
  gh run download <ID> --repo Rostand76/opennms-proxmox -n opennms-proxmox-plugin
  ```
- **Local build** (JDK 17+, Maven 3.9): `cd opennms-plugin && mvn -B verify`.

The file to use is **`opennms-proxmox-plugin-0.2.0.kar`**.

---

## 3. Install the plugin

On the **Core**:

```bash
cp opennms-proxmox-plugin-0.2.0.kar /opt/opennms/deploy/
echo "opennms-plugins-proxmox" > /opt/opennms/etc/featuresBoot.d/proxmox.boot
ssh -p 8101 admin@localhost
```

In the Karaf shell:

```
feature:install opennms-plugins-proxmox
feature:list | grep proxmox
help proxmox:inventory
```

The log must contain "Blueprint bundle cm.third.opennms.proxmox/0.2.0 has been started"
(`log:display | grep -i proxmox`).

On a **Minion** (remote site): same thing with `/opt/minion/deploy/`,
`/opt/minion/etc/featuresBoot.d/` and `ssh -p 8201 admin@localhost`.

---

## 4. Store the token in the vault (SCV)

In the Karaf shell of the **Core**:

```
opennms:scv-set _oia_proxmox-dla "opennms@pve!import" <SECRET>
opennms:scv-list
```

> ⚠️ **The `_oia_` prefix is mandatory.** OpenNMS only lets a plugin read aliases starting with
> `_oia_` (so a plugin cannot read the other secrets). Everywhere else, write the alias **without**
> the prefix: `scv-alias=proxmox-dla`.

> ⚠️ Type `opennms:scv-set` in full. A bare `set` command also exists in Karaf: it does nothing here
> and prints no error.

`scv-list` must show `_oia_proxmox-dla`.

---

## 5. Configure the monitors

Create `/opt/opennms/etc/cm.third.opennms.proxmox.cfg` **before the first import**:

```properties
# false when Proxmox uses its self-signed certificate (the default)
verifyTls = false
pollInterval = 300000
storageThreshold = 85
zfsThreshold = 85
backupWindowHours = 24
```

```bash
chown opennms: /opt/opennms/etc/cm.third.opennms.proxmox.cfg
```

> The `verify-tls=false` parameter of the import URL **only applies to the import**. The monitors use
> `verifyTls` from this file. Without it, every `Proxmox-*` service fails with a TLS error on a
> self-signed certificate.

---

## 6. Look before importing

**Inventory report** — every VM/CT of the cluster, with the decision and its reason
(nothing is imported):

```
proxmox:inventory "foreign-source=Proxmox-DLA&host=192.168.4.254,192.168.4.253&scv-alias=proxmox-dla&verify-tls=false"
```

```
=== [Proxmox-DLA] Cluster THIRD - API queried through 192.168.4.254
Nodes: pve01 (192.168.4.254, online), pve02 (192.168.4.253, online)

VMID    NAME                  TYPE   NODE        STATE     TAGS              AGENT           OS                        IP               DECISION
107     Ubuntu-GNS3           qemu   pve01       running   opennms;lab       ok              Ubuntu 22.04.4 LTS        192.168.4.95     IMPORTED (guest-agent)
104     GLPI                  qemu   pve01       running                     disabled                                  192.168.4.104    - no 'opennms' tag

Total: 2 VMs/CTs, 1 imported, 1 skipped
- Running without the 'opennms' tag: 104  -> scripts/pve-tag-vms.sh 104
- Guest agent disabled: 104  -> qm set <vmid> --agent enabled=1, then Shutdown/Start from Proxmox
```

`-f csv` or `-f json` for a spreadsheet or automation. The argument can also be the full
`requisition://proxmox?…` URL of your `provisiond-configuration.xml`.

**Requisition preview** (`-x` = XML, nothing is imported):

```
opennms:show-import -x proxmox foreign-source=Proxmox-DLA host=192.168.4.254,192.168.4.253 scv-alias=proxmox-dla verify-tls=false networks=192.168.4.0/24
```

You should see the hypervisors (`host-…`), a `cluster-…` node, and the tagged VMs.

**Monitor test**: parameters go **after the IP address**, as `key=value`
(`-P` selects a poller package, it is not a parameter):

```
opennms:poll -c cm.third.opennms.proxmox.ProxmoxMonitor 192.168.4.254 check=quorum 'token-id=opennms@pve!import' token-secret=<SECRET> verify-tls=false
opennms:poll -c cm.third.opennms.proxmox.ProxmoxMonitor 192.168.4.254 check=node pve-node=pve01 'token-id=opennms@pve!import' token-secret=<SECRET> verify-tls=false
```

`check` values: `api`, `quorum`, `ha`, `storage`, `backup`, `replication`, `ceph`, `node`, `zfs`.

---

## 7. Import and schedule

**One-off import**:

```
opennms:show-import -i proxmox foreign-source=Proxmox-DLA host=192.168.4.254,192.168.4.253 scv-alias=proxmox-dla verify-tls=false networks=192.168.4.0/24
```

**Automatic sync**: add to `/opt/opennms/etc/provisiond-configuration.xml`, just before
`</provisiond-configuration>` (`&` is written `&amp;`, and `import-name` = `foreign-source`):

```xml
<requisition-def import-name="Proxmox-DLA"
    import-url-resource="requisition://proxmox?foreign-source=Proxmox-DLA&amp;host=192.168.4.254,192.168.4.253&amp;scv-alias=proxmox-dla&amp;verify-tls=false&amp;networks=192.168.4.0/24">
    <cron-schedule>0 5 * * * ? *</cron-schedule>
</requisition-def>
```

```bash
/opt/opennms/bin/send-event.pl -p 'daemonName Provisiond' uei.opennms.org/internal/reloadDaemonConfig
```

For a remote site, add `&amp;location=<LOCATION>`: the import and the polling then go through the
Minion of that location.

Listing a single node in `host` is enough: from the second import on, the hypervisors found by the
previous import are used as entry points too. Listing several nodes also covers the very first import.

---

## 8. Check

```bash
cd /tmp
# Imported nodes
sudo -u postgres psql opennms -c "select n.nodeid, n.nodelabel, n.foreignid, a.operatingsystem from node n left join assets a on a.nodeid=n.nodeid where n.foreignsource='Proxmox-DLA' order by n.foreignid;"
# Services per node
sudo -u postgres psql opennms -c "select n.nodeid, sv.servicename, ifs.status from node n join ipinterface i on i.nodeid=n.nodeid join ifservices ifs on ifs.ipinterfaceid=i.id join service sv on sv.serviceid=ifs.serviceid where n.foreignsource='Proxmox-DLA' order by 1,2;"
# Current outages
sudo -u postgres psql opennms -c "select n.nodelabel, sv.servicename, o.iflostservice from outages o join ifservices ifs on ifs.id=o.ifserviceid join service sv on sv.serviceid=ifs.serviceid join ipinterface i on i.id=ifs.ipinterfaceid join node n on n.nodeid=i.nodeid where n.foreignsource='Proxmox-DLA' and o.ifregainedservice is null;"
```

Real polling test (token read from the vault through the node metadata):

```
opennms:poll -P proxmox -S Proxmox-Quorum -n <NODE_ID> 192.168.4.254
```

---

## 9. Moving from the Python script to the plugin

Never manage the same infrastructure with both tools: the nodes would be duplicated.

1. Stop the script: `systemctl disable --now proxmox2opennms.timer` (or delete
   `/etc/cron.d/proxmox2opennms`).
2. Import with the plugin (steps 6 and 7). Use **the same foreign source** (`Proxmox-DLA`) to keep the
   nodes and their history: the foreign IDs (`qemu-107`, `host-pve01`…) are the same.
3. If you used another name, delete the old requisition in **Admin → Manage Provisioning
   Requisitions**: *Delete Nodes*, *Synchronize*, then *Delete Requisition*.

---

## 10. Upgrade the plugin

```
feature:uninstall opennms-plugins-proxmox
kar:list
kar:uninstall <name of the old kar shown by kar:list>
```

```bash
cp opennms-proxmox-plugin-<new version>.kar /opt/opennms/deploy/
```

```
feature:install opennms-plugins-proxmox
```

The vault, the `.cfg` file, the requisition and the nodes are kept. After an upgrade to 0.2, run one
import so the nodes get the new metadata (`pve-api-hosts`, `pve-agent`…) used by the monitors.

## 11. Uninstall

```
feature:uninstall opennms-plugins-proxmox
kar:uninstall <kar name>
```

Then delete `proxmox.boot`, the `requisition-def` in `provisiond-configuration.xml` and, if needed,
the requisition (step 9.3). Delete the secret: `opennms:scv-delete _oia_proxmox-dla`.

## 12. Security

- The token is **read-only**; never give it another role.
- If it was displayed (shared terminal, screenshot, Karaf history), regenerate it:

  ```bash
  pveum user token remove opennms@pve import && pveum user token add opennms@pve import --privsep 0
  ```

  then `opennms:scv-set _oia_proxmox-dla "opennms@pve!import" <NEW_SECRET>`.
