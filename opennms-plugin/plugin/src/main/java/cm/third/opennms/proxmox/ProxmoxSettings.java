package cm.third.opennms.proxmox;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Connection settings, read from requisition URL or poller parameters. */
public final class ProxmoxSettings {

    public static final String HOST = "host";
    public static final String PORT = "port";
    public static final String TOKEN_ID = "token-id";
    public static final String TOKEN_SECRET = "token-secret";
    public static final String VERIFY_TLS = "verify-tls";
    public static final String TIMEOUT = "timeout";
    /** Extra entry points tried after "host" when it is unreachable (discovered cluster nodes). */
    public static final String FALLBACK_HOSTS = "fallback-hosts";

    private final List<String> hosts;
    private final int port;
    private final String tokenId;
    private final String tokenSecret;
    private final boolean verifyTls;
    private final Duration timeout;

    public ProxmoxSettings(String host, int port, String tokenId, String tokenSecret, boolean verifyTls, Duration timeout) {
        this(Collections.singletonList(host), port, tokenId, tokenSecret, verifyTls, timeout);
    }

    public ProxmoxSettings(List<String> hosts, int port, String tokenId, String tokenSecret, boolean verifyTls, Duration timeout) {
        if (hosts == null || hosts.isEmpty()) {
            throw new IllegalArgumentException("Missing parameter: " + HOST);
        }
        this.hosts = Collections.unmodifiableList(new ArrayList<>(hosts));
        this.port = port;
        this.tokenId = tokenId;
        this.tokenSecret = tokenSecret;
        this.verifyTls = verifyTls;
        this.timeout = timeout;
    }

    public static ProxmoxSettings from(Map<String, String> p, String defaultHost) {
        // "host" may list several entry points; discovered nodes come after them
        Set<String> hosts = new LinkedHashSet<>(splitHosts(p.get(HOST)));
        if (hosts.isEmpty() && defaultHost != null) {
            hosts.add(defaultHost);
        }
        if (hosts.isEmpty()) {
            throw new IllegalArgumentException("Missing parameter: " + HOST);
        }
        if (boolParam(p, "discover-nodes", true)) {
            hosts.addAll(splitHosts(p.get(FALLBACK_HOSTS)));
        }
        String tokenId = blankToNull(p.get(TOKEN_ID));
        String secret = blankToNull(p.get(TOKEN_SECRET));
        if (tokenId == null || secret == null) {
            throw new IllegalArgumentException("Missing Proxmox API token: set scv-alias (recommended) or token-id/token-secret");
        }
        return new ProxmoxSettings(new ArrayList<>(hosts),
                intParam(p, PORT, 8006),
                tokenId, secret,
                boolParam(p, VERIFY_TLS, true),
                Duration.ofMillis(intParam(p, TIMEOUT, 15000)));
    }

    /** First (configured) entry point. */
    public String getHost() { return hosts.get(0); }
    /** Every entry point, in the order they are tried. */
    public List<String> getHosts() { return hosts; }
    public int getPort() { return port; }
    public String getTokenId() { return tokenId; }
    public String getTokenSecret() { return tokenSecret; }
    public boolean isVerifyTls() { return verifyTls; }
    public Duration getTimeout() { return timeout; }

    // ------------------------------------------------------------------ helpers shared by the plugin

    /** Splits "a, b;c" into host names, ignoring blanks. */
    static List<String> splitHosts(String s) {
        List<String> out = new ArrayList<>();
        if (s != null) {
            for (String h : s.split("[,;\\s]+")) {
                if (!h.trim().isEmpty()) {
                    out.add(h.trim());
                }
            }
        }
        return out;
    }

    static String blankToNull(String s) {
        return s == null || s.trim().isEmpty() ? null : s.trim();
    }

    static int intParam(Map<String, String> p, String key, int def) {
        String v = blankToNull(p.get(key));
        if (v == null) {
            return def;
        }
        try {
            return Integer.parseInt(v);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Parameter " + key + " must be an integer: " + v);
        }
    }

    static double doubleParam(Map<String, String> p, String key, double def) {
        String v = blankToNull(p.get(key));
        if (v == null) {
            return def;
        }
        try {
            return Double.parseDouble(v);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Parameter " + key + " must be a number: " + v);
        }
    }

    static boolean boolParam(Map<String, String> p, String key, boolean def) {
        String v = blankToNull(p.get(key));
        if (v == null) {
            return def;
        }
        return v.equalsIgnoreCase("true") || v.equals("1") || v.equalsIgnoreCase("yes") || v.equalsIgnoreCase("on");
    }

    @Override
    public String toString() {
        // never print the secret
        return "ProxmoxSettings[" + String.join(",", hosts) + ":" + port + ", token=" + tokenId + ", verifyTls=" + verifyTls + "]";
    }
}
