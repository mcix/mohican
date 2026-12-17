package nl.bytesoflife.inspector;

/**
 * A camera operation failed in a way the v2 protocol can name: {@link #getCode()}
 * becomes the {@code CAMERA_RESULT} error code (for EDSDK failures
 * {@code EDSDK_<decimal code>}, the same shape {@code intResult} uses).
 */
public class CameraOpException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final String code;

    public CameraOpException(final String code, final String message) {
        super(message);
        this.code = code;
    }

    public String getCode() {
        return code;
    }
}
