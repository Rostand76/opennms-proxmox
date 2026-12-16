package cm.third.opennms.proxmox;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import java.util.logging.Logger;

import org.opennms.integration.api.v1.pollers.PollerRequest;
import org.opennms.integration.api.v1.pollers.PollerResult;
import org.opennms.integration.api.v1.pollers.ServicePoller;
import org.opennms.integration.api.v1.pollers.Status;
import org.opennms.integration.api.v1.pollers.immutables.ImmutablePollerResult;

/**
 * Service poller for Proxmox VE health. The "check" parameter selects what is verified:
 * api, quorum, ha, storage, backup, replication, ceph, node, zfs.
 * Runs on the Core or on a Minion.
 */
public class ProxmoxMonitor implements ServicePoller {

    private static final Logger LOG = Logger.getLogger(ProxmoxMonitor.class.getName());

    private final Function<ProxmoxSettings, ProxmoxApi> apiFactory;

    public ProxmoxMonitor() {
        this(HttpProxmoxApi::new);
    }

    public ProxmoxMonitor(Function<ProxmoxSettings, ProxmoxApi> apiFactory) {
        this.apiFactory = Objects.requireNonNull(apiFactory);
    }

    @Override
    public CompletableFuture<PollerResult> poll(PollerRequest request) {
        Map<String, String> attrs = new HashMap<>(request.getPollerAttributes());
        String check = attrs.get(ProxmoxChecks.CHECK);
        if (check == null) {
            check = ProxmoxChecks.allServices().get(request.getServiceName());
        }
        long start = System.nanoTime();
        PollerResult result;
        try {
            String host = request.getAddress() == null ? null : request.getAddress().getHostAddress();
            ProxmoxApi api = apiFactory.apply(ProxmoxSettings.from(attrs, host));
            ProxmoxHealth.Result r = new ProxmoxHealth(api, attrs, Instant.now().getEpochSecond()).run(check);
            double ms = (System.nanoTime() - start) / 1_000_000.0;
            ImmutablePollerResult.Builder b = ImmutablePollerResult.newBuilder()
                    .setStatus(r.up ? Status.Up : Status.Down)
                    .addProperty(PollerResult.PROPERTY_RESPONSE_TIME, ms);
            if (!r.up) {
                b.setReason(r.reason);
            }
            r.properties.forEach(b::addProperty);
            result = b.build();
            LOG.fine(request.getServiceName() + " on " + request.getAddress() + ": " + r);
        } catch (ProxmoxException e) {
            result = down("Proxmox API: " + e.getMessage());
        } catch (IllegalArgumentException e) {
            result = down("Configuration: " + e.getMessage());
        } catch (RuntimeException e) {
            result = down("Unexpected error: " + e);
        }
        return CompletableFuture.completedFuture(result);
    }

    private static PollerResult down(String reason) {
        return ImmutablePollerResult.newBuilder().setStatus(Status.Down).setReason(reason).build();
    }
}
