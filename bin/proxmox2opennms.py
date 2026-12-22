#!/usr/bin/env python3
"""
proxmox2opennms - Import Proxmox VE virtual machines (QEMU), containers (LXC) and hypervisors into OpenNMS.

The Proxmox equivalent of the OpenNMS vmware:// handler:
  1. reads the Proxmox VE API with a read-only token;
  2. gets the IPs from the QEMU Guest Agent / LXC interfaces (fallback: cloud-init / netX,
     then the last known IP);
  3. builds an OpenNMS requisition (model-import XML);
  4. pushes it through the OpenNMS REST API and triggers the import ("rest" mode, default),
     or writes it to a file ("file" mode).

Safeguards: an empty requisition is never pushed, a sudden drop of the node count blocks
the push (max_removal_pct) and a VM that temporarily loses its IP keeps the last known one.

Python 3.6+ - standard library only.

  proxmox2opennms.py -c /opt/opennms/etc/proxmox2opennms.ini     # sync every cluster
  proxmox2opennms.py -c ... --dry-run -v                         # print the XML, push nothing
  proxmox2opennms.py -c ... --only DLA                           # a single [cluster:DLA] section
  proxmox2opennms.py -c ... --init-foreign-source                # create/update the foreign sources
"""

import argparse
import base64
import configparser
import csv
import datetime
import fnmatch
import io
import ipaddress
import json
import logging
import os
import ssl
import sys
import urllib.error
import urllib.parse
import urllib.request
from xml.dom import minidom
from xml.etree import ElementTree as ET

__version__ = "1.1.0"
NS = "http://xmlns.opennms.org/xsd/config/model-import"
FS_NS = "http://xmlns.opennms.org/xsd/config/foreign-source"
log = logging.getLogger("proxmox2opennms")


# --------------------------------------------------------------------------- utilitaires
def as_bool(value, default=False):
    if value is None or str(value).strip() == "":
        return default
    return str(value).strip().lower() in ("1", "true", "yes", "oui", "on")


def as_list(value):
    if not value:
        return []
    return [v.strip() for v in str(value).split(",") if v.strip()]


def ssl_context(verify, cafile=None):
    if not verify:
        ctx = ssl.create_default_context()
        ctx.check_hostname = False
        ctx.verify_mode = ssl.CERT_NONE
        return ctx
    return ssl.create_default_context(cafile=cafile or None)


# --------------------------------------------------------------------------- client Proxmox
class ProxmoxUnreachable(Exception):
    """No Proxmox node answered (network error on every endpoint)."""


class ProxmoxAPI:
    """Proxmox VE API client with automatic failover between several nodes.

    hosts: list of nodes (configured + discovered). A network error (refused, timeout)
    moves on to the next node; an HTTP answer (401, 403, 500...) never triggers a
    failover: the node answered, the problem is elsewhere.
    """

    def __init__(self, hosts, port, token_id, token_secret, verify=True, cafile=None, timeout=15):
        if isinstance(hosts, str):
            hosts = as_list(hosts)
        self.hosts = list(dict.fromkeys(h for h in hosts if h))
        if not self.hosts:
            raise ValueError("no Proxmox node (host parameter)")
        self.port = port
        self.current = 0
        self.headers = {"Authorization": f"PVEAPIToken={token_id}={token_secret}"}
        self.ctx = ssl_context(verify, cafile)
        self.timeout = timeout

    @property
    def host(self):
        return self.hosts[self.current]

    def _url(self, host, path, params):
        h = f"[{host}]" if ":" in host and not host.startswith("[") else host
        url = f"https://{h}:{self.port}/api2/json{path}"
        if params:
            url += "?" + urllib.parse.urlencode(params)
        return url

    def _request(self, path, params=None):
        last = None
        n = len(self.hosts)
        for k in range(n):
            idx = (self.current + k) % n
            host = self.hosts[idx]
            req = urllib.request.Request(self._url(host, path, params), headers=self.headers)
            try:
                with urllib.request.urlopen(req, context=self.ctx, timeout=self.timeout) as r:
                    data = json.load(r).get("data")
            except urllib.error.HTTPError:
                raise  # the node answered: no failover
            except urllib.error.URLError as e:
                if isinstance(e.reason, ssl.SSLCertVerificationError):
                    raise  # TLS configuration error, identical on every node
                last = e
            except (OSError, TimeoutError) as e:  # read timeout, connection reset
                last = e
            else:
                if idx != self.current:
                    log.warning("Proxmox: %s unreachable, failing over to %s", self.hosts[self.current], host)
                    self.current = idx
                return data
            log.debug("Proxmox: %s unreachable (%s)", host, last)
        raise ProxmoxUnreachable(f"no reachable Proxmox node ({', '.join(self.hosts)}): {last}")

    def get(self, path, params=None, quiet=False):
        try:
            return self._request(path, params)
        except urllib.error.HTTPError as e:
            # e.g. 500 "QEMU guest agent is not running" -> not fatal
            if quiet:
                log.debug("GET %s -> HTTP %s", path, e.code)
                return None
            raise

    def try_get(self, path, params=None):
        """(data, None) when OK, (None, Proxmox error message) when the node answers with an error."""
        try:
            return self._request(path, params), None
        except urllib.error.HTTPError as e:
            msg = None
            try:
                msg = (json.loads(e.read().decode("utf-8", "replace")) or {}).get("message")
            except (ValueError, OSError):
                pass
            return None, f"HTTP {e.code} {(msg or e.reason or '').strip()}".strip()


def try_get(api, path, params=None):
    """Lenient try_get: also accepts a client without try_get (tests, older clients)."""
    if hasattr(api, "try_get"):
        return api.try_get(path, params)
    return api.get(path, params, quiet=True), None


# --------------------------------------------------------------------------- IP and OS extraction
def _cidr_ip(value):
    """'10.1.2.3/24' -> '10.1.2.3' ; 'dhcp' / 'manual' -> None"""
    if not value or value in ("dhcp", "manual", "auto"):
        return None
    return value.split("/")[0]


def _parse_kv(s):
    """'name=eth0,bridge=vmbr0,ip=10.0.0.5/24,gw=10.0.0.1' -> dict"""
    out = {}
    for part in (s or "").split(","):
        if "=" in part:
            k, v = part.split("=", 1)
            out[k.strip()] = v.strip()
    return out


def agent_state(error):
    """Turns the API error about the guest agent into a readable state."""
    if error is None:
        return "ok"
    e = error.lower()
    if "no qemu guest agent configured" in e or "not configured" in e:
        return "disabled"
    if "not running" in e or "timeout" in e or "got timeout" in e:
        return "not responding"
    if "403" in e or "permission" in e:
        return "insufficient rights"
    return "error"


def qemu_ips(api, node, vmid):
    """(list of (interface, ip), source, agent state) for a QEMU VM."""
    ips = []
    data, err = try_get(api, f"/nodes/{node}/qemu/{vmid}/agent/network-get-interfaces")
    agent = agent_state(err) if (data or err) else "unknown"
    if data and isinstance(data, dict):
        for iface in data.get("result", []):
            for a in iface.get("ip-addresses", []) or []:
                if a.get("ip-address-type") == "ipv4":
                    ips.append((iface.get("name", "?"), a.get("ip-address")))
    if ips:
        return ips, "guest-agent", agent
    # Fallback: cloud-init configuration (ipconfigN)
    cfg = api.get(f"/nodes/{node}/qemu/{vmid}/config", quiet=True) or {}
    for k in sorted(cfg):
        if k.startswith("ipconfig"):
            ip = _cidr_ip(_parse_kv(cfg[k]).get("ip"))
            if ip:
                ips.append((k.replace("ipconfig", "net"), ip))
    return ips, "cloud-init" if ips else "none", agent


def lxc_ips(api, node, vmid):
    """(list of (interface, ip), source, agent state) for an LXC container (no agent)."""
    ips = []
    data = api.get(f"/nodes/{node}/lxc/{vmid}/interfaces", quiet=True)
    if data and isinstance(data, list):
        for iface in data:
            ip = _cidr_ip(iface.get("inet"))
            if ip:
                ips.append((iface.get("name", "?"), ip))
    if ips:
        return ips, "lxc-interfaces", "n/a"
    cfg = api.get(f"/nodes/{node}/lxc/{vmid}/config", quiet=True) or {}
    for k in sorted(cfg):
        if k.startswith("net") and k[3:].isdigit():
            kv = _parse_kv(cfg[k])
            ip = _cidr_ip(kv.get("ip"))
            if ip:
                ips.append((kv.get("name", k), ip))
    return ips, "lxc-config" if ips else "none", "n/a"


# Proxmox ostype (VM config) -> OS family
_QEMU_OSTYPES = {"l24": "Linux", "l26": "Linux", "solaris": "Solaris", "other": None}


def discover_os(api, vtype, node, vmid, agent):
    """(OS, family, host name): guest agent first, then the OS type declared in Proxmox."""
    if vtype == "qemu":
        if agent == "ok":
            info, _ = try_get(api, f"/nodes/{node}/qemu/{vmid}/agent/get-osinfo")
            res = (info or {}).get("result") or {}
            host, _ = try_get(api, f"/nodes/{node}/qemu/{vmid}/agent/get-host-name")
            hostname = ((host or {}).get("result") or {}).get("host-name", "")
            if res:
                name = res.get("pretty-name") or " ".join(x for x in (res.get("name"), res.get("version")) if x)
                family = "Windows" if res.get("id") == "mswindows" else ("Linux" if res.get("kernel-release") else None)
                return name or "", family, hostname
        cfg = api.get(f"/nodes/{node}/qemu/{vmid}/config", quiet=True) or {}
        ostype = cfg.get("ostype", "")
        if ostype.startswith("w"):
            return f"Windows ({ostype})", "Windows", ""
        fam = _QEMU_OSTYPES.get(ostype)
        return (f"{fam} ({ostype})" if fam else ""), fam, ""
    cfg = api.get(f"/nodes/{node}/lxc/{vmid}/config", quiet=True) or {}
    ostype = cfg.get("ostype", "")
    return (ostype.capitalize() if ostype else ""), ("Linux" if ostype else None), cfg.get("hostname", "")


# "svc-xxx" tags -> OpenNMS service declared on the primary interface
SERVICE_ALIASES = {
    "http": "HTTP", "https": "HTTPS", "ssh": "SSH", "icmp": "ICMP", "snmp": "SNMP", "dns": "DNS",
    "smtp": "SMTP", "imap": "IMAP", "pop3": "POP3", "ftp": "FTP", "ntp": "NTP", "ldap": "LDAP",
    "rdp": "MS-RDP", "mysql": "MySQL", "mariadb": "MySQL", "postgres": "PostgreSQL",
    "postgresql": "PostgreSQL", "oracle": "Oracle", "mssql": "MSSQL", "redis": "Redis",
}


def tag_services(tags, prefix):
    out = []
    if not prefix:
        return out
    for t in tags:
        if t.lower().startswith(prefix.lower()) and len(t) > len(prefix):
            key = t[len(prefix):]
            out.append(SERVICE_ALIASES.get(key.lower(), key.upper()))
    return list(dict.fromkeys(out))


def select_ips(candidates, networks, exclude_ifaces, all_ips):
    """Filters the candidate IPs; the first one kept becomes the primary interface."""
    nets = [ipaddress.ip_network(n, strict=False) for n in networks]
    kept, seen = [], set()
    for iface, ip in candidates:
        if any(fnmatch.fnmatch(iface, pat) for pat in exclude_ifaces):
            continue
        try:
            addr = ipaddress.ip_address(ip)
        except ValueError:
            continue
        if addr.is_loopback or addr.is_link_local or addr.is_unspecified or ip in seen:
            continue
        if nets and not any(addr in n for n in nets):
            continue
        seen.add(ip)
        kept.append((iface, ip))
    return kept if all_ips else kept[:1]


# --------------------------------------------------------------------------- discovery
def cluster_info(api):
    """Cluster name (None for a standalone node) and list of nodes [{name, ip, online}]."""
    status = api.get("/cluster/status") or []
    name, nodes = None, []
    for item in status:
        if item.get("type") == "cluster":
            name = item.get("name")
        elif item.get("type") == "node":
            nodes.append({"name": item.get("name"), "ip": item.get("ip", ""), "online": bool(item.get("online"))})
    return name, nodes


def discover(api, cfg, state=None, inventory=False):
    """Evaluates every VM/CT of the cluster.

    Returns (cluster, hosts, records); each record describes a VM, the decision (imported or not)
    and its reason. inventory=True also queries running VMs that are not imported (agent, IP, OS)
    for the report; the import does not query them.
    """
    state = state if state is not None else {}
    networks = as_list(cfg.get("networks"))
    exclude = as_list(cfg.get("exclude_ifaces", "lo,docker*,veth*,br-*,cni*,flannel*,cali*,virbr*,tun*,tap*"))
    all_ips = as_bool(cfg.get("all_ips"), False)
    require_tag = (cfg.get("require_tag") or "").strip().lower()
    only_running = as_bool(cfg.get("only_running"), True)
    include_lxc = as_bool(cfg.get("include_lxc"), True)
    keep_without_ip = as_bool(cfg.get("keep_without_ip"), False)
    discover_os_on = as_bool(cfg.get("discover_os"), True)
    svc_prefix = cfg.get("service_tag_prefix", "svc-")

    cname, hosts = cluster_info(api)
    records = []
    for r in sorted(api.get("/cluster/resources", {"type": "vm"}) or [], key=lambda x: x.get("vmid", 0)):
        vtype, vmid, node = r.get("type"), r.get("vmid"), r.get("node")
        tags = [t for t in (r.get("tags") or "").replace(",", ";").split(";") if t]
        rec = {
            "vmid": vmid, "name": r.get("name") or f"vm{vmid}", "type": vtype, "node": node,
            "status": r.get("status", ""), "tags": tags, "pool": r.get("pool", ""),
            "maxcpu": r.get("maxcpu"), "maxmem": r.get("maxmem"),
            "agent": "n/a" if vtype == "lxc" else "", "os": "", "os_family": None, "hostname": "",
            "candidates": [], "ips": [], "ip_source": "", "services": tag_services(tags, svc_prefix),
            "fid": f"{vtype}-{vmid}", "imported": False, "reason": "",
        }
        records.append(rec)
        running = rec["status"] == "running"
        if r.get("template"):
            rec["reason"] = "template"
            continue
        if vtype == "lxc" and not include_lxc:
            rec["reason"] = "LXC container excluded (include_lxc)"
        elif require_tag and require_tag not in [t.lower() for t in tags]:
            rec["reason"] = f"no '{require_tag}' tag"
        elif only_running and not running:
            rec["reason"] = "stopped (only_running)"
        if rec["reason"] and not (inventory and running):
            continue  # the import does not query skipped VMs

        if running or not only_running:
            if vtype == "qemu":
                cand, src, rec["agent"] = qemu_ips(api, node, vmid)
            else:
                cand, src, _ = lxc_ips(api, node, vmid)
            rec["candidates"], rec["ip_source"] = cand, src
            if discover_os_on:
                rec["os"], rec["os_family"], rec["hostname"] = discover_os(api, vtype, node, vmid, rec["agent"])
            ips = select_ips(cand, networks, exclude, all_ips)
        else:
            cand, ips = [], []

        if rec["reason"]:
            rec["ips"] = ips
            continue  # skipped VM: queried for the report only

        fid = rec["fid"]
        if ips:
            state[fid] = [list(x) for x in ips]
        elif fid in state:
            # VM still there but IP temporarily unknown (agent not ready, reboot...):
            # keep the last known IP so the node is NOT deleted from OpenNMS
            ips = [tuple(x) for x in state[fid]]
            log.warning("%s %s (%s): no IP right now (source=%s, candidates=%s) -> keeping last known IP %s",
                        vtype, vmid, rec["name"], rec["ip_source"], cand, ips[0][1])
            rec["ip_source"] = "cache"
        else:
            rec["reason"] = ("IP outside the allowed networks (networks)" if cand and networks
                             else "no usable IP (agent: %s)" % (rec["agent"] or "n/a"))
            log.warning("%s %s (%s): %s (source=%s, candidates=%s)",
                        vtype, vmid, rec["name"], rec["reason"], rec["ip_source"], cand)
            if not keep_without_ip:
                continue
        rec["ips"] = ips
        rec["imported"] = True
    return cname, hosts, records


# --------------------------------------------------------------------------- requisition
def build_requisition(api, cfg, name, state=None, discovered=None):
    """Requisition XML (and node count). state: last known IPs, updated in place."""
    state = state if state is not None else {}
    include_hosts = as_bool(cfg.get("include_hosts"), False)
    tags_as_cat = as_bool(cfg.get("tags_as_categories"), True)
    os_cats = as_bool(cfg.get("os_categories"), True)
    require_tag = (cfg.get("require_tag") or "").strip().lower()
    svc_prefix = (cfg.get("service_tag_prefix", "svc-") or "").lower()
    static_cats = as_list(cfg.get("categories"))
    location = (cfg.get("location") or "").strip()
    label_suffix = cfg.get("label_suffix", "")

    cname, hosts, records = discovered or discover(api, cfg, state)
    nodes = []  # dicts ready to serialize

    # --- the Proxmox hypervisors themselves
    if include_hosts:
        for h in hosts:
            if h["ip"]:
                nodes.append({
                    "foreign_id": f"host-{h['name']}",
                    "label": h["name"] + label_suffix,
                    "ips": [("mgmt", h["ip"])],
                    "categories": static_cats + ["Proxmox-Host"],
                    "assets": {"description": "Proxmox VE hypervisor", "vendor": "Proxmox"},
                    "meta": {"pve-type": "host", "pve-online": "1" if h["online"] else "0", "pve-cluster": cname or ""},
                    "services": [],
                })

    # --- imported VMs and containers
    kept = [r for r in records if r["imported"]]
    for r in kept:
        tags = r["tags"]
        cats = list(static_cats) + ["Proxmox-VM" if r["type"] == "qemu" else "Proxmox-LXC"]
        if os_cats and r["os_family"]:
            cats.append(r["os_family"])
        if tags_as_cat:
            cats += [t for t in tags if t.lower() != require_tag and not (svc_prefix and t.lower().startswith(svc_prefix))]
        nodes.append({
            "foreign_id": r["fid"],
            "label": r["name"] + label_suffix,
            "ips": r["ips"],
            "categories": cats,
            "assets": {
                "description": f"Proxmox {r['type'].upper()} {r['vmid']} on {r['node']}",
                "cpu": str(r["maxcpu"] or ""),
                "ram": f"{int(r['maxmem']) // (1024 * 1024)} MB" if r["maxmem"] else "",
                "operatingSystem": r["os"],
                "comment": ";".join(tags),
                "vendor": "Proxmox",
            },
            "meta": {
                "pve-vmid": str(r["vmid"]), "pve-node": r["node"], "pve-type": r["type"],
                "pve-pool": r["pool"], "pve-tags": ";".join(tags), "pve-ip-source": r["ip_source"],
                "pve-hostname": r["hostname"], "pve-agent": r["agent"], "pve-cluster": cname or "",
            },
            "services": r["services"],
        })

    skipped = [r for r in records if not r["imported"]]
    log.info("[%s] VMs/CTs seen=%d imported=%d skipped(tag)=%d skipped(state)=%d no IP=%d | hosts=%d",
             name, len(records), len(kept),
             sum(1 for r in skipped if r["reason"].endswith("tag")),
             sum(1 for r in skipped if r["reason"].startswith("stopped")),
             sum(1 for r in skipped if "IP" in r["reason"]),
             len(nodes) - len(kept))

    # --- XML serialization (XSD order: interface[monitored-service], category, asset, meta-data)
    stamp = datetime.datetime.now().astimezone().isoformat(timespec="milliseconds")
    root = ET.Element("model-import", {"xmlns": NS, "foreign-source": name, "date-stamp": stamp})
    for n in nodes:
        attrs = {"foreign-id": n["foreign_id"], "node-label": n["label"]}
        if location:
            attrs["location"] = location
        el = ET.SubElement(root, "node", attrs)
        for i, (iface, ip) in enumerate(n["ips"]):
            ie = ET.SubElement(el, "interface", {"ip-addr": ip, "descr": iface,
                                                 "snmp-primary": "P" if i == 0 else "N", "status": "1"})
            if i == 0:
                for svc in n["services"]:
                    ET.SubElement(ie, "monitored-service", {"service-name": svc})
        for c in dict.fromkeys(n["categories"]):  # de-duplicated, order kept
            ET.SubElement(el, "category", {"name": c})
        for k, v in n["assets"].items():
            if v:
                ET.SubElement(el, "asset", {"name": k, "value": v[:255]})
        for k, v in n["meta"].items():
            if v:
                ET.SubElement(el, "meta-data", {"context": "requisition", "key": k, "value": v})
    raw = ET.tostring(root, encoding="unicode")
    return minidom.parseString(raw).toprettyxml(indent="  ", encoding="UTF-8").decode("utf-8"), len(nodes)


DEFAULT_DETECTORS = [
    ("ICMP", "org.opennms.netmgt.provision.detector.icmp.IcmpDetector", {}),
    ("SNMP", "org.opennms.netmgt.provision.detector.snmp.SnmpDetector", {}),
    ("SSH", "org.opennms.netmgt.provision.detector.ssh.SshDetector", {}),
    ("HTTP", "org.opennms.netmgt.provision.detector.simple.HttpDetector", {}),
    ("HTTPS", "org.opennms.netmgt.provision.detector.simple.HttpsDetector", {}),
    ("MS-RDP", "org.opennms.netmgt.provision.detector.simple.TcpDetector", {"port": "3389"}),
    ("Proxmox-API", "org.opennms.netmgt.provision.detector.simple.TcpDetector", {"port": "8006"}),
]


def build_foreign_source(name, template=None, scan_interval="1d"):
    """Foreign source: from an XML template ({name} is replaced) or the default detectors."""
    if template:
        with open(template, encoding="utf-8") as f:
            return f.read().replace("{name}", name)
    stamp = datetime.datetime.now().astimezone().isoformat(timespec="milliseconds")
    root = ET.Element("foreign-source", {"xmlns": FS_NS, "name": name, "date-stamp": stamp})
    ET.SubElement(root, "scan-interval").text = scan_interval
    dets = ET.SubElement(root, "detectors")
    for dname, cls, params in DEFAULT_DETECTORS:
        d = ET.SubElement(dets, "detector", {"name": dname, "class": cls})
        for k, v in params.items():
            ET.SubElement(d, "parameter", {"key": k, "value": v})
    pols = ET.SubElement(root, "policies")
    # Only the requisition IPs are kept (not docker0, veth... discovered through SNMP)
    pol = ET.SubElement(pols, "policy", {"name": "No-discovered-IPs",
                                         "class": "org.opennms.netmgt.provision.persist.policies.MatchingIpInterfacePolicy"})
    ET.SubElement(pol, "parameter", {"key": "action", "value": "DO_NOT_PERSIST"})
    ET.SubElement(pol, "parameter", {"key": "matchBehavior", "value": "NO_PARAMETERS"})
    raw = ET.tostring(root, encoding="unicode")
    return minidom.parseString(raw).toprettyxml(indent="  ", encoding="UTF-8").decode("utf-8")


def removal_blocked(previous, current, max_pct):
    """True when the node count drops by more than max_pct % compared to the last push."""
    if not previous or max_pct <= 0 or current >= previous:
        return False
    return (previous - current) * 100.0 / previous > max_pct


def save_state(path, state):
    tmp = path + ".tmp"
    with open(tmp, "w", encoding="utf-8") as f:
        json.dump(state, f, indent=1, sort_keys=True)
    os.replace(tmp, path)


# --------------------------------------------------------------------------- OpenNMS client
class OpenNMS:
    def __init__(self, url, user, password, verify=True, cafile=None, timeout=30):
        self.base = url.rstrip("/") + "/rest"
        token = base64.b64encode(f"{user}:{password}".encode()).decode()
        self.auth = {"Authorization": f"Basic {token}"}
        self.ctx = ssl_context(verify, cafile) if url.startswith("https") else None
        self.timeout = timeout

    def _call(self, method, path, body=None, ctype="application/xml"):
        headers = dict(self.auth)
        data = None
        if body is not None:
            data = body.encode("utf-8")
            headers["Content-Type"] = ctype
        req = urllib.request.Request(self.base + path, data=data, method=method, headers=headers)
        with urllib.request.urlopen(req, context=self.ctx, timeout=self.timeout) as r:
            return r.status

    def push_requisition(self, xml):
        return self._call("POST", "/requisitions", xml)

    def push_foreign_source(self, xml):
        return self._call("POST", "/foreignSources", xml)

    def import_requisition(self, name, rescan="dbonly"):
        q = urllib.parse.urlencode({"rescanExisting": rescan})
        return self._call("PUT", f"/requisitions/{urllib.parse.quote(name)}/import?{q}", "")


# --------------------------------------------------------------------------- main
# --------------------------------------------------------------------------- inventory report
INVENTORY_FIELDS = ["cluster", "vmid", "name", "type", "node", "status", "tags", "pool", "agent", "os",
                    "hostname", "ip", "ip_source", "all_ips", "services", "decision", "reason"]


def inventory_rows(section, cname, records):
    rows = []
    for r in records:
        rows.append({
            "cluster": cname or section, "vmid": r["vmid"], "name": r["name"], "type": r["type"],
            "node": r["node"], "status": r["status"], "tags": ";".join(r["tags"]), "pool": r["pool"],
            "agent": r["agent"] or "-", "os": r["os"], "hostname": r["hostname"],
            "ip": r["ips"][0][1] if r["ips"] else "", "ip_source": r["ip_source"],
            "all_ips": " ".join(f"{i}={ip}" for i, ip in r["candidates"]),
            "services": ";".join(r["services"]),
            "decision": "IMPORTED" if r["imported"] else "skipped", "reason": r["reason"],
        })
    return rows


def _clip(v, n):
    v = str(v)
    return v if len(v) <= n else v[: n - 1] + "~"


def render_inventory_table(section, cname, hosts, api_host, records, require_tag):
    out = io.StringIO()
    title = f"Cluster {cname}" if cname else "Standalone Proxmox node (no cluster)"
    out.write(f"\n=== [{section}] {title} - API queried through {api_host}\n")
    out.write("Nodes: " + ", ".join(f"{h['name']} ({h['ip'] or '?'}, {'online' if h['online'] else 'OFFLINE'})"
                                      for h in hosts) + "\n\n")
    cols = [("VMID", 6), ("NAME", 20), ("TYPE", 5), ("NODE", 10), ("STATE", 8), ("TAGS", 16), ("AGENT", 14),
            ("OS", 24), ("IP", 15), ("DECISION", 40)]
    out.write("  ".join(c.ljust(w) for c, w in cols).rstrip() + "\n")
    for r in records:
        dec = "IMPORTED" + (f" ({r['ip_source']})" if r["ip_source"] else "") if r["imported"] else "- " + r["reason"]
        vals = [r["vmid"], r["name"], r["type"], r["node"], r["status"], ";".join(r["tags"]), r["agent"] or "-",
                r["os"], r["ips"][0][1] if r["ips"] else "", dec]
        out.write("  ".join(_clip(v, w).ljust(w) for v, (_, w) in zip(vals, cols)).rstrip() + "\n")

    imported = [r for r in records if r["imported"]]
    out.write(f"\nTotal: {len(records)} VMs/CTs, {len(imported)} imported, {len(records) - len(imported)} skipped\n")
    # actionable hints
    untagged = [str(r["vmid"]) for r in records if r["status"] == "running" and r["reason"].endswith("tag")]
    if untagged and require_tag:
        out.write(f"- Running without the '{require_tag}' tag: {', '.join(untagged)}"
                  f"  -> scripts/pve-tag-vms.sh {' '.join(untagged)}\n")
    noagent = [str(r["vmid"]) for r in records if r["status"] == "running" and r["agent"] == "disabled"]
    if noagent:
        out.write(f"- Guest agent disabled: {', '.join(noagent)}  -> qm set <vmid> --agent enabled=1, "
                  "then Shutdown/Start from Proxmox\n")
    deadagent = [str(r["vmid"]) for r in records if r["status"] == "running" and r["agent"] == "not responding"]
    if deadagent:
        out.write(f"- Guest agent enabled but silent: {', '.join(deadagent)}  -> install/start qemu-guest-agent in the VM\n")
    offnet = [str(r["vmid"]) for r in records if "networks" in r["reason"]]
    if offnet:
        out.write(f"- IP outside the networks parameter: {', '.join(offnet)}\n")
    return out.getvalue()


def main():
    p = argparse.ArgumentParser(description="Import Proxmox VE into an OpenNMS requisition")
    p.add_argument("-c", "--config", default="/opt/opennms/etc/proxmox2opennms.ini")
    p.add_argument("--only", help="only process the [cluster:<name>] section")
    p.add_argument("--dry-run", action="store_true", help="print the XML without pushing or importing")
    p.add_argument("--no-import", action="store_true", help="push the requisition without triggering the import")
    p.add_argument("--force", action="store_true", help="ignore the max_removal_pct safeguard for this run")
    p.add_argument("--init-foreign-source", action="store_true",
                   help="create/update the foreign source of each requisition, then exit")
    p.add_argument("--inventory", action="store_true",
                   help="inventory report of every VM/CT of the cluster (nothing is pushed)")
    p.add_argument("--format", choices=["table", "csv", "json"], default="table", help="inventory report format")
    p.add_argument("-v", "--verbose", action="store_true")
    p.add_argument("--version", action="version", version="%(prog)s " + __version__)
    a = p.parse_args()

    logging.basicConfig(level=logging.DEBUG if a.verbose else logging.INFO,
                        format="%(asctime)s %(levelname)s %(message)s")

    if not os.path.exists(a.config):
        log.error("Configuration file not found: %s", a.config)
        return 2
    ini = configparser.ConfigParser(inline_comment_prefixes=(";", "#"), interpolation=None)
    ini.read(a.config, encoding="utf-8")

    onms = None
    ocfg = ini["opennms"] if ini.has_section("opennms") else {}
    mode = ocfg.get("mode", "rest").strip().lower() if ocfg else "file"
    if mode not in ("rest", "file"):
        log.error("[opennms] mode must be 'rest' or 'file'")
        return 2
    if not a.dry_run and not a.inventory and mode == "rest":
        o = ocfg
        onms = OpenNMS(o["url"], o["username"], o["password"],
                       verify=as_bool(o.get("verify_tls"), True), cafile=o.get("ca_file"))
        rescan = o.get("rescan_existing", "dbonly")

    rc = 0
    inventory = []  # (cluster, section, hosts, API node, records, required tag)
    for section in ini.sections():
        if not section.startswith("cluster:"):
            continue
        cname = section.split(":", 1)[1]
        if a.only and a.only != cname:
            continue
        c = ini[section]
        req_name = c.get("requisition", f"Proxmox-{cname}")
        if a.init_foreign_source:
            fs = build_foreign_source(req_name, c.get("foreign_source_template") or ocfg.get("foreign_source_template"))
            if a.dry_run or mode != "rest":
                print(fs)
            else:
                try:
                    onms.push_foreign_source(fs)
                    log.info("[%s] foreign source created/updated", req_name)
                except Exception as e:  # noqa: BLE001
                    log.error("[%s] foreign source: %s", req_name, e)
                    rc = 1
            continue
        try:
            state_file = c.get("state_file") or os.path.join(
                os.path.dirname(os.path.abspath(a.config)), f".proxmox2opennms-{req_name}.state.json")
            try:
                with open(state_file, encoding="utf-8") as f:
                    state = json.load(f)
            except (FileNotFoundError, ValueError):
                state = {}
            meta = state.setdefault("__meta__", {})
            # Endpoints: configured nodes, then nodes discovered during previous runs
            hosts = as_list(c["host"])
            if as_bool(c.get("discover_nodes"), True):
                hosts += [h for h in meta.get("api_nodes", []) if h not in hosts]
            api = ProxmoxAPI(hosts, c.get("port", "8006"), c["token_id"], c["token_secret"],
                             verify=as_bool(c.get("verify_tls"), True), cafile=c.get("ca_file"),
                             timeout=float(c.get("timeout", "15")))

            if a.inventory:
                cname, pve_hosts, records = discover(api, c, dict(state), inventory=True)
                inventory.append((cname, section.split(":", 1)[1], pve_hosts, getattr(api, "host", c["host"]), records,
                                  (c.get("require_tag") or "").strip().lower()))
                continue

            discovered = discover(api, c, state)
            xml, count = build_requisition(api, c, req_name, state, discovered=discovered)
            # Remember the cluster nodes to fail over automatically on the next run
            meta["api_nodes"] = [h["ip"] for h in discovered[1] if h["ip"]]
            used = getattr(api, "host", None)
            if used and used not in as_list(c["host"]):
                log.warning("[%s] configured node(s) %s unreachable: synced through %s",
                            req_name, c["host"], used)

            if a.dry_run:
                print(xml)
                continue
            if count == 0 and not as_bool(c.get("allow_empty"), False):
                # Safety: an empty requisition would delete every node on import
                log.error("[%s] 0 node: nothing written or pushed (allow_empty=true to force)", req_name)
                rc = 1
                continue

            max_pct = float(c.get("max_removal_pct", "50"))
            if removal_blocked(meta.get("last_count"), count, max_pct) and not a.force:
                log.error("[%s] %d nodes instead of %d on the last run (> %.0f %% drop): push blocked. "
                          "Check Proxmox, then run again with --force if this is intended.",
                          req_name, count, meta["last_count"], max_pct)
                rc = 1
                continue
            meta["last_count"] = count
            meta["last_run"] = datetime.datetime.now().astimezone().isoformat(timespec="seconds")

            out_dir = c.get("output_dir") or (ocfg.get("output_dir") if mode == "file" else None)
            if out_dir:
                os.makedirs(out_dir, exist_ok=True)
                path = os.path.join(out_dir, f"{req_name}.xml")
                tmp = path + ".tmp"
                with open(tmp, "w", encoding="utf-8") as f:
                    f.write(xml)
                os.replace(tmp, path)  # atomic write: Provisiond never reads a partial file
                log.info("[%s] requisition written: %s (%d nodes)", req_name, path, count)

            if mode == "file":
                save_state(state_file, state)
                continue  # Provisiond imports the file on its cron (provisiond-configuration.xml)
            onms.push_requisition(xml)
            save_state(state_file, state)  # state saved only once OpenNMS accepted the requisition
            log.info("[%s] requisition pushed (%d nodes)", req_name, count)
            if not a.no_import:
                onms.import_requisition(req_name, rescan)
                log.info("[%s] import triggered (rescanExisting=%s)", req_name, rescan)
        except urllib.error.HTTPError as e:
            log.error("[%s] HTTP %s on %s: %s", req_name, e.code, e.url, e.read()[:300])
            rc = 1
        except ProxmoxUnreachable as e:
            log.error("[%s] %s", req_name, e)
            rc = 1
        except Exception as e:  # noqa: BLE001
            log.error("[%s] failed: %s", req_name, e)
            rc = 1

    if a.inventory:
        if a.format == "json":
            print(json.dumps([{"section": sec, "cluster": cn, "api_host": ah, "nodes": hs,
                               "vms": inventory_rows(sec, cn, recs)}
                              for cn, sec, hs, ah, recs, _ in inventory], indent=2, ensure_ascii=False))
        elif a.format == "csv":
            w = csv.DictWriter(sys.stdout, fieldnames=INVENTORY_FIELDS, delimiter=";")
            w.writeheader()
            for cn, sec, _, _, recs, _ in inventory:
                w.writerows(inventory_rows(sec, cn, recs))
        else:
            for cn, sec, hs, ah, recs, tag in inventory:
                sys.stdout.write(render_inventory_table(sec, cn, hs, ah, recs, tag))
    return rc


if __name__ == "__main__":
    sys.exit(main())
