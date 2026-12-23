package nl.bytesoflife.inspector;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * A camera driver that can save a photo straight to a file on this machine,
 * instead of to the card ({@code takePhoto}) followed by a card listing and a
 * download ({@code getLastImage}).
 * <p>
 * Separate from {@link CanonDriverWrapperInterface} for the same reason as
 * {@link CanonLensControlSource}: the legacy JNI driver cannot do this. The v2
 * ops {@code takePhotoToFile} and {@code captureStack} answer UNSUPPORTED for a
 * driver without this interface.
 */
public interface CanonHostCaptureSource {

    /** What happens to live view around the photos. */
    enum LiveViewMode {
        /** Stop live view before the first photo, bring it back once at the end. */
        OFF,
        /** {@code captureStack} only: live view on while the lens moves, off for each shot. */
        MOVE,
        /** Leave live view as it is and shoot with it running. */
        KEEP;

        public static LiveViewMode fromId(final String id) {
            if (id == null) {
                return null;
            }
            switch (id.trim().toLowerCase()) {
                case "off":
                    return OFF;
                case "move":
                    return MOVE;
                case "keep":
                    return KEEP;
                default:
                    return null;
            }
        }
    }

    /** Where the camera writes the photo. */
    enum SaveTo {
        /** To this machine only. */
        HOST,
        /** To this machine and to the card. */
        BOTH;

        public static SaveTo fromId(final String id) {
            if (id == null) {
                return null;
            }
            switch (id.trim().toLowerCase()) {
                case "host":
                    return HOST;
                case "both":
                    return BOTH;
                default:
                    return null;
            }
        }
    }

    /**
     * The optional speed arguments of {@code captureStack}. {@link #DEFAULT} is the
     * behaviour without any of them.
     */
    final class StackOptions {
        public static final StackOptions DEFAULT = new StackOptions(FocusMotion.POLL_MS,
                FocusMotion.STILL_READINGS, false, null, null, false, true, true, false);

        /** Poll interval while waiting for the lens to stop. */
        public final long pollMs;
        /** Equal readings in a row that count as stopped. */
        public final int stillReads;
        /** Command the next lens move as soon as the camera offers the photo, and download while the lens travels. */
        public final boolean overlap;
        /** Command the next lens move this long after the shutter was accepted, without waiting for the offer; or null. */
        public final Long moveAfterShutterMs;
        /** {@code kEdsPropID_ShutterType} for the stack (0 = electronic first curtain, 2 = mechanical, 3 = electronic), or null to leave it. */
        public final Long shutterType;
        /** Report the timing detail even with every other value at its default. */
        public final boolean detail;
        /** Wait for the lens to stop before each shutter command; false presses right after the move command. */
        public final boolean settle;
        /** Read {@code tempStatus} with every photo. */
        public final boolean temp;
        /** Download each photo after the shutter command of the next one, while the camera takes it. */
        public final boolean downloadDuringNext;

        public StackOptions(final long pollMs, final int stillReads, final boolean overlap,
                            final Long moveAfterShutterMs, final Long shutterType, final boolean detail) {
            this(pollMs, stillReads, overlap, moveAfterShutterMs, shutterType, detail, true, true, false);
        }

        public StackOptions(final long pollMs, final int stillReads, final boolean overlap,
                            final Long moveAfterShutterMs, final Long shutterType, final boolean detail,
                            final boolean settle, final boolean temp, final boolean downloadDuringNext) {
            this.settle = settle;
            this.temp = temp;
            this.downloadDuringNext = downloadDuringNext;
            this.pollMs = pollMs;
            this.stillReads = stillReads;
            this.overlap = overlap;
            this.moveAfterShutterMs = moveAfterShutterMs;
            this.shutterType = shutterType;
            this.detail = detail;
        }

        public boolean isDefault() {
            return pollMs == FocusMotion.POLL_MS && stillReads == FocusMotion.STILL_READINGS && !overlap
                    && moveAfterShutterMs == null && shutterType == null && !detail
                    && settle && temp && !downloadDuringNext;
        }
    }

    /** One {@code captureStack}: a photo per focus position, each into its own file. */
    final class StackRequest {
        /** Focus positions, 0..0xFFFFFFFF, in shooting order. */
        public final List<Long> positions;
        /** The file for each position; same length as {@link #positions}. */
        public final List<File> files;
        /** How the first move arrives; later moves go straight to their target. */
        public final CanonLensControlSource.Approach approach;
        /** Overshoot of the first move, as for {@code setFocusPosition}. */
        public final double overshoot;
        /** Extra wait after each lens move, in ms. */
        public final long settleMs;
        public final LiveViewMode liveView;
        public final SaveTo saveTo;
        public final StackOptions options;

        public StackRequest(final List<Long> positions, final List<File> files,
                            final CanonLensControlSource.Approach approach, final double overshoot,
                            final long settleMs, final LiveViewMode liveView, final SaveTo saveTo) {
            this(positions, files, approach, overshoot, settleMs, liveView, saveTo, StackOptions.DEFAULT);
        }

        public StackRequest(final List<Long> positions, final List<File> files,
                            final CanonLensControlSource.Approach approach, final double overshoot,
                            final long settleMs, final LiveViewMode liveView, final SaveTo saveTo,
                            final StackOptions options) {
            if (positions.isEmpty() || positions.size() != files.size()) {
                throw new IllegalArgumentException("a stack needs one file per position, and at least one");
            }
            this.positions = Collections.unmodifiableList(new ArrayList<>(positions));
            this.files = Collections.unmodifiableList(new ArrayList<>(files));
            this.approach = approach;
            this.overshoot = overshoot;
            this.settleMs = settleMs;
            this.liveView = liveView;
            this.saveTo = saveTo;
            this.options = options;
        }
    }

    /**
     * Take one photo and save it to {@code file} (replaced if it exists; its folder
     * must exist).
     *
     * @return {@code file}, {@code bytes}, {@code shootMs} (shutter command until the
     *         camera offers the image) and {@code transferMs} (download to the file)
     */
    Map<String, Object> takePhotoToFile(File file, LiveViewMode liveView, SaveTo saveTo) throws Exception;

    /**
     * For each position: move the focus, shoot, save the photo to its file.
     *
     * @return {@code files}: per photo {@code file}, {@code position},
     *         {@code reachedPosition}, {@code focusMs}, {@code shootMs},
     *         {@code transferMs}, {@code bytes}; and {@code totalMs}
     */
    Map<String, Object> captureStack(StackRequest request) throws Exception;
}
