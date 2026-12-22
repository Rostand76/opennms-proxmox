package cm.third.opennms.proxmox;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.HashMap;
import java.util.Map;

import org.junit.Test;

public class ProxmoxHealthTest {

    private static final long NOW = 1_800_000_000L;

    private static ProxmoxHealth.Result run(FakeProxmoxApi api, String check, String... kv) throws Exception {
        Map<String, String> p = new HashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            p.put(kv[i], kv[i + 1]);
        }
        return new ProxmoxHealth(api, p, NOW).run(check);
    }

    private static final String CLUSTER_OK = "[{\"type\":\"cluster\",\"name\":\"C\",\"quorate\":1},"
            + "{\"type\":\"node\",\"name\":\"a\",\"online\":1},{\"type\":\"node\",\"name\":\"b\",\"online\":1}]";

    @Test
    public void quorum() throws Exception {
        ProxmoxHealth.Result r = run(new FakeProxmoxApi().on("/cluster/status", CLUSTER_OK), "quorum");
        assertTrue(r.reason, r.up);
        assertEquals(2, r.properties.get("nodes-online"));
        r = run(new FakeProxmoxApi().on("/cluster/status", "[{\"type\":\"cluster\",\"name\":\"C\",\"quorate\":0},"
                + "{\"type\":\"node\",\"name\":\"a\",\"online\":1},{\"type\":\"node\",\"name\":\"b\",\"online\":0}]"), "quorum");
        assertFalse(r.up);
        assertTrue(r.reason.contains("LOST QUORUM"));
        r = run(new FakeProxmoxApi().on("/cluster/status", "[{\"type\":\"cluster\",\"name\":\"C\",\"quorate\":1},"
                + "{\"type\":\"node\",\"name\":\"a\",\"online\":1},{\"type\":\"node\",\"name\":\"b\",\"online\":0}]"), "quorum");
        assertFalse(r.up);
        assertTrue(r.reason.contains("b"));
        assertTrue(run(new FakeProxmoxApi().on("/cluster/status", "[{\"type\":\"node\",\"name\":\"a\",\"online\":1}]"), "quorum").up);
    }

    @Test
    public void ha() throws Exception {
        FakeProxmoxApi api = new FakeProxmoxApi().on("/cluster/ha/status/current", "["
                + "{\"id\":\"quorum\",\"type\":\"quorum\",\"status\":\"OK\",\"quorate\":1},"
                + "{\"type\":\"service\",\"sid\":\"vm:100\",\"state\":\"started\",\"node\":\"a\"},"
                + "{\"type\":\"service\",\"sid\":\"vm:101\",\"state\":\"error\",\"node\":\"b\"}]");
        ProxmoxHealth.Result r = run(api, "ha");
        assertFalse(r.up);
        assertTrue(r.reason, r.reason.contains("vm:101 error on b"));
        assertTrue(run(new FakeProxmoxApi().on("/cluster/ha/status/current", "[]"), "ha").up);
    }

    @Test
    public void storageThresholdAndSharedDedup() throws Exception {
        String storages = "["
                + "{\"storage\":\"local\",\"node\":\"a\",\"disk\":50,\"maxdisk\":100,\"status\":\"available\"},"
                + "{\"storage\":\"nfs\",\"node\":\"a\",\"disk\":90,\"maxdisk\":100,\"shared\":1,\"status\":\"available\"},"
                + "{\"storage\":\"nfs\",\"node\":\"b\",\"disk\":90,\"maxdisk\":100,\"shared\":1,\"status\":\"available\"}]";
        ProxmoxHealth.Result r = run(new FakeProxmoxApi().on("/cluster/resources?type=storage", storages), "storage");
        assertFalse(r.up);
        assertEquals("storage above 85% or unavailable: nfs 90.0%", r.reason);
        assertEquals(90.0, r.properties.get("storage-max-pct"));
        assertTrue(run(new FakeProxmoxApi().on("/cluster/resources?type=storage", storages), "storage",
                "storage-threshold", "95").up);
        assertTrue(run(new FakeProxmoxApi().on("/cluster/resources?type=storage", storages), "storage",
                "storage-exclude", "nfs").up);
        assertFalse(run(new FakeProxmoxApi().on("/cluster/resources?type=storage",
                "[{\"storage\":\"pbs\",\"node\":\"a\",\"status\":\"unknown\"}]"), "storage").up);
    }

    @Test
    public void storageInvisibleToTokenIsNotReportedAsHealthy() throws Exception {
        // Seen on a lab PVE 8.4 whose role lacked Datastore.Audit: the API returns an empty list
        ProxmoxHealth.Result r = run(new FakeProxmoxApi().on("/cluster/resources?type=storage", "[]"), "storage");
        assertFalse(r.up);
        assertTrue(r.reason, r.reason.contains("Datastore.Audit"));
    }

    @Test
    public void backupWindowAndWarnings() throws Exception {
        String tasks = "["
                + "{\"type\":\"vzdump\",\"node\":\"a\",\"id\":\"\",\"status\":\"OK\",\"starttime\":" + (NOW - 3600) + ",\"endtime\":" + (NOW - 3000) + "},"
                + "{\"type\":\"vzdump\",\"node\":\"a\",\"id\":\"105\",\"status\":\"WARNINGS: 1\",\"starttime\":" + (NOW - 3600) + ",\"endtime\":" + (NOW - 3000) + "},"
                + "{\"type\":\"vzdump\",\"node\":\"b\",\"id\":\"\",\"status\":\"job errors\",\"starttime\":" + (NOW - 200000) + ",\"endtime\":" + (NOW - 199000) + "},"
                + "{\"type\":\"qmstart\",\"node\":\"a\",\"status\":\"failed\",\"starttime\":" + NOW + ",\"endtime\":" + NOW + "}]";
        ProxmoxHealth.Result r = run(new FakeProxmoxApi().on("/cluster/tasks", tasks), "backup");
        assertTrue(r.reason, r.up);                       // old failure outside 24h, warnings tolerated
        assertEquals(2, r.properties.get("backups-ok"));
        assertFalse(run(new FakeProxmoxApi().on("/cluster/tasks", tasks), "backup", "backup-window-hours", "72").up);
        assertFalse(run(new FakeProxmoxApi().on("/cluster/tasks", tasks), "backup", "backup-warnings-down", "true").up);
    }

    @Test
    public void replication() throws Exception {
        FakeProxmoxApi api = new FakeProxmoxApi().on("/cluster/status", CLUSTER_OK)
                .on("/nodes/a/replication", "[{\"id\":\"100-0\",\"fail_count\":0}]")
                .on("/nodes/b/replication", "[{\"id\":\"101-0\",\"fail_count\":3,\"error\":\"no space\"}]");
        ProxmoxHealth.Result r = run(api, "replication");
        assertFalse(r.up);
        assertTrue(r.reason, r.reason.contains("101-0 (3 failures: no space)"));
    }

    @Test
    public void cephNodeZfsApi() throws Exception {
        assertTrue(run(new FakeProxmoxApi().on("/cluster/ceph/status", "{\"health\":{\"status\":\"HEALTH_WARN\"}}"), "ceph").up);
        assertFalse(run(new FakeProxmoxApi().on("/cluster/ceph/status", "{\"health\":{\"status\":\"HEALTH_ERR\"}}"), "ceph").up);

        ProxmoxHealth.Result n = run(new FakeProxmoxApi().on("/nodes/pve01/status",
                "{\"uptime\":864000,\"cpu\":0.125,\"memory\":{\"used\":4,\"total\":16}}"), "node", "pve-node", "pve01");
        assertTrue(n.up);
        assertEquals(25.0, n.properties.get("mem-pct"));
        assertEquals(12.5, n.properties.get("cpu-pct"));

        assertFalse(run(new FakeProxmoxApi().on("/nodes/pve01/disks/zfs",
                "[{\"name\":\"rpool\",\"health\":\"DEGRADED\",\"size\":100,\"alloc\":10}]"), "zfs", "pve-node", "pve01").up);
        assertTrue(run(new FakeProxmoxApi().on("/nodes/pve01/disks/zfs", "[]"), "zfs", "pve-node", "pve01").up);
        assertTrue(run(new FakeProxmoxApi().on("/version", "{\"version\":\"8.4.1\"}"), "api").reason.contains("8.4.1"));
    }

    @Test(expected = IllegalArgumentException.class)
    public void unknownCheck() throws Exception {
        run(new FakeProxmoxApi(), "nope");
    }
}
