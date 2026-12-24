package nl.bytesoflife.inspector.protocol;

import nl.bytesoflife.inspector.CameraDriver;
import nl.bytesoflife.inspector.CameraDriverRegistry;
import nl.bytesoflife.inspector.CanonBracketSource;
import nl.bytesoflife.inspector.CanonDriver;
import nl.bytesoflife.inspector.CanonDriverWrapperInterface;
import nl.bytesoflife.inspector.CanonAutoFocusSource;
import nl.bytesoflife.inspector.CameraOpException;
import nl.bytesoflife.inspector.CanonHostCaptureSource;
import nl.bytesoflife.inspector.CanonLensControlSource;
import nl.bytesoflife.inspector.FocusMotion;
import nl.bytesoflife.inspector.DelegatingCanonDriverWrapper;
import nl.bytesoflife.inspector.CanonLiveViewSource;
import nl.bytesoflife.inspector.CanonTemperatureSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;

/**
 * The v2 camera protocol: one {@code CAMERA_COMMAND} in, one {@code CAMERA_RESULT}
 * out, correlated by request id.
 * <p>
 * <b>Why a second protocol.</b> v1 ({@code CANON_*}) is 25 separate message types
 * with no request/response correlation and no error channel — a client has to run
 * a state machine over unsolicited Redux pushes and guess which push answered
 * which request. v2 keeps the same transport but gives every command an id, a
 * structured payload and a real error, so a client can await a promise.
 * <p>
 * <b>Why it runs off the caller's thread.</b> v1 executes inside
 * {@code Mohican.onMessage}, which runs on the Tomcat request thread handling
 * {@code POST /mohicanreq}. A {@code CANON_TAKE_PHOTO} therefore pins a request
 * thread for however long the camera takes — seconds, and longer with focus
 * bracketing. Every command here is queued to a single worker instead; the POST
 * returns immediately and the answer arrives over the WebSocket. The worker is
 * single-threaded on purpose: EDSDK serialises anyway, and a queue makes the
 * ordering explicit rather than emergent.
 */
public class CameraCommandService {

    private static final Logger logger = LoggerFactory.getLogger(CameraCommandService.class);

    /** Pushes a Redux action to connected clients. Implemented by {@code Mohican}. */
    public interface MessageSink {
        void send(String type, Object value);
    }

    public static final String COMMAND_TYPE = "CAMERA_COMMAND";
    public static final String RESULT_TYPE = "CAMERA_RESULT";
    public static final String EVENT_TYPE = "CAMERA_EVENT";

    private final CameraDriverRegistry registry;
    private final CanonDriverWrapperInterface driver;
    private final MessageSink sink;

    /**
     * The shared camera worker (see {@code MessageDispatcher}). Deliberately not a
     * private executor: v1 {@code CANON_*} and v2 {@code CAMERA_COMMAND} drive the
     * same driver, and on two threads a v1 capture could interleave with a v2
     * {@code getLastImage} mid-operation. One queue makes them strictly ordered.
     */
    private final Executor worker;

    /** True when the calling thread is already {@link #worker}. */
    private final BooleanSupplier onWorkerThread;

    public CameraCommandService(final CameraDriverRegistry registry,
                                final CanonDriverWrapperInterface driver,
                                final MessageSink sink,
                                final Executor worker,
                                final BooleanSupplier onWorkerThread) {
        this.registry = registry;
        this.driver = driver;
        this.sink = sink;
        this.worker = worker;
        this.onWorkerThread = onWorkerThread;
        registry.addChangeListener(this::onDriverChanged);
    }

    /**
     * Queue a command. Returns immediately — the result is pushed as
     * {@code CAMERA_RESULT}.
     */
    public void submit(final Object rawValue) {
        final CameraCommand command;
        try {
            command = CameraCommand.parse(rawValue);
        } catch (IllegalArgumentException e) {
            // Malformed envelope: we may not even have an id to correlate with,
            // but the client still needs to see the failure rather than time out.
            logger.warn("Rejected CAMERA_COMMAND: {}", e.getMessage());
            sink.send(RESULT_TYPE, CameraResult.error(null, null, activeDriverId(),
                    "BAD_REQUEST", e.getMessage()));
            return;
        }

        // Run inline when already on the camera worker. submit() is normally called
        // from Mohican.handleMessage, which the dispatcher has already placed on
        // that worker — re-queueing there would append this command to the TAIL of
        // the queue, so a v1 CANON_* that arrived later would execute first. That
        // is exactly the v1/v2 interleaving the shared queue is meant to prevent.
        final Runnable task = () -> {
            CameraResult result;
            try {
                result = execute(command);
            } catch (IllegalArgumentException e) {
                result = CameraResult.error(command.getId(), command.getOp(), activeDriverId(),
                        "BAD_REQUEST", e.getMessage());
            } catch (UnsupportedOperationException e) {
                result = CameraResult.error(command.getId(), command.getOp(), activeDriverId(),
                        "UNSUPPORTED", e.getMessage());
            } catch (CameraOpException e) {
                result = CameraResult.error(command.getId(), command.getOp(), activeDriverId(),
                        e.getCode(), e.getMessage());
            } catch (Throwable t) {
                logger.error("CAMERA_COMMAND {} failed", command, t);
                result = CameraResult.error(command.getId(), command.getOp(), activeDriverId(),
                        "CAMERA_ERROR", String.valueOf(t.getMessage()));
            }
            sink.send(RESULT_TYPE, result);
        };

        if (onWorkerThread.getAsBoolean()) {
            task.run();
        } else {
            worker.execute(task);
        }
    }

    /** Push an unsolicited event (connect, disconnect, picture taken, driver change). */
    public void publishEvent(final String event, final Map<String, Object> extra) {
        final Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("event", event);
        payload.put("driver", activeDriverId());
        if (extra != null) {
            payload.putAll(extra);
        }
        sink.send(EVENT_TYPE, payload);
    }

    /** The worker is owned by MessageDispatcher, so there is nothing to shut down here. */
    public void shutdown() {
        // no-op
    }

    // --- dispatch ---------------------------------------------------------

    private CameraResult execute(final CameraCommand c) throws Exception {
        final String id = c.getId();
        final String op = c.getOp();

        switch (op) {
            // --- introspection & driver selection ---
            case "status":
                return CameraResult.ok(id, op, activeDriverId(), status());

            case "listDrivers":
                return CameraResult.ok(id, op, activeDriverId(), CameraResult.value("drivers", drivers()));

            case "selectDriver": {
                final String wanted = c.requireString("driver");
                final CameraDriver target = CameraDriver.fromId(wanted);
                if (target == null) {
                    throw new IllegalArgumentException("Unknown driver '" + wanted
                            + "'. Known: sdk, jni, simulate");
                }
                final boolean ready = registry.activate(target);
                final Map<String, Object> data = status();
                data.put("started", ready);
                return CameraResult.ok(id, op, activeDriverId(), data);
            }

            // --- session ---
            case "openSession":
                return intResult(id, op, driver.openSession());
            case "closeSession":
                return intResult(id, op, driver.closeSession());
            case "reinitialize": {
                driver.closeSession();
                return intResult(id, op, driver.openSession());
            }
            case "findCamera":
                return CameraResult.ok(id, op, activeDriverId(),
                        CameraResult.value("found", driver.findCamera()));

            // --- capture ---
            case "takePhoto":
                return intResult(id, op, driver.takePhoto());

            case "listImages":
                return CameraResult.ok(id, op, activeDriverId(),
                        CameraResult.value("images", driver.getAllImageInfo()));

            case "getImage":
                return imageResult(id, op, c.requireString("name"));

            case "getLastImage": {
                final String[] images = driver.getAllImageInfo();
                if (images == null || images.length == 0) {
                    return CameraResult.error(id, op, activeDriverId(),
                            "NO_IMAGES", "The camera card holds no images");
                }
                return imageResult(id, op, images[images.length - 1]);
            }

            case "formatCard":
                return intResult(id, op, driver.formatAll());

            // --- settings ---
            case "getSettings":
                return CameraResult.ok(id, op, activeDriverId(), settings());

            case "setSetting": {
                final String setting = c.requireString("setting");
                final int value = c.requireInt("value");
                return CameraResult.ok(id, op, activeDriverId(), setSetting(setting, value));
            }

            case "getFocusStacking":
                return CameraResult.ok(id, op, activeDriverId(), bracket().getFocusStacking());

            case "setFocusStacking": {
                if (flag(c, "merge")) {
                    // Read the camera's setting, change only the fields given, write it back.
                    final Map<String, Integer> changes = new LinkedHashMap<>();
                    for (String field : CanonBracketSource.FOCUS_STACKING_FIELDS) {
                        final Integer value = c.getInt(field);
                        if (value != null) {
                            changes.put(field, value);
                        }
                    }
                    final Integer reserved = c.getInt("reserved");
                    if (reserved != null && !changes.containsKey("flashInterval")) {
                        changes.put("flashInterval", reserved);
                    }
                    return CameraResult.ok(id, op, activeDriverId(), bracket().setFocusStacking(changes));
                }
                final CanonDriver.EdsFocusShiftSet set = new CanonDriver.EdsFocusShiftSet();
                set.setAll(
                        // version 3 is required for the camera to composite the
                        // bracket itself; anything lower shoots but does not stack.
                        c.getInt("version", 3),
                        c.getInt("focusShiftFunction", 1),
                        c.getInt("shootingNumber", 5),
                        c.getInt("stepWidth", 4),
                        c.getInt("exposureSmoothing", 1),
                        c.getInt("focusStackingFunction", 1),
                        c.getInt("focusStackingTrimming", 1),
                        c.getInt("reserved", 0));
                return intResult(id, op, driver.setFocusBracketing(set));
            }

            // --- auto focus ---
            case "autoFocus": {
                if (!(driver instanceof CanonAutoFocusSource)) {
                    throw new UnsupportedOperationException(
                            "The active driver cannot auto-focus on a point");
                }
                // Normalised 0..1 so the client never has to know the camera's EVF
                // coordinate system, which is neither the JPEG's pixel size nor the
                // same across bodies.
                final double x = requireFraction(c, "x");
                final double y = requireFraction(c, "y");
                return CameraResult.ok(id, op, activeDriverId(),
                        ((CanonAutoFocusSource) driver).focusAt(x, y));
            }

            // --- lens: focus position memory ---
            case "focusInit":
                return CameraResult.ok(id, op, activeDriverId(), lens().focusInit());

            case "getFocusPosition":
                return CameraResult.ok(id, op, activeDriverId(), lens().getFocusPosition());

            case "setFocusPosition": {
                final long position = requireUnsignedInt32(c, "position");
                final String approachArg = c.getString("approach");
                final CanonLensControlSource.Approach approach = approachArg == null
                        ? CanonLensControlSource.Approach.FAR
                        : CanonLensControlSource.Approach.fromId(approachArg);
                if (approach == null) {
                    throw new IllegalArgumentException("'approach' must be far, near or none, got: " + approachArg);
                }
                final double overshoot = optionalNonNegative(c, "overshoot", FocusMotion.DEFAULT_OVERSHOOT);
                return CameraResult.ok(id, op, activeDriverId(),
                        lens().setFocusPosition(position, approach, overshoot));
            }

            // --- photos straight to a file on this machine ---
            case "takePhotoToFile": {
                final File file = absoluteFile(c, "path");
                if (file.isDirectory()) {
                    throw new IllegalArgumentException("'path' is a folder, not a file: " + file);
                }
                final CanonHostCaptureSource.LiveViewMode liveView = liveViewMode(c);
                if (liveView == CanonHostCaptureSource.LiveViewMode.MOVE) {
                    throw new IllegalArgumentException("'liveView' must be off or keep for a single photo");
                }
                final CanonHostCaptureSource.SaveTo saveTo = saveTo(c);
                final CanonHostCaptureSource target = hostCapture();
                createFolder(file.getParentFile());
                return CameraResult.ok(id, op, activeDriverId(), target.takePhotoToFile(file, liveView, saveTo));
            }

            case "captureStack": {
                final List<Long> positions = requireFocusPositions(c, "positions");
                final File folder = absoluteFile(c, "folder");
                final String prefix = filePrefix(c);
                final String approachArg = c.getString("approach");
                final CanonLensControlSource.Approach approach = approachArg == null
                        ? CanonLensControlSource.Approach.FAR
                        : CanonLensControlSource.Approach.fromId(approachArg);
                if (approach == null) {
                    throw new IllegalArgumentException("'approach' must be far, near or none, got: " + approachArg);
                }
                final double overshoot = optionalNonNegative(c, "overshoot", FocusMotion.DEFAULT_OVERSHOOT);
                final double settleMs = optionalNonNegative(c, "settleMs", 0);
                if (settleMs > MAX_STACK_SETTLE_MS) {
                    throw new IllegalArgumentException("'settleMs' must be at most " + MAX_STACK_SETTLE_MS);
                }
                final CanonHostCaptureSource.LiveViewMode liveView = liveViewMode(c);
                final CanonHostCaptureSource.SaveTo saveTo = saveTo(c);
                final List<File> files = new ArrayList<>();
                for (int i = 0; i < positions.size(); i++) {
                    files.add(new File(folder, stackFileName(prefix, i)));
                }
                final CanonHostCaptureSource.StackOptions options = stackOptions(c);
                if (!options.isDefault() && liveView == CanonHostCaptureSource.LiveViewMode.MOVE) {
                    throw new IllegalArgumentException("'liveView' move cannot be combined with pollMs, "
                            + "stillReads, overlap, moveAfterShutterMs, shutter, detail, settle, temp or downloadDuringNext");
                }
                final CanonHostCaptureSource target = hostCapture();
                createFolder(folder);
                return CameraResult.ok(id, op, activeDriverId(), target.captureStack(
                        new CanonHostCaptureSource.StackRequest(positions, files, approach, overshoot,
                                Math.round(settleMs), liveView, saveTo, options)));
            }

            case "captureBracket": {
                final File folder = absoluteFile(c, "folder");
                final String prefix = filePrefix(c);
                final Integer shots = c.getInt("shots");
                if (shots != null && (shots < 2 || shots > 999)) {
                    throw new IllegalArgumentException("'shots' must be 2..999, got: " + shots);
                }
                final Integer increment = c.getInt("increment");
                if (increment != null && (increment < 1 || increment > 10)) {
                    throw new IllegalArgumentException("'increment' must be 1..10, got: " + increment);
                }
                final double idleMs = optionalNonNegative(c, "idleMs", DEFAULT_BRACKET_IDLE_MS);
                if (idleMs < 500 || idleMs > 60_000) {
                    throw new IllegalArgumentException("'idleMs' must be 500..60000, got: " + idleMs);
                }
                final double holdMs = optionalNonNegative(c, "holdMs", 0);
                if (holdMs > 10_000) {
                    throw new IllegalArgumentException("'holdMs' must be at most 10000");
                }
                final String download = c.getString("download");
                if (download != null && !download.equals("during") && !download.equals("after")) {
                    throw new IllegalArgumentException("'download' must be during or after, got: " + download);
                }
                final Long startPosition = c.getArgs().get("position") == null
                        ? null : requireUnsignedInt32(c, "position");
                final String bracketApproachArg = c.getString("approach");
                final CanonLensControlSource.Approach bracketApproach = bracketApproachArg == null
                        ? CanonLensControlSource.Approach.FAR
                        : CanonLensControlSource.Approach.fromId(bracketApproachArg);
                if (bracketApproach == null) {
                    throw new IllegalArgumentException("'approach' must be far, near or none, got: "
                            + bracketApproachArg);
                }
                final double bracketOvershoot = optionalNonNegative(c, "overshoot", FocusMotion.DEFAULT_OVERSHOOT);
                final Integer expect = c.getInt("expect");
                if (expect != null && (expect < 1 || expect > 999)) {
                    throw new IllegalArgumentException("'expect' must be 1..999, got: " + expect);
                }
                final double sampleMs = optionalNonNegative(c, "sampleMs", 10);
                if (sampleMs > 1000) {
                    throw new IllegalArgumentException("'sampleMs' must be at most 1000");
                }
                final CanonHostCaptureSource.SaveTo saveTo = saveTo(c);
                final CanonBracketSource target = bracket();
                createFolder(folder);
                final CanonBracketSource.BracketRequest bracketRequest =
                        new CanonBracketSource.BracketRequest(folder, prefix, shots, increment, saveTo,
                                flag(c, "af"), Math.round(idleMs), Math.round(holdMs),
                                "after".equals(download), flag(c, "samplePosition"), expect, startPosition,
                                bracketApproach, bracketOvershoot);
                bracketRequest.sampleMs = Math.round(sampleMs);
                return CameraResult.ok(id, op, activeDriverId(), target.captureBracket(bracketRequest));
            }

            // --- raw EDSDK access, for finding out what a camera body allows ---
            case "getProperty":
                return CameraResult.ok(id, op, activeDriverId(),
                        bracket().getProperty(requireCode(c, "id"), (int) optionalCode(c, "param", 0)));

            case "setProperty": {
                final long property = requireCode(c, "id");
                final int param = (int) optionalCode(c, "param", 0);
                final String hex = c.getString("hex");
                final byte[] data;
                if (hex != null) {
                    data = bytesOfHex(hex);
                } else {
                    final long value = requireCode(c, "value");
                    data = java.nio.ByteBuffer.allocate(4).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                            .putInt((int) value).array();
                }
                return CameraResult.ok(id, op, activeDriverId(), bracket().setProperty(property, param, data));
            }

            case "sendCommand":
                return CameraResult.ok(id, op, activeDriverId(),
                        bracket().sendCommand(requireCode(c, "command"), (int) optionalCode(c, "param", 0)));

            case "getLevel":
                return CameraResult.ok(id, op, activeDriverId(), bracket().getLevel());

            case "getShutter":
                return CameraResult.ok(id, op, activeDriverId(), bracket().getShutter());

            case "setShutter": {
                final String shutter = c.getString("shutter");
                final Long type = CanonBracketSource.shutterType(shutter);
                if (type == null) {
                    throw new IllegalArgumentException("'shutter' must be efcs, mechanical or electronic, got: "
                            + shutter);
                }
                return CameraResult.ok(id, op, activeDriverId(), bracket().setShutter(type));
            }

            case "sendStatusCommand":
                return CameraResult.ok(id, op, activeDriverId(),
                        bracket().sendStatusCommand(requireCode(c, "command"), (int) optionalCode(c, "param", 0)));

            // --- live view ---
            case "liveViewStatus":
                return CameraResult.ok(id, op, activeDriverId(), liveViewStatus());

            default:
                throw new IllegalArgumentException("Unknown op '" + op + "'");
        }
    }

    // --- op helpers -------------------------------------------------------

    /**
     * EDSDK returns 0 for success and an error code otherwise. Surface a non-zero
     * code as a failed result rather than a successful one carrying an error
     * number, which is the trap v1 fell into with {@code CANON_PHOTO_STATUS}.
     */
    private CameraResult intResult(final String id, final String op, final int code) {
        if (code == 0) {
            return CameraResult.ok(id, op, activeDriverId(), CameraResult.value("code", 0));
        }
        return CameraResult.error(id, op, activeDriverId(), "EDSDK_" + code,
                "Camera returned error code " + code);
    }

    private CameraResult imageResult(final String id, final String op, final String name) throws Exception {
        final byte[] bytes = driver.getImage(name);
        if (bytes == null || bytes.length == 0) {
            return CameraResult.error(id, op, activeDriverId(),
                    "IMAGE_UNAVAILABLE", "Could not read '" + name + "' from the camera");
        }
        final Map<String, Object> data = new LinkedHashMap<>();
        data.put("name", name);
        data.put("bytes", bytes.length);
        data.put("data", Base64.getEncoder().encodeToString(bytes));
        return CameraResult.ok(id, op, activeDriverId(), data);
    }

    private Map<String, Object> status() {
        final Map<String, Object> data = new LinkedHashMap<>();
        data.put("driver", activeDriverId());
        data.put("drivers", drivers());
        data.put("ready", safeReady());
        data.put("tempStatus", tempStatus());
        data.putAll(liveViewStatus());
        return data;
    }

    private List<Map<String, Object>> drivers() {
        final List<Map<String, Object>> out = new ArrayList<>();
        for (CameraDriver d : registry.getAll()) {
            final Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("id", d.getId());
            entry.put("label", d.getLabel());
            entry.put("active", d == registry.getActive());
            entry.put("liveView", d != CameraDriver.JNI);
            out.add(entry);
        }
        return out;
    }

    /**
     * The lens ops' driver. The injected bean is the delegating wrapper, which
     * implements the interface itself and answers UNSUPPORTED for a driver that
     * does not (jni).
     */
    private CanonLensControlSource lens() {
        if (!(driver instanceof CanonLensControlSource)) {
            throw new UnsupportedOperationException("The active driver cannot record or set the focus position");
        }
        return (CanonLensControlSource) driver;
    }

    static final long DEFAULT_BRACKET_IDLE_MS = 3000;

    /** The optional speed arguments of {@code captureStack}; all absent is today's behaviour. */
    private static CanonHostCaptureSource.StackOptions stackOptions(final CameraCommand c) {
        final double pollMs = optionalNonNegative(c, "pollMs", FocusMotion.POLL_MS);
        if (pollMs < 5 || pollMs > 1000) {
            throw new IllegalArgumentException("'pollMs' must be 5..1000, got: " + pollMs);
        }
        final int stillReads = c.getInt("stillReads", FocusMotion.STILL_READINGS);
        if (stillReads < 2 || stillReads > 10) {
            throw new IllegalArgumentException("'stillReads' must be 2..10, got: " + stillReads);
        }
        Long moveAfterShutterMs = null;
        if (c.getArgs().get("moveAfterShutterMs") != null) {
            final double value = optionalNonNegative(c, "moveAfterShutterMs", 0);
            if (value > 5000) {
                throw new IllegalArgumentException("'moveAfterShutterMs' must be at most 5000");
            }
            moveAfterShutterMs = Math.round(value);
        }
        Long shutterType = null;
        final String shutter = c.getString("shutter");
        if (shutter != null) {
            switch (shutter.trim().toLowerCase()) {
                case "efcs":
                    shutterType = 0L;
                    break;
                case "mechanical":
                    shutterType = 2L;
                    break;
                case "electronic":
                    shutterType = 3L;
                    break;
                default:
                    throw new IllegalArgumentException("'shutter' must be efcs, mechanical or electronic, got: "
                            + shutter);
            }
        }
        final boolean settle = flag(c, "settle", true);
        if (!settle && moveAfterShutterMs != null) {
            throw new IllegalArgumentException("'settle' false cannot be combined with moveAfterShutterMs");
        }
        return new CanonHostCaptureSource.StackOptions(Math.round(pollMs), stillReads, flag(c, "overlap"),
                moveAfterShutterMs, shutterType, flag(c, "detail"), settle, flag(c, "temp", true),
                flag(c, "downloadDuringNext"));
    }

    /**
     * The driver for the camera's own focus bracketing and the raw property ops;
     * the delegating wrapper answers UNSUPPORTED for a driver that cannot (jni).
     */
    private CanonBracketSource bracket() {
        if (!(driver instanceof CanonBracketSource)) {
            throw new UnsupportedOperationException("The active driver cannot run the camera's focus bracketing");
        }
        final CanonDriverWrapperInterface concrete = concreteDriver();
        if (concrete != null && !(concrete instanceof CanonBracketSource)) {
            throw new UnsupportedOperationException("Camera driver " + activeDriverId()
                    + " cannot run the camera's focus bracketing; use the sdk driver");
        }
        return (CanonBracketSource) driver;
    }

    /** The file name prefix of a numbered series: {@code prefix}, default {@code frame_}. */
    private static String filePrefix(final CameraCommand c) {
        final String prefixArg = c.getString("prefix");
        final String prefix = prefixArg == null ? DEFAULT_STACK_PREFIX : prefixArg;
        if (!prefix.matches("[^\\\\/:*?\"<>|]*") || prefix.contains("..")) {
            throw new IllegalArgumentException("'prefix' must be a plain file name prefix, got: " + prefix);
        }
        return prefix;
    }

    /** True for JSON {@code true} or the string "true". */
    private static boolean flag(final CameraCommand c, final String name) {
        return flag(c, name, false);
    }

    private static boolean flag(final CameraCommand c, final String name, final boolean fallback) {
        final Object raw = c.getArgs().get(name);
        if (raw == null) {
            return fallback;
        }
        final String text = String.valueOf(raw).trim();
        if (!"true".equalsIgnoreCase(text) && !"false".equalsIgnoreCase(text)) {
            throw new IllegalArgumentException("'" + name + "' must be true or false, got: " + text);
        }
        return "true".equalsIgnoreCase(text);
    }

    /**
     * An EDSDK id or 32-bit value: a JSON number, or a string such as
     * {@code "0x01000457"} (JSON has no hex literals, and the manual lists ids in hex).
     */
    static long requireCode(final CameraCommand c, final String name) {
        final Object raw = c.getArgs().get(name);
        if (raw == null) {
            throw new IllegalArgumentException("'" + c.getOp() + "' requires argument '" + name + "'");
        }
        final long value;
        try {
            if (raw instanceof Number) {
                final double d = ((Number) raw).doubleValue();
                if (d != Math.rint(d)) {
                    throw new NumberFormatException();
                }
                value = (long) d;
            } else {
                value = Long.decode(String.valueOf(raw).trim());
            }
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("'" + name + "' must be a whole number or a hex string like "
                    + "\"0x01000457\", got: " + raw);
        }
        if (value < Integer.MIN_VALUE || value > 0xFFFFFFFFL) {
            throw new IllegalArgumentException("'" + name + "' must fit in 32 bits, got: " + raw);
        }
        return value & 0xFFFFFFFFL;
    }

    private static long optionalCode(final CameraCommand c, final String name, final long fallback) {
        return c.getArgs().get(name) == null ? fallback : requireCode(c, name);
    }

    static byte[] bytesOfHex(final String hex) {
        final String clean = hex.replaceAll("[\\s:]", "");
        if (clean.isEmpty() || clean.length() % 2 != 0 || !clean.matches("[0-9a-fA-F]+")) {
            throw new IllegalArgumentException("'hex' must be an even number of hex digits, got: " + hex);
        }
        final byte[] out = new byte[clean.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(clean.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }

    static final String DEFAULT_STACK_PREFIX = "frame_";
    static final int MAX_STACK_PHOTOS = 200;
    static final long MAX_STACK_SETTLE_MS = 10_000;

    /** {@code <prefix>NN.jpg}, numbered from 01 in shooting order. */
    static String stackFileName(final String prefix, final int index) {
        return String.format("%s%02d.jpg", prefix, index + 1);
    }

    /**
     * The driver for the ops that save straight to a file; like {@link #lens()},
     * the delegating wrapper answers UNSUPPORTED for a driver that cannot (jni).
     */
    private CanonHostCaptureSource hostCapture() {
        if (!(driver instanceof CanonHostCaptureSource)) {
            throw new UnsupportedOperationException("The active driver cannot save photos straight to a file");
        }
        final CanonDriverWrapperInterface concrete = concreteDriver();
        if (concrete != null && !(concrete instanceof CanonHostCaptureSource)) {
            // Before any folder is created for a driver that cannot fill it.
            throw new UnsupportedOperationException("Camera driver " + activeDriverId()
                    + " cannot save photos straight to a file; use the sdk driver");
        }
        return (CanonHostCaptureSource) driver;
    }

    private CanonDriverWrapperInterface concreteDriver() {
        return driver instanceof DelegatingCanonDriverWrapper
                ? ((DelegatingCanonDriverWrapper) driver).activeDriverOrNull()
                : driver;
    }

    /** A path on this machine. Relative paths are refused: they would depend on where mohican was started. */
    private static File absoluteFile(final CameraCommand c, final String name) {
        final File file = new File(c.requireString(name).trim());
        if (!file.isAbsolute()) {
            throw new IllegalArgumentException("'" + name + "' must be an absolute path on the machine running mohican, got: "
                    + file.getPath());
        }
        return file;
    }

    private static void createFolder(final File folder) {
        if (folder == null) {
            return;
        }
        try {
            Files.createDirectories(folder.toPath());
        } catch (IOException | RuntimeException e) {
            throw new CameraOpException("BAD_PATH", "Cannot create folder " + folder + ": " + e);
        }
    }

    private static CanonHostCaptureSource.LiveViewMode liveViewMode(final CameraCommand c) {
        final String arg = c.getString("liveView");
        if (arg == null) {
            return CanonHostCaptureSource.LiveViewMode.OFF;
        }
        final CanonHostCaptureSource.LiveViewMode mode = CanonHostCaptureSource.LiveViewMode.fromId(arg);
        if (mode == null) {
            throw new IllegalArgumentException("'liveView' must be off, move or keep, got: " + arg);
        }
        return mode;
    }

    private static CanonHostCaptureSource.SaveTo saveTo(final CameraCommand c) {
        final String arg = c.getString("saveTo");
        if (arg == null) {
            return CanonHostCaptureSource.SaveTo.HOST;
        }
        final CanonHostCaptureSource.SaveTo saveTo = CanonHostCaptureSource.SaveTo.fromId(arg);
        if (saveTo == null) {
            throw new IllegalArgumentException("'saveTo' must be host or both, got: " + arg);
        }
        return saveTo;
    }

    /** A non-empty JSON array of focus positions. */
    static List<Long> requireFocusPositions(final CameraCommand c, final String name) {
        final Object raw = c.getArgs().get(name);
        if (!(raw instanceof List) || ((List<?>) raw).isEmpty()) {
            throw new IllegalArgumentException("'" + c.getOp() + "' requires '" + name
                    + "': a non-empty array of focus positions");
        }
        final List<?> list = (List<?>) raw;
        if (list.size() > MAX_STACK_PHOTOS) {
            throw new IllegalArgumentException("'" + name + "' holds " + list.size() + " positions; at most "
                    + MAX_STACK_PHOTOS);
        }
        final List<Long> positions = new ArrayList<>();
        for (int i = 0; i < list.size(); i++) {
            final Object item = list.get(i);
            if (item == null) {
                throw new IllegalArgumentException("'" + name + "[" + i + "]' must be a number");
            }
            positions.add(toUnsignedInt32(item, name + "[" + i + "]"));
        }
        return positions;
    }

    /**
     * An unsigned 32-bit argument (a focus position). JSON numbers above
     * {@code Integer.MAX_VALUE} arrive as Long or Double, so go through Number and
     * reject fractions and anything out of range rather than truncating.
     */
    static long requireUnsignedInt32(final CameraCommand c, final String name) {
        final Object raw = c.getArgs().get(name);
        if (raw == null) {
            throw new IllegalArgumentException("'" + c.getOp() + "' requires numeric argument '" + name + "'");
        }
        return toUnsignedInt32(raw, name);
    }

    private static long toUnsignedInt32(final Object raw, final String name) {
        final long value;
        if (raw instanceof Integer || raw instanceof Long || raw instanceof Short || raw instanceof Byte) {
            value = ((Number) raw).longValue();
        } else if (raw instanceof java.math.BigInteger) {
            final java.math.BigInteger big = (java.math.BigInteger) raw;
            if (big.bitLength() > 33) {
                throw new IllegalArgumentException("'" + name + "' must be 0.."
                        + CanonLensControlSource.MAX_FOCUS_POSITION + ", got: " + raw);
            }
            value = big.longValue();
        } else {
            final double d;
            if (raw instanceof Number) {
                d = ((Number) raw).doubleValue();
            } else {
                try {
                    d = Double.parseDouble(String.valueOf(raw).trim());
                } catch (NumberFormatException e) {
                    throw new IllegalArgumentException("'" + name + "' must be a number, got: " + raw);
                }
            }
            if (Double.isNaN(d) || d != Math.rint(d)) {
                throw new IllegalArgumentException("'" + name + "' must be a whole number, got: " + raw);
            }
            if (d < 0 || d > CanonLensControlSource.MAX_FOCUS_POSITION) {
                throw new IllegalArgumentException("'" + name + "' must be 0.."
                        + CanonLensControlSource.MAX_FOCUS_POSITION + ", got: " + raw);
            }
            value = (long) d;
        }
        if (value < 0 || value > CanonLensControlSource.MAX_FOCUS_POSITION) {
            throw new IllegalArgumentException("'" + name + "' must be 0.."
                    + CanonLensControlSource.MAX_FOCUS_POSITION + ", got: " + raw);
        }
        return value;
    }

    private static double optionalNonNegative(final CameraCommand c, final String name, final double fallback) {
        final Object raw = c.getArgs().get(name);
        if (raw == null) {
            return fallback;
        }
        final double value;
        if (raw instanceof Number) {
            value = ((Number) raw).doubleValue();
        } else {
            try {
                value = Double.parseDouble(String.valueOf(raw).trim());
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("'" + name + "' must be a number, got: " + raw);
            }
        }
        if (Double.isNaN(value) || value < 0) {
            throw new IllegalArgumentException("'" + name + "' must be 0 or more, got: " + raw);
        }
        return value;
    }

    /** A 0..1 fraction argument, rejected loudly rather than silently clamped. */
    private static double requireFraction(final CameraCommand c, final String name) {
        final Object raw = c.getArgs().get(name);
        if (raw == null) {
            throw new IllegalArgumentException("'" + c.getOp() + "' requires argument '" + name + "'");
        }
        final double value;
        if (raw instanceof Number) {
            value = ((Number) raw).doubleValue();
        } else {
            try {
                value = Double.parseDouble(String.valueOf(raw).trim());
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("'" + name + "' must be a number between 0 and 1, got: " + raw);
            }
        }
        if (value < 0 || value > 1 || Double.isNaN(value)) {
            throw new IllegalArgumentException("'" + name + "' must be between 0 and 1, got: " + value);
        }
        return value;
    }

    private Map<String, Object> liveViewStatus() {
        final Map<String, Object> data = new LinkedHashMap<>();
        // Must be false when nothing is active: `getActive() != JNI` is also true
        // for null, which reported live view as available with no driver at all.
        final CameraDriver active = registry.getActive();
        final boolean supported = active != null
                && active != CameraDriver.JNI
                && driver instanceof CanonLiveViewSource;
        data.put("liveViewSupported", supported);
        // Ask the *concrete* driver: the injected bean is a delegate that
        // implements every capability interface unconditionally, so testing it
        // would report every capability as available on every driver.
        final CanonDriverWrapperInterface concrete = concreteDriver();
        data.put("autoFocusSupported", supported && concrete instanceof CanonAutoFocusSource);
        data.put("lensControlSupported", active != null && concrete instanceof CanonLensControlSource);
        data.put("hostCaptureSupported", active != null && concrete instanceof CanonHostCaptureSource);
        // Live view is consumed over HTTP, not this protocol — a JSON channel
        // cannot carry 15fps of JPEG without wrecking the WebSocket.
        data.put("liveViewMjpeg", "/api/camera/liveview.mjpg");
        data.put("liveViewJpeg", "/api/camera/liveview.jpg");
        return data;
    }

    private Map<String, Object> settings() throws Exception {
        final Map<String, Object> data = new LinkedHashMap<>();
        data.put("iso", setting(driver.getIsoSetting(), driver.getListOfIsoOptions()));
        data.put("aperture", setting(driver.getApertureSetting(), driver.getListOfApertureOptions()));
        data.put("shutterSpeed", setting(driver.getCurrentShutterSpeed(), driver.getShutterSpeedOptions()));
        data.put("quality", setting(driver.getCurrentImageQuality(), driver.getImageQualityOptions()));
        data.put("whiteBalance", setting(driver.getWhiteBalanceSetting(), driver.getListOfWhiteBalanceOptions()));
        return data;
    }

    /**
     * Both current value and options use the historical {@code "<value>:<label>"}
     * encoding. v2 splits them so clients never have to parse strings.
     */
    private Map<String, Object> setting(final String current, final String[] options) {
        final Map<String, Object> data = new LinkedHashMap<>();
        data.put("current", decode(current));
        final List<Map<String, Object>> decoded = new ArrayList<>();
        if (options != null) {
            for (String option : options) {
                decoded.add(decode(option));
            }
        }
        data.put("options", decoded);
        return data;
    }

    private Map<String, Object> decode(final String encoded) {
        final Map<String, Object> data = new LinkedHashMap<>();
        if (encoded == null) {
            return data;
        }
        final int colon = encoded.indexOf(':');
        if (colon <= 0) {
            // Driver could not read the property (v1 signals this with a string
            // starting "camera") — pass the raw text through with no value.
            data.put("value", null);
            data.put("label", encoded);
            return data;
        }
        try {
            data.put("value", Integer.valueOf(encoded.substring(0, colon).trim()));
        } catch (NumberFormatException e) {
            data.put("value", null);
        }
        data.put("label", encoded.substring(colon + 1).trim());
        return data;
    }

    private Map<String, Object> setSetting(final String setting, final int value) throws Exception {
        final Map<String, Object> data = new LinkedHashMap<>();
        data.put("setting", setting);
        switch (setting) {
            case "iso":
                driver.setIso(value);
                data.put("current", decode(driver.getIsoSetting()));
                break;
            case "aperture":
                driver.setAperture(value);
                data.put("current", decode(driver.getApertureSetting()));
                break;
            case "shutterSpeed":
                driver.setShutterSpeed(value);
                data.put("current", decode(driver.getCurrentShutterSpeed()));
                break;
            case "quality":
                driver.setImageQuality(value);
                data.put("current", decode(driver.getCurrentImageQuality()));
                break;
            case "whiteBalance":
                driver.setWhiteBalance(value);
                data.put("current", decode(driver.getWhiteBalanceSetting()));
                break;
            default:
                throw new IllegalArgumentException("Unknown setting '" + setting
                        + "'. Known: iso, aperture, shutterSpeed, quality, whiteBalance");
        }
        return data;
    }

    /** The camera's raw temperature status, or null when the driver or camera cannot say. */
    private Long tempStatus() {
        try {
            return driver instanceof CanonTemperatureSource ? ((CanonTemperatureSource) driver).getTempStatus() : null;
        } catch (Throwable t) {
            return null;
        }
    }

    private boolean safeReady() {
        try {
            return driver.isReady();
        } catch (Throwable t) {
            return false;
        }
    }

    private String activeDriverId() {
        final CameraDriver current = registry.getActive();
        return current == null ? null : current.getId();
    }

    private void onDriverChanged(final CameraDriver driver) {
        final Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("ready", safeReady());
        publishEvent("driverChanged", extra);
    }
}
