package nl.bytesoflife.inspector;

import java.util.Map;

/**
 * A camera driver that can drive the lens focus to a recorded position, step it,
 * and switch the lens image stabiliser.
 * <p>
 * Separate from {@link CanonDriverWrapperInterface} for the same reason as
 * {@link CanonAutoFocusSource}: the legacy JNI driver cannot do any of this, so
 * folding it in would force stubs onto it. The v2 lens ops answer UNSUPPORTED for
 * a driver without this interface.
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

    /** One live view lens step: {@code kEdsEvfDriveLens_*}. */
    enum DriveStep {
        NEAR1("near1", 0x0001),
        NEAR2("near2", 0x0002),
        NEAR3("near3", 0x0003),
        FAR1("far1", 0x8001),
        FAR2("far2", 0x8002),
        FAR3("far3", 0x8003);

        private final String id;
        private final int edsValue;

        DriveStep(final String id, final int edsValue) {
            this.id = id;
            this.edsValue = edsValue;
        }

        public String getId() {
            return id;
        }

        /** The {@code kEdsEvfDriveLens_*} parameter for {@code kEdsCameraCommand_DriveLensEvf}. */
        public int getEdsValue() {
            return edsValue;
        }

        /** 1..3, the size of the step. */
        public int getSize() {
            return edsValue & 0x0F;
        }

        public boolean isFar() {
            return (edsValue & 0x8000) != 0;
        }

        public static DriveStep fromId(final String id) {
            if (id == null) {
                return null;
            }
            final String wanted = id.trim().toLowerCase();
            for (DriveStep step : values()) {
                if (step.id.equals(wanted)) {
                    return step;
                }
            }
            return null;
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

    /**
     * One live view lens step. Live view must be running.
     *
     * @return {@code position} if focus memory is initialised
     */
    Map<String, Object> driveFocus(DriveStep step) throws Exception;

    /** @return {@code off} and the raw {@code kEdsPropID_LensIsSetting} value */
    Map<String, Object> getLensIs() throws Exception;

    /** @return {@code off} and the raw value, read back after the write */
    Map<String, Object> setLensIs(boolean off) throws Exception;
}
