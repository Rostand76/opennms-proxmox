package cm.third.opennms.proxmox;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Collections;
import java.util.Map;
import java.util.Properties;
import java.util.TreeMap;

import org.opennms.integration.api.v1.requisition.RequisitionRequest;

/**
 * Everything needed to build the requisition, possibly on a Minion:
 * the URL parameters (credentials already resolved from the SCV on the Core),
 * the last known IPs and the previous node count (for the removal safeguard).
 */
public class ProxmoxRequisitionRequest implements RequisitionRequest {

    private static final String PREV = "prev-ip.";
    static final String PREVIOUS_COUNT = "previous-node-count";

    private final Map<String, String> parameters;
    private final Map<String, String> previousIps;

    public ProxmoxRequisitionRequest(Map<String, String> parameters, Map<String, String> previousIps) {
        this.parameters = Collections.unmodifiableMap(new TreeMap<>(parameters));
        this.previousIps = Collections.unmodifiableMap(new TreeMap<>(previousIps));
    }

    public Map<String, String> getParameters() {
        return parameters;
    }

    public Map<String, String> getPreviousIps() {
        return previousIps;
    }

    public byte[] marshal() {
        Properties props = new Properties();
        parameters.forEach(props::setProperty);
        previousIps.forEach((k, v) -> props.setProperty(PREV + k, v));
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            props.store(out, null);
            return out.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    public static ProxmoxRequisitionRequest unmarshal(byte[] bytes) {
        Properties props = new Properties();
        try {
            props.load(new ByteArrayInputStream(bytes));
        } catch (IOException e) {
            throw new IllegalArgumentException(e);
        }
        Map<String, String> params = new TreeMap<>();
        Map<String, String> prev = new TreeMap<>();
        for (String k : props.stringPropertyNames()) {
            if (k.startsWith(PREV)) {
                prev.put(k.substring(PREV.length()), props.getProperty(k));
            } else {
                params.put(k, props.getProperty(k));
            }
        }
        return new ProxmoxRequisitionRequest(params, prev);
    }

    @Override
    public String toString() {
        return "ProxmoxRequisitionRequest[foreign-source=" + parameters.get("foreign-source")
                + ", host=" + parameters.get(ProxmoxSettings.HOST) + "]";
    }
}
