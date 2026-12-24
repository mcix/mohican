package nl.bytesoflife.inspector;

import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A camera driver that can run the camera's own focus bracketing and bring every
 * frame of the bracket straight to a folder on this machine, plus the raw
 * property access used to find out what a camera body allows.
 * <p>
 * Separate from {@link CanonDriverWrapperInterface} like the other capability
 * interfaces: the legacy JNI driver cannot do this.
 */
public interface CanonBracketSource {

    /** EDSDK {@code kEdsPropID_FocusShiftSetting}. */
    long PROP_FOCUS_SHIFT_SETTING = 0x01000457L;

    /**
     * The Int32 fields of {@code EdsFocusShiftSet}, in order (EDSDK 13.20.10: eight
     * fields, 32 bytes). A camera that reports a shorter or longer property is
     * decoded as far as these names go.
     */
    String[] FOCUS_STACKING_FIELDS = {
            "version", "focusShiftFunction", "shootingNumber", "stepWidth", "exposureSmoothing",
            "focusStackingFunction", "focusStackingTrimming", "flashInterval"};

    /**
     * The bracketing setting as the camera holds it.
     *
     * @return {@code size}, {@code dataType}, {@code hex} (the raw bytes) and one
     *         entry per field of {@link #FOCUS_STACKING_FIELDS} the size covers
     */
    Map<String, Object> getFocusStacking() throws Exception;

    /**
     * Read the setting, change only the given fields, write it back at the size
     * the camera reported, and read it again.
     *
     * @param changes field name to new value; names from {@link #FOCUS_STACKING_FIELDS}
     * @return as {@link #getFocusStacking()}, plus {@code previousHex} and {@code writtenHex}
     */
    Map<String, Object> setFocusStacking(Map<String, Integer> changes) throws Exception;

    /** One shutter press with focus bracketing on; every frame goes to {@code folder}. */
    Map<String, Object> captureBracket(BracketRequest request) throws Exception;

    /** Raw {@code EdsGetPropertySize} + {@code EdsGetPropertyData}: {@code dataType}, {@code size}, {@code hex}, {@code values}. */
    Map<String, Object> getProperty(long id, int param) throws Exception;

    /** Raw {@code EdsSetPropertyData} with exactly these bytes. */
    Map<String, Object> setProperty(long id, int param, byte[] data) throws Exception;

    /** Raw {@code EdsSendCommand}. */
    Map<String, Object> sendCommand(long command, int param) throws Exception;

    /** Raw {@code EdsSendStatusCommand} (UI lock and unlock). */
    Map<String, Object> sendStatusCommand(long command, int param) throws Exception;

    /** One {@code captureBracket}. */
    final class BracketRequest {
        public final File folder;
        public final String prefix;
        /** Frames to set before shooting, or null to use what the camera holds. */
        public final Integer shots;
        /** Focus increment (step width) to set before shooting, or null to use what the camera holds. */
        public final Integer increment;
        public final CanonHostCaptureSource.SaveTo saveTo;
        /** Press the shutter with autofocus (true) or without (false). */
        public final boolean autoFocus;
        /** The bracket is over when no new frame was offered for this long. */
        public final long idleMs;
        /** How long the shutter button stays pressed. */
        public final long holdMs;
        /** Download each frame only after the last one was offered, instead of as they come. */
        public final boolean downloadAfter;
        /** Poll the focus position while the bracket runs. */
        public final boolean samplePosition;
        /** Pause between two position readings while sampling, in ms; the reading itself comes on top. */
        public long sampleMs = 10;
        /** Frames to wait for when the camera's setting cannot be read, or null. */
        public final Integer expect;
        /**
         * Where the bracket starts, or null to start where the lens is. Bracketing is
         * switched off for the move (the position is unavailable while it is on) and
         * is left off afterwards.
         */
        public final Long position;
        public final CanonLensControlSource.Approach approach;
        public final double overshoot;

        public BracketRequest(final File folder, final String prefix, final Integer shots, final Integer increment,
                              final CanonHostCaptureSource.SaveTo saveTo, final boolean autoFocus,
                              final long idleMs, final long holdMs, final boolean downloadAfter,
                              final boolean samplePosition, final Integer expect, final Long position,
                              final CanonLensControlSource.Approach approach, final double overshoot) {
            this.folder = folder;
            this.prefix = prefix;
            this.shots = shots;
            this.increment = increment;
            this.saveTo = saveTo;
            this.autoFocus = autoFocus;
            this.idleMs = idleMs;
            this.holdMs = holdMs;
            this.downloadAfter = downloadAfter;
            this.samplePosition = samplePosition;
            this.expect = expect;
            this.position = position;
            this.approach = approach;
            this.overshoot = overshoot;
        }

        /** {@code <prefix>NN.jpg}, numbered from 01 in the order the camera offered the frames. */
        public File file(final int index) {
            return new File(folder, String.format("%s%02d.jpg", prefix, index + 1));
        }

        /** The fields a bracket needs set; the rest of the camera's setting is kept. */
        public Map<String, Integer> settingChanges() {
            final Map<String, Integer> changes = new LinkedHashMap<>();
            changes.put("focusShiftFunction", 1);
            if (shots != null) {
                changes.put("shootingNumber", shots);
            }
            if (increment != null) {
                changes.put("stepWidth", increment);
            }
            // A composite would be one more file, made in the camera after the burst.
            changes.put("focusStackingFunction", 0);
            return changes;
        }
    }

    // --- the raw setting ----------------------------------------------------

    /** The named fields in {@code raw}, as far as it reaches. */
    static Map<String, Object> decodeFocusStacking(final byte[] raw) {
        final Map<String, Object> out = new LinkedHashMap<>();
        final ByteBuffer buffer = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < FOCUS_STACKING_FIELDS.length && (i + 1) * 4 <= raw.length; i++) {
            out.put(FOCUS_STACKING_FIELDS[i], buffer.getInt(i * 4));
        }
        return out;
    }

    /**
     * A copy of {@code raw} with the given fields changed.
     *
     * @throws IllegalArgumentException for an unknown field, or one beyond the size the camera reported
     */
    static byte[] applyFocusStacking(final byte[] raw, final Map<String, Integer> changes) {
        final byte[] out = raw.clone();
        final ByteBuffer buffer = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN);
        for (Map.Entry<String, Integer> change : changes.entrySet()) {
            int index = -1;
            for (int i = 0; i < FOCUS_STACKING_FIELDS.length; i++) {
                if (FOCUS_STACKING_FIELDS[i].equals(change.getKey())) {
                    index = i;
                }
            }
            if (index < 0) {
                throw new IllegalArgumentException("Unknown focus stacking field: " + change.getKey());
            }
            if ((index + 1) * 4 > out.length) {
                throw new IllegalArgumentException("The camera's focus stacking setting is " + out.length
                        + " bytes and has no field '" + change.getKey() + "'");
            }
            buffer.putInt(index * 4, change.getValue());
        }
        return out;
    }

    static String hex(final byte[] bytes) {
        final StringBuilder out = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            out.append(String.format("%02x", b & 0xFF));
        }
        return out.toString();
    }
}
