package nl.bytesoflife.inspector;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

public class SimulatedCanonDriverWrapper implements CanonDriverWrapperInterface, CanonLiveViewSource, CanonAutoFocusSource,
        CanonLensControlSource, CanonHostCaptureSource, CanonTemperatureSource, CanonBracketSource {

    private static final Logger logger = LoggerFactory.getLogger(SimulatedCanonDriverWrapper.class);

    private final ExecutorService executorService = Executors.newSingleThreadExecutor();
    private List<CanonDriverListener> listeners = new ArrayList<>();
    
    // Simulated camera state
    private boolean isInitialized = false;
    private boolean isSessionOpen = false;
    private int currentAperture = 2;   // index into APERTURES
    private int currentIso = 0;        // index into ISO_SPEEDS
    private int currentShutterSpeed = 3; // index into SHUTTER_SPEEDS
    private int currentImageQuality = 2; // index into IMAGE_QUALITIES
    private int currentWhiteBalance = 0;  // index into WHITE_BALANCES
    private int photoCounter = 0;

    public void addListener(CanonDriverListener listener) {
        listeners.add(listener);
    }

    private void handleConnect() {
        for (CanonDriverListener listener : listeners) {
            listener.onCameraConnect();
        }
    }

    private void handleDisconnect() {
        for (CanonDriverListener listener : listeners) {
            listener.onCameraDisconnect();
        }
    }

    private void handlePictureTaken() {
        for (CanonDriverListener listener : listeners) {
            listener.onCameraPictureTaken();
        }
    }

    /** Started explicitly by CameraDriverRegistry — see CanonDriverWrapperInterface#start. */
    public synchronized void start() {
        executorService.submit(() -> {
            logger.info("Starting simulated camera");
            isInitialized = true;
            isSessionOpen = true;
            handleConnect();
        });
    }

    public synchronized void stop() {
        executorService.submit(() -> {
            logger.info("Stopping simulated camera");
            isSessionOpen = false;
            isInitialized = false;
            liveViewConsumers.set(0);
            handleDisconnect();
        });
    }

    public boolean isReady() {
        return isInitialized && isSessionOpen;
    }

    public synchronized int init() throws ExecutionException, InterruptedException {
        return executorService.submit(() -> {
            logger.info("Simulated camera init");
            isInitialized = true;
            return 0; // Success
        }).get();
    }

    public synchronized int terminate() throws ExecutionException, InterruptedException {
        return executorService.submit(() -> {
            logger.info("Simulated camera terminate");
            isInitialized = false;
            isSessionOpen = false;
            return 0; // Success
        }).get();
    }

    public synchronized int initCamera() throws ExecutionException, InterruptedException {
        return executorService.submit(() -> {
            logger.info("Simulated camera initCamera");
            return 0; // Success
        }).get();
    }

    public synchronized int takePhoto() throws ExecutionException, InterruptedException {
        return executorService.submit(() -> {
            logger.info("Simulated camera takePhoto");
            photoCounter++;
            handlePictureTaken();
            return 0; // Success
        }).get();
    }

    public synchronized int openSession() throws ExecutionException, InterruptedException {
        return executorService.submit(() -> {
            logger.info("Simulated camera openSession");
            isSessionOpen = true;
            return 0; // Success
        }).get();
    }

    public synchronized int closeSession() throws ExecutionException, InterruptedException {
        return executorService.submit(() -> {
            logger.info("Simulated camera closeSession");
            isSessionOpen = false;
            return 0; // Success
        }).get();
    }

    public synchronized int setFocusBracketing(CanonDriver.EdsFocusShiftSet item) throws ExecutionException, InterruptedException {
        return executorService.submit(() -> {
            logger.info("Simulated camera setFocusBracketing");
            return 0; // Success
        }).get();
    }

    public synchronized String[] getAllImageInfo() throws ExecutionException, InterruptedException {
        return executorService.submit(() -> {
            logger.info("Simulated camera getAllImageInfo");
            // Return simulated image names
            String[] images = new String[photoCounter];
            for (int i = 0; i < photoCounter; i++) {
                images[i] = "IMG_" + String.format("%04d", i + 1) + ".JPG";
            }
            return images;
        }).get();
    }

    public synchronized int formatAll() throws ExecutionException, InterruptedException {
        return executorService.submit(() -> {
            logger.info("Simulated camera formatAll");
            photoCounter = 0;
            return 0; // Success
        }).get();
    }

    public synchronized byte[] getImage(String imageName) throws ExecutionException, InterruptedException {
        return executorService.submit(() -> {
            logger.info("Simulated camera getImage: " + imageName);
            // Return a small simulated JPEG image (minimal valid JPEG data)
            return new byte[]{
                (byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, // JPEG header
                0x00, 0x10, 0x4A, 0x46, 0x49, 0x46, 0x00, 0x01,     // JFIF marker
                0x01, 0x00, 0x01, 0x00, 0x01,                        // Basic image data
                (byte) 0xFF, (byte) 0xD9                             // JPEG end marker
            };
        }).get();
    }

    public synchronized void doAll() throws ExecutionException, InterruptedException {
        executorService.submit(() -> {
            logger.info("Simulated camera doAll");
            return null;
        }).get();
    }

    public synchronized boolean findCamera() throws ExecutionException, InterruptedException {
        return executorService.submit(() -> {
            logger.info("Simulated camera findCamera");
            return true; // Always find camera in simulation
        }).get();
    }

    public synchronized int setFocusBracketing() throws ExecutionException, InterruptedException {
        return executorService.submit(() -> {
            logger.info("Simulated camera setFocusBracketing");
            return 0; // Success
        }).get();
    }

    // Option lists use the "<index>:<label>" contract that CanonManager.js parses
    // with parseInt(v.split(':')[0]) and posts back as CANON_SET_*. Emitting a bare
    // label made that parse NaN, so simulated settings never actually changed.

    private static final String[] SHUTTER_SPEEDS =
            {"1/30", "1/60", "1/125", "1/250", "1/500", "1/1000", "1/2000", "1/4000"};
    private static final String[] WHITE_BALANCES =
            {"Auto", "Daylight", "Cloudy", "Tungsten", "Fluorescent"};
    private static final String[] ISO_SPEEDS =
            {"100", "200", "400", "800", "1600", "3200", "6400"};
    private static final String[] APERTURES =
            {"f/1.4", "f/2.0", "f/2.8", "f/4.0", "f/5.6", "f/8.0", "f/11", "f/16"};
    private static final String[] IMAGE_QUALITIES =
            {"RAW", "RAW+JPEG", "JPEG Fine", "JPEG Normal", "JPEG Basic"};

    private static String[] optionsOf(String[] labels) {
        String[] result = new String[labels.length];
        for (int i = 0; i < labels.length; i++) {
            result[i] = i + ":" + labels[i];
        }
        return result;
    }

    private static String optionAt(String[] labels, int index) {
        int clamped = Math.max(0, Math.min(index, labels.length - 1));
        return clamped + ":" + labels[clamped];
    }

    public synchronized String[] getShutterSpeedOptions() throws ExecutionException, InterruptedException {
        return executorService.submit(() -> {
            logger.info("Simulated camera getShutterSpeedOptions");
            return optionsOf(SHUTTER_SPEEDS);
        }).get();
    }

    public synchronized String getCurrentShutterSpeed() throws ExecutionException, InterruptedException {
        return executorService.submit(() -> {
            logger.info("Simulated camera getCurrentShutterSpeed");
            return optionAt(SHUTTER_SPEEDS, currentShutterSpeed);
        }).get();
    }

    public synchronized String setShutterSpeed(int shutterSpeed) throws ExecutionException, InterruptedException {
        return executorService.submit(() -> {
            logger.info("Simulated camera setShutterSpeed: " + shutterSpeed);
            currentShutterSpeed = shutterSpeed;
            return optionAt(SHUTTER_SPEEDS, currentShutterSpeed);
        }).get();
    }

    public synchronized String[] getListOfWhiteBalanceOptions() throws ExecutionException, InterruptedException {
        return executorService.submit(() -> {
            logger.info("Simulated camera getListOfWhiteBalanceOptions");
            return optionsOf(WHITE_BALANCES);
        }).get();
    }

    public synchronized String getWhiteBalanceSetting() throws ExecutionException, InterruptedException {
        return executorService.submit(() -> {
            logger.info("Simulated camera getWhiteBalanceSetting");
            return optionAt(WHITE_BALANCES, currentWhiteBalance);
        }).get();
    }

    public synchronized int setWhiteBalance(int whiteBalance) throws ExecutionException, InterruptedException {
        return executorService.submit(() -> {
            logger.info("Simulated camera setWhiteBalance: " + whiteBalance);
            currentWhiteBalance = whiteBalance;
            return 0; // Success
        }).get();
    }

    public synchronized String[] getListOfIsoOptions() throws ExecutionException, InterruptedException {
        return executorService.submit(() -> {
            logger.info("Simulated camera getListOfIsoOptions");
            return optionsOf(ISO_SPEEDS);
        }).get();
    }

    public synchronized String getIsoSetting() throws ExecutionException, InterruptedException {
        return executorService.submit(() -> {
            logger.info("Simulated camera getIsoSetting");
            return optionAt(ISO_SPEEDS, currentIso);
        }).get();
    }

    public synchronized int setIso(int iso) throws ExecutionException, InterruptedException {
        return executorService.submit(() -> {
            logger.info("Simulated camera setIso: " + iso);
            currentIso = iso;
            return 0; // Success
        }).get();
    }

    public synchronized String[] getListOfApertureOptions() throws ExecutionException, InterruptedException {
        return executorService.submit(() -> {
            logger.info("Simulated camera getListOfApertureOptions");
            return optionsOf(APERTURES);
        }).get();
    }

    public synchronized String getApertureSetting() throws ExecutionException, InterruptedException {
        return executorService.submit(() -> {
            logger.info("Simulated camera getApertureSetting");
            return optionAt(APERTURES, currentAperture);
        }).get();
    }

    public synchronized int setAperture(int aperture) throws ExecutionException, InterruptedException {
        return executorService.submit(() -> {
            logger.info("Simulated camera setAperture: " + aperture);
            currentAperture = aperture;
            return 0; // Success
        }).get();
    }

    public synchronized String[] getImageQualityOptions() throws ExecutionException, InterruptedException {
        return executorService.submit(() -> {
            logger.info("Simulated camera getImageQualityOptions");
            return optionsOf(IMAGE_QUALITIES);
        }).get();
    }

    public synchronized String getCurrentImageQuality() throws ExecutionException, InterruptedException {
        return executorService.submit(() -> {
            logger.info("Simulated camera getCurrentImageQuality");
            return optionAt(IMAGE_QUALITIES, currentImageQuality);
        }).get();
    }

    public synchronized int setImageQuality(int imageQuality) throws ExecutionException, InterruptedException {
        return executorService.submit(() -> {
            logger.info("Simulated camera setImageQuality: " + imageQuality);
            currentImageQuality = imageQuality;
            return 0; // Success
        }).get();
    }

    // --- simulated live view ---------------------------------------------
    // Exists so the protofoto live view UI can be driven end-to-end on a machine
    // with no camera attached. Frames are synthetic but they move, which is what
    // CanonLiveView.jsx's pixel-sampling staleness detector looks for.

    private final AtomicInteger liveViewConsumers = new AtomicInteger(0);
    private final AtomicInteger frameCounter = new AtomicInteger(0);

    @Override
    public void acquireLiveView() {
        if (liveViewConsumers.incrementAndGet() == 1) {
            logger.info("Simulated live view started");
        }
    }

    @Override
    public void releaseLiveView() {
        if (liveViewConsumers.get() <= 0) {
            return;
        }
        if (liveViewConsumers.decrementAndGet() == 0) {
            logger.info("Simulated live view stopped");
        }
    }

    /**
     * Pretend to focus.
     * <p>
     * Reports failure near the frame edges so the UI's red state is reachable
     * without a camera — real bodies do struggle at the extremes, and a simulator
     * that only ever succeeds leaves half the interface untested.
     */
    @Override
    public java.util.Map<String, Object> focusAt(double nx, double ny) throws InterruptedException {
        if (liveViewConsumers.get() <= 0) {
            throw new IllegalStateException("Live view must be running to focus on a point");
        }
        Thread.sleep(400); // lens travel, roughly
        boolean focused = nx >= 0.1 && nx <= 0.9 && ny >= 0.1 && ny <= 0.9;
        logger.info("Simulated auto-focus at ({}, {}) -> {}", nx, ny, focused ? "OK" : "failed");
        java.util.Map<String, Object> result = new java.util.LinkedHashMap<>();
        result.put("focused", focused);
        result.put("code", 0);
        result.put("reason", focused ? null : "SIMULATED_AF_NG");
        result.put("x", nx);
        result.put("y", ny);
        return result;
    }

    // --- simulated lens -------------------------------------------------
    // A lens whose focus position is a number in 0..0xFFFFFFFF, near edge at 0
    // and far edge at the top, so the lens ops can be exercised end-to-end with
    // no camera. Moves are instant; the real driver waits for the lens to stop.

    private static final long SIM_NEAR = 0L;
    private static final long SIM_FAR = MAX_FOCUS_POSITION;

    private long simFocusPosition = MAX_FOCUS_POSITION / 2;
    private boolean simFocusInitialised = false;

    @Override
    public synchronized java.util.Map<String, Object> focusInit() {
        requireSimSession();
        final java.util.List<java.util.Map<String, Object>> moves = new java.util.ArrayList<>();
        moves.add(simMove("near edge", SIM_NEAR));
        moves.add(simMove("far edge", SIM_FAR));
        simFocusInitialised = true;
        logger.info("Simulated focus edges registered: near {} far {}", SIM_NEAR, SIM_FAR);
        final java.util.Map<String, Object> result = new java.util.LinkedHashMap<>();
        result.put("near", SIM_NEAR);
        result.put("far", SIM_FAR);
        result.put("position", simFocusPosition);
        result.put("moves", moves);
        return result;
    }

    @Override
    public synchronized java.util.Map<String, Object> getFocusPosition() {
        requireSimSession();
        final java.util.Map<String, Object> result = new java.util.LinkedHashMap<>();
        result.put("position", simFocusPosition);
        result.put("initialised", simFocusInitialised);
        result.put("near", simFocusInitialised ? SIM_NEAR : null);
        result.put("far", simFocusInitialised ? SIM_FAR : null);
        return result;
    }

    @Override
    public synchronized java.util.Map<String, Object> setFocusPosition(final long position, final Approach approach,
                                                                       final double overshoot) {
        requireSimSession();
        if (position < 0 || position > MAX_FOCUS_POSITION) {
            throw new IllegalArgumentException("position must be 0.." + MAX_FOCUS_POSITION + ", got " + position);
        }
        final java.util.List<java.util.Map<String, Object>> moves = new java.util.ArrayList<>();
        if (approach != Approach.NONE) {
            final boolean fromFar = approach == Approach.FAR;
            final Long via = FocusMotion.approachPoint(position, fromFar,
                    simFocusInitialised ? SIM_NEAR : null, simFocusInitialised ? SIM_FAR : null, overshoot);
            if (via == null) {
                moves.add(simMove(fromFar ? "far edge" : "near edge", fromFar ? SIM_FAR : SIM_NEAR));
            } else {
                moves.add(simMove("position", via));
            }
        }
        moves.add(simMove("position", position));
        final java.util.Map<String, Object> result = new java.util.LinkedHashMap<>();
        result.put("position", simFocusPosition);
        result.put("target", position);
        result.put("approach", approach.name().toLowerCase());
        result.put("initialised", simFocusInitialised);
        result.put("moves", moves);
        return result;
    }

    private java.util.Map<String, Object> simMove(final String name, final long to) {
        final java.util.Map<String, Object> move = new java.util.LinkedHashMap<>();
        move.put("move", name);
        move.put("from", simFocusPosition);
        simFocusPosition = to;
        move.put("position", to);
        return move;
    }

    /** Always normal: the simulated camera does not heat up. */
    @Override
    public Long getTempStatus() {
        return isReady() ? 0L : null;
    }

    // --- simulated photos straight to a file -----------------------------
    // Real JPEG files, so a page that fuses a stack can be driven with no camera.
    // Each one is labelled with its focus position and file name.

    @Override
    public synchronized java.util.Map<String, Object> takePhotoToFile(final java.io.File file,
                                                                      final LiveViewMode liveView,
                                                                      final SaveTo saveTo) throws IOException {
        requireSimSession();
        final long started = System.nanoTime();
        final long bytes = writeSimPhoto(file);
        photoCounter++;
        logger.info("Simulated photo to file {} ({} bytes)", file, bytes);
        final java.util.Map<String, Object> result = new java.util.LinkedHashMap<>();
        result.put("file", file.getPath());
        result.put("bytes", bytes);
        result.put("shootMs", 0L);
        result.put("transferMs", (System.nanoTime() - started) / 1_000_000);
        result.put("tempStatus", getTempStatus());
        return result;
    }

    @Override
    public synchronized java.util.Map<String, Object> captureStack(final StackRequest request) {
        requireSimSession();
        final long started = System.nanoTime();
        final int count = request.positions.size();
        final java.util.List<java.util.Map<String, Object>> files = new java.util.ArrayList<>();
        for (int i = 0; i < count; i++) {
            final long position = request.positions.get(i);
            final java.io.File file = request.files.get(i);
            try {
                final long focusStarted = System.nanoTime();
                final java.util.Map<String, Object> moved = setFocusPosition(position,
                        i == 0 ? request.approach : Approach.NONE, request.overshoot);
                if (request.settleMs > 0) {
                    Thread.sleep(request.settleMs);
                }
                final long focusMs = (System.nanoTime() - focusStarted) / 1_000_000;
                final long transferStarted = System.nanoTime();
                final long bytes = writeSimPhoto(file);
                photoCounter++;
                final java.util.Map<String, Object> entry = new java.util.LinkedHashMap<>();
                entry.put("file", file.getPath());
                entry.put("position", position);
                entry.put("reachedPosition", moved.get("position"));
                entry.put("focusMs", focusMs);
                entry.put("shootMs", 0L);
                entry.put("transferMs", (System.nanoTime() - transferStarted) / 1_000_000);
                entry.put("bytes", bytes);
                if (request.options.temp) {
                    entry.put("tempStatus", getTempStatus());
                }
                files.add(entry);
            } catch (Exception e) {
                if (e instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
                throw new CameraOpException(e instanceof CameraOpException
                        ? ((CameraOpException) e).getCode() : "CAMERA_ERROR",
                        "photo " + (i + 1) + " of " + count + " (position " + position + "): " + e.getMessage());
            }
        }
        final long totalMs = (System.nanoTime() - started) / 1_000_000;
        logger.info("Simulated stack of {} photos in {} ms", count, totalMs);
        final java.util.Map<String, Object> result = new java.util.LinkedHashMap<>();
        if (request.options.shutterType != null) {
            result.put("shutterType", request.options.shutterType);
            result.put("previousShutterType", 0L);
        }
        result.put("files", files);
        result.put("totalMs", totalMs);
        return result;
    }

    // --- simulated focus bracketing ---------------------------------------
    // The setting is a real 32-byte EdsFocusShiftSet, so reading, merging and
    // writing it run the same code as on a camera. A bracket steps the simulated
    // lens towards far by SIM_BRACKET_STEP per increment.

    /** Focus units the simulated lens moves per frame at increment 1. */
    static final long SIM_BRACKET_STEP = 100_000L;

    private byte[] simFocusStacking = CanonBracketSource.applyFocusStacking(new byte[32], simStackingDefaults());

    private static java.util.Map<String, Integer> simStackingDefaults() {
        final java.util.Map<String, Integer> defaults = new java.util.LinkedHashMap<>();
        defaults.put("version", 3);
        defaults.put("shootingNumber", 10);
        defaults.put("stepWidth", 1);
        return defaults;
    }

    private java.util.Map<String, Object> simStackingResult() {
        final java.util.Map<String, Object> result = new java.util.LinkedHashMap<>();
        result.put("source", "struct");
        result.put("size", simFocusStacking.length);
        result.put("dataType", 14);
        result.put("hex", CanonBracketSource.hex(simFocusStacking));
        result.putAll(CanonBracketSource.decodeFocusStacking(simFocusStacking));
        return result;
    }

    @Override
    public synchronized java.util.Map<String, Object> getFocusStacking() {
        requireSimSession();
        return simStackingResult();
    }

    @Override
    public synchronized java.util.Map<String, Object> setFocusStacking(final java.util.Map<String, Integer> changes) {
        requireSimSession();
        final byte[] before = simFocusStacking;
        simFocusStacking = CanonBracketSource.applyFocusStacking(before, changes);
        final java.util.Map<String, Object> result = simStackingResult();
        result.put("previous", CanonBracketSource.decodeFocusStacking(before));
        result.put("previousHex", CanonBracketSource.hex(before));
        result.put("writtenHex", CanonBracketSource.hex(simFocusStacking));
        return result;
    }

    @Override
    public synchronized java.util.Map<String, Object> captureBracket(final BracketRequest request) {
        requireSimSession();
        final long started = System.nanoTime();
        final byte[] previous = simFocusStacking;
        final byte[] active = CanonBracketSource.applyFocusStacking(previous, request.settingChanges());
        final java.util.Map<String, Object> setting = CanonBracketSource.decodeFocusStacking(active);
        final int shots = (Integer) setting.get("shootingNumber");
        final int increment = (Integer) setting.get("stepWidth");
        final java.util.Map<String, Object> result = new java.util.LinkedHashMap<>();
        result.put("setting", setting);
        result.put("settingWritten", !java.util.Arrays.equals(active, previous));
        result.put("shots", shots);
        if (request.position != null) {
            if (request.approach != CanonLensControlSource.Approach.NONE && !simFocusInitialised) {
                throw new CameraOpException("FOCUS_NOT_INITIALISED", "the lens edges are not registered: "
                        + "run focusInit first, or pass approach none");
            }
            final java.util.Map<String, Object> moved = setFocusPosition(request.position, request.approach,
                    request.overshoot);
            result.put("startPosition", moved.get("position"));
            result.put("startMoves", moved.get("moves"));
        }
        result.put("positionBefore", simFocusPosition);
        result.put("pressMs", 0L);
        final java.util.List<java.util.Map<String, Object>> frames = new java.util.ArrayList<>();
        for (int i = 0; i < shots; i++) {
            final java.io.File file = request.file(i);
            try {
                if (i > 0) {
                    simFocusPosition = Math.min(SIM_FAR, simFocusPosition + increment * SIM_BRACKET_STEP);
                }
                final long transferStarted = System.nanoTime();
                final long bytes = writeSimPhoto(file);
                photoCounter++;
                final java.util.Map<String, Object> frame = new java.util.LinkedHashMap<>();
                frame.put("file", file.getPath());
                frame.put("bytes", bytes);
                frame.put("offeredMs", (transferStarted - started) / 1_000_000);
                frame.put("transferMs", (System.nanoTime() - transferStarted) / 1_000_000);
                frame.put("exifTime", ExifTime.read(file));
                if (request.samplePosition) {
                    frame.put("position", simFocusPosition);
                    frame.put("positionSource", "simulated");
                }
                frames.add(frame);
            } catch (Exception e) {
                throw new CameraOpException("CAMERA_ERROR",
                        "bracket frame " + (i + 1) + " of " + shots + ": " + e.getMessage());
            }
        }
        result.put("burstMs", (System.nanoTime() - started) / 1_000_000);
        result.put("positionAfter", simFocusPosition);
        result.put("orderChecked", CanonBracketSource.checkFrames(frames, shots));
        result.put("frames", frames);
        result.put("complete", true);
        if (request.samplePosition) {
            result.put("positionSource", "simulated");
            result.put("positionSamples", new java.util.ArrayList<>());
        }
        result.put("totalMs", (System.nanoTime() - started) / 1_000_000);
        logger.info("Simulated bracket of {} frames, increment {}", shots, increment);
        return result;
    }

    /** Only the two properties the bracket work is about; anything else is "unavailable" (0x50). */
    @Override
    public synchronized java.util.Map<String, Object> getProperty(final long id, final int param) {
        requireSimSession();
        final byte[] data;
        if (id == PROP_FOCUS_SHIFT_SETTING) {
            data = simFocusStacking;
        } else if (id == SIM_PROP_FOCUS_POSITION) {
            data = java.nio.ByteBuffer.allocate(4).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                    .putInt((int) simFocusPosition).array();
        } else {
            throw new CameraOpException("EDSDK_80", String.format(
                    "EdsGetPropertySize of property 0x%08X failed: EDS_ERR_PROPERTIES_UNAVAILABLE (0x00000050)", id));
        }
        final java.util.Map<String, Object> result = new java.util.LinkedHashMap<>();
        result.put("id", String.format("0x%08X", id));
        result.put("param", param);
        result.put("dataType", id == PROP_FOCUS_SHIFT_SETTING ? 14 : 9);
        result.put("size", data.length);
        result.put("hex", CanonBracketSource.hex(data));
        final java.nio.ByteBuffer buffer = java.nio.ByteBuffer.wrap(data).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        final java.util.List<Long> values = new java.util.ArrayList<>();
        for (int i = 0; i < data.length; i += 4) {
            values.add(Integer.toUnsignedLong(buffer.getInt(i)));
        }
        result.put("values", values);
        return result;
    }

    private static final long SIM_PROP_FOCUS_POSITION = 0x0100046eL;

    @Override
    public synchronized java.util.Map<String, Object> setProperty(final long id, final int param, final byte[] data) {
        requireSimSession();
        if (id == PROP_FOCUS_SHIFT_SETTING && data.length == simFocusStacking.length) {
            simFocusStacking = data.clone();
        } else if (id == SIM_PROP_FOCUS_POSITION && data.length == 4) {
            simFocusPosition = Integer.toUnsignedLong(
                    java.nio.ByteBuffer.wrap(data).order(java.nio.ByteOrder.LITTLE_ENDIAN).getInt());
        } else {
            throw new CameraOpException("EDSDK_80", String.format(
                    "write property 0x%08X failed: EDS_ERR_PROPERTIES_UNAVAILABLE (0x00000050)", id));
        }
        final java.util.Map<String, Object> result = new java.util.LinkedHashMap<>();
        result.put("id", String.format("0x%08X", id));
        result.put("param", param);
        result.put("size", data.length);
        result.put("hex", CanonBracketSource.hex(data));
        return result;
    }

    @Override
    public synchronized java.util.Map<String, Object> getLevel() {
        // A camera hanging slightly turned: roll 0.47, pitch -0.12 degrees.
        final java.nio.ByteBuffer pos = java.nio.ByteBuffer.allocate(CanonBracketSource.CAMERA_POS_SIZE)
                .order(java.nio.ByteOrder.LITTLE_ENDIAN);
        pos.putInt(2).putInt(0).putInt(47).putInt(-12);
        final java.util.Map<String, Object> result = CanonBracketSource.decodeLevel(pos.array());
        result.put("startedLiveView", false);
        result.put("startedLevel", !simLevelOn);
        result.put("ms", 0L);
        simLevelOn = true;
        return result;
    }

    private boolean simLevelOn = false;

    @Override
    public synchronized java.util.Map<String, Object> getShutter() {
        final java.util.Map<String, Object> result = new java.util.LinkedHashMap<>();
        result.put("shutter", CanonBracketSource.shutterName(simShutterType));
        result.put("shutterType", simShutterType);
        return result;
    }

    @Override
    public synchronized java.util.Map<String, Object> setShutter(final long shutterType) {
        final long previous = simShutterType;
        simShutterType = shutterType;
        final java.util.Map<String, Object> result = getShutter();
        result.put("previousShutterType", previous);
        return result;
    }

    private long simShutterType = 0;

    @Override
    public synchronized java.util.Map<String, Object> sendStatusCommand(final long command, final int param) {
        return sendCommand(command, param);
    }

    @Override
    public synchronized java.util.Map<String, Object> sendCommand(final long command, final int param) {
        requireSimSession();
        final java.util.Map<String, Object> result = new java.util.LinkedHashMap<>();
        result.put("command", String.format("0x%08X", command));
        result.put("param", param);
        return result;
    }

    private long writeSimPhoto(final java.io.File file) throws IOException {
        if (file.isDirectory()) {
            // ImageIO would delete an empty folder and write the file in its place.
            throw new IOException(file + " is a folder");
        }
        final BufferedImage image = new BufferedImage(1200, 800, BufferedImage.TYPE_INT_RGB);
        final Graphics2D g = image.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setColor(new Color(24, 32, 40));
            g.fillRect(0, 0, 1200, 800);
            // A band whose place follows the focus position, so frames of a stack differ.
            final int y = (int) (700.0 * simFocusPosition / MAX_FOCUS_POSITION);
            g.setColor(new Color(80, 200, 120));
            g.fillRect(0, y, 1200, 100);
            g.setColor(Color.WHITE);
            g.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 40));
            g.drawString("SIMULATED PHOTO", 40, 80);
            g.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 28));
            g.drawString("focus " + simFocusPosition, 40, 130);
            g.drawString(file.getName(), 40, 170);
        } finally {
            g.dispose();
        }
        if (!ImageIO.write(image, "jpeg", file)) {
            throw new IOException("No JPEG writer available");
        }
        return file.length();
    }

    private void requireSimSession() {
        if (!isReady()) {
            throw new CameraOpException("NO_SESSION", "No camera session open");
        }
    }

    @Override
    public byte[] nextLiveViewFrame() {
        if (liveViewConsumers.get() <= 0) {
            return null;
        }
        final int frame = frameCounter.getAndIncrement();
        final BufferedImage image = new BufferedImage(640, 426, BufferedImage.TYPE_INT_RGB);
        final Graphics2D g = image.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setColor(new Color(24, 32, 40));
            g.fillRect(0, 0, 640, 426);

            // Sweeping bar: guarantees the sampled pixel changes between frames.
            final int x = (int) (320 + 260 * Math.sin(frame / 12.0));
            g.setColor(new Color(80, 200, 120));
            g.fillRect(x - 20, 0, 40, 426);

            g.setColor(Color.WHITE);
            g.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 22));
            g.drawString("SIMULATED LIVE VIEW", 24, 40);
            g.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 16));
            g.drawString("frame " + frame, 24, 68);

            final ByteArrayOutputStream out = new ByteArrayOutputStream();
            ImageIO.write(image, "jpeg", out);
            return out.toByteArray();
        } catch (IOException e) {
            logger.warn("Failed to render simulated live view frame", e);
            return null;
        } finally {
            g.dispose();
        }
    }
}
