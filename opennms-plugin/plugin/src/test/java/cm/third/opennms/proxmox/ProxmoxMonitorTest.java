package cm.third.opennms.proxmox;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.net.InetAddress;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import org.junit.Test;
import org.opennms.integration.api.v1.config.poller.Package;
import org.opennms.integration.api.v1.config.poller.Parameter;
import org.opennms.integration.api.v1.dao.NodeDao;
import org.opennms.integration.api.v1.model.IpInterface;
import org.opennms.integration.api.v1.model.MetaData;
import org.opennms.integration.api.v1.model.Node;
import org.opennms.integration.api.v1.model.NodeAssetRecord;
import org.opennms.integration.api.v1.model.SnmpInterface;
import org.opennms.integration.api.v1.pollers.PollerRequest;
import org.opennms.integration.api.v1.pollers.PollerResult;
import org.opennms.integration.api.v1.pollers.Status;

public class ProxmoxMonitorTest {

    static PollerRequest request(String service, Map<String, String> attrs) throws Exception {
        InetAddress addr = InetAddress.getByName("10.20.4.254");
        return new PollerRequest() {
            @Override public String getServiceName() { return service; }
            @Override public InetAddress getAddress() { return addr; }
            @Override public int getNodeId() { return 47; }
            @Override public Map<String, String> getPollerAttributes() { return attrs; }
        };
    }

    @Test
    public void upWithProperties() throws Exception {
        Map<String, String> a = new HashMap<>(Map.of("token-id", "t@pve!x", "token-secret", "s", "check", "quorum"));
        String[] host = new String[1];
        PollerResult r = new ProxmoxMonitor(s -> {
            host[0] = s.getHost();
            return new FakeProxmoxApi().on("/cluster/status", "[{\"type\":\"node\",\"name\":\"a\",\"online\":1}]");
        }).poll(request("Proxmox-Quorum", a)).get();
        assertEquals(Status.Up, r.getStatus());
        assertEquals("10.20.4.254", host[0]); // the polled interface is the API host
        assertNotNull(r.getProperties().get(PollerResult.PROPERTY_RESPONSE_TIME));
        assertEquals(1, r.getProperties().get("nodes-online"));
    }

    @Test
    public void checkDeducedFromServiceNameAndErrorsGoDown() throws Exception {
        Map<String, String> a = new HashMap<>(Map.of("token-id", "t@pve!x", "token-secret", "s"));
        PollerResult r = new ProxmoxMonitor(s -> new FakeProxmoxApi().fail("/cluster/ha/status/current", 403))
                .poll(request("Proxmox-HA", a)).get();
        assertEquals(Status.Down, r.getStatus());
        assertTrue(r.getReason(), r.getReason().contains("403"));

        r = new ProxmoxMonitor(s -> new FakeProxmoxApi()).poll(request("Proxmox-HA", new HashMap<>())).get();
        assertEquals(Status.Down, r.getStatus());
        assertTrue(r.getReason(), r.getReason().startsWith("Configuration"));
    }

    @Test
    public void factoryInjectsScvTokenAndNodeNameFromMetadata() throws Exception {
        NodeDao dao = (NodeDao) java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{NodeDao.class}, (proxy, m, args) -> m.getName().equals("getNodeById") ? node() : null);
        ProxmoxMonitorFactory f = new ProxmoxMonitorFactory(dao,
                ProxmoxRequisitionProviderTest.scv("proxmox-dla", "opennms@pve!import", "s3cr3t"));
        Map<String, String> rt = f.getRuntimeAttributes(request("Proxmox-Node", Map.of("check", "node")));
        assertEquals("pve01", rt.get("pve-node"));
        assertEquals("opennms@pve!import", rt.get("token-id"));
        assertEquals("s3cr3t", rt.get("token-secret"));
        assertEquals("10.20.4.254,10.20.4.253", rt.get("fallback-hosts"));
        // the monitor then tries the polled interface first, then the other nodes
        Map<String, String> attrs = new HashMap<>(rt);
        assertEquals(java.util.List.of("10.20.4.254", "10.20.4.253"), ProxmoxSettings.from(attrs, "10.20.4.254").getHosts());
        assertEquals(ProxmoxMonitor.class.getCanonicalName(), f.getPollerClassName());
    }

    @Test
    public void pollerPackageDeclaresEveryService() {
        ProxmoxPollerConfiguration c = new ProxmoxPollerConfiguration(300000, false, 85, 85, 24);
        Package p = c.getPackages().get(0);
        Map<String, String> checks = p.getServices().stream().collect(Collectors.toMap(s -> s.getName(),
                s -> s.getParameters().stream().filter(x -> x.getKey().equals("check")).map(Parameter::getValue).findFirst().get()));
        assertEquals(ProxmoxChecks.allServices(), checks);
        assertEquals(ProxmoxChecks.allServices().size(), c.getMonitors().size());
        assertTrue(p.getServices().get(0).getParameters().stream().anyMatch(x -> x.getKey().equals("verify-tls") && x.getValue().equals("false")));
    }

    private static Node node() {
        MetaData m1 = md("pve-node", "pve01");
        MetaData m2 = md("pve-scv-alias", "proxmox-dla");
        MetaData m3 = md("pve-api-hosts", "10.20.4.254,10.20.4.253");
        return new Node() {
            @Override public Integer getId() { return 47; }
            @Override public String getForeignSource() { return "Proxmox-DLA"; }
            @Override public String getForeignId() { return "host-pve01"; }
            @Override public String getLabel() { return "pve01"; }
            @Override public String getLocation() { return "Default"; }
            @Override public NodeAssetRecord getAssetRecord() { return null; }
            @Override public List<IpInterface> getIpInterfaces() { return List.of(); }
            @Override public Optional<IpInterface> getInterfaceByIp(InetAddress ipAddr) { return Optional.empty(); }
            @Override public List<SnmpInterface> getSnmpInterfaces() { return List.of(); }
            @Override public List<MetaData> getMetaData() { return List.of(m1, m2, m3); }
            @Override public List<String> getCategories() { return List.of(); }
        };
    }

    private static MetaData md(String k, String v) {
        return new MetaData() {
            @Override public String getContext() { return "requisition"; }
            @Override public String getKey() { return k; }
            @Override public String getValue() { return v; }
        };
    }

}
