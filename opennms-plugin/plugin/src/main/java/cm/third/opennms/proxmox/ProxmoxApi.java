package cm.third.opennms.proxmox;

/** Read-only access to the Proxmox VE API (returns the content of the "data" field). */
public interface ProxmoxApi {

    /**
     * @param path API path below /api2/json, e.g. "/cluster/resources?type=vm"
     * @return the parsed "data" field (Map, List, String, Number, Boolean or null)
     */
    Object get(String path) throws ProxmoxException;

    /** Host that answered the last call (after a failover), or null when unknown. */
    default String currentHost() {
        return null;
    }
}
