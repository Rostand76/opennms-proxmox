package cm.third.opennms.proxmox;

import java.time.Duration;
import java.util.Map;

/** Connection settings, read from requisition URL or poller parameters. */
public final class ProxmoxSettings {

    public static final String HOST = "host";
    public static final String PORT = "port";
    public static final String TOKEN_ID = "token-id";
    public static final String TOKEN_SECRET = "token-secret";
    public static final String VERIFY_TLS = "verify-tls";
    public static final String TIMEOUT = "timeout";

    private final String host;
    private final int port;
    private final String tokenId;
    private final String tokenSecret;
    private final boolean verifyTls;
    private final Duration timeout;

    public ProxmoxSettings(String host, int port, String tokenId, String tokenSecret, boolean verifyTls, Duration timeout) {
        this.host = host;
        this.port = port;
        this.tokenId = tokenId;
        this.tokenSecret = tokenSecret;
        this.verifyTls = verifyTls;
        this.timeout = timeout;
    }

    public static ProxmoxSettings from(Map<String, String> p, String defaultHost) {
        String host = blankToNull(p.get(HOST));
        if (host == null) {
            host = defaultHost;
        }
        if (host == null) {
            throw new IllegalArgumentException("Missing parameter: " + HOST);
        }
        String tokenId = blankToNull(p.get(TOKEN_ID));
        String secret = blankToNull(p.get(TOKEN_SECRET));
        if (tokenId == null || secret == null) {
            throw new IllegalArgumentException("Missing Proxmox API token: set scv-alias (recommended) or token-id/token-secret");
        }
        return new ProxmoxSettings(host,
                intParam(p, PORT, 8006),
                tokenId, secret,
                boolParam(p, VERIFY_TLS, true),
                Duration.ofMillis(intParam(p, TIMEOUT, 15000)));
    }

    public String getHost() { return host; }
    public int getPort() { return port; }
    public String getTokenId() { return tokenId; }
    public String getTokenSecret() { return tokenSecret; }
    public boolean isVerifyTls() { return verifyTls; }
    public Duration getTimeout() { return timeout; }

    // ------------------------------------------------------------------ helpers shared by the plugin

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
        return "ProxmoxSettings[" + host + ":" + port + ", token=" + tokenId + ", verifyTls=" + verifyTls + "]";
    }
}
