package cm.third.opennms.proxmox;

/** Error returned by, or while talking to, the Proxmox VE API. */
public class ProxmoxException extends Exception {

    private static final long serialVersionUID = 1L;

    private final int status;
    private final boolean unreachable;

    public ProxmoxException(int status, String message) {
        super(message);
        this.status = status;
        this.unreachable = false;
    }

    public ProxmoxException(String message, Throwable cause) {
        this(message, cause, false);
    }

    private ProxmoxException(String message, Throwable cause, boolean unreachable) {
        super(message, cause);
        this.status = -1;
        this.unreachable = unreachable;
    }

    /** Network error (refused, timeout, no route): the next node of the cluster may answer. */
    public static ProxmoxException unreachable(String message, Throwable cause) {
        return new ProxmoxException(message, cause, true);
    }

    /** HTTP status, or -1 for a transport error. */
    public int getStatus() {
        return status;
    }

    /** True when the host could not be reached at all (failover candidate). */
    public boolean isUnreachable() {
        return unreachable;
    }
}
