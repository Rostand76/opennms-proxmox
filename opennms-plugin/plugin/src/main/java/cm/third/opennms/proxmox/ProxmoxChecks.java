package cm.third.opennms.proxmox;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Service names and the check each one runs. */
public final class ProxmoxChecks {

    private ProxmoxChecks() { }

    public static final String CHECK = "check";

    /** Cluster-wide services, attached to the cluster node (or the single host of a standalone PVE). */
    public static final Map<String, String> CLUSTER_SERVICES;
    /** Per-hypervisor services. */
    public static final Map<String, String> HOST_SERVICES;
    /** Optional cluster-wide service, only when ceph=true. */
    public static final String CEPH_SERVICE = "Proxmox-Ceph";

    static {
        Map<String, String> c = new LinkedHashMap<>();
        c.put("Proxmox-API", "api");
        c.put("Proxmox-Quorum", "quorum");
        c.put("Proxmox-HA", "ha");
        c.put("Proxmox-Storage", "storage");
        c.put("Proxmox-Backup", "backup");
        c.put("Proxmox-Replication", "replication");
        CLUSTER_SERVICES = Collections.unmodifiableMap(c);
        Map<String, String> h = new LinkedHashMap<>();
        h.put("Proxmox-Node", "node");
        h.put("Proxmox-ZFS", "zfs");
        HOST_SERVICES = Collections.unmodifiableMap(h);
    }

    public static final List<String> ALL_CHECKS =
            Arrays.asList("api", "quorum", "ha", "storage", "backup", "replication", "ceph", "node", "zfs");

    /** Every service the plugin knows, with its check. */
    public static Map<String, String> allServices() {
        Map<String, String> all = new LinkedHashMap<>(CLUSTER_SERVICES);
        all.put(CEPH_SERVICE, "ceph");
        all.putAll(HOST_SERVICES);
        return all;
    }
}
