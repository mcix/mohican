package nl.bytesoflife.inspector.protocol;

import nl.bytesoflife.inspector.CameraDriver;
import nl.bytesoflife.inspector.CameraDriverRegistry;
import nl.bytesoflife.inspector.DelegatingCanonDriverWrapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code takePhotoToFile} and {@code captureStack} through the v2 protocol,
 * against the simulated driver (and the jni driver for the unsupported case).
 * No camera needed.
 */
class CameraHostCaptureCommandTest {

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
    private static List<Map<String, Object>> files(final Map<String, Object> stack) {
        return (List<Map<String, Object>>) stack.get("files");
    }

    @Test
    void takePhotoToFileWritesAJpegAndCreatesTheFolder() throws Exception {
        final File target = temp.resolve("scan/a/photo.jpg").toFile();
        final Map<String, Object> photo = data(run("takePhotoToFile", "path", target.getPath()));

        assertEquals(target.getPath(), photo.get("file"));
        assertTrue(photo.get("shootMs") instanceof Long);
        assertTrue(photo.get("transferMs") instanceof Long);
        assertEquals(target.length(), photo.get("bytes"));
        assertEquals(0L, photo.get("tempStatus"));
        assertNotNull(ImageIO.read(target), "a readable JPEG");
    }

    @Test
    void takePhotoToFileReplacesAnExistingFile() throws Exception {
        final File target = temp.resolve("photo.jpg").toFile();
        Files.write(target.toPath(), new byte[]{1, 2, 3});
        data(run("takePhotoToFile", "path", target.getPath()));
        assertTrue(target.length() > 3);
    }

    @Test
    void takePhotoToFileRejectsBadArguments() {
        assertEquals("BAD_REQUEST", run("takePhotoToFile").getErrorCode());
        assertEquals("BAD_REQUEST", run("takePhotoToFile", "path", "relative/photo.jpg").getErrorCode());
        assertEquals("BAD_REQUEST", run("takePhotoToFile", "path", temp.toString()).getErrorCode(), "a folder");
        final String ok = temp.resolve("p.jpg").toString();
        assertEquals("BAD_REQUEST", run("takePhotoToFile", "path", ok, "liveView", "move").getErrorCode());
        assertEquals("BAD_REQUEST", run("takePhotoToFile", "path", ok, "liveView", "sometimes").getErrorCode());
        assertEquals("BAD_REQUEST", run("takePhotoToFile", "path", ok, "saveTo", "cloud").getErrorCode());
        assertTrue(run("takePhotoToFile", "path", ok, "liveView", "keep", "saveTo", "both").isOk());
    }

    @Test
    void captureStackWritesOneNumberedFilePerPosition() throws Exception {
        run("focusInit");
        final File folder = temp.resolve("stacks/20261221-112016").toFile();
        final List<Object> positions = Arrays.<Object>asList(3_000_000_000L, 2_900_000_000L, 2_800_000_000L);

        final Map<String, Object> stack = data(run("captureStack", "positions", positions, "folder", folder.getPath()));

        assertTrue(stack.get("totalMs") instanceof Long);
        final List<Map<String, Object>> files = files(stack);
        assertEquals(3, files.size());
        for (int i = 0; i < 3; i++) {
            final Map<String, Object> entry = files.get(i);
            final File expected = new File(folder, String.format("frame_%02d.jpg", i + 1));
            assertEquals(expected.getPath(), entry.get("file"));
            assertEquals(positions.get(i), entry.get("position"));
            assertEquals(positions.get(i), entry.get("reachedPosition"));
            assertEquals(0L, entry.get("tempStatus"));
            for (String timing : new String[]{"focusMs", "shootMs", "transferMs"}) {
                assertTrue(entry.get(timing) instanceof Long, timing);
            }
            assertNotNull(ImageIO.read(expected), "a readable JPEG: " + expected);
        }
        assertEquals(3, folder.list().length);
        assertEquals(2_800_000_000L, data(run("getFocusPosition")).get("position"), "the lens stays at the last position");
    }

    @Test
    void captureStackTakesPrefixApproachAndSettle() {
        run("focusInit");
        final File folder = temp.resolve("s").toFile();
        final Map<String, Object> stack = data(run("captureStack",
                "positions", Arrays.<Object>asList(10, 20),
                "folder", folder.getPath(),
                "prefix", "pos3_",
                "approach", "none",
                "settleMs", 20,
                "liveView", "move",
                "saveTo", "both"));
        assertEquals(new File(folder, "pos3_01.jpg").getPath(), files(stack).get(0).get("file"));
        assertEquals(new File(folder, "pos3_02.jpg").getPath(), files(stack).get(1).get("file"));
        assertTrue((Long) files(stack).get(0).get("focusMs") >= 20, "settleMs counts towards focusMs");
    }

    @Test
    void captureStackTakesTheSpeedArgumentsAndKeepsItsResult() {
        final File folder = temp.resolve("fast").toFile();
        final Map<String, Object> stack = data(run("captureStack",
                "positions", Arrays.<Object>asList(10, 20, 30), "folder", folder.getPath(),
                "pollMs", 20, "stillReads", 2, "overlap", true, "moveAfterShutterMs", 150,
                "shutter", "electronic", "detail", true));
        assertEquals(3, files(stack).size());
        assertEquals(20L, ((Number) files(stack).get(1).get("position")).longValue());
        assertEquals(20L, ((Number) files(stack).get(1).get("reachedPosition")).longValue());
        assertTrue(new File(folder, "frame_03.jpg").isFile());
        assertEquals(3L, stack.get("shutterType"));

        final String path = temp.resolve("fastbad").toString();
        final List<Object> one = Arrays.<Object>asList(5);
        assertEquals("BAD_REQUEST", run("captureStack", "positions", one, "folder", path, "pollMs", 1).getErrorCode());
        assertEquals("BAD_REQUEST", run("captureStack", "positions", one, "folder", path, "stillReads", 1)
                .getErrorCode());
        assertEquals("BAD_REQUEST", run("captureStack", "positions", one, "folder", path, "shutter", "silent")
                .getErrorCode());
        assertEquals("BAD_REQUEST", run("captureStack", "positions", one, "folder", path,
                "moveAfterShutterMs", 60000).getErrorCode());
        assertEquals("BAD_REQUEST", run("captureStack", "positions", one, "folder", path,
                "overlap", true, "liveView", "move").getErrorCode());
        assertEquals("BAD_REQUEST", run("captureStack", "positions", one, "folder", path,
                "settle", false, "moveAfterShutterMs", 100).getErrorCode());
        assertEquals("BAD_REQUEST", run("captureStack", "positions", one, "folder", path,
                "settle", "maybe").getErrorCode());
        assertFalse(new File(path).exists());

        final File quick = temp.resolve("quick").toFile();
        final Map<String, Object> noWait = data(run("captureStack",
                "positions", Arrays.<Object>asList(10, 20, 30), "folder", quick.getPath(),
                "settle", false, "temp", false, "downloadDuringNext", true));
        assertEquals(3, files(noWait).size());
        assertFalse(files(noWait).get(0).containsKey("tempStatus"));
        assertTrue(new File(quick, "frame_03.jpg").isFile());
        assertTrue(files(data(run("captureStack", "positions", one, "folder", quick.getPath(), "prefix", "t_")))
                .get(0).containsKey("tempStatus"));
    }

    @Test
    void captureStackRejectsBadArguments() {
        final String folder = temp.resolve("bad").toString();
        final List<Object> one = Arrays.<Object>asList(5);
        assertEquals("BAD_REQUEST", run("captureStack", "folder", folder).getErrorCode());
        assertEquals("BAD_REQUEST", run("captureStack", "positions", new ArrayList<>(), "folder", folder).getErrorCode());
        assertEquals("BAD_REQUEST", run("captureStack", "positions", 5, "folder", folder).getErrorCode());
        assertEquals("BAD_REQUEST", run("captureStack", "positions", Arrays.<Object>asList(5, -1), "folder", folder)
                .getErrorCode());
        assertEquals("BAD_REQUEST", run("captureStack", "positions", Arrays.<Object>asList(5, 1.5), "folder", folder)
                .getErrorCode());
        assertEquals("BAD_REQUEST", run("captureStack", "positions", one).getErrorCode());
        assertEquals("BAD_REQUEST", run("captureStack", "positions", one, "folder", "stacks/rel").getErrorCode());
        assertEquals("BAD_REQUEST", run("captureStack", "positions", one, "folder", folder, "prefix", "../x_")
                .getErrorCode());
        assertEquals("BAD_REQUEST", run("captureStack", "positions", one, "folder", folder, "prefix", "a/b")
                .getErrorCode());
        assertEquals("BAD_REQUEST", run("captureStack", "positions", one, "folder", folder, "approach", "sideways")
                .getErrorCode());
        assertEquals("BAD_REQUEST", run("captureStack", "positions", one, "folder", folder, "settleMs", -1)
                .getErrorCode());
        assertEquals("BAD_REQUEST", run("captureStack", "positions", one, "folder", folder, "liveView", "x")
                .getErrorCode());
        assertFalse(new File(folder).exists(), "a rejected request creates nothing");
    }

    @Test
    void aFailingPhotoIsReportedByNumber() throws Exception {
        final File folder = temp.resolve("blocked").toFile();
        assertTrue(folder.mkdirs());
        // The second file cannot be written: a folder already has its name.
        assertTrue(new File(folder, "frame_02.jpg").mkdir());

        final CameraResult result = run("captureStack",
                "positions", Arrays.<Object>asList(1, 2, 3), "folder", folder.getPath());

        assertFalse(result.isOk());
        assertTrue(result.getErrorMessage().startsWith("photo 2 of 3 (position 2)"), result.getErrorMessage());
        assertTrue(new File(folder, "frame_01.jpg").isFile(), "photos before the failure stay");
        assertFalse(new File(folder, "frame_03.jpg").exists());
    }

    @Test
    void statusReportsHostCaptureAndTempStatus() {
        assertEquals(true, data(run("status")).get("hostCaptureSupported"));
        assertEquals(0L, data(run("status")).get("tempStatus"));
    }

    @Test
    void jniDriverAnswersUnsupportedAndCreatesNothing() {
        registry.activate(CameraDriver.JNI); // fails to start here, but becomes active
        final File folder = temp.resolve("jni").toFile();
        assertEquals("UNSUPPORTED", run("captureStack",
                "positions", Arrays.<Object>asList(1), "folder", folder.getPath()).getErrorCode());
        assertEquals("UNSUPPORTED", run("takePhotoToFile",
                "path", new File(folder, "p.jpg").getPath()).getErrorCode());
        assertFalse(folder.exists());
        assertEquals(false, data(run("status")).get("hostCaptureSupported"));
        assertNull(data(run("status")).get("tempStatus"));
    }
}
