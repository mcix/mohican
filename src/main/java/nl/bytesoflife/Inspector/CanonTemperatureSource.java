package nl.bytesoflife.inspector;

/**
 * A camera driver that can report the camera's temperature status
 * (EDSDK {@code kEdsPropID_TempStatus}).
 * <p>
 * This is a status level, not degrees: 0 is normal and higher values mean the
 * camera is warning about, or restricting itself because of, heat. The value is
 * passed on as the camera gives it; what each level above 0 means has not been
 * checked against the EDSDK reference or an R8.
 */
public interface CanonTemperatureSource {

    /**
     * @return the raw status, or {@code null} when it cannot be read now (no
     *         session, or the camera does not report it). Never opens a session
     *         and never throws: it is read alongside other work.
     */
    Long getTempStatus();
}
