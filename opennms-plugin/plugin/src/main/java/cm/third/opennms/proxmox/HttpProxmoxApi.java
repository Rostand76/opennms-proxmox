package cm.third.opennms.proxmox;

import java.io.IOException;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.List;
import java.util.Map;
import java.util.logging.Logger;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.TrustManager;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.X509ExtendedTrustManager;

/** {@link ProxmoxApi} over HTTPS with an API token (java.net.http, no dependency). */
public class HttpProxmoxApi implements ProxmoxApi {

    private static final Logger LOG = Logger.getLogger(HttpProxmoxApi.class.getName());

    private final ProxmoxSettings settings;
    private final HttpClient client;
    private final List<String> hosts;
    /** Index of the host that answered last: the next call starts there. */
    private volatile int current;

    public HttpProxmoxApi(ProxmoxSettings settings) {
        this.settings = settings;
        this.hosts = settings.getHosts();
        HttpClient.Builder b = HttpClient.newBuilder().connectTimeout(settings.getTimeout());
        if (!settings.isVerifyTls()) {
            b.sslContext(trustAll());
            SSLParameters params = new SSLParameters();
            params.setEndpointIdentificationAlgorithm(null); // self-signed PVE certificates
            b.sslParameters(params);
        }
        this.client = b.build();
    }

    static String baseUrl(String host, int port) {
        String h = host.contains(":") && !host.startsWith("[") ? "[" + host + "]" : host;
        return "https://" + h + ":" + port + "/api2/json";
    }

    @Override
    public String currentHost() {
        return hosts.get(current);
    }

    /**
     * Tries the hosts in order, starting with the last one that answered.
     * Only network errors fail over: an HTTP answer (401, 403, 500...) or a rejected certificate
     * comes from a reachable node and would be the same on the others.
     */
    @Override
    public Object get(String path) throws ProxmoxException {
        int start = current;
        ProxmoxException last = null;
        for (int i = 0; i < hosts.size(); i++) {
            int idx = (start + i) % hosts.size();
            String host = hosts.get(idx);
            try {
                Object data = get(host, path);
                if (idx != current) {
                    current = idx;
                }
                return data;
            } catch (ProxmoxException e) {
                if (!e.isUnreachable()) {
                    throw e;
                }
                last = e;
                if (i + 1 < hosts.size()) {
                    LOG.warning("Proxmox: " + host + " unreachable, failing over to " + hosts.get((idx + 1) % hosts.size()));
                }
            }
        }
        if (hosts.size() > 1) {
            throw new ProxmoxException("No reachable Proxmox node (" + String.join(", ", hosts) + "): " + last.getMessage(), last);
        }
        throw last;
    }

    private Object get(String host, String path) throws ProxmoxException {
        HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl(host, settings.getPort()) + path))
                .timeout(settings.getTimeout())
                .header("Authorization", "PVEAPIToken=" + settings.getTokenId() + "=" + settings.getTokenSecret())
                .header("Accept", "application/json")
                .GET().build();
        HttpResponse<String> resp;
        try {
            resp = client.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (javax.net.ssl.SSLException e) {
            throw new ProxmoxException("TLS error with " + host + ":" + settings.getPort() + " (" + e.getMessage()
                    + "). Self-signed Proxmox certificate? Set verify-tls=false or install a trusted certificate.", e);
        } catch (IOException e) {
            throw ProxmoxException.unreachable("Cannot reach " + host + ":" + settings.getPort() + " (" + e + ")", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ProxmoxException("Interrupted", e);
        }
        String body = resp.body() == null ? "" : resp.body();
        if (resp.statusCode() != 200) {
            String msg = resp.headers().firstValue("x-proxmox-error").orElse(null);
            if (msg == null) {
                try {
                    Object o = Json.parse(body);
                    msg = Json.str(Json.map(o), "message");
                } catch (RuntimeException ignored) {
                    // not JSON
                }
            }
            throw new ProxmoxException(resp.statusCode(), "HTTP " + resp.statusCode() + " on " + path
                    + (msg != null ? ": " + msg.trim() : ""));
        }
        try {
            Map<String, Object> root = Json.map(Json.parse(body));
            return root.get("data");
        } catch (IllegalArgumentException e) {
            throw new ProxmoxException("Invalid JSON from " + path, e);
        }
    }

    /**
     * Trust-all context for self-signed Proxmox certificates (verify-tls=false).
     * An X509ExtendedTrustManager is required: a plain X509TrustManager gets wrapped by the JDK,
     * which would still enforce the host name check.
     */
    private static SSLContext trustAll() {
        try {
            TrustManager[] tm = {new X509ExtendedTrustManager() {
                @Override public void checkClientTrusted(X509Certificate[] c, String a) { }
                @Override public void checkServerTrusted(X509Certificate[] c, String a) { }
                @Override public void checkClientTrusted(X509Certificate[] c, String a, Socket s) { }
                @Override public void checkServerTrusted(X509Certificate[] c, String a, Socket s) { }
                @Override public void checkClientTrusted(X509Certificate[] c, String a, SSLEngine e) { }
                @Override public void checkServerTrusted(X509Certificate[] c, String a, SSLEngine e) { }
                @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
            }};
            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(null, tm, new SecureRandom());
            return ctx;
        } catch (Exception e) {
            throw new IllegalStateException("Cannot build TLS context", e);
        }
    }
}
