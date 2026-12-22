package cm.third.opennms.proxmox;

import java.util.HashMap;
import java.util.Map;
import java.util.logging.Logger;

import org.opennms.integration.api.v1.dao.NodeDao;
import org.opennms.integration.api.v1.model.MetaData;
import org.opennms.integration.api.v1.model.Node;
import org.opennms.integration.api.v1.pollers.PollerRequest;
import org.opennms.integration.api.v1.pollers.ServicePollerFactory;
import org.opennms.integration.api.v1.scv.SecureCredentialsVault;

/**
 * Creates {@link ProxmoxMonitor}s. On the Core, getRuntimeAttributes() completes the poll parameters
 * with the API token (from the SCV alias stored in the node metadata) and the Proxmox node name,
 * so no secret has to be written in the poller configuration.
 */
public class ProxmoxMonitorFactory implements ServicePollerFactory<ProxmoxMonitor> {

    private static final Logger LOG = Logger.getLogger(ProxmoxMonitorFactory.class.getName());

    private final NodeDao nodeDao;
    private final SecureCredentialsVault scv;

    /** Both references are optional (null on Minion). */
    public ProxmoxMonitorFactory(NodeDao nodeDao, SecureCredentialsVault scv) {
        this.nodeDao = nodeDao;
        this.scv = scv;
    }

    @Override
    public ProxmoxMonitor createPoller() {
        return new ProxmoxMonitor();
    }

    @Override
    public String getPollerClassName() {
        return ProxmoxMonitor.class.getCanonicalName();
    }

    @Override
    public Map<String, String> getRuntimeAttributes(PollerRequest request) {
        Map<String, String> attrs = new HashMap<>();
        Map<String, String> given = request.getPollerAttributes();
        Map<String, String> meta = new HashMap<>();
        if (nodeDao != null) {
            try {
                Node node = nodeDao.getNodeById(request.getNodeId());
                if (node != null && node.getMetaData() != null) {
                    for (MetaData m : node.getMetaData()) {
                        if (ProxmoxInventory.META_CONTEXT.equals(m.getContext())) {
                            meta.put(m.getKey(), m.getValue());
                        }
                    }
                }
            } catch (RuntimeException e) {
                LOG.warning("Cannot read metadata of node " + request.getNodeId() + ": " + e);
            }
        }
        if (meta.containsKey("pve-node") && (given == null || !given.containsKey("pve-node"))) {
            attrs.put("pve-node", meta.get("pve-node"));
        }
        // the other cluster nodes, so a health check survives the loss of the node it targets
        if (meta.containsKey("pve-api-hosts") && (given == null || !given.containsKey(ProxmoxSettings.FALLBACK_HOSTS))) {
            attrs.put(ProxmoxSettings.FALLBACK_HOSTS, meta.get("pve-api-hosts"));
        }
        if (given == null || ProxmoxSettings.blankToNull(given.get(ProxmoxSettings.TOKEN_SECRET)) == null) {
            Map<String, String> creds = new HashMap<>();
            if (given != null && given.get("scv-alias") != null) {
                creds.put("scv-alias", given.get("scv-alias"));
            } else if (meta.get("pve-scv-alias") != null) {
                creds.put("scv-alias", meta.get("pve-scv-alias"));
            }
            try {
                ProxmoxRequisitionProvider.resolveCredentials(creds, scv);
                if (creds.get(ProxmoxSettings.TOKEN_SECRET) != null) {
                    attrs.put(ProxmoxSettings.TOKEN_ID, creds.get(ProxmoxSettings.TOKEN_ID));
                    attrs.put(ProxmoxSettings.TOKEN_SECRET, creds.get(ProxmoxSettings.TOKEN_SECRET));
                }
            } catch (RuntimeException e) { // unknown alias, or SCV unavailable
                LOG.warning("Proxmox credentials: " + e.getMessage());
            }
        }
        return attrs;
    }
}
