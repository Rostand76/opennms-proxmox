package cm.third.opennms.proxmox;

import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.logging.Logger;

import org.opennms.integration.api.v1.config.requisition.Requisition;
import org.opennms.integration.api.v1.config.requisition.RequisitionInterface;
import org.opennms.integration.api.v1.config.requisition.RequisitionNode;
import org.opennms.integration.api.v1.requisition.RequisitionProvider;
import org.opennms.integration.api.v1.requisition.RequisitionRepository;
import org.opennms.integration.api.v1.requisition.RequisitionRequest;
import org.opennms.integration.api.v1.scv.Credentials;
import org.opennms.integration.api.v1.scv.SecureCredentialsVault;

/**
 * Requisition provider of type "proxmox".
 *
 * <pre>
 * requisition://proxmox?foreign-source=Proxmox-DLA&amp;host=pve01.example.org,pve02.example.org&amp;scv-alias=proxmox-dla&amp;location=DLA
 * </pre>
 *
 * getRequest() runs on the Core (SCV and deployed requisition are available there);
 * getRequisition() runs on the Core or on a Minion of the given location.
 */
public class ProxmoxRequisitionProvider implements RequisitionProvider {

    public static final String TYPE = "proxmox";
    public static final String DEFAULT_SCV_ALIAS = "proxmox";

    private static final Logger LOG = Logger.getLogger(ProxmoxRequisitionProvider.class.getName());

    private final SecureCredentialsVault scv;
    private final RequisitionRepository repository;
    private final Function<ProxmoxSettings, ProxmoxApi> apiFactory;

    /** Blueprint constructor (both references are optional: null on Minion). */
    public ProxmoxRequisitionProvider(SecureCredentialsVault scv, RequisitionRepository repository) {
        this(scv, repository, HttpProxmoxApi::new);
    }

    public ProxmoxRequisitionProvider(SecureCredentialsVault scv, RequisitionRepository repository,
                                      Function<ProxmoxSettings, ProxmoxApi> apiFactory) {
        this.scv = scv;
        this.repository = repository;
        this.apiFactory = Objects.requireNonNull(apiFactory);
    }

    @Override
    public String getType() {
        return TYPE;
    }

    @Override
    public RequisitionRequest getRequest(Map<String, String> parameters) {
        Map<String, String> params = new HashMap<>(parameters);
        params.remove("type");
        params.remove("path");
        String fs = ProxmoxSettings.blankToNull(params.get("foreign-source"));
        if (fs == null) {
            throw new IllegalArgumentException("Missing parameter: foreign-source");
        }
        resolveCredentials(params, scv);

        Map<String, String> previousIps = new HashMap<>();
        if (repository != null) {
            try {
                Requisition deployed = repository.getDeployedRequisition(fs);
                if (deployed != null) {
                    Set<String> discovered = new LinkedHashSet<>();
                    for (RequisitionNode n : deployed.getNodes()) {
                        for (RequisitionInterface i : n.getInterfaces()) {
                            if (i.getIpAddress() != null) {
                                previousIps.putIfAbsent(n.getForeignId(), i.getIpAddress().getHostAddress());
                            }
                        }
                        // hypervisors found by the last import: entry points if "host" stops answering
                        if (n.getForeignId() != null && n.getForeignId().startsWith("host-") && !n.getInterfaces().isEmpty()
                                && n.getInterfaces().get(0).getIpAddress() != null) {
                            discovered.add(n.getInterfaces().get(0).getIpAddress().getHostAddress());
                        }
                    }
                    if (!discovered.isEmpty() && ProxmoxSettings.blankToNull(params.get(ProxmoxSettings.FALLBACK_HOSTS)) == null) {
                        params.put(ProxmoxSettings.FALLBACK_HOSTS, String.join(",", discovered));
                    }
                    params.put(ProxmoxRequisitionRequest.PREVIOUS_COUNT, String.valueOf(deployed.getNodes().size()));
                }
            } catch (RuntimeException e) {
                LOG.warning("Cannot read deployed requisition " + fs + ": " + e);
            }
        }
        return new ProxmoxRequisitionRequest(params, previousIps);
    }

    /** Fills token-id/token-secret from the SCV alias when they are not given explicitly. */
    public static void resolveCredentials(Map<String, String> params, SecureCredentialsVault scv) {
        if (ProxmoxSettings.blankToNull(params.get(ProxmoxSettings.TOKEN_SECRET)) != null) {
            return;
        }
        String alias = ProxmoxSettings.blankToNull(params.get("scv-alias"));
        if (alias == null) {
            alias = DEFAULT_SCV_ALIAS;
            params.put("scv-alias", alias);
        }
        if (scv == null) {
            return;
        }
        Credentials c = scv.getCredentials(alias);
        if (c == null) {
            // The OIA only exposes SCV entries whose alias starts with "_oia_" (lower case) to plugins
            throw new IllegalArgumentException("No credentials for scv-alias '" + alias + "': store them in the Karaf shell with "
                    + "opennms:scv-set _oia_" + alias.toLowerCase(java.util.Locale.ROOT)
                    + " \"<token id, e.g. opennms@pve!import>\" <token secret>  (plugins can only read aliases prefixed with _oia_)");
        }
        params.put(ProxmoxSettings.TOKEN_ID, c.getUsername());
        params.put(ProxmoxSettings.TOKEN_SECRET, c.getPassword());
    }

    @Override
    public Requisition getRequisition(RequisitionRequest request) {
        if (!(request instanceof ProxmoxRequisitionRequest)) {
            throw new IllegalArgumentException("Unexpected request: " + request);
        }
        ProxmoxRequisitionRequest r = (ProxmoxRequisitionRequest) request;
        Map<String, String> p = r.getParameters();
        ProxmoxApi api = apiFactory.apply(ProxmoxSettings.from(p, null));
        Requisition requisition;
        try {
            requisition = new ProxmoxInventory(api, p, r.getPreviousIps()).build();
        } catch (ProxmoxException e) {
            // Failing the import keeps the current nodes untouched in OpenNMS
            throw new IllegalStateException("Proxmox API error: " + e.getMessage(), e);
        }
        checkSafeguards(requisition.getNodes().size(), p);
        return requisition;
    }

    /** Refuses requisitions that would wipe or massively shrink the current inventory. */
    static void checkSafeguards(int count, Map<String, String> p) {
        if (count == 0 && !ProxmoxSettings.boolParam(p, "allow-empty", false)) {
            throw new IllegalStateException("Proxmox returned 0 node: import aborted to protect existing nodes (allow-empty=true to force)");
        }
        int previous = ProxmoxSettings.intParam(p, ProxmoxRequisitionRequest.PREVIOUS_COUNT, 0);
        double maxPct = ProxmoxSettings.doubleParam(p, "max-removal-pct", 50);
        if (previous > 0 && maxPct > 0 && count < previous
                && (previous - count) * 100.0 / previous > maxPct
                && !ProxmoxSettings.boolParam(p, "force", false)) {
            throw new IllegalStateException(String.format(
                    "Proxmox returned %d nodes instead of %d (more than %.0f%% fewer): import aborted. "
                            + "Check the tags/VMs, then import once with force=true if this is intended.",
                    count, previous, maxPct));
        }
    }

    @Override
    public byte[] marshalRequest(RequisitionRequest request) {
        return ((ProxmoxRequisitionRequest) request).marshal();
    }

    @Override
    public RequisitionRequest unmarshalRequest(byte[] bytes) {
        return ProxmoxRequisitionRequest.unmarshal(bytes);
    }
}
