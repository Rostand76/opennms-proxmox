package cm.third.opennms.proxmox;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.time.Duration;
import java.util.concurrent.Executors;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;

import org.junit.Test;

import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;

/** Real HTTPS round trips against a local server using a self-signed certificate (test-pve.p12). */
public class HttpProxmoxApiTest {

    private static final String[] AUTH = new String[1];

    private static HttpsServer start() throws Exception {
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (InputStream in = HttpProxmoxApiTest.class.getResourceAsStream("/test-pve.p12")) {
            ks.load(in, "changeit".toCharArray());
        }
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, "changeit".toCharArray());
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(kmf.getKeyManagers(), null, null);
        HttpsServer srv = HttpsServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        srv.setHttpsConfigurator(new HttpsConfigurator(ctx));
        srv.setExecutor(Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r);
            t.setDaemon(true);
            return t;
        }));
        srv.createContext("/api2/json/", ex -> {
            AUTH[0] = ex.getRequestHeaders().getFirst("Authorization");
            String path = ex.getRequestURI().toString();
            int code = 200;
            String body;
            if (path.endsWith("/version")) {
                body = "{\"data\":{\"version\":\"8.4.1\"}}";
            } else {
                code = 403;
                ex.getResponseHeaders().add("x-proxmox-error", "Permission check failed (/, Sys.Audit)");
                body = "{\"data\":null}";
            }
            byte[] b = body.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(code, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        srv.start();
        return srv;
    }

    private static ProxmoxApi api(int port, boolean verify) {
        return new HttpProxmoxApi(new ProxmoxSettings("127.0.0.1", port, "opennms@pve!import", "s3cr3t", verify, Duration.ofSeconds(5)));
    }

    @Test
    public void selfSignedAcceptedOnlyWhenVerificationIsOff() throws Exception {
        HttpsServer srv = start();
        try {
            int port = srv.getAddress().getPort();
            assertEquals("8.4.1", Json.str(Json.map(api(port, false).get("/version")), "version"));
            assertEquals("PVEAPIToken=opennms@pve!import=s3cr3t", AUTH[0]);
            try {
                api(port, true).get("/version");
                fail("self-signed certificate must be rejected with verify-tls=true");
            } catch (ProxmoxException e) {
                assertTrue(e.getMessage(), e.getMessage().contains("verify-tls=false"));
            }
        } finally {
            srv.stop(0);
        }
    }

    @Test
    public void proxmoxErrorMessageIsReported() throws Exception {
        HttpsServer srv = start();
        try {
            api(srv.getAddress().getPort(), false).get("/cluster/tasks");
            fail();
        } catch (ProxmoxException e) {
            assertEquals(403, e.getStatus());
            assertTrue(e.getMessage(), e.getMessage().contains("Sys.Audit"));
        } finally {
            srv.stop(0);
        }
    }

    @Test
    public void unreachableHost() {
        try {
            api(1, false).get("/version");
            fail();
        } catch (ProxmoxException e) {
            assertEquals(-1, e.getStatus());
            assertTrue(e.getMessage(), e.getMessage().startsWith("Cannot reach"));
        }
    }

}
