package nl.bytesoflife.inspector;

import java.util.Map;

/**
 * A camera driver that can record the lens focus position as a number and drive
 * the lens back to it (EDSDK "Focus Position Memory").
 * <p>
 * Separate from {@link CanonDriverWrapperInterface} for the same reason as
 * {@link CanonAutoFocusSource}: the legacy JNI driver cannot do any of this, so
 * folding it in would force stubs onto it. The v2 focus position ops answer
 * UNSUPPORTED for a driver without this interface.
 * <p>
 * Focus positions are EDSDK's {@code kEdsPropID_FocusPosition}, an unsigned 32-bit
 * value, carried here as a {@code long} in {@code 0..0xFFFFFFFF} so it never turns
 * negative on the way to JSON. They only mean something after {@link #focusInit()}
 * has registered both lens edges, and that registration is lost whenever the
 * camera is powered off or the lens is changed.
 */
public interface CanonLensControlSource {

    /** Largest focus position, {@code 0xFFFFFFFF}. */
    long MAX_FOCUS_POSITION = 0xFFFFFFFFL;

    /** How a {@code setFocusPosition} arrives at its target. */
    enum Approach {
        /** Come from the far side: overshoot towards the far edge, then move back. */
        FAR,
        /** Come from the near side: overshoot towards the near edge, then move back. */
        NEAR,
        /** Move straight to the target, from wherever the lens is. */
        NONE;

        public static Approach fromId(final String id) {
            if (id == null) {
                return null;
            }
            switch (id.trim().toLowerCase()) {
                case "far":
                    return FAR;
                case "near":
                    return NEAR;
                case "none":
                    return NONE;
                default:
                    return null;
            }
        }
    }

    /**
     * Register both lens edges: drive to the near edge and register it, then drive
     * to the far edge and register it.
     *
     * @return {@code near}, {@code far} (each read right after its registration)
     *         and {@code position}
     */
    Map<String, Object> focusInit() throws Exception;

    /** @return {@code position} and {@code initialised} */
    Map<String, Object> getFocusPosition() throws Exception;

    /**
     * Move the lens to {@code position}.
     *
     * @param position  0..0xFFFFFFFF
     * @param approach  side to arrive from
     * @param overshoot how far past the target to go first, as a fraction of the
     *                  registered near–far range; 1 or more means the edge itself
     * @return {@code position} read back after the lens stopped
     */
    Map<String, Object> setFocusPosition(long position, Approach approach, double overshoot) throws Exception;
}
