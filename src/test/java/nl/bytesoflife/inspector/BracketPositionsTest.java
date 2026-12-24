package nl.bytesoflife.inspector;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Test;

class BracketPositionsTest {

    private static BracketPositions.Sample at(final long ms, final Long position) {
        return new BracketPositions.Sample(ms, position, position == null ? 0x50 : 0);
    }

    @Test
    void aStandingLensGivesOnePlateauPerFrame() {
        // Start plateau, a back-off, then three frames with one moving reading between them.
        final List<BracketPositions.Sample> samples = Arrays.asList(
                at(-20, 1000L), at(-10, 1000L), at(5, 990L), at(15, 995L),
                at(25, 1001L), at(35, 1001L), at(45, 1050L),
                at(55, 1100L), at(65, 1100L), at(75, 1100L), at(85, 1150L),
                at(95, 1200L), at(105, 1200L));
        final BracketPositions.Derived derived = BracketPositions.derive(samples,
                Arrays.asList(null, null, null));
        assertEquals(BracketPositions.PLATEAU, derived.source);
        assertEquals(4, derived.plateaus);
        assertEquals(Arrays.asList(1001L, 1100L, 1200L), derived.positions);
    }

    @Test
    void tooFewPlateausFallBackToTheExifSpacing() {
        // Readings too slow to see the lens stand still; the lens arrives at 300 ms.
        final List<BracketPositions.Sample> samples = Arrays.asList(
                at(0, 1000L), at(100, 1100L), at(200, 1200L), at(300, 1300L), at(400, 1300L));
        final BracketPositions.Derived derived = BracketPositions.derive(samples, Arrays.asList(
                "2026:12:23 16:44:01.00", "2026:12:23 16:44:01.15", "2026:12:23 16:44:01.30"));
        assertEquals(BracketPositions.INTERPOLATED, derived.source);
        assertEquals(Arrays.asList(1000L, 1150L, 1300L), derived.positions);
    }

    @Test
    void withoutReadingsOrTimesThereIsNoPosition() {
        final BracketPositions.Derived derived = BracketPositions.derive(
                new ArrayList<>(Arrays.asList(at(0, null), at(10, null))), Arrays.asList("x", null));
        assertEquals(BracketPositions.NONE, derived.source);
        assertNull(derived.positions.get(0));
        assertEquals(2, derived.positions.size());
        assertEquals(1, BracketPositions.runs(Arrays.asList(at(0, null), at(10, null))).size());
    }

    @Test
    void exifTimesAcrossASecondAndMidnight() {
        assertEquals(250L, BracketPositions.exifMs("2026:12:24 00:00:00.10")
                - BracketPositions.exifMs("2026:12:23 23:59:59.85"));
        assertNull(BracketPositions.exifMs("garbage"));
    }
}
