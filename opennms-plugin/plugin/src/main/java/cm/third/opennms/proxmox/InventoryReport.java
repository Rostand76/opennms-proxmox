package cm.third.opennms.proxmox;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Renders the result of a {@link ProxmoxInventory} build as a table, CSV or JSON.
 * Same layout as the proxmox2opennms.py --inventory report.
 */
public final class InventoryReport {

    private InventoryReport() { }

    /** Columns of the CSV and JSON outputs (same as proxmox2opennms.py). */
    static final List<String> HEADER = java.util.Arrays.asList("cluster", "vmid", "name", "type", "node", "status", "tags",
            "agent", "os", "hostname", "ip", "ip_source", "all_ips", "services", "decision", "reason");

    public static String render(String format, String section, ProxmoxInventory inv, String apiHost, String requireTag) {
        switch (format == null ? "table" : format.toLowerCase(java.util.Locale.ROOT)) {
            case "csv":
                return csv(section, inv);
            case "json":
                return json(section, inv);
            case "table":
                return table(section, inv, apiHost, requireTag);
            default:
                throw new IllegalArgumentException("Unknown format: " + format + " (table, csv or json)");
        }
    }

    static List<Map<String, String>> rows(String section, ProxmoxInventory inv) {
        List<Map<String, String>> rows = new ArrayList<>();
        for (ProxmoxInventory.Record r : inv.records) {
            Map<String, String> m = new LinkedHashMap<>();
            m.put("cluster", inv.clusterName != null ? inv.clusterName : section);
            m.put("vmid", String.valueOf(r.vmid));
            m.put("name", r.name);
            m.put("type", r.type);
            m.put("node", nz(r.node));
            m.put("status", nz(r.status));
            m.put("tags", String.join(";", r.tags));
            m.put("agent", r.agent.isEmpty() ? "-" : r.agent);
            m.put("os", r.os);
            m.put("hostname", r.hostname);
            m.put("ip", r.primaryIp());
            m.put("ip_source", r.ipSource);
            List<String> all = new ArrayList<>();
            for (String[] c : r.candidates) {
                all.add(c[0] + "=" + c[1]);
            }
            m.put("all_ips", String.join(" ", all));
            m.put("services", String.join(";", r.services));
            m.put("decision", r.imported ? "IMPORTED" : "skipped");
            m.put("reason", r.reason);
            rows.add(m);
        }
        return rows;
    }

    static String table(String section, ProxmoxInventory inv, String apiHost, String requireTag) {
        StringBuilder out = new StringBuilder();
        String title = inv.clusterName != null ? "Cluster " + inv.clusterName : "Standalone Proxmox node (no cluster)";
        out.append("\n=== [").append(section).append("] ").append(title)
           .append(" - API queried through ").append(apiHost == null ? "?" : apiHost).append('\n');
        List<String> hs = new ArrayList<>();
        for (ProxmoxInventory.Host h : inv.hosts) {
            hs.add(h.name + " (" + (h.ip == null || h.ip.isEmpty() ? "?" : h.ip) + ", " + (h.online ? "online" : "OFFLINE") + ")");
        }
        out.append("Nodes: ").append(String.join(", ", hs)).append("\n\n");
        String[] cols = {"VMID", "NAME", "TYPE", "NODE", "STATE", "TAGS", "AGENT", "OS", "IP", "DECISION"};
        int[] w = {6, 20, 5, 10, 8, 16, 14, 24, 15, 40};
        out.append(line(cols, w));
        for (ProxmoxInventory.Record r : inv.records) {
            String dec = r.imported ? "IMPORTED" + (r.ipSource.isEmpty() ? "" : " (" + r.ipSource + ")") : "- " + r.reason;
            out.append(line(new String[]{String.valueOf(r.vmid), r.name, r.type, nz(r.node), nz(r.status),
                String.join(";", r.tags), r.agent.isEmpty() ? "-" : r.agent, r.os, r.primaryIp(), dec}, w));
        }
        int imported = 0;
        List<String> untagged = new ArrayList<>(), noAgent = new ArrayList<>(), deadAgent = new ArrayList<>(), offNet = new ArrayList<>();
        for (ProxmoxInventory.Record r : inv.records) {
            boolean running = "running".equals(r.status);
            if (r.imported) {
                imported++;
            }
            if (running && r.reason.endsWith("tag")) {
                untagged.add(String.valueOf(r.vmid));
            }
            if (running && "disabled".equals(r.agent)) {
                noAgent.add(String.valueOf(r.vmid));
            }
            if (running && "not responding".equals(r.agent)) {
                deadAgent.add(String.valueOf(r.vmid));
            }
            if (r.reason.contains("networks")) {
                offNet.add(String.valueOf(r.vmid));
            }
        }
        out.append("\nTotal: ").append(inv.records.size()).append(" VMs/CTs, ").append(imported).append(" imported, ")
           .append(inv.records.size() - imported).append(" skipped\n");
        if (!untagged.isEmpty() && requireTag != null && !requireTag.isEmpty()) {
            out.append("- Running without the '").append(requireTag).append("' tag: ").append(String.join(", ", untagged))
               .append("  -> scripts/pve-tag-vms.sh ").append(String.join(" ", untagged)).append('\n');
        }
        if (!noAgent.isEmpty()) {
            out.append("- Guest agent disabled: ").append(String.join(", ", noAgent))
               .append("  -> qm set <vmid> --agent enabled=1, then Shutdown/Start from Proxmox\n");
        }
        if (!deadAgent.isEmpty()) {
            out.append("- Guest agent enabled but silent: ").append(String.join(", ", deadAgent))
               .append("  -> install/start qemu-guest-agent in the VM\n");
        }
        if (!offNet.isEmpty()) {
            out.append("- IP outside the networks parameter: ").append(String.join(", ", offNet)).append('\n');
        }
        return out.toString();
    }

    static String csv(String section, ProxmoxInventory inv) {
        List<Map<String, String>> rows = rows(section, inv);
        StringBuilder out = new StringBuilder();
        List<String> header = HEADER;
        out.append(String.join(";", header)).append('\n');
        for (Map<String, String> r : rows) {
            List<String> v = new ArrayList<>();
            for (String k : header) {
                v.add(csvCell(r.get(k)));
            }
            out.append(String.join(";", v)).append('\n');
        }
        return out.toString();
    }

    static String json(String section, ProxmoxInventory inv) {
        StringBuilder out = new StringBuilder("[");
        boolean firstRow = true;
        for (Map<String, String> r : rows(section, inv)) {
            out.append(firstRow ? "\n  {" : ",\n  {");
            firstRow = false;
            boolean first = true;
            for (Map.Entry<String, String> e : r.entrySet()) {
                out.append(first ? "" : ", ").append(jsonString(e.getKey())).append(": ");
                out.append("vmid".equals(e.getKey()) ? e.getValue() : jsonString(e.getValue()));
                first = false;
            }
            out.append('}');
        }
        return out.append(firstRow ? "]\n" : "\n]\n").toString();
    }

    // ------------------------------------------------------------------ helpers

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    private static String clip(String v, int n) {
        v = nz(v);
        return v.length() <= n ? v : v.substring(0, n - 1) + "~";
    }

    private static String line(String[] vals, int[] w) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < vals.length; i++) {
            String c = clip(vals[i], w[i]);
            b.append(c);
            if (i + 1 < vals.length) {
                b.append(" ".repeat(w[i] - c.length() + 2));
            }
        }
        int end = b.length();
        while (end > 0 && b.charAt(end - 1) == ' ') {
            end--;
        }
        return b.substring(0, end) + "\n";
    }

    private static String csvCell(String v) {
        v = nz(v);
        return v.contains(";") || v.contains("\"") || v.contains("\n") ? "\"" + v.replace("\"", "\"\"") + "\"" : v;
    }

    static String jsonString(String v) {
        if (v == null) {
            return "null";
        }
        StringBuilder b = new StringBuilder("\"");
        for (char c : v.toCharArray()) {
            switch (c) {
                case '"': b.append("\\\""); break;
                case '\\': b.append("\\\\"); break;
                case '\n': b.append("\\n"); break;
                case '\r': b.append("\\r"); break;
                case '\t': b.append("\\t"); break;
                default:
                    if (c < 0x20) {
                        b.append(String.format("\\u%04x", (int) c));
                    } else {
                        b.append(c);
                    }
            }
        }
        return b.append('"').toString();
    }
}
