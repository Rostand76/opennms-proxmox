package cm.third.opennms.proxmox;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.net.InetAddress;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

import org.junit.Test;
import org.opennms.integration.api.v1.config.requisition.Requisition;
import org.opennms.integration.api.v1.config.requisition.immutables.ImmutableRequisition;
import org.opennms.integration.api.v1.config.requisition.immutables.ImmutableRequisitionInterface;
import org.opennms.integration.api.v1.config.requisition.immutables.ImmutableRequisitionNode;
import org.opennms.integration.api.v1.requisition.RequisitionRequest;
import org.opennms.integration.api.v1.scv.Credentials;
import org.opennms.integration.api.v1.scv.SecureCredentialsVault;

public class ProxmoxRequisitionProviderTest {

    static SecureCredentialsVault scv(String alias, String user, String pass) {
        return new SecureCredentialsVault() {
            @Override public Set<String> getAliases() { return Set.of(alias); }
            @Override public Credentials getCredentials(String a) {
                if (!alias.equals(a)) {
                    return null;
                }
                return new Credentials() {
                    @Override public String getUsername() { return user; }
                    @Override public String getPassword() { return pass; }
                    @Override public String getAttribute(String key) { return null; }
                    @Override public Set<String> getAttributeKeys() { return Set.of(); }
                    @Override public Map<String, String> getAttributes() { return Map.of(); }
                };
            }
            @Override public void setCredentials(String a, Credentials c) { }
            @Override public void deleteCredentials(String a) { }
        };
    }

    static Requisition deployed(int nodes) throws Exception {
        ImmutableRequisition.Builder b = ImmutableRequisition.newBuilder().setForeignSource("Proxmox-DLA");
        for (int i = 0; i < nodes; i++) {
            b.addNode(ImmutableRequisitionNode.newBuilder().setForeignId(i == 0 ? "qemu-107" : "x" + i).setNodeLabel("n" + i)
                    .addInterface(ImmutableRequisitionInterface.newBuilder()
                            .setIpAddress(InetAddress.getByName("10.20.4." + (95 + i))).build()).build());
        }
        return b.build();
    }

    private static Map<String, String> url() {
        Map<String, String> m = new HashMap<>();
        m.put("type", "proxmox");
        m.put("path", "");
        m.put("foreign-source", "Proxmox-DLA");
        m.put("host", "10.20.4.254");
        m.put("scv-alias", "proxmox-dla");
        return m;
    }

    @Test
    public void resolvesScvAndPreviousStateOnCoreAndSurvivesMinionMarshalling() throws Exception {
        Requisition prev = deployed(4);
        ProxmoxRequisitionProvider core = new ProxmoxRequisitionProvider(
                scv("proxmox-dla", "opennms@pve!import", "s3cr3t"), fs -> prev, s -> FakeProxmoxApi.lab());
        RequisitionRequest req = core.getRequest(url());
        ProxmoxRequisitionRequest pr = (ProxmoxRequisitionRequest) req;
        assertEquals("opennms@pve!import", pr.getParameters().get("token-id"));
        assertEquals("s3cr3t", pr.getParameters().get("token-secret"));
        assertEquals("10.20.4.95", pr.getPreviousIps().get("qemu-107"));
        assertEquals("4", pr.getParameters().get("previous-node-count"));

        // Core -> Minion
        ProxmoxRequisitionProvider minion = new ProxmoxRequisitionProvider(null, null, s -> {
            assertEquals("opennms@pve!import", s.getTokenId());
            return FakeProxmoxApi.lab();
        });
        RequisitionRequest onMinion = minion.unmarshalRequest(core.marshalRequest(req));
        assertEquals(pr.getParameters(), ((ProxmoxRequisitionRequest) onMinion).getParameters());
        assertEquals(pr.getPreviousIps(), ((ProxmoxRequisitionRequest) onMinion).getPreviousIps());
        Requisition r = minion.getRequisition(onMinion);
        assertEquals(5, r.getNodes().size());
    }

    @Test
    public void unknownScvAliasIsAClearError() {
        ProxmoxRequisitionProvider p = new ProxmoxRequisitionProvider(scv("other", "u", "p"), null, s -> FakeProxmoxApi.lab());
        try {
            p.getRequest(url());
            fail();
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage().contains("proxmox-dla"));
        }
    }

    @Test
    public void explicitTokenWinsOverScv() {
        Map<String, String> u = url();
        u.put("token-id", "a@pve!b");
        u.put("token-secret", "explicit");
        ProxmoxRequisitionRequest r = (ProxmoxRequisitionRequest) new ProxmoxRequisitionProvider(
                scv("proxmox-dla", "x", "y"), null, s -> FakeProxmoxApi.lab()).getRequest(u);
        assertEquals("explicit", r.getParameters().get("token-secret"));
    }

    @Test
    public void safeguards() {
        Map<String, String> p = new HashMap<>();
        expectAbort(0, p);                                    // empty
        p.put("allow-empty", "true");
        ProxmoxRequisitionProvider.checkSafeguards(0, p);     // forced
        p.clear();
        p.put("previous-node-count", "10");
        expectAbort(4, p);                                    // -60 %
        ProxmoxRequisitionProvider.checkSafeguards(6, p);     // -40 % ok
        ProxmoxRequisitionProvider.checkSafeguards(12, p);    // growth ok
        p.put("force", "true");
        ProxmoxRequisitionProvider.checkSafeguards(1, p);
        p.remove("force");
        p.put("max-removal-pct", "0");
        ProxmoxRequisitionProvider.checkSafeguards(1, p);     // guard disabled
    }

    @Test
    public void apiErrorFailsTheImportInsteadOfEmptyingIt() {
        ProxmoxRequisitionProvider p = new ProxmoxRequisitionProvider(scv("proxmox-dla", "u", "p"), null,
                s -> new FakeProxmoxApi().fail("/cluster/status", 401));
        try {
            p.getRequisition(p.getRequest(url()));
            fail();
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage().contains("401"));
        }
    }

    private static void expectAbort(int count, Map<String, String> p) {
        try {
            ProxmoxRequisitionProvider.checkSafeguards(count, p);
            fail("should abort with " + count + " nodes and " + p);
        } catch (IllegalStateException expected) {
            // ok
        }
    }
}
