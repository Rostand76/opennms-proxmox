package cm.third.opennms.proxmox;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.net.InetAddress;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.junit.Test;
import org.opennms.integration.api.v1.config.requisition.Requisition;
import org.opennms.integration.api.v1.config.requisition.RequisitionNode;
import org.opennms.integration.api.v1.config.requisition.immutables.ImmutableRequisition;
import org.opennms.integration.api.v1.config.requisition.immutables.ImmutableRequisitionInterface;
import org.opennms.integration.api.v1.config.requisition.immutables.ImmutableRequisitionNode;

/** v0.2: agent state, OS, services declared with tags, node discovery, inventory report. */
public class DiscoveryTest {

    /** Two-node cluster: Ubuntu VM with agent, Windows VM without agent, Debian CT, untagged VM. */
    static FakeProxmoxApi cluster() {
        return new FakeProxmoxApi()
            .on("/cluster/status", "[{\"type\":\"cluster\",\"name\":\"C1\",\"quorate\":1,\"nodes\":2},"
                + "{\"type\":\"node\",\"name\":\"pve1\",\"ip\":\"10.0.0.11\",\"online\":1},"
                + "{\"type\":\"node\",\"name\":\"pve2\",\"ip\":\"10.0.0.12\",\"online\":0}]")
            .on("/cluster/resources?type=vm", "["
                + "{\"type\":\"qemu\",\"vmid\":101,\"node\":\"pve1\",\"name\":\"srv-db\",\"status\":\"running\",\"tags\":\"opennms;prod;svc-postgres;svc-ssh\"},"
                + "{\"type\":\"qemu\",\"vmid\":102,\"node\":\"pve1\",\"name\":\"srv-app\",\"status\":\"running\",\"tags\":\"opennms;svc-rdp;svc-custom\"},"
                + "{\"type\":\"qemu\",\"vmid\":103,\"node\":\"pve1\",\"name\":\"no-tag\",\"status\":\"running\"},"
                + "{\"type\":\"qemu\",\"vmid\":104,\"node\":\"pve1\",\"name\":\"stopped\",\"status\":\"stopped\",\"tags\":\"opennms\"},"
                + "{\"type\":\"lxc\",\"vmid\":200,\"node\":\"pve1\",\"name\":\"ct-dns\",\"status\":\"running\",\"tags\":\"opennms\"}]")
            // 101: agent ok
            .on("/nodes/pve1/qemu/101/agent/network-get-interfaces", "{\"result\":[{\"name\":\"ens18\",\"ip-addresses\":"
                + "[{\"ip-address\":\"10.0.1.5\",\"ip-address-type\":\"ipv4\"}]}]}")
            .on("/nodes/pve1/qemu/101/agent/get-osinfo", "{\"result\":{\"id\":\"ubuntu\",\"pretty-name\":\"Ubuntu 22.04.4 LTS\","
                + "\"kernel-release\":\"5.15.0\"}}")
            .on("/nodes/pve1/qemu/101/agent/get-host-name", "{\"result\":{\"host-name\":\"db01\"}}")
            // 102: agent disabled, cloud-init IP, Windows ostype
            .failWith("/nodes/pve1/qemu/102/agent/network-get-interfaces", 500, "No QEMU guest agent configured")
            .on("/nodes/pve1/qemu/102/config", "{\"ostype\":\"win11\",\"ipconfig0\":\"ip=10.0.2.7/24\"}")
            // 103: untagged, agent ok (queried only by the inventory report)
            .on("/nodes/pve1/qemu/103/agent/network-get-interfaces", "{\"result\":[{\"name\":\"eth0\",\"ip-addresses\":"
                + "[{\"ip-address\":\"10.0.3.33\",\"ip-address-type\":\"ipv4\"}]}]}")
            // 200: container
            .on("/nodes/pve1/lxc/200/interfaces", "[{\"name\":\"eth0\",\"inet\":\"10.0.1.53/24\"}]")
            .on("/nodes/pve1/lxc/200/config", "{\"ostype\":\"debian\",\"hostname\":\"dns1\"}");
    }

    static Map<String, String> params(String... kv) {
        Map<String, String> m = new HashMap<>();
        m.put("foreign-source", "Proxmox-C1");
        m.put("host", "10.0.0.11");
        for (int i = 0; i < kv.length; i += 2) {
            m.put(kv[i], kv[i + 1]);
        }
        return m;
    }

    static RequisitionNode node(Requisition r, String fid) {
        return r.getNodes().stream().filter(n -> n.getForeignId().equals(fid)).findFirst().orElse(null);
    }

    static String meta(RequisitionNode n, String key) {
        return n.getMetaData().stream().filter(m -> m.getKey().equals(key)).map(m -> m.getValue()).findFirst().orElse(null);
    }

    static String asset(RequisitionNode n, String key) {
        return n.getAssets().stream().filter(a -> a.getName().equals(key)).map(a -> a.getValue()).findFirst().orElse(null);
    }

    static List<String> services(RequisitionNode n) {
        return n.getInterfaces().get(0).getMonitoredServices().stream().map(s -> s.getName()).collect(Collectors.toList());
    }

    @Test
    public void osFromAgentThenFromProxmoxConfig() throws Exception {
        Requisition r = new ProxmoxInventory(cluster(), params(), null).build();
        RequisitionNode db = node(r, "qemu-101");
        assertEquals("Ubuntu 22.04.4 LTS", asset(db, "operatingSystem"));
        assertEquals("db01", meta(db, "pve-hostname"));
        assertEquals("ok", meta(db, "pve-agent"));
        assertTrue(db.getCategories().contains("Linux"));

        RequisitionNode app = node(r, "qemu-102");
        assertEquals("Windows (win11)", asset(app, "operatingSystem"));
        assertEquals("disabled", meta(app, "pve-agent"));
        assertEquals("cloud-init", meta(app, "pve-ip-source"));
        assertTrue(app.getCategories().contains("Windows"));

        RequisitionNode ct = node(r, "lxc-200");
        assertEquals("Debian", asset(ct, "operatingSystem"));
        assertEquals("dns1", meta(ct, "pve-hostname"));
        assertEquals("n/a", meta(ct, "pve-agent"));
        assertTrue(ct.getCategories().contains("Linux"));

        assertEquals("Proxmox VE", asset(node(r, "host-pve1"), "operatingSystem"));
    }

    @Test
    public void osDiscoveryCanBeTurnedOff() throws Exception {
        Requisition r = new ProxmoxInventory(cluster(), params("discover-os", "false"), null).build();
        assertNull(asset(node(r, "qemu-101"), "operatingSystem"));
        assertFalse(node(r, "qemu-101").getCategories().contains("Linux"));
        Requisition r2 = new ProxmoxInventory(cluster(), params("os-categories", "false"), null).build();
        assertEquals("Ubuntu 22.04.4 LTS", asset(node(r2, "qemu-101"), "operatingSystem"));
        assertFalse(node(r2, "qemu-101").getCategories().contains("Linux"));
    }

    @Test
    public void servicesDeclaredWithTags() throws Exception {
        Requisition r = new ProxmoxInventory(cluster(), params(), null).build();
        RequisitionNode db = node(r, "qemu-101");
        assertEquals(List.of("PostgreSQL", "SSH"), services(db));
        assertTrue(db.getCategories().contains("prod"));
        assertFalse(db.getCategories().contains("svc-postgres"));      // svc- tags are not categories
        assertEquals(List.of("MS-RDP", "CUSTOM"), services(node(r, "qemu-102")));
        Requisition off = new ProxmoxInventory(cluster(), params("service-tag-prefix", ""), null).build();
        assertTrue(services(node(off, "qemu-101")).isEmpty());
    }

    @Test
    public void agentStates() {
        assertEquals("ok", ProxmoxInventory.agentState(null));
        assertEquals("disabled", ProxmoxInventory.agentState(new ProxmoxException(500, "HTTP 500: No QEMU guest agent configured")));
        assertEquals("not responding", ProxmoxInventory.agentState(new ProxmoxException(500, "HTTP 500: QEMU guest agent is not running")));
        assertEquals("insufficient rights", ProxmoxInventory.agentState(new ProxmoxException(403, "HTTP 403: Permission check failed")));
        assertEquals("error", ProxmoxInventory.agentState(new ProxmoxException(500, "HTTP 500: boom")));
    }

    @Test
    public void everyNodeIsAnEntryPointForTheMonitors() throws Exception {
        Requisition r = new ProxmoxInventory(cluster(), params(), null).build();
        assertEquals("10.0.0.11,10.0.0.12", meta(node(r, "cluster-C1"), "pve-api-hosts"));
        assertEquals("10.0.0.11,10.0.0.12", meta(node(r, "host-pve2"), "pve-api-hosts"));
        // "host" may now list several nodes: the cluster node uses the first one
        Requisition r2 = new ProxmoxInventory(cluster(), params("host", "10.0.0.12, 10.0.0.11"), null).build();
        assertEquals("10.0.0.12", node(r2, "cluster-C1").getInterfaces().get(0).getIpAddress().getHostAddress());
    }

    @Test
    public void providerPassesDiscoveredHypervisorsAsFallbackHosts() throws Exception {
        Requisition deployed = ImmutableRequisition.newBuilder().setForeignSource("Proxmox-C1")
            .addNode(ImmutableRequisitionNode.newBuilder().setForeignId("host-pve1").setNodeLabel("pve1")
                .addInterface(ImmutableRequisitionInterface.newBuilder().setIpAddress(InetAddress.getByName("10.0.0.11")).build()).build())
            .addNode(ImmutableRequisitionNode.newBuilder().setForeignId("host-pve2").setNodeLabel("pve2")
                .addInterface(ImmutableRequisitionInterface.newBuilder().setIpAddress(InetAddress.getByName("10.0.0.12")).build()).build())
            .build();
        ProxmoxRequisitionProvider p = new ProxmoxRequisitionProvider(null, fs -> deployed, s -> cluster());
        Map<String, String> url = params("token-id", "t", "token-secret", "s");
        ProxmoxRequisitionRequest req = (ProxmoxRequisitionRequest) p.getRequest(url);
        assertEquals("10.0.0.11,10.0.0.12", req.getParameters().get("fallback-hosts"));
        assertEquals(List.of("10.0.0.11", "10.0.0.12"), ProxmoxSettings.from(req.getParameters(), null).getHosts());
    }

    @Test
    public void importDoesNotQuerySkippedVmsButTheInventoryDoes() throws Exception {
        FakeProxmoxApi api = cluster();
        ProxmoxInventory imp = new ProxmoxInventory(api, params(), null);
        imp.build();
        assertFalse(api.calls.stream().anyMatch(c -> c.contains("/103/")));
        ProxmoxInventory.Record untagged = imp.records.stream().filter(x -> x.vmid == 103).findFirst().get();
        assertEquals("no 'opennms' tag", untagged.reason);
        assertFalse(untagged.imported);

        FakeProxmoxApi api2 = cluster();
        ProxmoxInventory inv = new ProxmoxInventory(api2, params(), null, true);
        Requisition r = inv.build();
        assertNull(node(r, "qemu-103"));                                  // still not imported
        ProxmoxInventory.Record u = inv.records.stream().filter(x -> x.vmid == 103).findFirst().get();
        assertEquals("10.0.3.33", u.primaryIp());                         // but its IP is known
        assertEquals("ok", u.agent);
        assertEquals("stopped (only-running)", inv.records.stream().filter(x -> x.vmid == 104).findFirst().get().reason);
    }

    @Test
    public void inventoryReportTableCsvJson() throws Exception {
        ProxmoxInventory inv = new ProxmoxInventory(cluster(), params(), null, true);
        inv.build();
        String t = InventoryReport.render("table", "Proxmox-C1", inv, "10.0.0.11", "opennms");
        assertTrue(t, t.contains("=== [Proxmox-C1] Cluster C1 - API queried through 10.0.0.11"));
        assertTrue(t, t.contains("Nodes: pve1 (10.0.0.11, online), pve2 (10.0.0.12, OFFLINE)"));
        assertTrue(t, t.contains("VMID    NAME"));
        assertTrue(t, t.contains("IMPORTED (guest-agent)"));
        assertTrue(t, t.contains("- no 'opennms' tag"));
        assertTrue(t, t.contains("Total: 5 VMs/CTs, 3 imported, 2 skipped"));
        assertTrue(t, t.contains("- Running without the 'opennms' tag: 103  -> scripts/pve-tag-vms.sh 103"));
        assertTrue(t, t.contains("- Guest agent disabled: 102"));

        String csv = InventoryReport.render("csv", "Proxmox-C1", inv, null, "opennms");
        String[] lines = csv.split("\n");
        assertEquals(String.join(";", InventoryReport.HEADER), lines[0]);
        assertEquals(6, lines.length);
        assertTrue(lines[1], lines[1].startsWith("C1;101;srv-db;qemu;pve1;running;\"opennms;prod;svc-postgres;svc-ssh\";ok;"));

        String json = InventoryReport.render("json", "Proxmox-C1", inv, null, "opennms");
        Object parsed = Json.parse(json);
        List<Map<String, Object>> rows = Json.list(parsed);
        assertEquals(5, rows.size());
        assertEquals(101.0, Json.num(rows.get(0), "vmid", 0), 0);
        assertEquals("IMPORTED", Json.str(rows.get(0), "decision"));
        assertEquals("PostgreSQL;SSH", Json.str(rows.get(0), "services"));
    }

    @Test
    public void commandArgumentParsing() {
        assertEquals(Map.of("foreign-source", "Proxmox-DLA", "host", "pve01,pve02", "scv-alias", "proxmox-dla"),
            InventoryCommand.parse("requisition://proxmox?foreign-source=Proxmox-DLA&host=pve01%2Cpve02&scv-alias=proxmox-dla"));
        assertEquals(Map.of("host", "10.0.0.11"), InventoryCommand.parse("host=10.0.0.11"));
        try {
            InventoryCommand.parse("Proxmox-DLA");
            org.junit.Assert.fail();
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("key=value"));
        }
    }
}
