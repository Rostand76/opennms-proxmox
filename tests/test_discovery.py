"""v1.1 tests: node discovery (failover), inventory, OS and service discovery.
Run: python3 -m unittest discover -s tests -v
"""
import configparser
import copy
import csv
import io
import json
import os
import ssl
import sys
import tempfile
import unittest
import urllib.error
from contextlib import redirect_stdout
from unittest import mock
from xml.etree import ElementTree as ET

from test_proxmox2opennms import BASE_DATA, CLUSTER_CFG, NS, p2o


class FakePVE2:
    """Fake Proxmox client with try_get: path -> data, or path -> error message."""

    def __init__(self, data, errors=None):
        self.data = data
        self.errors = errors or {}
        self.calls = []

    def get(self, path, params=None, quiet=False):
        self.calls.append(path)
        if path in self.errors:
            if quiet:
                return None
            raise RuntimeError(self.errors[path])
        return copy.deepcopy(self.data.get(path))

    def try_get(self, path, params=None):
        self.calls.append(path)
        if path in self.errors:
            return None, self.errors[path]
        return copy.deepcopy(self.data.get(path)), None


def lab_data():
    d = copy.deepcopy(BASE_DATA)
    d["/cluster/status"] = [{"type": "cluster", "name": "C1"},
                            {"type": "node", "name": "pve1", "ip": "10.0.0.11", "online": 1},
                            {"type": "node", "name": "pve2", "ip": "10.0.0.12", "online": 0}]
    d["/nodes/pve1/qemu/101/agent/get-osinfo"] = {"result": {
        "id": "ubuntu", "name": "Ubuntu", "pretty-name": "Ubuntu 22.04.4 LTS", "kernel-release": "5.15.0"}}
    d["/nodes/pve1/qemu/101/agent/get-host-name"] = {"result": {"host-name": "srv-db.lab"}}
    d["/nodes/pve1/qemu/102/config"] = {"ipconfig0": "ip=10.0.2.7/24,gw=10.0.2.1", "ostype": "win11"}
    d["/nodes/pve1/lxc/200/config"] = {"ostype": "debian", "hostname": "ct-dns"}
    d["/nodes/pve1/qemu/103/agent/network-get-interfaces"] = {"result": [
        {"name": "eth0", "ip-addresses": [{"ip-address": "10.0.3.33", "ip-address-type": "ipv4"}]}]}
    d["/cluster/resources"][0]["tags"] = "opennms;prod;svc-http;svc-postgres"
    return d


ERRORS = {"/nodes/pve1/qemu/102/agent/network-get-interfaces": "HTTP 500 No QEMU guest agent configured"}


class TestFailover(unittest.TestCase):
    """ProxmoxAPI: fail over on network errors, never on an HTTP answer."""

    def setUp(self):
        self.api = p2o.ProxmoxAPI(["pve1", "pve2"], 8006, "t@pve!x", "s", verify=False)

    @staticmethod
    def fake_urlopen(behaviour):
        def _open(req, context=None, timeout=None):
            host = req.full_url.split("//")[1].split(":")[0]
            b = behaviour[host]
            if isinstance(b, BaseException):
                raise b
            return io.BytesIO(json.dumps({"data": b}).encode())
        return _open

    def test_failover_on_unreachable_node(self):
        beh = {"pve1": urllib.error.URLError(ConnectionRefusedError()), "pve2": {"version": "8.4"}}
        with mock.patch("urllib.request.urlopen", self.fake_urlopen(beh)), self.assertLogs(p2o.log, "WARNING") as lg:
            self.assertEqual(self.api.get("/version"), {"version": "8.4"})
        self.assertEqual(self.api.host, "pve2")
        self.assertIn("failing over to pve2", lg.output[0])

    def test_read_timeout_also_fails_over(self):
        beh = {"pve1": TimeoutError("read timeout"), "pve2": []}
        with mock.patch("urllib.request.urlopen", self.fake_urlopen(beh)), self.assertLogs(p2o.log, "WARNING"):
            self.assertEqual(self.api.get("/cluster/status"), [])

    def test_no_failover_on_http_answer(self):
        err = urllib.error.HTTPError("u", 401, "authentication failure", {}, io.BytesIO(b"{}"))
        beh = {"pve1": err, "pve2": {"version": "8.4"}}
        with mock.patch("urllib.request.urlopen", self.fake_urlopen(beh)):
            with self.assertRaises(urllib.error.HTTPError):
                self.api.get("/version")
        self.assertEqual(self.api.host, "pve1")

    def test_no_failover_on_rejected_certificate(self):
        e = urllib.error.URLError(ssl.SSLCertVerificationError("self-signed"))
        with mock.patch("urllib.request.urlopen", self.fake_urlopen({"pve1": e, "pve2": {}})):
            with self.assertRaises(urllib.error.URLError):
                self.api.get("/version")

    def test_all_unreachable(self):
        down = urllib.error.URLError(OSError("no route"))
        with mock.patch("urllib.request.urlopen", self.fake_urlopen({"pve1": down, "pve2": down})):
            with self.assertRaises(p2o.ProxmoxUnreachable) as cm:
                self.api.get("/version")
        self.assertIn("pve1, pve2", str(cm.exception))

    def test_try_get_returns_proxmox_message(self):
        body = io.BytesIO(json.dumps({"data": None, "message": "No QEMU guest agent configured\n"}).encode())
        err = urllib.error.HTTPError("u", 500, "err", {}, body)
        with mock.patch("urllib.request.urlopen", self.fake_urlopen({"pve1": err, "pve2": {}})):
            data, msg = self.api.try_get("/nodes/pve1/qemu/1/agent/network-get-interfaces")
        self.assertIsNone(data)
        self.assertEqual(p2o.agent_state(msg), "disabled")


class TestDiscovery(unittest.TestCase):

    def test_agent_states(self):
        self.assertEqual(p2o.agent_state(None), "ok")
        self.assertEqual(p2o.agent_state("HTTP 500 No QEMU guest agent configured"), "disabled")
        self.assertEqual(p2o.agent_state("HTTP 500 QEMU guest agent is not running"), "not responding")
        self.assertEqual(p2o.agent_state("HTTP 500 VM 107 qmp command 'guest-ping' failed - got timeout"), "not responding")
        self.assertEqual(p2o.agent_state("HTTP 403 Permission check failed"), "insufficient rights")

    def test_os_linux_windows_lxc(self):
        api = FakePVE2(lab_data(), ERRORS)
        self.assertEqual(p2o.discover_os(api, "qemu", "pve1", 101, "ok"), ("Ubuntu 22.04.4 LTS", "Linux", "srv-db.lab"))
        self.assertEqual(p2o.discover_os(api, "qemu", "pve1", 102, "disabled"), ("Windows (win11)", "Windows", ""))
        self.assertEqual(p2o.discover_os(api, "lxc", "pve1", 200, "n/a"), ("Debian", "Linux", "ct-dns"))

    def test_services_from_tags(self):
        self.assertEqual(p2o.tag_services(["opennms", "svc-http", "svc-postgres", "svc-MonAppli", "svc-"], "svc-"),
                         ["HTTP", "PostgreSQL", "MONAPPLI"])
        self.assertEqual(p2o.tag_services(["svc-http"], ""), [])

    def test_requisition_os_services_categories(self):
        xml, n = p2o.build_requisition(FakePVE2(lab_data(), ERRORS), dict(CLUSTER_CFG), "T", {})
        root = ET.fromstring(xml.encode())
        db = root.find("m:node[@foreign-id='qemu-101']", NS)
        svcs = [s.get("service-name") for s in db.findall("m:interface/m:monitored-service", NS)]
        self.assertEqual(svcs, ["HTTP", "PostgreSQL"])
        cats = [c.get("name") for c in db.findall("m:category", NS)]
        self.assertIn("Linux", cats)
        self.assertIn("prod", cats)
        self.assertNotIn("svc-http", cats)
        assets = {a.get("name"): a.get("value") for a in db.findall("m:asset", NS)}
        self.assertEqual(assets["operatingSystem"], "Ubuntu 22.04.4 LTS")
        meta = {m.get("key"): m.get("value") for m in db.findall("m:meta-data", NS)}
        self.assertEqual(meta["pve-hostname"], "srv-db.lab")
        self.assertEqual(meta["pve-cluster"], "C1")
        win = root.find("m:node[@foreign-id='qemu-102']", NS)
        self.assertIn("Windows", [c.get("name") for c in win.findall("m:category", NS)])

    def test_import_does_not_query_skipped_vms(self):
        api = FakePVE2(lab_data(), ERRORS)
        p2o.discover(api, dict(CLUSTER_CFG), {})
        self.assertFalse(any("/qemu/103/" in c for c in api.calls))  # VM 103 has no tag
        self.assertFalse(any("/qemu/104/" in c for c in api.calls))  # VM 104 is stopped

    def test_inventory_queries_running_untagged_vms(self):
        api = FakePVE2(lab_data(), ERRORS)
        cname, hosts, recs = p2o.discover(api, dict(CLUSTER_CFG), {}, inventory=True)
        self.assertEqual(cname, "C1")
        self.assertEqual([h["online"] for h in hosts], [True, False])
        by = {r["vmid"]: r for r in recs}
        self.assertFalse(by[103]["imported"])
        self.assertEqual(by[103]["reason"], "no 'opennms' tag")
        self.assertEqual(by[103]["ips"], [("eth0", "10.0.3.33")])     # queried for the report
        self.assertEqual(by[104]["reason"], "stopped (only_running)")
        self.assertEqual(by[9000]["reason"], "template")
        self.assertEqual(by[102]["agent"], "disabled")
        self.assertTrue(by[102]["imported"])                           # IP from cloud-init
        self.assertEqual(by[102]["ip_source"], "cloud-init")
        table = p2o.render_inventory_table("DLA", cname, hosts, "10.0.0.11", recs, "opennms")
        self.assertIn("pve2 (10.0.0.12, OFFLINE)", table)
        self.assertIn("scripts/pve-tag-vms.sh 103", table)
        self.assertIn("Guest agent disabled: 102", table)

    def test_ip_outside_networks_is_explained(self):
        cfg = dict(CLUSTER_CFG, networks="192.168.0.0/16")
        _, _, recs = p2o.discover(FakePVE2(lab_data(), ERRORS), cfg, {})
        self.assertEqual({r["vmid"]: r["reason"] for r in recs}[101], "IP outside the allowed networks (networks)")


class TestMainInventoryAndNodes(unittest.TestCase):

    def setUp(self):
        self.tmp = tempfile.mkdtemp()
        self.ini = os.path.join(self.tmp, "p.ini")
        cp = configparser.ConfigParser()
        cp["opennms"] = {"mode": "file", "output_dir": self.tmp}
        cp["cluster:DLA"] = dict(CLUSTER_CFG, requisition="Proxmox-T", host="pve-api.lab", token_id="a@pve!b",
                                 token_secret="s")
        with open(self.ini, "w") as f:
            cp.write(f)
        self.hosts_seen = []
        data = lab_data()

        def factory(hosts, *a, **k):
            self.hosts_seen.append(list(hosts))
            return FakePVE2(data, ERRORS)
        self._orig = p2o.ProxmoxAPI
        p2o.ProxmoxAPI = factory

    def tearDown(self):
        p2o.ProxmoxAPI = self._orig

    def run_main(self, *args):
        old = sys.argv
        sys.argv = ["proxmox2opennms.py", "-c", self.ini] + list(args)
        out = io.StringIO()
        try:
            with redirect_stdout(out):
                rc = p2o.main()
        finally:
            sys.argv = old
        return rc, out.getvalue()

    def test_discovered_nodes_remembered_then_used(self):
        rc, _ = self.run_main()
        self.assertEqual(rc, 0)
        state = json.load(open(os.path.join(self.tmp, ".proxmox2opennms-Proxmox-T.state.json")))
        self.assertEqual(state["__meta__"]["api_nodes"], ["10.0.0.11", "10.0.0.12"])
        self.run_main()
        self.assertEqual(self.hosts_seen[-1], ["pve-api.lab", "10.0.0.11", "10.0.0.12"])

    def test_inventory_csv_json_writes_nothing(self):
        rc, out = self.run_main("--inventory", "--format", "csv")
        self.assertEqual(rc, 0)
        rows = list(csv.DictReader(io.StringIO(out), delimiter=";"))
        self.assertEqual(len(rows), len(lab_data()["/cluster/resources"]))
        self.assertEqual({r["vmid"]: r["decision"] for r in rows}["101"], "IMPORTED")
        self.assertEqual({r["vmid"]: r["services"] for r in rows}["101"], "HTTP;PostgreSQL")
        self.assertFalse(os.path.exists(os.path.join(self.tmp, "Proxmox-T.xml")))       # nothing written
        self.assertFalse(os.path.exists(os.path.join(self.tmp, ".proxmox2opennms-Proxmox-T.state.json")))
        rc, out = self.run_main("--inventory", "--format", "json")
        doc = json.loads(out)
        self.assertEqual(doc[0]["cluster"], "C1")
        self.assertEqual(len(doc[0]["nodes"]), 2)


if __name__ == "__main__":
    unittest.main()
