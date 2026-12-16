package cm.third.opennms.proxmox;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.opennms.integration.api.v1.config.poller.AddressRange;
import org.opennms.integration.api.v1.config.poller.Downtime;
import org.opennms.integration.api.v1.config.poller.Monitor;
import org.opennms.integration.api.v1.config.poller.Package;
import org.opennms.integration.api.v1.config.poller.Parameter;
import org.opennms.integration.api.v1.config.poller.PollerConfigurationExtension;
import org.opennms.integration.api.v1.config.poller.Rrd;
import org.opennms.integration.api.v1.config.poller.Service;

/**
 * Ships the "proxmox" poller package: every Proxmox-* service added by the requisition provider
 * is polled by {@link ProxmoxMonitor} without editing poller-configuration.xml.
 * Settings come from $OPENNMS_HOME/etc/cm.third.opennms.proxmox.cfg.
 */
public class ProxmoxPollerConfiguration implements PollerConfigurationExtension {

    private final long intervalMs;
    private final List<Parameter> common;

    public ProxmoxPollerConfiguration(long intervalMs, boolean verifyTls, double storageThreshold,
                                      double zfsThreshold, double backupWindowHours) {
        this.intervalMs = intervalMs;
        this.common = Arrays.asList(
                param(ProxmoxSettings.VERIFY_TLS, String.valueOf(verifyTls)),
                param("storage-threshold", String.valueOf(storageThreshold)),
                param("zfs-threshold", String.valueOf(zfsThreshold)),
                param("backup-window-hours", String.valueOf(backupWindowHours)));
    }

    @Override
    public List<Package> getPackages() {
        List<Service> services = new ArrayList<>();
        for (Map.Entry<String, String> e : ProxmoxChecks.allServices().entrySet()) {
            List<Parameter> params = new ArrayList<>(common);
            params.add(param(ProxmoxChecks.CHECK, e.getValue()));
            services.add(service(e.getKey(), intervalMs, params));
        }
        return Collections.singletonList(new Package() {
            @Override public String getName() { return "proxmox"; }
            @Override public String getFilter() { return "IPADDR != '0.0.0.0'"; }
            @Override public List<String> getSpecifics() { return Collections.emptyList(); }
            @Override public List<AddressRange> getIncludeRanges() {
                return Arrays.asList(range("1.1.1.1", "254.254.254.254"),
                        range("::1", "ffff:ffff:ffff:ffff:ffff:ffff:ffff:ffff"));
            }
            @Override public List<AddressRange> getExcludeRanges() { return Collections.emptyList(); }
            @Override public Rrd getRrd() {
                return new Rrd() {
                    @Override public int getStep() { return 300; }
                    @Override public List<String> getRras() {
                        return Arrays.asList("RRA:AVERAGE:0.5:1:2016", "RRA:AVERAGE:0.5:12:1488",
                                "RRA:AVERAGE:0.5:288:366", "RRA:MAX:0.5:288:366", "RRA:MIN:0.5:288:366");
                    }
                };
            }
            @Override public List<Service> getServices() { return services; }
            @Override public List<String> getOutageCalendars() { return Collections.emptyList(); }
            @Override public List<Downtime> getDowntimes() {
                return Arrays.asList(
                        downtime(0, 300_000L, 30_000L, null),
                        downtime(300_000L, 43_200_000L, 300_000L, null),
                        downtime(43_200_000L, 432_000_000L, 600_000L, null),
                        downtime(432_000_000L, null, null, Downtime.DeletingMode.MANAGED));
            }
        });
    }

    @Override
    public List<Monitor> getMonitors() {
        List<Monitor> monitors = new ArrayList<>();
        for (String name : ProxmoxChecks.allServices().keySet()) {
            monitors.add(new Monitor() {
                @Override public String getService() { return name; }
                @Override public String getClassName() { return ProxmoxMonitor.class.getCanonicalName(); }
                @Override public List<Parameter> getParameters() { return Collections.emptyList(); }
            });
        }
        return monitors;
    }

    // ------------------------------------------------------------------ small model implementations

    static Parameter param(String k, String v) {
        return new Parameter() {
            @Override public String getKey() { return k; }
            @Override public String getValue() { return v; }
        };
    }

    private static Service service(String name, long interval, List<Parameter> params) {
        return new Service() {
            @Override public String getName() { return name; }
            @Override public long getInterval() { return interval; }
            @Override public List<Parameter> getParameters() { return params; }
        };
    }

    private static AddressRange range(String begin, String end) {
        return new AddressRange() {
            @Override public String getBegin() { return begin; }
            @Override public String getEnd() { return end; }
        };
    }

    private static Downtime downtime(long beginMs, Long endMs, Long intervalMs, Downtime.DeletingMode delete) {
        return new Downtime() {
            @Override public Duration getBegin() { return Duration.ofMillis(beginMs); }
            @Override public Optional<Duration> getEnd() {
                return endMs == null ? Optional.empty() : Optional.of(Duration.ofMillis(endMs));
            }
            @Override public Optional<DeletingMode> getDelete() { return Optional.ofNullable(delete); }
            @Override public Optional<Long> getInterval() { return Optional.ofNullable(intervalMs); }
        };
    }
}
