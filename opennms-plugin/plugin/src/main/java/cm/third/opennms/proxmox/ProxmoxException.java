package cm.third.opennms.proxmox;

/** Error returned by, or while talking to, the Proxmox VE API. */
public class ProxmoxException extends Exception {

    private static final long serialVersionUID = 1L;

    private final int status;

    public ProxmoxException(int status, String message) {
        super(message);
        this.status = status;
    }

    public ProxmoxException(String message, Throwable cause) {
        super(message, cause);
        this.status = -1;
    }

    /** HTTP status, or -1 for a transport error. */
    public int getStatus() {
        return status;
    }
}
