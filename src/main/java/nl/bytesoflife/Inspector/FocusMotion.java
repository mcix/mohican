package nl.bytesoflife.inspector;

/**
 * Driver-independent arithmetic for lens moves: where to go first so a move
 * always ends in the same direction, and how to tell the lens has stopped.
 * <p>
 * EDSDK gives no "drive finished" signal for focus moves, so a move is judged
 * finished when the reported position stops changing.
 */
public final class FocusMotion {

    /** Poll interval while waiting for the lens to stop. */
    public static final long POLL_MS = 100;

    /** Identical readings in a row that count as stopped. */
    public static final int STILL_READINGS = 3;

    /** Give up waiting after this long and use the last reading. */
    public static final long TIMEOUT_MS = 10_000;

    /**
     * A lens that has not moved at all is only believed stopped after this long:
     * right after a command the lens may not have started yet, and three equal
     * readings of the starting position would otherwise end the wait at once.
     */
    public static final long MIN_WAIT_IF_UNMOVED_MS = 1_000;

    /** Default overshoot for {@code setFocusPosition}: 5 % of the near–far range. */
    public static final double DEFAULT_OVERSHOOT = 0.05;

    /** Reads the current position; may throw. */
    @FunctionalInterface
    public interface PositionReader {
        long read() throws Exception;
    }

    /** Sleeps; replaced in tests. */
    @FunctionalInterface
    public interface Sleeper {
        void sleep(long ms) throws InterruptedException;
    }

    /** The outcome of {@link #waitUntilStill}. */
    public static final class Still {
        public final long position;
        public final boolean timedOut;
        public final long elapsedMs;

        Still(final long position, final boolean timedOut, final long elapsedMs) {
            this.position = position;
            this.timedOut = timedOut;
            this.elapsedMs = elapsedMs;
        }
    }

    private FocusMotion() {
    }

    /**
     * Poll until {@link #STILL_READINGS} readings in a row are equal (and either
     * differ from {@code start} or {@link #MIN_WAIT_IF_UNMOVED_MS} has passed), or
     * until {@link #TIMEOUT_MS}.
     *
     * @param start the position before the move, or {@code null} if unknown
     */
    public static Still waitUntilStill(final PositionReader reader, final Long start,
                                       final Sleeper sleeper) throws Exception {
        return waitUntilStill(reader, start, sleeper, POLL_MS, TIMEOUT_MS, MIN_WAIT_IF_UNMOVED_MS);
    }

    static Still waitUntilStill(final PositionReader reader, final Long start, final Sleeper sleeper,
                                final long pollMs, final long timeoutMs, final long minWaitIfUnmovedMs)
            throws Exception {
        long elapsed = 0;
        long last = reader.read();
        int same = 1;
        while (true) {
            final boolean moved = start == null || last != start;
            if (same >= STILL_READINGS && (moved || elapsed >= minWaitIfUnmovedMs)) {
                return new Still(last, false, elapsed);
            }
            if (elapsed >= timeoutMs) {
                return new Still(last, true, elapsed);
            }
            sleeper.sleep(pollMs);
            elapsed += pollMs;
            final long now = reader.read();
            if (now == last) {
                same++;
            } else {
                same = 1;
                last = now;
            }
        }
    }

    /**
     * Where to move first so the final move to {@code target} arrives from the
     * {@code far} (or near) side.
     *
     * @param near      registered near-edge position, or null if not initialised
     * @param far       registered far-edge position, or null if not initialised
     * @param overshoot fraction of the near–far range to go past the target
     * @return the intermediate position, or {@code null} to drive to the edge itself
     *         (edges unknown, overshoot of 1 or more, or the overshoot point would
     *         pass the edge)
     */
    public static Long approachPoint(final long target, final boolean fromFar,
                                     final Long near, final Long far, final double overshoot) {
        if (near == null || far == null || near.longValue() == far.longValue() || overshoot >= 1.0) {
            return null;
        }
        final long range = Math.abs(far - near);
        final long offset = Math.max(1L, Math.round(range * Math.max(0.0, overshoot)));
        final long edge = fromFar ? far : near;
        final long other = fromFar ? near : far;
        // +1 when the chosen edge has the larger number.
        final long direction = edge > other ? 1 : -1;
        final long point = target + direction * offset;
        final boolean pastEdge = direction > 0 ? point >= edge : point <= edge;
        if (pastEdge) {
            return null;
        }
        return clamp(point);
    }

    public static long clamp(final long position) {
        return Math.max(0L, Math.min(CanonLensControlSource.MAX_FOCUS_POSITION, position));
    }
}
