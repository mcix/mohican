package nl.bytesoflife.inspector;

/**
 * Driver-independent arithmetic for lens moves: where to go first so a move
 * always ends in the same direction, and how to tell the lens has stopped.
 * <p>
 * EDSDK gives no "drive finished" signal for focus moves, so a move is judged
 * finished when the reported position stops changing. While the lens is driving
 * the position may not be readable at all (an R8 answers
 * {@code EDS_ERR_PROPERTIES_UNAVAILABLE} during an edge drive); such a reading
 * counts as "not yet", never as stopped.
 */
public final class FocusMotion {

    /** Poll interval while waiting for the lens to stop. */
    public static final long POLL_MS = 100;

    /** Identical readable readings in a row that count as stopped. */
    public static final int STILL_READINGS = 3;

    /** Give up waiting on an ordinary move after this long. */
    public static final long TIMEOUT_MS = 10_000;

    /** Give up waiting on a drive to a lens edge (full travel) after this long. */
    public static final long EDGE_TIMEOUT_MS = 15_000;

    /**
     * A lens that has not moved at all is only believed stopped after this long:
     * right after a command the lens may not have started yet, and three equal
     * readings of the starting position would otherwise end the wait at once.
     */
    public static final long MIN_WAIT_IF_UNMOVED_MS = 1_000;

    /** Default overshoot for {@code setFocusPosition}: 5 % of the near–far range. */
    public static final double DEFAULT_OVERSHOOT = 0.05;

    /**
     * Reads the current position. Returns {@code null} when the position is not
     * readable right now (the lens is busy); throws for a real failure.
     */
    @FunctionalInterface
    public interface PositionReader {
        Long read() throws Exception;
    }

    /** Sleeps; replaced in tests. */
    @FunctionalInterface
    public interface Sleeper {
        void sleep(long ms) throws InterruptedException;
    }

    /**
     * Told about the first reading and every reading that differs from the one
     * before it ({@code null} = not readable), so a log shows the timing of a move
     * without one line per poll.
     */
    @FunctionalInterface
    public interface PollListener {
        void onChange(long elapsedMs, Long position);
    }

    public static final PollListener NO_LISTENER = (elapsedMs, position) -> { };

    /** The outcome of {@link #waitUntilStill}. */
    public static final class Still {
        /** Last readable position, or null if none was ever readable. */
        public final Long position;
        /** True when the wait ended on the timeout rather than on a still lens. */
        public final boolean timedOut;
        /** False when no reading at all succeeded: the wait was effectively a fixed one. */
        public final boolean everReadable;
        public final long elapsedMs;

        Still(final Long position, final boolean timedOut, final boolean everReadable, final long elapsedMs) {
            this.position = position;
            this.timedOut = timedOut;
            this.everReadable = everReadable;
            this.elapsedMs = elapsedMs;
        }
    }

    private FocusMotion() {
    }

    /**
     * Poll every {@link #POLL_MS} until {@link #STILL_READINGS} readable readings
     * in a row are equal (and either differ from {@code start} or
     * {@link #MIN_WAIT_IF_UNMOVED_MS} has passed), or until {@code timeoutMs}.
     * An unreadable reading breaks a run of equal readings.
     *
     * @param start the position before the move, or {@code null} if unknown
     */
    public static Still waitUntilStill(final PositionReader reader, final Long start, final Sleeper sleeper,
                                       final long timeoutMs, final PollListener listener) throws Exception {
        return waitUntilStill(reader, start, sleeper, POLL_MS, timeoutMs, MIN_WAIT_IF_UNMOVED_MS, listener);
    }

    static Still waitUntilStill(final PositionReader reader, final Long start, final Sleeper sleeper,
                                final long pollMs, final long timeoutMs, final long minWaitIfUnmovedMs,
                                final PollListener listener) throws Exception {
        return waitUntilStill(reader, start, sleeper, pollMs, STILL_READINGS, timeoutMs, minWaitIfUnmovedMs,
                listener);
    }

    /**
     * As {@link #waitUntilStill(PositionReader, Long, Sleeper, long, PollListener)} with
     * the poll interval and the number of equal readings chosen by the caller.
     * {@code elapsedMs} counts the sleeps only, not the time the readings took.
     */
    public static Still waitUntilStill(final PositionReader reader, final Long start, final Sleeper sleeper,
                                       final long pollMs, final int stillReadings, final long timeoutMs,
                                       final long minWaitIfUnmovedMs, final PollListener listener)
            throws Exception {
        long elapsed = 0;
        Long previous = reader.read();
        listener.onChange(0, previous);
        Long lastReadable = previous;
        boolean everReadable = previous != null;
        int same = previous == null ? 0 : 1;
        while (true) {
            if (same >= stillReadings) {
                final boolean moved = start == null || !lastReadable.equals(start);
                if (moved || elapsed >= minWaitIfUnmovedMs) {
                    return new Still(lastReadable, false, true, elapsed);
                }
            }
            if (elapsed >= timeoutMs) {
                return new Still(lastReadable, true, everReadable, elapsed);
            }
            sleeper.sleep(pollMs);
            elapsed += pollMs;
            final Long now = reader.read();
            if (now == null ? previous != null : !now.equals(previous)) {
                listener.onChange(elapsed, now);
            }
            if (now == null) {
                same = 0;
            } else {
                same = now.equals(previous) ? same + 1 : 1;
                lastReadable = now;
                everReadable = true;
            }
            previous = now;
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
