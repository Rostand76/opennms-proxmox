"""Tests unitaires et d'integration (API Proxmox simulee + faux serveur REST OpenNMS).
Lancer : python3 -m unittest discover -s tests -v
"""
import configparser
import copy
import http.server
import importlib.util
import json
import os
import sys
import tempfile
import threading
import unittest
from xml.etree import ElementTree as ET

HERE = os.path.dirname(os.path.abspath(__file__))
spec = importlib.util.spec_from_file_location("p2o", os.path.join(HERE, "..", "bin", "proxmox2opennms.py"))
p2o = importlib.util.module_from_spec(spec)
spec.loader.exec_module(p2o)
NS = {"m": p2o.NS}

BASE_DATA = {
    "/cluster/status": [{"type": "cluster", "name": "c"},
                        {"type": "node", "name": "pve1", "ip": "10.0.0.11", "online": 1}],
    "/cluster/resources": [
        {"type": "qemu", "vmid": 101, "node": "pve1", "name": "srv-db", "status": "running",
         "tags": "opennms;prod", "maxcpu": 4, "maxmem": 8589934592},
        {"type": "qemu", "vmid": 102, "node": "pve1", "name": "srv-app", "status": "running", "tags": "opennms"},
        {"type": "lxc", "vmid": 200, "node": "pve1", "name": "ct-dns", "status": "running", "tags": "opennms;infra"},
        {"type": "qemu", "vmid": 103, "node": "pve1", "name": "no-tag", "status": "running", "tags": ""},
        {"type": "qemu", "vmid": 104, "node": "pve1", "name": "stopped", "status": "stopped", "tags": "opennms"},
        {"type": "qemu", "vmid": 9000, "node": "pve1", "name": "tpl", "status": "stopped", "template": 1,
         "tags": "opennms"},
    ],
    "/nodes/pve1/qemu/101/agent/network-get-interfaces": {"result": [
        {"name": "lo", "ip-addresses": [{"ip-address": "127.0.0.1", "ip-address-type": "ipv4"}]},
        {"name": "docker0", "ip-addresses": [{"ip-address": "172.17.0.1", "ip-address-type": "ipv4"}]},
        {"name": "ens18", "ip-addresses": [{"ip-address": "10.0.1.5", "ip-address-type": "ipv4"},
                                           {"ip-address": "fe80::1", "ip-address-type": "ipv6"}]}]},
    "/nodes/pve1/qemu/102/config": {"ipconfig0": "ip=10.0.2.7/24,gw=10.0.2.1"},
    "/nodes/pve1/lxc/200/interfaces": [{"name": "lo", "inet": "127.0.0.1/8"}, {"name": "eth0", "inet": "10.0.3.9/24"}],
}


class FakePVE:
    def __init__(self, data):
        self.data = data

    def get(self, path, params=None, quiet=False):
        return copy.deepcopy(self.data.get(path))


CLUSTER_CFG = {
    "require_tag": "opennms", "only_running": "true", "include_hosts": "true", "include_lxc": "true",
    "networks": "10.0.0.0/8", "categories": "Proxmox", "tags_as_categories": "true", "location": "SITE-A",
}


def foreign_ids(xml):
    return [n.get("foreign-id") for n in ET.fromstring(xml.encode()).findall("m:node", NS)]


class TestBuild(unittest.TestCase):
    def setUp(self):
        self.data = copy.deepcopy(BASE_DATA)

    def build(self, state=None, **over):
        cfg = dict(CLUSTER_CFG, **over)
        return p2o.build_requisition(FakePVE(self.data), cfg, "Proxmox-T", state)

    def test_filtrage_tag_etat_template(self):
        xml, n = self.build()
        self.assertEqual(foreign_ids(xml), ["host-pve1", "qemu-101", "qemu-102", "lxc-200"])
        self.assertEqual(n, 4)

    def test_sources_ip(self):
        xml, _ = self.build()
        root = ET.fromstring(xml.encode())
        ip = lambda fid: root.find(f"m:node[@foreign-id='{fid}']/m:interface", NS).get("ip-addr")
        self.assertEqual(ip("qemu-101"), "10.0.1.5")   # guest agent, lo/docker0 ignores
        self.assertEqual(ip("qemu-102"), "10.0.2.7")   # repli cloud-init
        self.assertEqual(ip("lxc-200"), "10.0.3.9")    # interfaces LXC

    def test_location_categories_metadata(self):
        xml, _ = self.build()
        node = ET.fromstring(xml.encode()).find("m:node[@foreign-id='qemu-101']", NS)
        self.assertEqual(node.get("location"), "SITE-A")
        self.assertEqual([c.get("name") for c in node.findall("m:category", NS)], ["Proxmox", "Proxmox-VM", "prod"])
        meta = {m.get("key"): m.get("value") for m in node.findall("m:meta-data", NS)}
        self.assertEqual(meta["pve-vmid"], "101")

    def test_sans_tag_requis(self):
        self.data["/nodes/pve1/qemu/103/config"] = {"ipconfig0": "ip=192.168.5.3/24"}
        xml, _ = self.build(require_tag="", networks="")
        self.assertIn("qemu-103", foreign_ids(xml))

    def test_networks_filtre(self):
        xml, _ = self.build(networks="192.168.0.0/16", include_hosts="false")
        self.assertEqual(foreign_ids(xml), [])

    def test_ip_perdue_conserve_derniere_connue(self):
        state = {}
        self.build(state)
        self.data["/nodes/pve1/qemu/101/agent/network-get-interfaces"] = {"result": [
            {"name": "lo", "ip-addresses": [{"ip-address": "127.0.0.1", "ip-address-type": "ipv4"}]}]}
        with self.assertLogs(p2o.log, "WARNING"):
            xml, n = self.build(state)
        self.assertEqual(n, 4)
        self.assertIn('ip-addr="10.0.1.5"', xml)
        self.assertIn('value="cache"', xml)

    def test_select_ips(self):
        cand = [("lo", "127.0.0.1"), ("veth1", "10.9.9.9"), ("eth0", "169.254.1.1"), ("eth1", "10.1.1.1"),
                ("eth2", "10.1.1.2")]
        self.assertEqual(p2o.select_ips(cand, [], ["lo", "veth*"], False), [("eth1", "10.1.1.1")])
        self.assertEqual(len(p2o.select_ips(cand, [], ["lo", "veth*"], True)), 2)


class TestGardeFous(unittest.TestCase):
    def test_removal_blocked(self):
        self.assertTrue(p2o.removal_blocked(10, 4, 50))
        self.assertFalse(p2o.removal_blocked(10, 6, 50))
        self.assertFalse(p2o.removal_blocked(None, 1, 50))
        self.assertFalse(p2o.removal_blocked(10, 1, 0))
        self.assertFalse(p2o.removal_blocked(2, 5, 50))

    def test_foreign_source_valide(self):
        root = ET.fromstring(p2o.build_foreign_source("Proxmox-T").encode())
        self.assertEqual(root.get("name"), "Proxmox-T")
        dets = [d.get("name") for d in root.iter("{%s}detector" % p2o.FS_NS)]
        self.assertIn("ICMP", dets)


class FakeOpenNMS(http.server.BaseHTTPRequestHandler):
    calls = []

    def log_message(self, *a):
        pass

    def _handle(self):
        n = int(self.headers.get("Content-Length") or 0)
        body = self.rfile.read(n).decode() if n else ""
        FakeOpenNMS.calls.append((self.command, self.path, body, self.headers.get("Authorization")))
        self.send_response(202)
        self.end_headers()

    do_POST = do_PUT = _handle


class TestIntegrationRest(unittest.TestCase):
    def setUp(self):
        FakeOpenNMS.calls = []
        self.srv = http.server.HTTPServer(("127.0.0.1", 0), FakeOpenNMS)
        threading.Thread(target=self.srv.serve_forever, daemon=True).start()
        self.tmp = tempfile.mkdtemp()
        self.ini = os.path.join(self.tmp, "p.ini")
        cp = configparser.ConfigParser()
        cp["opennms"] = {"mode": "rest", "url": f"http://127.0.0.1:{self.srv.server_port}/opennms",
                         "username": "u", "password": "p", "rescan_existing": "dbonly"}
        cp["cluster:T"] = dict(CLUSTER_CFG, requisition="Proxmox-T", host="x", token_id="a@pve!b", token_secret="s")
        with open(self.ini, "w") as f:
            cp.write(f)
        self.data = copy.deepcopy(BASE_DATA)
        self._orig = p2o.ProxmoxAPI
        p2o.ProxmoxAPI = lambda *a, **k: FakePVE(self.data)

    def tearDown(self):
        p2o.ProxmoxAPI = self._orig
        self.srv.shutdown()
        self.srv.server_close()

    def run_main(self, *args):
        old = sys.argv
        sys.argv = ["proxmox2opennms.py", "-c", self.ini] + list(args)
        try:
            return p2o.main()
        finally:
            sys.argv = old

    def test_push_puis_import(self):
        self.assertEqual(self.run_main(), 0)
        (m1, p1, b1, auth), (m2, p2, _, _) = FakeOpenNMS.calls
        self.assertEqual((m1, p1), ("POST", "/opennms/rest/requisitions"))
        self.assertEqual(len(foreign_ids(b1)), 4)
        self.assertTrue(auth.startswith("Basic "))
        self.assertEqual((m2, p2), ("PUT", "/opennms/rest/requisitions/Proxmox-T/import?rescanExisting=dbonly"))

    def test_garde_fou_chute_brutale(self):
        self.assertEqual(self.run_main(), 0)
        FakeOpenNMS.calls = []
        for r in self.data["/cluster/resources"]:
            r["tags"] = ""          # tags retires par erreur -> 1 seul noeud (hyperviseur)
        with self.assertLogs(p2o.log, "ERROR"):
            self.assertEqual(self.run_main(), 1)
        self.assertEqual(FakeOpenNMS.calls, [])
        self.assertEqual(self.run_main("--force"), 0)

    def test_requisition_vide_jamais_poussee(self):
        self.data["/cluster/resources"] = []
        self.data["/cluster/status"] = []
        with self.assertLogs(p2o.log, "ERROR"):
            self.assertEqual(self.run_main(), 1)
        self.assertEqual(FakeOpenNMS.calls, [])

    def test_init_foreign_source(self):
        self.assertEqual(self.run_main("--init-foreign-source"), 0)
        self.assertEqual(FakeOpenNMS.calls[0][:2], ("POST", "/opennms/rest/foreignSources"))


if __name__ == "__main__":
    unittest.main()
