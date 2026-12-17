package nl.bytesoflife.inspector;

import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;

import static org.junit.jupiter.api.Assertions.*;

class FocusMotionTest {

    /** Returns the given readings in turn, then repeats the last. */
    private static FocusMotion.PositionReader readings(final Long... values) {
        final Deque<Long> queue = new ArrayDeque<>(Arrays.asList(values));
        return () -> queue.size() > 1 ? queue.poll() : queue.peek();
    }

    private static final FocusMotion.Sleeper NO_SLEEP = ms -> { };

    @Test
    void stopsAfterThreeEqualReadingsOnceMoved() throws Exception {
        final FocusMotion.Still still = FocusMotion.waitUntilStill(
                readings(100L, 200L, 300L, 400L, 400L, 400L, 999L), 100L, NO_SLEEP);
        assertEquals(400L, still.position);
        assertFalse(still.timedOut);
        assertEquals(500, still.elapsedMs); // 6 readings, 5 polls of 100 ms
    }

    @Test
    void unmovedLensWaitsBeforeBelievingItStopped() throws Exception {
        // The lens has not started yet for a few readings, then moves.
        final FocusMotion.Still still = FocusMotion.waitUntilStill(
                readings(100L, 100L, 100L, 100L, 150L, 200L, 200L, 200L), 100L, NO_SLEEP);
        assertEquals(200L, still.position);
        assertFalse(still.timedOut);
    }

    @Test
    void lensAlreadyAtTargetEndsAfterTheMinimumWait() throws Exception {
        final FocusMotion.Still still = FocusMotion.waitUntilStill(readings(100L), 100L, NO_SLEEP);
        assertEquals(100L, still.position);
        assertFalse(still.timedOut);
        assertEquals(FocusMotion.MIN_WAIT_IF_UNMOVED_MS, still.elapsedMs);
    }

    @Test
    void unknownStartNeedsOnlyThreeEqualReadings() throws Exception {
        final FocusMotion.Still still = FocusMotion.waitUntilStill(readings(7L), null, NO_SLEEP);
        assertEquals(200, still.elapsedMs);
    }

    @Test
    void timesOutOnALensThatKeepsMoving() throws Exception {
        final long[] counter = {0};
        final FocusMotion.Still still = FocusMotion.waitUntilStill(() -> counter[0]++, 0L, NO_SLEEP);
        assertTrue(still.timedOut);
        assertEquals(FocusMotion.TIMEOUT_MS, still.elapsedMs);
    }

    @Test
    void approachFromFarOvershootsTowardsTheFarEdge() {
        // near 0, far 1000: 5 % is 50 past the target, on the far side.
        assertEquals(Long.valueOf(550), FocusMotion.approachPoint(500, true, 0L, 1000L, 0.05));
        assertEquals(Long.valueOf(450), FocusMotion.approachPoint(500, false, 0L, 1000L, 0.05));
    }

    @Test
    void approachHandlesFarBeingTheSmallerNumber() {
        // If registration puts far below near, "towards far" means down.
        assertEquals(Long.valueOf(450), FocusMotion.approachPoint(500, true, 1000L, 0L, 0.05));
        assertEquals(Long.valueOf(550), FocusMotion.approachPoint(500, false, 1000L, 0L, 0.05));
    }

    @Test
    void approachUsesTheEdgeWhenItCannotOvershoot() {
        assertNull(FocusMotion.approachPoint(980, true, 0L, 1000L, 0.05), "overshoot would pass the far edge");
        assertNull(FocusMotion.approachPoint(500, true, null, null, 0.05), "edges not registered");
        assertNull(FocusMotion.approachPoint(500, true, 0L, 1000L, 1.0), "overshoot 1 means the edge");
        assertNull(FocusMotion.approachPoint(500, true, 300L, 300L, 0.05), "no range");
    }

    @Test
    void approachWorksAcrossTheFullUnsignedRange() {
        final long far = CanonLensControlSource.MAX_FOCUS_POSITION;
        final Long via = FocusMotion.approachPoint(3_000_000_000L, true, 0L, far, 0.05);
        assertNotNull(via);
        assertTrue(via > 3_000_000_000L && via < far);
    }

    @Test
    void driveStepValuesMatchEdsdk() {
        assertEquals(0x0001, CanonLensControlSource.DriveStep.fromId("near1").getEdsValue());
        assertEquals(0x0003, CanonLensControlSource.DriveStep.fromId("NEAR3").getEdsValue());
        assertEquals(0x8001, CanonLensControlSource.DriveStep.fromId("far1").getEdsValue());
        assertEquals(0x8003, CanonLensControlSource.DriveStep.fromId("far3").getEdsValue());
        assertTrue(CanonLensControlSource.DriveStep.FAR2.isFar());
        assertEquals(2, CanonLensControlSource.DriveStep.FAR2.getSize());
        assertNull(CanonLensControlSource.DriveStep.fromId("far4"));
    }
}
