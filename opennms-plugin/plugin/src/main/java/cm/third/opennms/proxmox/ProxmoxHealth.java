package cm.third.opennms.proxmox;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Health checks of a Proxmox VE cluster. Each check returns a {@link Result}:
 * up/down, a human readable reason and numeric properties (for graphs and thresholds).
 */
public class ProxmoxHealth {

    /** Outcome of one check. */
    public static final class Result {
        public final boolean up;
        public final String reason;
        public final Map<String, Number> properties = new LinkedHashMap<>();

        private Result(boolean up, String reason) {
            this.up = up;
            this.reason = reason;
        }

        static Result up(String reason) {
            return new Result(true, reason);
        }

        static Result down(String reason) {
            return new Result(false, reason);
        }

        Result with(String key, Number value) {
            properties.put(key, value);
            return this;
        }

        @Override
        public String toString() {
            return (up ? "UP" : "DOWN") + ": " + reason + " " + properties;
        }
    }

    private final ProxmoxApi api;
    private final Map<String, String> p;
    private final long nowEpochSeconds;

    public ProxmoxHealth(ProxmoxApi api, Map<String, String> params, long nowEpochSeconds) {
        this.api = api;
        this.p = params;
        this.nowEpochSeconds = nowEpochSeconds;
    }

    public Result run(String check) throws ProxmoxException {
        switch (check == null ? "" : check.toLowerCase(Locale.ROOT)) {
            case "api": return api();
            case "quorum": return quorum();
            case "ha": return ha();
            case "storage": return storage();
            case "backup": return backup();
            case "replication": return replication();
            case "ceph": return ceph();
            case "node": return node();
            case "zfs": return zfs();
            default:
                throw new IllegalArgumentException("Unknown check '" + check + "', expected one of " + ProxmoxChecks.ALL_CHECKS);
        }
    }

    Result api() throws ProxmoxException {
        Map<String, Object> v = Json.map(api.get("/version"));
        return Result.up("Proxmox VE " + Json.str(v, "version"));
    }

    Result quorum() throws ProxmoxException {
        List<Map<String, Object>> status = Json.list(api.get("/cluster/status"));
        Map<String, Object> cluster = null;
        int total = 0, online = 0;
        List<String> offline = new ArrayList<>();
        for (Map<String, Object> e : status) {
            String type = Json.str(e, "type");
            if ("cluster".equals(type)) {
                cluster = e;
            } else if ("node".equals(type)) {
                total++;
                if (Json.truthy(e, "online")) {
                    online++;
                } else {
                    offline.add(Json.str(e, "name"));
                }
            }
        }
        if (cluster == null) {
            return Result.up("standalone node (no cluster)").with("nodes-online", online).with("nodes-total", total);
        }
        String name = Json.str(cluster, "name");
        if (!Json.truthy(cluster, "quorate")) {
            return Result.down("cluster " + name + " has LOST QUORUM (" + online + "/" + total + " nodes online)")
                    .with("nodes-online", online).with("nodes-total", total);
        }
        if (!offline.isEmpty() && ProxmoxSettings.boolParam(p, "offline-node-down", true)) {
            return Result.down("cluster " + name + " quorate but node(s) offline: " + String.join(", ", offline))
                    .with("nodes-online", online).with("nodes-total", total);
        }
        return Result.up("cluster " + name + " quorate, " + online + "/" + total + " nodes online")
                .with("nodes-online", online).with("nodes-total", total);
    }

    Result ha() throws ProxmoxException {
        List<Map<String, Object>> items = Json.list(api.get("/cluster/ha/status/current"));
        int services = 0;
        List<String> bad = new ArrayList<>();
        for (Map<String, Object> e : items) {
            String type = Json.str(e, "type");
            if ("quorum".equals(type) && e.containsKey("quorate") && !Json.truthy(e, "quorate")) {
                bad.add("HA quorum lost");
            } else if ("service".equals(type)) {
                services++;
                String state = String.valueOf(Json.str(e, "state")).toLowerCase(Locale.ROOT);
                if (state.equals("error") || state.equals("fence") || state.equals("recovery")) {
                    bad.add(Json.str(e, "sid") + " " + state + (Json.str(e, "node") != null ? " on " + Json.str(e, "node") : ""));
                }
            }
        }
        if (!bad.isEmpty()) {
            return Result.down("HA problem: " + String.join(", ", bad)).with("ha-services", services).with("ha-errors", bad.size());
        }
        return Result.up(services == 0 ? "no HA resources" : services + " HA resource(s) OK")
                .with("ha-services", services).with("ha-errors", 0);
    }

    Result storage() throws ProxmoxException {
        double threshold = ProxmoxSettings.doubleParam(p, "storage-threshold", 85);
        String exclude = ProxmoxSettings.blankToNull(p.get("storage-exclude"));
        Pattern ex = exclude == null ? null : Pattern.compile(exclude);
        Set<String> seen = new LinkedHashSet<>();
        double max = 0;
        String maxName = null;
        List<String> problems = new ArrayList<>();
        for (Map<String, Object> s : Json.list(api.get("/cluster/resources?type=storage"))) {
            String storage = Json.str(s, "storage");
            String node = Json.str(s, "node");
            if (storage == null || (ex != null && ex.matcher(storage).matches())) {
                continue;
            }
            boolean shared = Json.truthy(s, "shared");
            if (!seen.add(shared ? storage : node + "/" + storage)) {
                continue; // a shared storage is reported once per node
            }
            String label = shared ? storage : node + "/" + storage;
            String status = Json.str(s, "status");
            if (status != null && !"available".equals(status)) {
                problems.add(label + " " + status);
                continue;
            }
            double total = Json.num(s, "maxdisk", 0);
            if (total <= 0) {
                continue;
            }
            double pct = Json.num(s, "disk", 0) * 100.0 / total;
            if (pct > max) {
                max = pct;
                maxName = label;
            }
            if (pct >= threshold) {
                problems.add(String.format(Locale.ROOT, "%s %.1f%%", label, pct));
            }
        }
        double rounded = Math.round(max * 10) / 10.0;
        if (seen.isEmpty()) {
            // Proxmox hides storages the token may not audit: never report a misleading "0 %" as healthy
            return Result.down("no storage visible to the API token: add the Datastore.Audit privilege to its role "
                    + "(pveum role modify OpenNMS-Import -privs ...)").with("storage-max-pct", 0);
        }
        if (!problems.isEmpty()) {
            return Result.down(String.format(Locale.ROOT, "storage above %.0f%% or unavailable: %s", threshold,
                    String.join(", ", problems))).with("storage-max-pct", rounded);
        }
        return Result.up(String.format(Locale.ROOT, "fullest storage %s at %.1f%%",
                maxName == null ? "(no capacity reported)" : maxName, max)).with("storage-max-pct", rounded);
    }

    Result backup() throws ProxmoxException {
        long windowSec = (long) (ProxmoxSettings.doubleParam(p, "backup-window-hours", 24) * 3600);
        boolean warningsFail = ProxmoxSettings.boolParam(p, "backup-warnings-down", false);
        int ok = 0;
        List<String> failed = new ArrayList<>();
        for (Map<String, Object> t : Json.list(api.get("/cluster/tasks"))) {
            if (!"vzdump".equals(Json.str(t, "type"))) {
                continue;
            }
            double end = Json.num(t, "endtime", 0);
            if (end <= 0 || Json.num(t, "starttime", 0) < nowEpochSeconds - windowSec) {
                continue; // still running, or outside the window
            }
            String status = Json.str(t, "status");
            String id = Json.str(t, "id");
            String where = (id == null || id.isEmpty() ? "all guests" : "guest " + id) + " on " + Json.str(t, "node");
            if ("OK".equals(status) || (!warningsFail && status != null && status.startsWith("WARNINGS"))) {
                ok++;
            } else {
                failed.add(where + " (" + status + ")");
            }
        }
        long hours = windowSec / 3600;
        if (!failed.isEmpty()) {
            return Result.down("backup failed in the last " + hours + "h: " + String.join("; ", failed))
                    .with("backups-ok", ok).with("backups-failed", failed.size());
        }
        return Result.up(ok + " backup job(s) OK in the last " + hours + "h").with("backups-ok", ok).with("backups-failed", 0);
    }

    Result replication() throws ProxmoxException {
        List<String> failed = new ArrayList<>();
        int jobs = 0;
        for (String node : onlineNodes()) {
            for (Map<String, Object> j : Json.list(api.get("/nodes/" + node + "/replication"))) {
                jobs++;
                if (Json.num(j, "fail_count", 0) > 0) {
                    String err = Json.str(j, "error");
                    failed.add(Json.str(j, "id") + " (" + (long) Json.num(j, "fail_count", 0) + " failures"
                            + (err != null ? ": " + err.trim() : "") + ")");
                }
            }
        }
        if (!failed.isEmpty()) {
            return Result.down("replication failing: " + String.join("; ", failed))
                    .with("replication-jobs", jobs).with("replication-failed", failed.size());
        }
        return Result.up(jobs == 0 ? "no replication job" : jobs + " replication job(s) OK")
                .with("replication-jobs", jobs).with("replication-failed", 0);
    }

    Result ceph() throws ProxmoxException {
        Map<String, Object> health = Json.map(Json.map(api.get("/cluster/ceph/status")).get("health"));
        String status = Json.str(health, "status");
        if ("HEALTH_OK".equals(status)) {
            return Result.up("Ceph HEALTH_OK").with("ceph-health", 0);
        }
        if ("HEALTH_WARN".equals(status) && !ProxmoxSettings.boolParam(p, "ceph-warn-down", false)) {
            return Result.up("Ceph HEALTH_WARN").with("ceph-health", 1);
        }
        return Result.down("Ceph " + status).with("ceph-health", "HEALTH_WARN".equals(status) ? 1 : 2);
    }

    Result node() throws ProxmoxException {
        String node = pveNode();
        Map<String, Object> s = Json.map(api.get("/nodes/" + node + "/status"));
        Map<String, Object> mem = Json.map(s.get("memory"));
        double memPct = Json.num(mem, "total", 0) > 0 ? Json.num(mem, "used", 0) * 100.0 / Json.num(mem, "total", 1) : 0;
        double cpuPct = Json.num(s, "cpu", 0) * 100.0;
        return Result.up(String.format(Locale.ROOT, "node %s up %dd, CPU %.0f%%, RAM %.0f%%", node,
                        (long) Json.num(s, "uptime", 0) / 86400, cpuPct, memPct))
                .with("cpu-pct", Math.round(cpuPct * 10) / 10.0)
                .with("mem-pct", Math.round(memPct * 10) / 10.0)
                .with("uptime", (long) Json.num(s, "uptime", 0));
    }

    Result zfs() throws ProxmoxException {
        String node = pveNode();
        double threshold = ProxmoxSettings.doubleParam(p, "zfs-threshold", 85);
        List<String> problems = new ArrayList<>();
        int pools = 0;
        double max = 0;
        for (Map<String, Object> z : Json.list(api.get("/nodes/" + node + "/disks/zfs"))) {
            pools++;
            String name = Json.str(z, "name");
            String health = Json.str(z, "health");
            if (health != null && !"ONLINE".equals(health)) {
                problems.add(name + " " + health);
            }
            double size = Json.num(z, "size", 0);
            if (size > 0) {
                double pct = Json.num(z, "alloc", 0) * 100.0 / size;
                max = Math.max(max, pct);
                if (pct >= threshold) {
                    problems.add(String.format(Locale.ROOT, "%s %.1f%% full", name, pct));
                }
            }
        }
        double rounded = Math.round(max * 10) / 10.0;
        if (!problems.isEmpty()) {
            return Result.down("ZFS on " + node + ": " + String.join(", ", problems)).with("zfs-max-pct", rounded);
        }
        return Result.up(pools == 0 ? "no ZFS pool on " + node : pools + " ZFS pool(s) ONLINE on " + node)
                .with("zfs-max-pct", rounded);
    }

    private String pveNode() {
        String n = ProxmoxSettings.blankToNull(p.get("pve-node"));
        if (n == null) {
            throw new IllegalArgumentException("Missing parameter pve-node (set automatically from the node metadata requisition:pve-node)");
        }
        return n;
    }

    private List<String> onlineNodes() throws ProxmoxException {
        List<String> nodes = new ArrayList<>();
        for (Map<String, Object> e : Json.list(api.get("/cluster/status"))) {
            if ("node".equals(Json.str(e, "type")) && Json.truthy(e, "online")) {
                nodes.add(Json.str(e, "name"));
            }
        }
        return nodes;
    }
}
