package cm.third.opennms.proxmox;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.junit.Test;
import org.opennms.integration.api.v1.config.requisition.Requisition;
import org.opennms.integration.api.v1.config.requisition.RequisitionNode;
import org.opennms.integration.api.v1.config.requisition.SnmpPrimaryType;

public class ProxmoxInventoryTest {

    private static Map<String, String> params(String... kv) {
        Map<String, String> m = new HashMap<>();
        m.put("foreign-source", "Proxmox-DLA");
        m.put("host", "10.20.4.254");
        for (int i = 0; i < kv.length; i += 2) {
            m.put(kv[i], kv[i + 1]);
        }
        return m;
    }

    private static RequisitionNode node(Requisition r, String fid) {
        return r.getNodes().stream().filter(n -> n.getForeignId().equals(fid)).findFirst().orElse(null);
    }

    private static String ip(RequisitionNode n) {
        return n.getInterfaces().get(0).getIpAddress().getHostAddress();
    }

    private static String meta(RequisitionNode n, String key) {
        return n.getMetaData().stream().filter(m -> m.getKey().equals(key)).map(m -> m.getValue()).findFirst().orElse(null);
    }

    @Test
    public void buildsClusterHostsAndTaggedRunningGuests() throws Exception {
        ProxmoxInventory inv = new ProxmoxInventory(FakeProxmoxApi.lab(), params("location", "DLA", "scv-alias", "proxmox-dla"), null);
        Requisition r = inv.build();
        List<String> fids = r.getNodes().stream().map(RequisitionNode::getForeignId).collect(Collectors.toList());
        assertEquals(List.of("cluster-THIRD-DLA", "host-pve01", "qemu-107", "qemu-114", "lxc-200"), fids);
        assertEquals("Proxmox-DLA", r.getForeignSource());
        assertEquals(1, inv.skippedTag);   // GLPI has no tag
        assertEquals(1, inv.skippedState); // cs-mgmt01 stopped
        for (RequisitionNode n : r.getNodes()) {
            assertEquals("DLA", n.getLocation());
            assertEquals("proxmox-dla", meta(n, "pve-scv-alias"));
        }
    }

    @Test
    public void ipSourcesAndFiltering() throws Exception {
        Requisition r = new ProxmoxInventory(FakeProxmoxApi.lab(), params(), null).build();
        RequisitionNode gns3 = node(r, "qemu-107");
        assertEquals("10.20.4.95", ip(gns3));                    // lo and virbr0 ignored
        assertEquals("ens18", gns3.getInterfaces().get(0).getDescription());
        assertEquals(SnmpPrimaryType.PRIMARY, gns3.getInterfaces().get(0).getSnmpPrimary());
        assertEquals("guest-agent", meta(gns3, "pve-ip-source"));
        assertEquals("10.20.4.114", ip(node(r, "qemu-114")));      // cloud-init fallback
        assertEquals("cloud-init", meta(node(r, "qemu-114"), "pve-ip-source"));
        assertEquals("10.20.4.53", ip(node(r, "lxc-200")));
        assertTrue(gns3.getCategories().containsAll(List.of("Proxmox", "Proxmox-VM", "lab")));
        assertFalse(gns3.getCategories().contains("opennms"));
        assertEquals("8192 MB", gns3.getAssets().stream().filter(a -> a.getName().equals("ram")).findFirst().get().getValue());
    }

    @Test
    public void clusterAndHostCarryHealthServices() throws Exception {
        Requisition r = new ProxmoxInventory(FakeProxmoxApi.lab(), params("ceph", "true"), null).build();
        List<String> cluster = node(r, "cluster-THIRD-DLA").getInterfaces().get(0).getMonitoredServices()
                .stream().map(s -> s.getName()).collect(Collectors.toList());
        assertTrue(cluster.containsAll(ProxmoxChecks.CLUSTER_SERVICES.keySet()));
        assertTrue(cluster.contains("Proxmox-Ceph"));
        List<String> host = node(r, "host-pve01").getInterfaces().get(0).getMonitoredServices()
                .stream().map(s -> s.getName()).collect(Collectors.toList());
        assertEquals(List.copyOf(ProxmoxChecks.HOST_SERVICES.keySet()), host);
        assertEquals("pve01", meta(node(r, "host-pve01"), "pve-node"));
        assertTrue(node(r, "qemu-107").getInterfaces().get(0).getMonitoredServices().isEmpty());
    }

    @Test
    public void standaloneHostCarriesClusterServices() throws Exception {
        FakeProxmoxApi api = FakeProxmoxApi.lab()
                .on("/cluster/status", "[{\"type\":\"node\",\"name\":\"pve01\",\"ip\":\"10.20.4.254\",\"online\":1}]");
        Requisition r = new ProxmoxInventory(api, params(), null).build();
        assertNull(node(r, "cluster-THIRD-DLA"));
        List<String> host = node(r, "host-pve01").getInterfaces().get(0).getMonitoredServices()
                .stream().map(s -> s.getName()).collect(Collectors.toList());
        assertTrue(host.contains("Proxmox-Quorum") && host.contains("Proxmox-Node"));
    }

    @Test
    public void networksTagAndOptions() throws Exception {
        Requisition r = new ProxmoxInventory(FakeProxmoxApi.lab(),
                params("networks", "192.168.0.0/16", "include-hosts", "false", "cluster-node", "false"), null).build();
        assertTrue(r.getNodes().isEmpty());

        r = new ProxmoxInventory(FakeProxmoxApi.lab().on("/nodes/pve01/qemu/104/config", "{\"ipconfig0\":\"ip=10.20.4.104/24\"}"),
                params("require-tag", "", "only-running", "false", "include-lxc", "false"), null).build();
        assertTrue(node(r, "qemu-104") != null);
        assertNull(node(r, "lxc-200"));
        assertNull(node(r, "qemu-9000")); // templates never imported
    }

    @Test
    public void lastKnownIpKeepsVmWhenAgentLosesIt() throws Exception {
        FakeProxmoxApi api = FakeProxmoxApi.lab().on("/nodes/pve01/qemu/107/agent/network-get-interfaces",
                "{\"result\":[{\"name\":\"lo\",\"ip-addresses\":[{\"ip-address\":\"127.0.0.1\",\"ip-address-type\":\"ipv4\"}]}]}")
                .on("/nodes/pve01/qemu/107/config", "{}");
        Map<String, String> prev = Map.of("qemu-107", "10.20.4.95");
        ProxmoxInventory inv = new ProxmoxInventory(api, params(), prev);
        Requisition r = inv.build();
        assertEquals("10.20.4.95", ip(node(r, "qemu-107")));
        assertEquals("cache", meta(node(r, "qemu-107"), "pve-ip-source"));
        assertEquals(1, inv.fromCache);

        inv = new ProxmoxInventory(api, params(), null);
        r = inv.build();
        assertNull(node(r, "qemu-107"));
        assertEquals(1, inv.noIp);
    }

    @Test
    public void cidrMatching() {
        assertTrue(ProxmoxInventory.Cidr.parse("10.20.0.0/16").contains(ProxmoxInventory.literal("10.20.4.95")));
        assertFalse(ProxmoxInventory.Cidr.parse("10.20.0.0/16").contains(ProxmoxInventory.literal("10.21.0.1")));
        assertTrue(ProxmoxInventory.Cidr.parse("10.20.4.0/25").contains(ProxmoxInventory.literal("10.20.4.127")));
        assertFalse(ProxmoxInventory.Cidr.parse("10.20.4.0/25").contains(ProxmoxInventory.literal("10.20.4.128")));
        assertTrue(ProxmoxInventory.Cidr.parse("2001:db8::/32").contains(ProxmoxInventory.literal("2001:db8::1")));
        assertFalse(ProxmoxInventory.Cidr.parse("2001:db8::/32").contains(ProxmoxInventory.literal("10.0.0.1")));
        assertNull(ProxmoxInventory.literal("pve01.example.org"));
    }
}
