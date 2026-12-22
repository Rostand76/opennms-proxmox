package cm.third.opennms.proxmox;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** In-memory Proxmox API: path -> JSON of the "data" field, or an HTTP error code. */
public class FakeProxmoxApi implements ProxmoxApi {

    private final Map<String, String> json = new HashMap<>();
    private final Map<String, Integer> errors = new HashMap<>();
    private final Map<String, String> messages = new HashMap<>();
    public final List<String> calls = new ArrayList<>();

    public FakeProxmoxApi on(String path, String dataJson) {
        json.put(path, dataJson);
        errors.remove(path);
        return this;
    }

    /** Error with the message Proxmox would return (e.g. "No QEMU guest agent configured"). */
    public FakeProxmoxApi failWith(String path, int status, String message) {
        fail(path, status);
        messages.put(path, message);
        return this;
    }

    public FakeProxmoxApi fail(String path, int status) {
        errors.put(path, status);
        json.remove(path);
        return this;
    }

    @Override
    public Object get(String path) throws ProxmoxException {
        calls.add(path);
        if (errors.containsKey(path)) {
            throw new ProxmoxException(errors.get(path), "HTTP " + errors.get(path) + " on " + path
                    + (messages.containsKey(path) ? ": " + messages.get(path) : ""));
        }
        if (!json.containsKey(path)) {
            throw new ProxmoxException(500, "HTTP 500 on " + path + ": not simulated");
        }
        return Json.parse(json.get(path));
    }

    /** A 1-node cluster "THIRD-DLA" looking like pve01 in the lab. */
    public static FakeProxmoxApi lab() {
        return new FakeProxmoxApi()
            .on("/cluster/status", "[{\"type\":\"cluster\",\"name\":\"THIRD-DLA\",\"quorate\":1,\"nodes\":1},"
                + "{\"type\":\"node\",\"name\":\"pve01\",\"ip\":\"10.20.4.254\",\"online\":1}]")
            .on("/cluster/resources?type=vm", "["
                + "{\"type\":\"qemu\",\"vmid\":107,\"node\":\"pve01\",\"name\":\"Ubuntu-GNS3\",\"status\":\"running\",\"tags\":\"opennms;lab\",\"maxcpu\":4,\"maxmem\":8589934592},"
                + "{\"type\":\"qemu\",\"vmid\":114,\"node\":\"pve01\",\"name\":\"VM-MINION\",\"status\":\"running\",\"tags\":\"opennms\"},"
                + "{\"type\":\"qemu\",\"vmid\":104,\"node\":\"pve01\",\"name\":\"GLPI\",\"status\":\"running\"},"
                + "{\"type\":\"qemu\",\"vmid\":100,\"node\":\"pve01\",\"name\":\"cs-mgmt01\",\"status\":\"stopped\",\"tags\":\"opennms\"},"
                + "{\"type\":\"lxc\",\"vmid\":200,\"node\":\"pve01\",\"name\":\"ct-dns\",\"status\":\"running\",\"tags\":\"opennms\"},"
                + "{\"type\":\"qemu\",\"vmid\":9000,\"node\":\"pve01\",\"name\":\"tpl\",\"status\":\"stopped\",\"template\":1,\"tags\":\"opennms\"}]")
            .on("/nodes/pve01/qemu/107/agent/network-get-interfaces", "{\"result\":["
                + "{\"name\":\"lo\",\"ip-addresses\":[{\"ip-address\":\"127.0.0.1\",\"ip-address-type\":\"ipv4\"}]},"
                + "{\"name\":\"virbr0\",\"ip-addresses\":[{\"ip-address\":\"192.168.122.1\",\"ip-address-type\":\"ipv4\"}]},"
                + "{\"name\":\"ens18\",\"ip-addresses\":[{\"ip-address\":\"10.20.4.95\",\"ip-address-type\":\"ipv4\"},"
                + "{\"ip-address\":\"fe80::1\",\"ip-address-type\":\"ipv6\"}]}]}")
            .fail("/nodes/pve01/qemu/114/agent/network-get-interfaces", 500)
            .on("/nodes/pve01/qemu/114/config", "{\"ipconfig0\":\"ip=10.20.4.114/24,gw=10.20.4.1\"}")
            .on("/nodes/pve01/lxc/200/interfaces", "[{\"name\":\"lo\",\"inet\":\"127.0.0.1/8\"},{\"name\":\"eth0\",\"inet\":\"10.20.4.53/24\"}]");
    }
}
