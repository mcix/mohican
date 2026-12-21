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

        public StackRequest(final List<Long> positions, final List<File> files,
                            final CanonLensControlSource.Approach approach, final double overshoot,
                            final long settleMs, final LiveViewMode liveView, final SaveTo saveTo) {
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
