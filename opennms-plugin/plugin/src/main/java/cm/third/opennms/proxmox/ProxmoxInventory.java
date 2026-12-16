package cm.third.opennms.proxmox;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.logging.Logger;
import java.util.regex.Pattern;

import org.opennms.integration.api.v1.config.requisition.Requisition;
import org.opennms.integration.api.v1.config.requisition.SnmpPrimaryType;
import org.opennms.integration.api.v1.config.requisition.immutables.ImmutableRequisition;
import org.opennms.integration.api.v1.config.requisition.immutables.ImmutableRequisitionInterface;
import org.opennms.integration.api.v1.config.requisition.immutables.ImmutableRequisitionMetaData;
import org.opennms.integration.api.v1.config.requisition.immutables.ImmutableRequisitionNode;

/**
 * Builds an OpenNMS requisition from the Proxmox VE inventory.
 * Pure logic on top of {@link ProxmoxApi}, so it can be tested with a fake API.
 */
public class ProxmoxInventory {

    private static final Logger LOG = Logger.getLogger(ProxmoxInventory.class.getName());

    public static final String META_CONTEXT = "requisition";
    public static final String DEFAULT_EXCLUDES = "lo,docker*,veth*,br-*,cni*,flannel*,cali*,virbr*,tun*,tap*";

    private final ProxmoxApi api;
    private final Map<String, String> p;
    private final Map<String, String> previousIps;

    // options
    private final String foreignSource;
    private final String location;
    private final String requireTag;
    private final boolean onlyRunning;
    private final boolean includeLxc;
    private final boolean includeHosts;
    private final boolean clusterNode;
    private final boolean addServices;
    private final boolean ceph;
    private final boolean allIps;
    private final boolean tagsAsCategories;
    private final List<String> categories;
    private final List<Cidr> networks;
    private final List<Pattern> excludes;
    private final String labelSuffix;
    private final String scvAlias;

    /** Statistics of the last build, for logs and tests. */
    public int seen, kept, skippedTag, skippedState, noIp, fromCache;

    public ProxmoxInventory(ProxmoxApi api, Map<String, String> params, Map<String, String> previousIps) {
        this.api = api;
        this.p = params;
        this.previousIps = previousIps == null ? Collections.emptyMap() : previousIps;
        this.foreignSource = ProxmoxSettings.blankToNull(params.get("foreign-source"));
        if (foreignSource == null) {
            throw new IllegalArgumentException("Missing parameter: foreign-source");
        }
        this.location = ProxmoxSettings.blankToNull(params.get("location"));
        String tag = params.containsKey("require-tag") ? params.get("require-tag") : "opennms";
        this.requireTag = tag == null ? "" : tag.trim().toLowerCase(Locale.ROOT);
        this.onlyRunning = ProxmoxSettings.boolParam(params, "only-running", true);
        this.includeLxc = ProxmoxSettings.boolParam(params, "include-lxc", true);
        this.includeHosts = ProxmoxSettings.boolParam(params, "include-hosts", true);
        this.clusterNode = ProxmoxSettings.boolParam(params, "cluster-node", true);
        this.addServices = ProxmoxSettings.boolParam(params, "monitor-services", true);
        this.ceph = ProxmoxSettings.boolParam(params, "ceph", false);
        this.allIps = ProxmoxSettings.boolParam(params, "all-ips", false);
        this.tagsAsCategories = ProxmoxSettings.boolParam(params, "tags-as-categories", true);
        this.categories = csv(params.getOrDefault("categories", "Proxmox"));
        this.networks = new ArrayList<>();
        for (String n : csv(params.get("networks"))) {
            networks.add(Cidr.parse(n));
        }
        this.excludes = new ArrayList<>();
        for (String g : csv(params.getOrDefault("exclude-ifaces", DEFAULT_EXCLUDES))) {
            excludes.add(glob(g));
        }
        this.labelSuffix = params.getOrDefault("label-suffix", "");
        this.scvAlias = ProxmoxSettings.blankToNull(params.get("scv-alias"));
    }

    public Requisition build() throws ProxmoxException {
        ImmutableRequisition.Builder req = ImmutableRequisition.newBuilder().setForeignSource(foreignSource);
        seen = kept = skippedTag = skippedState = noIp = fromCache = 0;

        List<Map<String, Object>> status = Json.list(api.get("/cluster/status"));
        String clusterName = null;
        List<Map<String, Object>> pveNodes = new ArrayList<>();
        for (Map<String, Object> e : status) {
            if ("cluster".equals(Json.str(e, "type"))) {
                clusterName = Json.str(e, "name");
            } else if ("node".equals(Json.str(e, "type"))) {
                pveNodes.add(e);
            }
        }
        boolean standalone = clusterName == null;

        // --- cluster node: carries the cluster-wide health services
        if (clusterNode && !standalone) {
            InetAddress apiIp = resolve(ProxmoxSettings.blankToNull(p.get(ProxmoxSettings.HOST)));
            if (apiIp == null && !pveNodes.isEmpty()) {
                apiIp = resolve(Json.str(pveNodes.get(0), "ip"));
            }
            if (apiIp != null) {
                ImmutableRequisitionNode.Builder n = node("cluster-" + clusterName, clusterName + labelSuffix);
                n.addInterface(iface(apiIp, "pve-api", true, clusterServices()));
                addCategories(n, "Proxmox-Cluster");
                n.addAsset("description", "Proxmox VE cluster " + clusterName);
                n.addAsset("vendor", "Proxmox");
                meta(n, "pve-type", "cluster");
                meta(n, "pve-cluster", clusterName);
                req.addNode(n.build());
            }
        }

        // --- hypervisors
        if (includeHosts) {
            for (Map<String, Object> e : pveNodes) {
                String name = Json.str(e, "name");
                InetAddress ip = resolve(Json.str(e, "ip"));
                if (name == null || ip == null) {
                    continue;
                }
                List<String> services = new ArrayList<>();
                if (addServices) {
                    services.addAll(ProxmoxChecks.HOST_SERVICES.keySet());
                    if (standalone) {
                        services.addAll(clusterServices()); // no cluster node: the host carries everything
                    }
                }
                ImmutableRequisitionNode.Builder n = node("host-" + name, name + labelSuffix);
                n.addInterface(iface(ip, "mgmt", true, services));
                addCategories(n, "Proxmox-Host");
                n.addAsset("description", "Proxmox VE node");
                n.addAsset("vendor", "Proxmox");
                meta(n, "pve-type", "host");
                meta(n, "pve-node", name);
                if (clusterName != null) {
                    meta(n, "pve-cluster", clusterName);
                }
                req.addNode(n.build());
            }
        }

        // --- VMs and containers
        List<Map<String, Object>> vms = new ArrayList<>(Json.list(api.get("/cluster/resources?type=vm")));
        vms.sort((a, b) -> Double.compare(Json.num(a, "vmid", 0), Json.num(b, "vmid", 0)));
        for (Map<String, Object> r : vms) {
            seen++;
            String type = Json.str(r, "type");
            long vmid = (long) Json.num(r, "vmid", -1);
            String pveNode = Json.str(r, "node");
            String name = Json.str(r, "name");
            if (name == null || name.isEmpty()) {
                name = "vm" + vmid;
            }
            List<String> tags = tags(Json.str(r, "tags"));
            if (Json.truthy(r, "template")) {
                continue;
            }
            if ("lxc".equals(type) && !includeLxc) {
                continue;
            }
            if (!requireTag.isEmpty() && !containsIgnoreCase(tags, requireTag)) {
                skippedTag++;
                continue;
            }
            if (onlyRunning && !"running".equals(Json.str(r, "status"))) {
                skippedState++;
                continue;
            }
            String fid = type + "-" + vmid;
            List<String[]> candidates = new ArrayList<>();
            String source = "qemu".equals(type)
                    ? qemuIps(pveNode, vmid, candidates)
                    : lxcIps(pveNode, vmid, candidates);
            List<String[]> ips = selectIps(candidates);
            if (ips.isEmpty() && previousIps.containsKey(fid)) {
                ips = Collections.singletonList(new String[]{"cached", previousIps.get(fid)});
                source = "cache";
                fromCache++;
                LOG.warning(fid + " (" + name + "): no IP right now, keeping last known " + previousIps.get(fid));
            }
            if (ips.isEmpty()) {
                noIp++;
                LOG.warning(fid + " (" + name + "): no usable IP (source=" + source + ")");
                continue;
            }
            ImmutableRequisitionNode.Builder n = node(fid, name + labelSuffix);
            boolean first = true;
            for (String[] ip : ips) {
                InetAddress a = resolve(ip[1]);
                if (a != null) {
                    n.addInterface(iface(a, ip[0], first, Collections.emptyList()));
                    first = false;
                }
            }
            List<String> cats = new ArrayList<>();
            cats.add("qemu".equals(type) ? "Proxmox-VM" : "Proxmox-LXC");
            if (tagsAsCategories) {
                for (String t : tags) {
                    if (!t.equalsIgnoreCase(requireTag)) {
                        cats.add(t);
                    }
                }
            }
            addCategories(n, cats.toArray(new String[0]));
            n.addAsset("description", "Proxmox " + type.toUpperCase(Locale.ROOT) + " " + vmid + " on " + pveNode);
            n.addAsset("vendor", "Proxmox");
            if (r.get("maxcpu") != null) {
                n.addAsset("cpu", String.valueOf((long) Json.num(r, "maxcpu", 0)));
            }
            if (r.get("maxmem") != null) {
                n.addAsset("ram", ((long) Json.num(r, "maxmem", 0) / (1024 * 1024)) + " MB");
            }
            if (!tags.isEmpty()) {
                n.addAsset("comment", String.join(";", tags));
            }
            meta(n, "pve-vmid", String.valueOf(vmid));
            meta(n, "pve-node", pveNode);
            meta(n, "pve-type", type);
            meta(n, "pve-pool", Json.str(r, "pool"));
            meta(n, "pve-tags", String.join(";", tags));
            meta(n, "pve-ip-source", source);
            if (clusterName != null) {
                meta(n, "pve-cluster", clusterName);
            }
            req.addNode(n.build());
            kept++;
        }
        Requisition r = req.build();
        LOG.info("[" + foreignSource + "] VMs/CTs seen=" + seen + " kept=" + kept + " skipped(tag)=" + skippedTag
                + " skipped(state)=" + skippedState + " noIp=" + noIp + " fromCache=" + fromCache
                + " | nodes in requisition=" + r.getNodes().size());
        return r;
    }

    // ------------------------------------------------------------------ IP discovery

    private String qemuIps(String node, long vmid, List<String[]> out) {
        try {
            Map<String, Object> data = Json.map(api.get("/nodes/" + node + "/qemu/" + vmid + "/agent/network-get-interfaces"));
            for (Map<String, Object> ifc : Json.list(data.get("result"))) {
                for (Map<String, Object> a : Json.list(ifc.get("ip-addresses"))) {
                    if ("ipv4".equals(Json.str(a, "ip-address-type"))) {
                        out.add(new String[]{Json.str(ifc, "name"), Json.str(a, "ip-address")});
                    }
                }
            }
        } catch (ProxmoxException e) {
            LOG.fine("qemu " + vmid + ": guest agent unavailable: " + e.getMessage());
        }
        if (!out.isEmpty()) {
            return "guest-agent";
        }
        try {
            Map<String, Object> cfg = Json.map(api.get("/nodes/" + node + "/qemu/" + vmid + "/config"));
            for (String k : new java.util.TreeSet<>(cfg.keySet())) {
                if (k.startsWith("ipconfig")) {
                    String ip = cidrIp(kv(String.valueOf(cfg.get(k))).get("ip"));
                    if (ip != null) {
                        out.add(new String[]{"net" + k.substring("ipconfig".length()), ip});
                    }
                }
            }
        } catch (ProxmoxException e) {
            LOG.fine("qemu " + vmid + ": config unavailable: " + e.getMessage());
        }
        return out.isEmpty() ? "none" : "cloud-init";
    }

    private String lxcIps(String node, long vmid, List<String[]> out) {
        try {
            for (Map<String, Object> ifc : Json.list(api.get("/nodes/" + node + "/lxc/" + vmid + "/interfaces"))) {
                String ip = cidrIp(Json.str(ifc, "inet"));
                if (ip != null) {
                    out.add(new String[]{Json.str(ifc, "name"), ip});
                }
            }
        } catch (ProxmoxException e) {
            LOG.fine("lxc " + vmid + ": interfaces unavailable: " + e.getMessage());
        }
        if (!out.isEmpty()) {
            return "lxc-interfaces";
        }
        try {
            Map<String, Object> cfg = Json.map(api.get("/nodes/" + node + "/lxc/" + vmid + "/config"));
            for (String k : new java.util.TreeSet<>(cfg.keySet())) {
                if (k.matches("net\\d+")) {
                    Map<String, String> kv = kv(String.valueOf(cfg.get(k)));
                    String ip = cidrIp(kv.get("ip"));
                    if (ip != null) {
                        out.add(new String[]{kv.getOrDefault("name", k), ip});
                    }
                }
            }
        } catch (ProxmoxException e) {
            LOG.fine("lxc " + vmid + ": config unavailable: " + e.getMessage());
        }
        return out.isEmpty() ? "none" : "lxc-config";
    }

    /** Filters candidate (iface, ip) pairs; the first one kept becomes the primary interface. */
    List<String[]> selectIps(List<String[]> candidates) {
        List<String[]> kept = new ArrayList<>();
        Set<String> seenIps = new LinkedHashSet<>();
        for (String[] c : candidates) {
            String ifName = c[0] == null ? "" : c[0];
            if (excludes.stream().anyMatch(pt -> pt.matcher(ifName).matches())) {
                continue;
            }
            InetAddress a = literal(c[1]);
            if (a == null || a.isLoopbackAddress() || a.isLinkLocalAddress() || a.isAnyLocalAddress()
                    || !seenIps.add(a.getHostAddress())) {
                continue;
            }
            if (!networks.isEmpty() && networks.stream().noneMatch(n -> n.contains(a))) {
                continue;
            }
            kept.add(new String[]{ifName, a.getHostAddress()});
            if (!allIps) {
                break;
            }
        }
        return kept;
    }

    // ------------------------------------------------------------------ builders

    private ImmutableRequisitionNode.Builder node(String fid, String label) {
        ImmutableRequisitionNode.Builder n = ImmutableRequisitionNode.newBuilder().setForeignId(fid).setNodeLabel(label);
        if (location != null) {
            n.setLocation(location);
        }
        if (scvAlias != null) {
            meta(n, "pve-scv-alias", scvAlias);
        }
        return n;
    }

    private static org.opennms.integration.api.v1.config.requisition.RequisitionInterface iface(
            InetAddress ip, String descr, boolean primary, List<String> services) {
        ImmutableRequisitionInterface.Builder b = ImmutableRequisitionInterface.newBuilder()
                .setIpAddress(ip)
                .setDescription(descr)
                .setSnmpPrimary(primary ? SnmpPrimaryType.PRIMARY : SnmpPrimaryType.NOT_ELIGIBLE);
        for (String s : services) {
            b.addMonitoredService(s);
        }
        return b.build();
    }

    private void addCategories(ImmutableRequisitionNode.Builder n, String... extra) {
        Set<String> all = new LinkedHashSet<>(categories);
        all.addAll(Arrays.asList(extra));
        for (String c : all) {
            n.addCategory(c);
        }
    }

    private static void meta(ImmutableRequisitionNode.Builder n, String key, String value) {
        if (value != null && !value.isEmpty()) {
            n.addMetaData(ImmutableRequisitionMetaData.newBuilder()
                    .setContext(META_CONTEXT).setKey(key).setValue(value).build());
        }
    }

    private List<String> clusterServices() {
        List<String> s = new ArrayList<>();
        if (addServices) {
            s.addAll(ProxmoxChecks.CLUSTER_SERVICES.keySet());
            if (ceph) {
                s.add(ProxmoxChecks.CEPH_SERVICE);
            }
        }
        return s;
    }

    // ------------------------------------------------------------------ small utilities

    static List<String> csv(String s) {
        List<String> out = new ArrayList<>();
        if (s != null) {
            for (String part : s.split(",")) {
                if (!part.trim().isEmpty()) {
                    out.add(part.trim());
                }
            }
        }
        return out;
    }

    static List<String> tags(String s) {
        List<String> out = new ArrayList<>();
        if (s != null) {
            for (String t : s.split("[;,]")) {
                if (!t.trim().isEmpty()) {
                    out.add(t.trim());
                }
            }
        }
        return out;
    }

    private static boolean containsIgnoreCase(List<String> l, String v) {
        return l.stream().anyMatch(x -> x.equalsIgnoreCase(v));
    }

    static Map<String, String> kv(String s) {
        Map<String, String> m = new LinkedHashMap<>();
        for (String part : s.split(",")) {
            int eq = part.indexOf('=');
            if (eq > 0) {
                m.put(part.substring(0, eq).trim(), part.substring(eq + 1).trim());
            }
        }
        return m;
    }

    static String cidrIp(String v) {
        if (v == null || v.isEmpty() || v.equals("dhcp") || v.equals("manual") || v.equals("auto")) {
            return null;
        }
        int slash = v.indexOf('/');
        return slash >= 0 ? v.substring(0, slash) : v;
    }

    static Pattern glob(String g) {
        StringBuilder b = new StringBuilder();
        for (char c : g.toCharArray()) {
            if (c == '*') {
                b.append(".*");
            } else if (c == '?') {
                b.append('.');
            } else {
                b.append(Pattern.quote(String.valueOf(c)));
            }
        }
        return Pattern.compile(b.toString());
    }

    /** Parses an IP literal without any DNS lookup. */
    static InetAddress literal(String ip) {
        if (ip == null || !ip.matches("[0-9a-fA-F:.]+") || (!ip.contains(".") && !ip.contains(":"))) {
            return null;
        }
        try {
            return InetAddress.getByName(ip);
        } catch (UnknownHostException e) {
            return null;
        }
    }

    /** IP literal, or a DNS name resolved once (API host). */
    static InetAddress resolve(String hostOrIp) {
        if (hostOrIp == null) {
            return null;
        }
        InetAddress a = literal(hostOrIp);
        if (a != null) {
            return a;
        }
        try {
            return InetAddress.getByName(hostOrIp);
        } catch (UnknownHostException e) {
            LOG.warning("Cannot resolve " + hostOrIp);
            return null;
        }
    }

    /** IPv4/IPv6 network in CIDR notation. */
    static final class Cidr {
        private final byte[] net;
        private final int bits;

        private Cidr(byte[] net, int bits) {
            this.net = net;
            this.bits = bits;
        }

        static Cidr parse(String s) {
            String[] parts = s.split("/");
            InetAddress a = literal(parts[0]);
            if (a == null) {
                throw new IllegalArgumentException("Invalid network: " + s);
            }
            int bits = parts.length > 1 ? Integer.parseInt(parts[1]) : a.getAddress().length * 8;
            return new Cidr(a.getAddress(), bits);
        }

        boolean contains(InetAddress a) {
            byte[] b = a.getAddress();
            if (b.length != net.length) {
                return false;
            }
            int full = bits / 8;
            int rest = bits % 8;
            for (int i = 0; i < full; i++) {
                if (b[i] != net[i]) {
                    return false;
                }
            }
            if (rest == 0) {
                return true;
            }
            int mask = (0xFF << (8 - rest)) & 0xFF;
            return (b[full] & mask) == (net[full] & mask);
        }
    }
}
