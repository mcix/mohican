package nl.bytesoflife.inspector.protocol;

import nl.bytesoflife.inspector.CameraDriver;
import nl.bytesoflife.inspector.CameraDriverRegistry;
import nl.bytesoflife.inspector.DelegatingCanonDriverWrapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.io.File;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code getFocusStacking}, {@code setFocusStacking} with {@code merge},
 * {@code captureBracket} and the raw property ops through the v2 protocol,
 * against the simulated driver. No camera needed: this covers argument
 * handling, the setting's byte layout and the result shape, not what a camera does.
 */
class CameraBracketCommandTest {

    @TempDir
    Path temp;

    private CameraDriverRegistry registry;
    private CameraCommandService service;
    private final List<CameraResult> results = new ArrayList<>();

    @BeforeEach
    void setUp() {
        registry = new CameraDriverRegistry();
        final DelegatingCanonDriverWrapper driver = new DelegatingCanonDriverWrapper(registry);
        service = new CameraCommandService(registry, driver,
                (type, value) -> {
                    if (CameraCommandService.RESULT_TYPE.equals(type)) {
                        results.add((CameraResult) value);
                    }
                },
                Runnable::run, () -> true);
        assertTrue(registry.activate(CameraDriver.SIMULATE));
    }

    private CameraResult run(final String op, final Object... args) {
        final Map<String, Object> argMap = new LinkedHashMap<>();
        for (int i = 0; i < args.length; i += 2) {
            argMap.put((String) args[i], args[i + 1]);
        }
        final Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("id", "t-" + results.size());
        envelope.put("op", op);
        envelope.put("args", argMap);
        service.submit(envelope);
        return results.get(results.size() - 1);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> data(final CameraResult result) {
        assertTrue(result.isOk(), () -> result.getErrorCode() + ": " + result.getErrorMessage());
        return (Map<String, Object>) result.getData();
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> frames(final Map<String, Object> bracket) {
        return (List<Map<String, Object>>) bracket.get("frames");
    }

    private long position() {
        return ((Number) data(run("getFocusPosition")).get("position")).longValue();
    }

    @Test
    void getFocusStackingDecodesTheRawSetting() {
        final Map<String, Object> setting = data(run("getFocusStacking"));
        assertEquals(32, setting.get("size"));
        assertEquals(3, setting.get("version"));
        assertEquals(0, setting.get("focusShiftFunction"));
        assertEquals(10, setting.get("shootingNumber"));
        assertEquals(1, setting.get("stepWidth"));
        // Little-endian Int32 fields, in the order of the EDSDK struct.
        assertEquals("03000000" + "00000000" + "0a000000" + "01000000" + "00000000" + "00000000"
                + "00000000" + "00000000", setting.get("hex"));
    }

    @Test
    void mergeChangesOnlyTheFieldsGiven() {
        final Map<String, Object> written = data(run("setFocusStacking", "merge", true, "shootingNumber", 33));
        assertEquals(33, written.get("shootingNumber"));
        assertEquals(0, written.get("focusShiftFunction"), "not switched on by a merge that did not ask for it");
        assertEquals(1, written.get("stepWidth"));
        assertEquals(3, written.get("version"));
        assertNotEquals(written.get("previousHex"), written.get("writtenHex"));
        assertEquals(written.get("hex"), written.get("writtenHex"));

        assertEquals(33, data(run("getFocusStacking")).get("shootingNumber"));
    }

    @Test
    void withoutMergeSetFocusStackingIsTheOldOp() {
        assertEquals(0, data(run("setFocusStacking")).get("code"));
        assertEquals(10, data(run("getFocusStacking")).get("shootingNumber"),
                "the legacy path does not go through the merged setting");
    }

    @Test
    void captureBracketWritesEveryFrameAndReportsThePositions() throws Exception {
        final File folder = temp.resolve("bracket/p01").toFile();
        final long before = position();
        final Map<String, Object> bracket = data(run("captureBracket",
                "folder", folder.getPath(), "shots", 5, "increment", 2));

        final List<Map<String, Object>> frames = frames(bracket);
        assertEquals(5, frames.size());
        assertEquals(5, bracket.get("shots"));
        assertEquals(true, bracket.get("complete"));
        for (int i = 0; i < 5; i++) {
            final File file = new File(folder, String.format("frame_%02d.jpg", i + 1));
            assertEquals(file.getPath(), frames.get(i).get("file"));
            assertNotNull(ImageIO.read(file), "a readable JPEG");
            assertEquals(file.length(), ((Number) frames.get(i).get("bytes")).longValue());
            assertTrue(frames.get(i).containsKey("exifTime"));
            assertTrue(frames.get(i).containsKey("offeredMs"));
        }
        assertEquals(before, ((Number) bracket.get("positionBefore")).longValue());
        final long after = ((Number) bracket.get("positionAfter")).longValue();
        assertTrue(after > before, "the bracket steps towards far");
        assertEquals(after, position());

        @SuppressWarnings("unchecked")
        final Map<String, Object> setting = (Map<String, Object>) bracket.get("setting");
        assertEquals(1, setting.get("focusShiftFunction"));
        assertEquals(0, setting.get("focusStackingFunction"));
        assertEquals(2, setting.get("stepWidth"));

        // Bracketing is left as it was found: off, so the next single photo is one photo.
        final Map<String, Object> afterwards = data(run("getFocusStacking"));
        assertEquals(0, afterwards.get("focusShiftFunction"));
        assertEquals(10, afterwards.get("shootingNumber"));
    }

    @Test
    void captureBracketStartsAtAGivenPosition() {
        data(run("focusInit"));
        final Map<String, Object> bracket = data(run("captureBracket",
                "folder", temp.resolve("start").toString(), "shots", 4, "increment", 1,
                "position", 1_000_000_000L, "approach", "near"));
        assertEquals(1_000_000_000L, ((Number) bracket.get("startPosition")).longValue());
        assertEquals(1_000_000_000L, ((Number) bracket.get("positionBefore")).longValue());
        assertEquals(1_000_300_000L, ((Number) bracket.get("positionAfter")).longValue());
        assertEquals(4, frames(bracket).size());
        assertEquals("BAD_REQUEST", run("captureBracket", "folder", temp.resolve("s2").toString(),
                "position", -5).getErrorCode());
        assertEquals("BAD_REQUEST", run("captureBracket", "folder", temp.resolve("s2").toString(),
                "position", 5, "approach", "sideways").getErrorCode());
    }

    @Test
    void captureBracketNeedsRegisteredEdgesForAnApproach() {
        final String folder = temp.resolve("noinit").toString();
        assertEquals("FOCUS_NOT_INITIALISED", run("captureBracket", "folder", folder, "shots", 3,
                "position", 1_000_000_000L).getErrorCode());
        final Map<String, Object> bracket = data(run("captureBracket", "folder", folder, "shots", 3,
                "position", 1_000_000_000L, "approach", "none"));
        assertEquals(3, frames(bracket).size());
        // Simulated photos carry no EXIF time, so the order cannot be checked there.
        assertEquals(false, bracket.get("orderChecked"));
    }

    @Test
    void aShortOrShuffledBracketIsAnErrorNotAResult() {
        final java.util.List<Map<String, Object>> frames = new java.util.ArrayList<>();
        for (String time : new String[] {"2026:12:24 10:00:00.10", "2026:12:24 10:00:00.10",
                "2026:12:24 10:00:00.19"}) {
            final Map<String, Object> frame = new java.util.LinkedHashMap<>();
            frame.put("exifTime", time);
            frames.add(frame);
        }
        assertTrue(nl.bytesoflife.inspector.CanonBracketSource.checkFrames(frames, 3));
        assertEquals("BRACKET_INCOMPLETE", org.junit.jupiter.api.Assertions.assertThrows(
                nl.bytesoflife.inspector.CameraOpException.class,
                () -> nl.bytesoflife.inspector.CanonBracketSource.checkFrames(frames, 33)).getCode());
        frames.get(2).put("exifTime", "2026:12:24 10:00:00.05");
        assertEquals("BRACKET_ORDER", org.junit.jupiter.api.Assertions.assertThrows(
                nl.bytesoflife.inspector.CameraOpException.class,
                () -> nl.bytesoflife.inspector.CanonBracketSource.checkFrames(frames, 3)).getCode());
        frames.get(2).put("exifTime", null);
        assertEquals(false, nl.bytesoflife.inspector.CanonBracketSource.checkFrames(frames, 3));
    }

    @Test
    void getLevelGivesRollAndPitchInDegrees() {
        final Map<String, Object> level = data(run("getLevel"));
        assertEquals(2, ((Number) level.get("status")).intValue());
        assertEquals("detecting", level.get("statusText"));
        assertEquals(47, ((Number) level.get("rolling")).intValue());
        assertEquals(0.47, ((Number) level.get("rollDeg")).doubleValue(), 1e-9);
        assertEquals(-0.12, ((Number) level.get("pitchDeg")).doubleValue(), 1e-9);
        assertEquals(true, level.get("startedLevel"));
        assertEquals(false, data(run("getLevel")).get("startedLevel"));
        assertFalse(level.containsKey("hex"));

        // A DLL with another struct size: the raw bytes come along.
        final Map<String, Object> odd = nl.bytesoflife.inspector.CanonBracketSource.decodeLevel(
                new byte[] {2, 0, 0, 0, 3, 0, 0, 0, (byte) 0xF4, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF});
        assertEquals(12, odd.get("size"));
        assertEquals("unable to determine", odd.get("positionText"));
        assertEquals(-0.12, ((Number) odd.get("rollDeg")).doubleValue(), 1e-9);
        assertEquals(null, odd.get("pitchDeg"));
        assertTrue(odd.containsKey("hex"));
    }

    @Test
    void shutterModeCanBeReadAndSet() {
        assertEquals("efcs", data(run("getShutter")).get("shutter"));
        final Map<String, Object> set = data(run("setShutter", "shutter", "electronic"));
        assertEquals("electronic", set.get("shutter"));
        assertEquals(3L, ((Number) set.get("shutterType")).longValue());
        assertEquals(0L, ((Number) set.get("previousShutterType")).longValue());
        assertEquals("electronic", data(run("getShutter")).get("shutter"));
        assertEquals("BAD_REQUEST", run("setShutter", "shutter", "silent").getErrorCode());
        assertEquals("BAD_REQUEST", run("setShutter").getErrorCode());
    }

    @Test
    void captureBracketUsesTheCamerasSettingWhenNoneIsGiven() {
        data(run("setFocusStacking", "merge", true, "shootingNumber", 3));
        final Map<String, Object> bracket = data(run("captureBracket",
                "folder", temp.resolve("b").toString(), "prefix", "z", "af", true,
                "saveTo", "both", "download", "after", "samplePosition", true, "holdMs", 100, "idleMs", 1000));
        assertEquals(3, frames(bracket).size());
        assertTrue(temp.resolve("b/z03.jpg").toFile().isFile());
        assertTrue(bracket.containsKey("positionSamples"));
    }

    @Test
    void captureBracketRejectsBadArguments() {
        final String folder = temp.resolve("bad").toString();
        assertEquals("BAD_REQUEST", run("captureBracket").getErrorCode());
        assertEquals("BAD_REQUEST", run("captureBracket", "folder", "rel/b").getErrorCode());
        assertEquals("BAD_REQUEST", run("captureBracket", "folder", folder, "shots", 1).getErrorCode());
        assertEquals("BAD_REQUEST", run("captureBracket", "folder", folder, "shots", 1000).getErrorCode());
        assertEquals("BAD_REQUEST", run("captureBracket", "folder", folder, "increment", 0).getErrorCode());
        assertEquals("BAD_REQUEST", run("captureBracket", "folder", folder, "increment", 11).getErrorCode());
        assertEquals("BAD_REQUEST", run("captureBracket", "folder", folder, "prefix", "../x").getErrorCode());
        assertEquals("BAD_REQUEST", run("captureBracket", "folder", folder, "saveTo", "card").getErrorCode());
        assertEquals("BAD_REQUEST", run("captureBracket", "folder", folder, "download", "later").getErrorCode());
        assertEquals("BAD_REQUEST", run("captureBracket", "folder", folder, "idleMs", 10).getErrorCode());
        assertEquals("BAD_REQUEST", run("captureBracket", "folder", folder, "holdMs", 60000).getErrorCode());
        assertEquals("BAD_REQUEST", run("captureBracket", "folder", folder, "expect", 0).getErrorCode());
        assertFalse(temp.resolve("bad").toFile().exists());
    }

    @Test
    void rawPropertiesTakeHexIdsAndValues() {
        final Map<String, Object> setting = data(run("getProperty", "id", "0x01000457"));
        assertEquals("0x01000457", setting.get("id"));
        assertEquals(32, setting.get("size"));
        assertEquals(Arrays.asList(3L, 0L, 10L, 1L, 0L, 0L, 0L, 0L), setting.get("values"));

        // The same property by decimal id, and a whole-struct write in hex.
        final String hex = "03000000" + "01000000" + "21000000" + "02000000" + "00000000" + "00000000"
                + "00000000" + "00000000";
        assertEquals(32, data(run("setProperty", "id", 0x01000457, "hex", hex)).get("size"));
        final Map<String, Object> read = data(run("getFocusStacking"));
        assertEquals(1, read.get("focusShiftFunction"));
        assertEquals(33, read.get("shootingNumber"));

        // A UInt32 write: the focus position.
        data(run("setProperty", "id", "0x0100046E", "value", 123456));
        assertEquals(123456L, position());
        assertEquals(Arrays.asList(123456L), data(run("getProperty", "id", "0x0100046e")).get("values"));

        assertEquals("EDSDK_80", run("getProperty", "id", "0x00000404").getErrorCode());
        assertEquals("BAD_REQUEST", run("getProperty").getErrorCode());
        assertEquals("BAD_REQUEST", run("getProperty", "id", "focus").getErrorCode());
        assertEquals("BAD_REQUEST", run("setProperty", "id", 1).getErrorCode());
        assertEquals("BAD_REQUEST", run("setProperty", "id", 1, "hex", "abc").getErrorCode());
        assertTrue(run("sendCommand", "command", "0x00000103", "param", 1).isOk());
        assertEquals("BAD_REQUEST", run("sendCommand").getErrorCode());
        assertTrue(run("sendStatusCommand", "command", 0).isOk());
    }

    @Test
    void jniDriverAnswersUnsupportedAndCreatesNothing() {
        registry.activate(CameraDriver.JNI); // fails to start here, but becomes active
        final File folder = temp.resolve("jni").toFile();
        assertEquals("UNSUPPORTED", run("captureBracket", "folder", folder.getPath()).getErrorCode());
        assertEquals("UNSUPPORTED", run("getFocusStacking").getErrorCode());
        assertEquals("UNSUPPORTED", run("setFocusStacking", "merge", true, "stepWidth", 2).getErrorCode());
        assertEquals("UNSUPPORTED", run("getProperty", "id", 1).getErrorCode());
        assertFalse(folder.exists());
    }
}
