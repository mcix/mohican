package nl.bytesoflife.inspector.protocol;

import nl.bytesoflife.inspector.CameraDriver;
import nl.bytesoflife.inspector.CameraDriverRegistry;
import nl.bytesoflife.inspector.DelegatingCanonDriverWrapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The lens ops through the v2 protocol, against the simulated driver (and the jni
 * driver for the unsupported case). No camera needed.
 */
class CameraLensCommandTest {

    private static final long MAX = 0xFFFFFFFFL;

    private CameraDriverRegistry registry;
    private DelegatingCanonDriverWrapper driver;
    private CameraCommandService service;
    private final List<CameraResult> results = new ArrayList<>();

    @BeforeEach
    void setUp() {
        registry = new CameraDriverRegistry();
        driver = new DelegatingCanonDriverWrapper(registry);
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

    @Test
    void focusInitRegistersBothEdges() {
        assertEquals(false, data(run("getFocusPosition")).get("initialised"));

        final Map<String, Object> init = data(run("focusInit"));
        assertEquals(0L, init.get("near"));
        assertEquals(MAX, init.get("far"));
        assertEquals(MAX, init.get("position"));

        final Map<String, Object> now = data(run("getFocusPosition"));
        assertEquals(true, now.get("initialised"));
        assertEquals(MAX, now.get("position"));
    }

    @Test
    void setFocusPositionAcceptsTheFullUnsignedRangeAndArrivesFromFar() {
        run("focusInit");
        final long target = 3_000_000_000L; // above Integer.MAX_VALUE
        final Map<String, Object> set = data(run("setFocusPosition", "position", target));
        assertEquals(target, set.get("position"));
        assertEquals("far", set.get("approach"));

        @SuppressWarnings("unchecked")
        final List<Map<String, Object>> moves = (List<Map<String, Object>>) set.get("moves");
        assertEquals(2, moves.size());
        assertTrue((Long) moves.get(0).get("position") > target, "first move overshoots on the far side");
        assertEquals(target, moves.get(1).get("position"));
    }

    @Test
    void setFocusPositionFromNearAndStraight() {
        run("focusInit");
        final Map<String, Object> near = data(run("setFocusPosition", "position", 1_000_000_000, "approach", "near"));
        @SuppressWarnings("unchecked")
        final List<Map<String, Object>> moves = (List<Map<String, Object>>) near.get("moves");
        assertTrue((Long) moves.get(0).get("position") < 1_000_000_000L);

        final Map<String, Object> none = data(run("setFocusPosition", "position", 5, "approach", "none"));
        assertEquals(1, ((List<?>) none.get("moves")).size());
        assertEquals(5L, none.get("position"));
    }

    @Test
    void setFocusPositionRejectsBadPositions() {
        assertEquals("BAD_REQUEST", run("setFocusPosition", "position", -1).getErrorCode());
        assertEquals("BAD_REQUEST", run("setFocusPosition", "position", MAX + 1).getErrorCode());
        assertEquals("BAD_REQUEST", run("setFocusPosition", "position", 1.5).getErrorCode());
        assertEquals("BAD_REQUEST", run("setFocusPosition").getErrorCode());
        assertEquals("BAD_REQUEST", run("setFocusPosition", "position", 5, "approach", "sideways").getErrorCode());
    }

    @Test
    void driveFocusNeedsLiveViewAndStepsTheLens() throws Exception {
        run("focusInit");
        run("setFocusPosition", "position", 2_000_000_000L, "approach", "none");

        assertEquals("LIVE_VIEW_REQUIRED", run("driveFocus", "step", "far3").getErrorCode());

        driver.acquireLiveView();
        try {
            final Map<String, Object> far = data(run("driveFocus", "step", "far3"));
            assertTrue((Long) far.get("position") > 2_000_000_000L);
            final Map<String, Object> near = data(run("driveFocus", "step", "near1"));
            assertTrue((Long) near.get("position") < (Long) far.get("position"));
            assertEquals("BAD_REQUEST", run("driveFocus", "step", "far9").getErrorCode());
        } finally {
            driver.releaseLiveView();
        }
    }

    @Test
    void lensIsRoundTrips() {
        assertEquals(false, data(run("getLensIs")).get("off"));
        final Map<String, Object> off = data(run("setLensIs", "off", true));
        assertEquals(true, off.get("off"));
        assertEquals(1L, off.get("raw"));
        assertEquals(true, data(run("getLensIs")).get("off"));
        assertEquals(false, data(run("setLensIs", "off", "false")).get("off"));
        assertEquals("BAD_REQUEST", run("setLensIs").getErrorCode());
    }

    @Test
    void statusReportsLensControl() {
        assertEquals(true, data(run("status")).get("lensControlSupported"));
    }

    @Test
    void jniDriverAnswersUnsupported() {
        registry.activate(CameraDriver.JNI); // fails to start here, but becomes active
        for (String op : new String[]{"focusInit", "getFocusPosition", "getLensIs"}) {
            final CameraResult result = run(op);
            assertFalse(result.isOk());
            assertEquals("UNSUPPORTED", result.getErrorCode(), op);
        }
        assertEquals("UNSUPPORTED", run("setLensIs", "off", true).getErrorCode());
        assertEquals(false, data(run("status")).get("lensControlSupported"));
    }
}
