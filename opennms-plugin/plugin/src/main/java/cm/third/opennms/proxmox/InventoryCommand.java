package cm.third.opennms.proxmox;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

import org.apache.karaf.shell.api.action.Action;
import org.apache.karaf.shell.api.action.Argument;
import org.apache.karaf.shell.api.action.Command;
import org.apache.karaf.shell.api.action.Option;
import org.apache.karaf.shell.api.action.lifecycle.Reference;
import org.apache.karaf.shell.api.action.lifecycle.Service;
import org.opennms.integration.api.v1.requisition.RequisitionRepository;
import org.opennms.integration.api.v1.scv.SecureCredentialsVault;

/**
 * Karaf shell command, the native equivalent of proxmox2opennms.py --inventory:
 *
 * <pre>
 * proxmox:inventory "requisition://proxmox?foreign-source=Proxmox-DLA&amp;host=pve01,pve02&amp;scv-alias=proxmox-dla"
 * proxmox:inventory -f csv "host=10.0.0.11&amp;scv-alias=proxmox-dla"
 * </pre>
 *
 * Lists every VM/CT of the cluster with the import decision and its reason. Nothing is imported.
 */
@Command(scope = "proxmox", name = "inventory",
        description = "Lists every VM/CT of a Proxmox VE cluster with the import decision (nothing is imported)")
@Service
public class InventoryCommand implements Action {

    @Reference(optional = true)
    private SecureCredentialsVault scv;

    @Reference(optional = true)
    private RequisitionRepository repository;

    @Option(name = "-f", aliases = "--format", description = "table (default), csv or json")
    private String format = "table";

    @Argument(index = 0, name = "requisition", required = true,
            description = "the requisition URL (requisition://proxmox?host=...&scv-alias=...) or just its parameters")
    private String target;

    @Override
    public Object execute() throws Exception {
        Map<String, String> params = parse(target);
        params.putIfAbsent("foreign-source", "Proxmox");
        ProxmoxRequisitionRequest req = (ProxmoxRequisitionRequest)
                new ProxmoxRequisitionProvider(scv, repository).getRequest(params);
        Map<String, String> p = req.getParameters();
        ProxmoxApi api = new HttpProxmoxApi(ProxmoxSettings.from(p, null));
        ProxmoxInventory inv = new ProxmoxInventory(api, p, req.getPreviousIps(), true);
        inv.build();
        String tag = p.containsKey("require-tag") ? p.get("require-tag") : "opennms";
        System.out.print(InventoryReport.render(format, p.get("foreign-source"), inv, api.currentHost(), tag));
        return null;
    }

    /** "requisition://proxmox?a=1&amp;b=2", "proxmox?a=1" or "a=1&amp;b=2" -> {a=1, b=2}. */
    static Map<String, String> parse(String s) {
        Map<String, String> m = new LinkedHashMap<>();
        if (s == null) {
            return m;
        }
        String q = s.trim();
        int qm = q.indexOf('?');
        if (qm >= 0) {
            q = q.substring(qm + 1);
        } else if (!q.contains("=")) {
            throw new IllegalArgumentException("Expected a requisition URL or key=value parameters: " + s);
        }
        for (String part : q.split("&")) {
            int eq = part.indexOf('=');
            if (eq > 0) {
                m.put(decode(part.substring(0, eq)), decode(part.substring(eq + 1)));
            }
        }
        return m;
    }

    private static String decode(String v) {
        return URLDecoder.decode(v, StandardCharsets.UTF_8).trim();
    }
}
