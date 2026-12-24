package nl.bytesoflife.inspector.sdk;

import com.sun.jna.Memory;
import com.sun.jna.Pointer;
import org.blackdread.camerabinding.jna.EdsFocusShiftSet;
import nl.bytesoflife.inspector.CanonDriver;
import nl.bytesoflife.inspector.CanonDriverListener;
import nl.bytesoflife.inspector.CanonDriverWrapperInterface;
import nl.bytesoflife.inspector.CameraOpException;
import nl.bytesoflife.inspector.CanonAutoFocusSource;
import nl.bytesoflife.inspector.BracketPositions;
import nl.bytesoflife.inspector.CanonBracketSource;
import nl.bytesoflife.inspector.ExifTime;
import nl.bytesoflife.inspector.CanonHostCaptureSource;
import nl.bytesoflife.inspector.CanonLensControlSource;
import nl.bytesoflife.inspector.CanonLiveViewSource;
import nl.bytesoflife.inspector.CanonTemperatureSource;
import nl.bytesoflife.inspector.FocusMotion;
import com.sun.jna.ptr.IntByReference;
import org.blackdread.camerabinding.jna.EdsdkLibrary;
import org.blackdread.cameraframework.api.command.builder.OpenSessionOptionBuilder;
import org.blackdread.cameraframework.util.ReleaseUtil;
import org.blackdread.camerabinding.jna.EdsdkLibrary.EdsCameraRef;
import org.blackdread.camerabinding.jna.EdsdkLibrary.EdsDirectoryItemRef;
import org.blackdread.camerabinding.jna.EdsCapacity;
import org.blackdread.camerabinding.jna.EdsPoint;
import org.blackdread.camerabinding.jna.EdsSize;
import org.blackdread.cameraframework.api.CallableCommand;
import org.blackdread.cameraframework.api.camera.CanonCamera;
import org.blackdread.cameraframework.api.command.CanonCommand;
import org.blackdread.cameraframework.api.command.TerminateSdkCommand;
import org.blackdread.cameraframework.api.command.builder.ShootOption;
import org.blackdread.cameraframework.api.command.builder.ShootOptionBuilder;
import org.blackdread.cameraframework.api.constant.EdsAv;
import org.blackdread.cameraframework.api.constant.EdsCameraCommand;
import org.blackdread.cameraframework.api.constant.EdsEvfAf;
import org.blackdread.cameraframework.api.constant.EdsEvfOutputDevice;
import org.blackdread.cameraframework.api.constant.EdsISOSpeed;
import org.blackdread.cameraframework.api.constant.EdsObjectEvent;
import org.blackdread.cameraframework.api.constant.EdsImageQuality;
import org.blackdread.cameraframework.api.constant.EdsPropertyID;
import org.blackdread.cameraframework.api.constant.EdsSaveTo;
import org.blackdread.cameraframework.api.constant.EdsShutterButton;
import org.blackdread.cameraframework.api.constant.EdsStateEvent;
import org.blackdread.cameraframework.api.constant.EdsTv;
import org.blackdread.cameraframework.api.constant.EdsWhiteBalance;
import org.blackdread.cameraframework.api.constant.EdsdkError;
import org.blackdread.cameraframework.api.constant.NativeEnum;
import org.blackdread.cameraframework.api.helper.factory.CanonFactory;
import org.blackdread.cameraframework.api.helper.initialisation.FrameworkInitialisation;
import org.blackdread.cameraframework.api.helper.logic.LiveViewReference;
import org.blackdread.cameraframework.util.ErrorUtil;
import org.blackdread.cameraframework.api.helper.logic.event.CameraAddedListener;
import org.blackdread.cameraframework.api.helper.logic.event.CameraObjectListener;
import org.blackdread.cameraframework.api.helper.logic.event.CameraStateListener;
import org.blackdread.cameraframework.exception.error.EdsdkErrorException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

/**
 * Canon driver backed by <a href="https://github.com/Blackdread/canon-sdk-java">canon-sdk-java</a>
 * (pure Java + JNA over EDSDK) instead of the hand-written {@code InspectorCamera.dll}
 * JNI layer.
 * <p>
 * Wire-compatible with {@link CanonDriverWrapperInterface} so the {@code CANON_*}
 * protocol in {@code Mohican} and the protofoto frontend need no changes. In
 * particular the option lists keep the historical {@code "<int>:<label>"} shape
 * that {@code CanonManager.js} parses with {@code parseInt(v.split(':')[0])} —
 * but the integer is now the real EDSDK property value (e.g. {@code 0x48} for ISO
 * 100) rather than an ordinal into a C++ lookup table, so it is stable across
 * bodies and lens combinations.
 * <p>
 * Threading: EDSDK requires all calls from one thread. canon-sdk-java enforces
 * that with its {@code CommandDispatcher}, so every SDK touch here goes through
 * {@link #submit} rather than a local executor.
 */
public class CanonSdkDriverWrapper implements CanonDriverWrapperInterface, CanonLiveViewSource, CanonAutoFocusSource,
        CanonLensControlSource, CanonHostCaptureSource, CanonTemperatureSource, CanonBracketSource {

    private static final Logger logger = LoggerFactory.getLogger(CanonSdkDriverWrapper.class);

    private static final int OK = EdsdkError.EDS_ERR_OK.value();
    /** Returned when we are asked to do something that needs an open session and there is none. */
    private static final int ERR_DEVICE_NOT_FOUND = EdsdkError.EDS_ERR_DEVICE_NOT_FOUND.value();

    /**
     * Save to the card, not the host. Focus bracketing is composited by the camera
     * and only the composite is written to the card, so a host-targeted shot would
     * hand us the individual frames instead of the stacked image.
     * <p>
     * {@code fetchEvents} and {@code waitForItemDownloadEvent} must be turned off
     * <b>together</b> — {@code ShootOptionBuilder.validate()} rejects
     * fetch-without-wait. Both are off here because the shot lands on the card:
     * there is no host download to wait for, and the framework's own event-fetcher
     * thread ({@code withEventFetcherLogic()} in {@link #init()}) already pumps
     * {@code EdsGetEvent}, so the shoot command must not also pump it.
     */
    private static ShootOption shootOption() {
        return new ShootOptionBuilder()
                .setSaveTo(EdsSaveTo.kEdsSaveTo_Camera)
                .setShootWithNoAF(true)
                .setShootAttemptCount(2)
                // We stop live view ourselves before shooting, so this would only
                // add an extra EVF probe at the moment the camera is busiest —
                // visible in the logs as "Live view seems off while testing status"
                // and a plausible contributor to the DEVICE_BUSY we then retry past.
                .setCheckLiveViewState(false)
                .setWaitForItemDownloadEvent(false)
                .setFetchEvents(false)
                .build();
    }

    private final List<CanonDriverListener> listeners = new ArrayList<>();
    private final AtomicInteger liveViewConsumers = new AtomicInteger(0);

    /** Set while a capture is in flight; counted down by the DirItemCreated event. */
    private final AtomicReference<CountDownLatch> pendingCapture = new AtomicReference<>();

    /** Set while an auto-focus is in flight; counted down by the AfResult event. */
    private final AtomicReference<CountDownLatch> pendingAf = new AtomicReference<>();
    private final AtomicReference<Long> lastAfResult = new AtomicReference<>();

    /** How long to wait for the lens to report back before releasing AF. */
    private static final long AF_RESULT_TIMEOUT_MS = 2500;

    /**
     * How long to let the camera write a shot before touching the card. Covers a
     * normal JPEG comfortably; an in-camera focus stack takes longer, but the
     * session refresh that follows is itself timeout-protected, so a slow write
     * degrades to a retryable failure rather than a wedge.
     */
    private static final long CAPTURE_SETTLE_MS = 2500;

    /** How long the camera needs after EVF goes down before it will accept a shot. */
    private static final long LIVE_VIEW_TO_SHOOT_SETTLE_MS = 2000;

    /** Retries for a busy camera: 1s, 2s, 4s, 8s — ~15s total, matching what the R8 needs. */
    private static final int SHOOT_BUSY_ATTEMPTS = 5;
    private static final long SHOOT_BUSY_RETRY_START_MS = 1000;

    /** Set by a capture; makes the next listing rebuild the session snapshot. */
    private volatile boolean cardDirty = false;
    /** Bumped on every acquire/release so a stale linger-stop can identify itself. */
    private final AtomicInteger liveViewGeneration = new AtomicInteger(0);

    /** How long EVF stays up after the last consumer leaves. Covers the ~200ms iOS poll gap. */
    private static final long LIVE_VIEW_LINGER_MS = 3000;

    private static final ScheduledExecutorService LINGER = Executors.newSingleThreadScheduledExecutor(r -> {
        final Thread t = new Thread(r, "camera-liveview-linger");
        t.setDaemon(true);
        return t;
    });

    private volatile CanonCamera camera;
    private volatile EdsCameraRef cameraRef;
    private volatile boolean sdkInitialised = false;
    private volatile boolean sessionOpen = false;
    private volatile boolean liveViewRunning = false;

    // Keep hard references: the framework holds these listeners weakly.
    private CameraAddedListener cameraAddedListener;
    private CameraObjectListener cameraObjectListener;
    private CameraStateListener cameraStateListener;

    @Override
    public void addListener(final CanonDriverListener listener) {
        listeners.add(listener);
    }

    /**
     * Set while {@link #refreshSession()} tears the session down and rebuilds it.
     * <p>
     * That refresh is an internal implementation detail of reading the card, not a
     * real disconnect — without this every image listing fired
     * disconnect/connect at the UI and pushed spurious CAMERA_EVENTs, twice per
     * {@code CANON_GET_LAST_IMAGE}.
     */
    private volatile boolean suppressConnectionEvents = false;

    /** Set by {@link #stop()} so in-flight reconnect attempts give up. */
    private volatile boolean stopped = false;

    /** Coalesces the several signals a single disconnect produces. */
    private final java.util.concurrent.atomic.AtomicBoolean reconnecting =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    /** Reconnect backoff: 1s doubling to 30s, then every 30s for as long as it takes. */
    private static final long RECONNECT_START_MS = 1000;
    private static final long RECONNECT_MAX_MS = 30_000;

    /** How often to probe a session nobody is using. Slow: this is a backstop, not the primary signal. */
    private static final long HEALTH_CHECK_SECONDS = 20;

    private java.util.concurrent.ScheduledFuture<?> healthCheck;

    private static final ScheduledExecutorService HEALTH = Executors.newSingleThreadScheduledExecutor(r -> {
        final Thread t = new Thread(r, "camera-health");
        t.setDaemon(true);
        return t;
    });

    private static final ExecutorService RECONNECT = Executors.newCachedThreadPool(r -> {
        final Thread t = new Thread(r, "camera-reconnect");
        t.setDaemon(true);
        return t;
    });

    private void handleConnect() {
        if (suppressConnectionEvents) {
            return;
        }
        for (CanonDriverListener listener : listeners) {
            listener.onCameraConnect();
        }
    }

    private void handleDisconnect() {
        if (suppressConnectionEvents) {
            return;
        }
        // A real disconnect may be a power cycle or a lens change, and either loses
        // the registered focus edges. The session refresh after a capture is
        // suppressed above and keeps them: the camera stays on through it.
        forgetFocusEdges();
        for (CanonDriverListener listener : listeners) {
            listener.onCameraDisconnect();
        }
    }

    private void handlePictureTaken() {
        for (CanonDriverListener listener : listeners) {
            listener.onCameraPictureTaken();
        }
    }

    /**
     * Auto-focus on a point of the live view image.
     *
     * @param nx horizontal position, 0..1 across the live view frame
     * @param ny vertical position, 0..1 down the live view frame
     * @return what happened, for the caller to turn into UI
     */
    @Override
    public Map<String, Object> focusAt(final double nx, final double ny) throws Exception {
        if (!requireSession()) {
            throw new IllegalStateException("No camera session open");
        }
        if (!liveViewRunning) {
            // The AF frame is a live-view concept: without EVF running there is no
            // coordinate system to place it in and the camera ignores the command.
            throw new IllegalStateException("Live view must be running to focus on a point");
        }

        final double cx = Math.max(0.0, Math.min(1.0, nx));
        final double cy = Math.max(0.0, Math.min(1.0, ny));

        final CountDownLatch afDone = new CountDownLatch(1);
        lastAfResult.set(null);
        pendingAf.set(afDone);
        try {
            return submit(() -> {
                // The coordinate system lives on the EVF *image*, not the camera ref
                // — asking the camera ref returns nothing useful. It is also not the
                // same as the JPEG's pixel size, which is why the caller sends a
                // fraction and we scale here rather than trusting client pixels.
                final EdsSize coord;
                try (LiveViewReference lv =
                             CanonFactory.liveViewLogic().getLiveViewImageReference(cameraRef)) {
                    coord = CanonFactory.propertyGetShortcutLogic()
                            .getEvfCoordinateSystem(lv.getImageRef().getValue());
                }

                final EdsPoint.ByValue point = new EdsPoint.ByValue();
                point.x = (int) Math.round(cx * coord.width);
                point.y = (int) Math.round(cy * coord.height);

                final EdsdkError placed = ErrorUtil.toEdsdkError(
                        CanonFactory.edsdkLibrary().EdsSetFramePoint(cameraRef, point, false));
                if (placed != EdsdkError.EDS_ERR_OK) {
                    throw placed.getException();
                }

                final EdsdkError started = ErrorUtil.toEdsdkError(
                        CanonFactory.edsdkLibrary().EdsSendCommand(cameraRef,
                                EdsCameraCommand.kEdsCameraCommand_DoEvfAf.value(),
                                EdsEvfAf.kEdsCameraCommand_EvfAf_ON.value()));

                // Give the lens a moment, then release AF. Leaving DoEvfAf ON holds
                // the lens driving and the next shot then reports the camera busy.
                boolean signalled = false;
                try {
                    signalled = afDone.await(AF_RESULT_TIMEOUT_MS, TimeUnit.MILLISECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                ErrorUtil.toEdsdkError(CanonFactory.edsdkLibrary().EdsSendCommand(cameraRef,
                        EdsCameraCommand.kEdsCameraCommand_DoEvfAf.value(),
                        EdsEvfAf.kEdsCameraCommand_EvfAf_OFF.value()));

                final Map<String, Object> result = new LinkedHashMap<>();
                // The command's return code is the only signal whose meaning is
                // documented, so it decides focused/not. kEdsStateEvent_AfResult is
                // reported raw alongside it: the API reference does not specify its
                // payload, so guessing a polarity would be worse than saying what we
                // saw. Once its meaning is confirmed on the R8 this can tighten.
                result.put("focused", started == EdsdkError.EDS_ERR_OK);
                result.put("code", started.value());
                result.put("reason", started == EdsdkError.EDS_ERR_OK ? null : started.name());
                result.put("afResultSignalled", signalled);
                result.put("afResultRaw", lastAfResult.get());
                result.put("x", cx);
                result.put("y", cy);
                result.put("coordinateSystem", coordMap(coord));
                result.put("point", pointMap(point));
                if (started != EdsdkError.EDS_ERR_OK) {
                    logger.info("Auto-focus at ({}, {}) did not lock: {}", cx, cy, started);
                }
                return result;
            });
        } finally {
            pendingAf.set(null);
        }
    }

    private static Map<String, Object> coordMap(final EdsSize size) {
        final Map<String, Object> m = new LinkedHashMap<>();
        m.put("width", size.width);
        m.put("height", size.height);
        return m;
    }

    private static Map<String, Object> pointMap(final EdsPoint point) {
        final Map<String, Object> m = new LinkedHashMap<>();
        m.put("x", point.x);
        m.put("y", point.y);
        return m;
    }

    /**
     * Bring live view back after a capture, off the caller's thread and retrying
     * while the camera is busy.
     * <p>
     * The first attempt lands milliseconds after the shutter, when the camera is
     * still writing the file, so it reliably gets EDS_ERR_DEVICE_BUSY. The original
     * version tried once and logged the failure — which left liveViewRunning false
     * while the browser's MJPEG connection was still open, so the stream fed on
     * nulls until it hit its empty-frame limit and killed itself. One photo
     * permanently ended live view for that session.
     * <p>
     * Asynchronous on purpose: the operator's photo must not wait on the feed
     * coming back. takePhoto returns as soon as the image exists, and live view
     * reappears a moment later.
     */
    private void restoreLiveViewAsync() {
        RECONNECT.execute(() -> {
            long delayMs = SHOOT_BUSY_RETRY_START_MS;
            for (int attempt = 1; attempt <= SHOOT_BUSY_ATTEMPTS; attempt++) {
                if (stopped || !sessionOpen || liveViewConsumers.get() <= 0) {
                    return; // nobody left watching, or we are going down
                }
                try {
                    synchronized (this) {
                        if (liveViewRunning || liveViewHold) {
                            // Held: a series of photos is running, and it brings
                            // live view back itself when it ends.
                            return;
                        }
                        submit(() -> {
                            CanonFactory.liveViewLogic().beginLiveView(cameraRef,
                                    EdsEvfOutputDevice.kEdsEvfOutputDevice_PC);
                            return null;
                        });
                        liveViewRunning = true;
                    }
                    logger.info("Live view restored after the shot");
                    return;
                } catch (Exception e) {
                    if (codeOf(e) != EdsdkError.EDS_ERR_DEVICE_BUSY.value()
                            || attempt == SHOOT_BUSY_ATTEMPTS) {
                        logger.warn("Could not restore live view after the shot", e);
                        return;
                    }
                    logger.debug("Camera busy restoring live view {}/{}, retrying in {}ms",
                            attempt, SHOOT_BUSY_ATTEMPTS, delayMs);
                }
                try {
                    Thread.sleep(delayMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                delayMs *= 2;
            }
        });
    }

    /**
     * Shoot, retrying on {@code EDS_ERR_DEVICE_BUSY} with a growing delay.
     * <p>
     * This is Canon's own documented remedy for 129 ("reissue the command after a
     * while"), and on an R8 it is needed in the normal case rather than an
     * exceptional one: coming out of live view the body stays busy for several
     * seconds, far longer than {@code ShootOption.shootAttemptCount} retries — which
     * fire back-to-back with no delay — can cover.
     */
    private void shootWithBusyRetry() throws Exception {
        final int busyCode = EdsdkError.EDS_ERR_DEVICE_BUSY.value();
        Exception last = null;
        long delayMs = SHOOT_BUSY_RETRY_START_MS;
        for (int attempt = 1; attempt <= SHOOT_BUSY_ATTEMPTS; attempt++) {
            try {
                camera.getShoot().shoot(shootOption());
                return;
            } catch (Exception e) {
                last = e;
                if (codeOf(e) != busyCode || attempt == SHOOT_BUSY_ATTEMPTS) {
                    throw e;
                }
                logger.info("Camera busy on shot attempt {}/{}, retrying in {}ms",
                        attempt, SHOOT_BUSY_ATTEMPTS, delayMs);
                Thread.sleep(delayMs);
                delayMs *= 2;
            }
        }
        throw last;
    }

    /** EDSDK code carried by an exception chain, or -1 if it is not an EDSDK failure. */
    private static int codeOf(final Throwable t) {
        Throwable cause = t;
        while (cause != null) {
            if (cause instanceof EdsdkErrorException) {
                return ((EdsdkErrorException) cause).getEdsdkError().value();
            }
            cause = cause.getCause();
        }
        return -1;
    }

    /** Started explicitly by CameraDriverRegistry — see CanonDriverWrapperInterface#start. */
    @Override
    public void start() {
        stopped = false;
        startHealthCheck();
        try {
            final int initResult = init();
            if (initResult != OK) {
                logger.error("Canon SDK init failed: {}", initResult);
                return;
            }
            final int openResult = openSession();
            if (openResult != OK) {
                logger.error("Canon SDK openSession failed: {}", openResult);
            }
            // openSession() already notifies listeners on success.
        } catch (Throwable t) {
            // UnsatisfiedLinkError when EDSDK itself is missing (no EDSDK.dll on
            // Windows / no EDSDK.framework on macOS). Must not take mohican down.
            logger.error("Canon SDK startup failed", t);
        }
    }

    @Override
    public void stop() {
        // Before terminate(): otherwise the reconnect loop races the shutdown and
        // reopens the session we are trying to release, and the registry's switch
        // away from this driver never settles.
        stopped = true;
        stopHealthCheck();
        try {
            terminate();
        } catch (Throwable t) {
            logger.warn("Canon SDK shutdown failed", t);
        }
    }

    // --- health check -----------------------------------------------------

    /**
     * Backstop for a disconnect that produces no event at all — USB yanked, or the
     * camera switched off while idle. EDSDK does not always deliver
     * {@code kEdsStateEvent_Shutdown} in those cases, and without a poll the loss
     * would only surface when the operator next tried to shoot.
     * <p>
     * Deliberately cheap and non-intrusive: it only probes when the session is
     * believed open and nothing else is using the camera. Probing during a capture
     * or a live view stream would add USB traffic exactly when the camera is
     * busiest, which is what provokes DEVICE_BUSY.
     */
    private synchronized void startHealthCheck() {
        stopHealthCheck();
        healthCheck = HEALTH.scheduleWithFixedDelay(() -> {
            try {
                if (stopped || !sdkInitialised) {
                    return;
                }
                if (!sessionOpen) {
                    scheduleReconnect("health check found no session");
                    return;
                }
                if (liveViewRunning || pendingCapture.get() != null || pendingTransfers != null) {
                    return; // busy; a failing command would tell us anyway
                }
                final int connected = submit(() -> CanonFactory.cameraLogic().getCameraConnectedCount());
                if (connected <= 0) {
                    handleCameraLost("health check found no camera");
                }
            } catch (Exception e) {
                logger.debug("Camera health check failed", e);
                handleCameraLost("health check error: " + e.getMessage());
            }
        }, HEALTH_CHECK_SECONDS, HEALTH_CHECK_SECONDS, TimeUnit.SECONDS);
    }

    private synchronized void stopHealthCheck() {
        if (healthCheck != null) {
            healthCheck.cancel(false);
            healthCheck = null;
        }
    }

    @Override
    public boolean isReady() {
        return sdkInitialised && sessionOpen && cameraRef != null;
    }

    // --- lifecycle --------------------------------------------------------

    @Override
    public synchronized int init() {
        if (sdkInitialised) {
            return OK;
        }
        try {
            cameraAddedListener = event -> {
                // EDSDK saw a camera appear on the bus. Usually the operator just
                // plugged ours back in (or switched it on), so try to reclaim it.
                logger.info("Camera added: {}", event);
                scheduleReconnect("camera added");
            };
            cameraObjectListener = event -> {
                logger.debug("Object event: {}", event);
                if (event.getObjectEvent() == EdsObjectEvent.kEdsObjectEvent_DirItemCreated) {
                    // The camera has finished writing a file to the card. This is
                    // also what tells EDSDK's own directory tree about it, so a
                    // listing taken after this point will see the new image.
                    final CountDownLatch latch = pendingCapture.get();
                    if (latch != null) {
                        latch.countDown();
                    }
                }
                if (event.getObjectEvent() == EdsObjectEvent.kEdsObjectEvent_DirItemRequestTransfer) {
                    // A SaveTo Host shot: the camera holds the image until we
                    // download or cancel it. The handler owns this ref, so whoever
                    // takes it from here releases it.
                    onTransferOffered(new EdsDirectoryItemRef(event.getBaseRef().getPointer()));
                }
            };
            cameraStateListener = event -> {
                logger.debug("State event: {}", event);
                if (event.getStateEvent() == EdsStateEvent.kEdsStateEvent_AfResult) {
                    // Undocumented payload ("Not specified in API Reference"), so we
                    // record it rather than interpret it — see focusAt().
                    lastAfResult.set(event.getEventData());
                    final CountDownLatch latch = pendingAf.get();
                    if (latch != null) {
                        latch.countDown();
                    }
                }
                if (event.getStateEvent() == EdsStateEvent.kEdsStateEvent_Shutdown) {
                    // The camera is telling us it is going away — powered off, USB
                    // pulled, or auto-power-off. This is the only prompt notice we
                    // get; ignoring it left a stale session that every later command
                    // failed against.
                    logger.warn("Camera reported shutdown/disconnect");
                    handleCameraLost("camera reported shutdown");
                }
            };

            new FrameworkInitialisation()
                    .withEventFetcherLogic()
                    .registerCameraAddedEvent()
                    .withCameraAddedListener(cameraAddedListener)
                    .initialize();

            camera = new CanonCamera();
            sdkInitialised = true;
            return OK;
        } catch (Exception e) {
            return errorOf(e, "init");
        }
    }

    @Override
    public synchronized int terminate() {
        if (!sdkInitialised) {
            return OK;
        }
        try {
            closeSession();
            CanonFactory.commandDispatcher().scheduleCommand(new TerminateSdkCommand());
            sdkInitialised = false;
            camera = null;
            cameraRef = null;
            return OK;
        } catch (Exception e) {
            return errorOf(e, "terminate");
        }
    }

    /**
     * The JNI driver used this to (re)acquire the camera handle. Here the handle
     * comes from {@link #openSession()}, so this only has to make sure the SDK is up.
     */
    @Override
    public synchronized int initCamera() {
        return init();
    }

    @Override
    public synchronized int openSession() {
        final int initResult = init();
        if (initResult != OK) {
            return initResult;
        }
        if (sessionOpen) {
            return OK;
        }
        try {
            cameraRef = openSessionWithLensProperties();
            sessionOpen = true;

            await(camera.getEvent().registerObjectEventCommand());
            await(camera.getEvent().registerStateEventCommand());
            CanonFactory.cameraObjectEventLogic().addCameraObjectListener(cameraObjectListener);
            CanonFactory.cameraStateEventLogic().addCameraStateListener(cameraRef, cameraStateListener);

            handleConnect();
            return OK;
        } catch (Exception e) {
            sessionOpen = false;
            return errorOf(e, "openSession");
        }
    }

    @Override
    public synchronized int closeSession() {
        if (!sessionOpen) {
            return OK;
        }
        try {
            if (liveViewRunning) {
                stopLiveView();
            }
            await(camera.closeSession());
            return OK;
        } catch (Exception e) {
            return errorOf(e, "closeSession");
        } finally {
            sessionOpen = false;
            cameraRef = null;
            liveViewConsumers.set(0);
            handleDisconnect();
        }
    }

    @Override
    public boolean findCamera() {
        if (!sdkInitialised && init() != OK) {
            return false;
        }
        try {
            return submit(() -> CanonFactory.cameraLogic().getCameraConnectedCount()) > 0;
        } catch (Exception e) {
            logger.warn("findCamera failed", e);
            return false;
        }
    }

    // --- capture ----------------------------------------------------------

    @Override
    public int takePhoto() {
        if (!requireSession()) {
            return ERR_DEVICE_NOT_FOUND;
        }
        // Drop live view before shooting and let the camera settle.
        //
        // Measured on an R8: a shot taken while (or just after) live view is
        // running returns EDS_ERR_DEVICE_BUSY, and the same shot succeeds once EVF
        // has been down for a moment. ShootOption.checkLiveViewState pauses EVF but
        // does not wait long enough for this body. It matters because protofoto's
        // whole flow is "aim with live view, then capture", so the busy path is the
        // normal path, not an edge case.
        final int liveViewWatchers = liveViewConsumers.get();
        final boolean liveViewWasUp;
        synchronized (this) {
            liveViewWasUp = liveViewRunning;
            if (liveViewWasUp) {
                stopLiveView();
            }
        }
        if (liveViewWasUp) {
            try {
                Thread.sleep(LIVE_VIEW_TO_SHOOT_SETTLE_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return errorOf(e, "takePhoto");
            }
        }

        // Arm before shooting: the event can arrive while shoot() is still returning.
        final CountDownLatch landed = new CountDownLatch(1);
        pendingCapture.set(landed);
        try {
            shootWithBusyRetry();

            // Let the camera finish writing before anything touches the card.
            // shoot() returns when the shutter command completes, well before the
            // file exists — and tearing the session down mid-write is what wedged
            // the R8 badly enough to need a power cycle.
            //
            // DirItemCreated is only a fast path here, not a requirement: measured
            // on an R8, a save-to-card shot never fires it (the object event
            // announces items offered to the *host*, and nothing is offered when
            // the image goes to the card). waitForItemDownloadEvent is unusable for
            // the same reason. So we wait for the event but fall back to a fixed
            // settle, and treat the timeout as normal rather than an error.
            landed.await(CAPTURE_SETTLE_MS, TimeUnit.MILLISECONDS);
            cardDirty = true;
            handlePictureTaken();
            return OK;
        } catch (Exception e) {
            return errorOf(e, "takePhoto");
        } finally {
            pendingCapture.set(null);
            // Put live view back for anyone still watching, so a capture does not
            // silently kill the feed the operator is aiming with.
            if (liveViewWasUp && liveViewWatchers > 0 && sessionOpen) {
                restoreLiveViewAsync();
            }
        }
    }

    @Override
    public String[] getAllImageInfo() {
        // EDSDK snapshots the card's directory tree when the session opens, so a
        // photo taken since then is invisible until the session is rebuilt. Verified
        // on an R8: after a shot the listing still ended at IMG_0466, and only a
        // fresh process saw IMG_0467.
        //
        // The rebuild is therefore necessary — but only after a capture, not on
        // every listing. Doing it unconditionally cost a session teardown per call
        // and, run immediately after the shutter, hung the camera hard. Gating on
        // cardDirty means a plain listing stays on the fast path (0.26s measured)
        // and the expensive rebuild happens once, after the settle in takePhoto.
        if (cardDirty) {
            cardDirty = false;
            refreshSession();
        }
        if (!requireSession()) {
            return new String[0];
        }
        try {
            final List<String> names = submit(() -> CanonSdkStorage.listImageNames(cameraRef));
            return names.toArray(new String[0]);
        } catch (Exception e) {
            logger.error("getAllImageInfo failed", e);
            return new String[0];
        }
    }

    /**
     * Close and re-open the session so the card listing is current, putting live
     * view back afterwards if anyone was watching. Without the restore, taking a
     * photo would silently kill the live view feed of every open protofoto tab.
     */
    private synchronized void refreshSession() {
        if (!sessionOpen) {
            return;
        }
        final int watchers = liveViewConsumers.get();
        suppressConnectionEvents = true;
        try {
            closeSession();
            if (openSession() != OK) {
                return;
            }
        } finally {
            suppressConnectionEvents = false;
        }
        if (watchers > 0) {
            liveViewConsumers.set(watchers);
            try {
                submit(() -> {
                    CanonFactory.liveViewLogic().beginLiveView(cameraRef,
                            EdsEvfOutputDevice.kEdsEvfOutputDevice_PC);
                    return null;
                });
                liveViewRunning = true;
            } catch (Exception e) {
                logger.warn("Could not restore live view after session refresh", e);
                liveViewConsumers.set(0);
            }
        }
    }

    @Override
    public byte[] getImage(final String imageName) {
        if (!requireSession()) {
            return new byte[0];
        }
        try {
            return submit(() -> CanonSdkStorage.download(cameraRef, imageName));
        } catch (Exception e) {
            logger.error("getImage({}) failed", imageName, e);
            return new byte[0];
        }
    }

    @Override
    public int formatAll() {
        if (!requireSession()) {
            return ERR_DEVICE_NOT_FOUND;
        }
        try {
            submit(() -> {
                CanonSdkStorage.formatAll(cameraRef);
                return null;
            });
            return OK;
        } catch (Exception e) {
            return errorOf(e, "formatAll");
        }
    }

    /** Legacy debug entry point from the JNI driver; nothing to do here. */
    @Override
    public void doAll() {
        logger.debug("doAll() is a no-op on the canon-sdk-java driver");
    }

    // --- focus bracketing -------------------------------------------------

    @Override
    public int setFocusBracketing(final CanonDriver.EdsFocusShiftSet item) {
        if (!requireSession()) {
            return ERR_DEVICE_NOT_FOUND;
        }
        try {
            return submit(() -> {
                final EdsFocusShiftSet struct = new EdsFocusShiftSet();
                struct.version = item.getVersion();
                struct.focusShiftFunction = item.getFocusShiftFunction();
                struct.shootingNumber = item.getShootingNumber();
                struct.stepWidth = item.getStepWidth();
                struct.exposureSmoothing = item.getExposureSmoothing();
                struct.focusStackingFunction = item.getFocusStackingFunction();
                struct.focusStackingTrimming = item.getFocusStackingTrimming();
                struct.flashInterval = item.getReserved();
                struct.write();

                final Pointer data = struct.getPointer();
                final EdsdkError error = org.blackdread.cameraframework.util.ErrorUtil.toEdsdkError(
                        CanonFactory.edsdkLibrary().EdsSetPropertyData(
                                cameraRef,
                                EdsPropertyID.kEdsPropID_FocusShiftSetting.value(),
                                0,
                                struct.size(),
                                data));
                if (error != EdsdkError.EDS_ERR_OK) {
                    logger.error("setFocusBracketing failed: {}", error);
                }
                return error.value();
            });
        } catch (Exception e) {
            return errorOf(e, "setFocusBracketing");
        }
    }

    /** No-arg variant kept for interface compatibility; the JNI driver had a hard-coded default. */
    @Override
    public int setFocusBracketing() {
        final CanonDriver.EdsFocusShiftSet defaults = new CanonDriver.EdsFocusShiftSet();
        defaults.setAll(3, 1, 5, 4, 1, 1, 1, 0);
        return setFocusBracketing(defaults);
    }

    // --- shutter speed ----------------------------------------------------

    @Override
    public String[] getShutterSpeedOptions() {
        return options(ref -> CanonFactory.propertyDescShortcutLogic().getTvDesc(ref));
    }

    @Override
    public String getCurrentShutterSpeed() {
        return current(ref -> CanonFactory.propertyGetShortcutLogic().getTv(ref));
    }

    @Override
    public String setShutterSpeed(final int shutterSpeed) {
        final int result = setProperty("shutterSpeed", shutterSpeed,
                value -> camera.getProperty().setShutterSpeedAsync(EdsTv.ofValue(value)));
        return result == OK ? getCurrentShutterSpeed() : "error: " + result;
    }

    // --- white balance ----------------------------------------------------

    @Override
    public String[] getListOfWhiteBalanceOptions() {
        return options(ref -> CanonFactory.propertyDescShortcutLogic().getWhiteBalanceDesc(ref));
    }

    @Override
    public String getWhiteBalanceSetting() {
        return current(ref -> CanonFactory.propertyGetShortcutLogic().getWhiteBalance(ref));
    }

    @Override
    public int setWhiteBalance(final int whiteBalance) {
        return setProperty("whiteBalance", whiteBalance,
                value -> camera.getProperty().setWhiteBalanceAsync(EdsWhiteBalance.ofValue(value)));
    }

    // --- ISO --------------------------------------------------------------

    @Override
    public String[] getListOfIsoOptions() {
        return options(ref -> CanonFactory.propertyDescShortcutLogic().getISOSpeedDesc(ref));
    }

    @Override
    public String getIsoSetting() {
        return current(ref -> CanonFactory.propertyGetShortcutLogic().getISOSpeed(ref));
    }

    @Override
    public int setIso(final int iso) {
        return setProperty("iso", iso,
                value -> camera.getProperty().setIsoSpeedAsync(EdsISOSpeed.ofValue(value)));
    }

    // --- aperture ---------------------------------------------------------

    @Override
    public String[] getListOfApertureOptions() {
        return options(ref -> CanonFactory.propertyDescShortcutLogic().getAvDesc(ref));
    }

    @Override
    public String getApertureSetting() {
        return current(ref -> CanonFactory.propertyGetShortcutLogic().getAv(ref));
    }

    @Override
    public int setAperture(final int aperture) {
        return setProperty("aperture", aperture,
                value -> camera.getProperty().setApertureAsync(EdsAv.ofValue(value)));
    }

    // --- image quality ----------------------------------------------------

    @Override
    public String[] getImageQualityOptions() {
        return options(ref -> CanonFactory.propertyDescShortcutLogic().getImageQualityDesc(ref));
    }

    @Override
    public String getCurrentImageQuality() {
        return current(ref -> CanonFactory.propertyGetShortcutLogic().getImageQuality(ref));
    }

    @Override
    public int setImageQuality(final int imageQuality) {
        return setProperty("imageQuality", imageQuality,
                value -> camera.getProperty().setImageQualityAsync(EdsImageQuality.ofValue(value)));
    }

    // --- lens: focus position memory ---------------------------------------
    //
    // EDSDK 13.20.10, "Focus Position Memory" (6.27).
    // The fork of canon-sdk-java carries some of these IDs, but they are used here
    // by number so the code reads against the manual and does not depend on it.

    /** Write, UInt32: 1 = register the current position as the near edge, 2 = as the far edge. */
    private static final int PROP_REGISTER_FOCUS_EDGE = 0x0100046c;
    /** Write, UInt32: 1 = drive to the near edge, 2 = drive to the far edge. */
    private static final int PROP_DRIVE_FOCUS_TO_EDGE = 0x0100046d;
    /** Read/write, UInt32: the focus position. */
    private static final int PROP_FOCUS_POSITION = 0x0100046e;

    /** Pseudo-property that switches the properties above on, written before EdsOpenSession. */
    private static final int PROP_ENABLE = 0x01000000;

    /** EDSDK {@code kEdsPropID_ShutterType}: 0 = electronic first curtain, 2 = mechanical, 3 = electronic. */
    private static final int PROP_SHUTTER_TYPE = 0x01000461;

    private static final int EDGE_NEAR = 1;
    private static final int EDGE_FAR = 2;

    /**
     * Property id and the magic {@code inParam} that enables it, from the manual.
     * Order as listed there.
     */
    private static final int[][] LENS_PROPERTY_ENABLES = {
            {PROP_REGISTER_FOCUS_EDGE, 0x5B960B1C},
            {PROP_DRIVE_FOCUS_TO_EDGE, 0x5AB16AAC},
            {PROP_FOCUS_POSITION, 0x5F745B48},
            // 6.16.2 "Focus bracketing settings": without it the property answers
            // EDS_ERR_PROTECTION_VIOLATION already at EdsGetPropertySize (measured on an R8).
            {(int) PROP_FOCUS_SHIFT_SETTING, 0x707571DF},
            // 6.24.2 "Shutter mode".
            {PROP_SHUTTER_TYPE, 0x4C157D57},
            // 6.12.2 "GetAngleInformation": the electronic level on live-view images.
            {(int) PROP_EVF_ROLLING_PITCHING, 0x5B3740D},
    };

    /**
     * {@code EDS_ERR_PROPERTIES_UNAVAILABLE} (0x50). Measured on an R8: reading
     * FocusPosition before the edges are registered, and while the lens drives to
     * an edge, answers this. It means "not readable right now", not a failure.
     */
    private static final int ERR_PROPERTIES_UNAVAILABLE = 0x50;

    /** How long to wait for the position to become readable right after a registration. */
    private static final long READABLE_AFTER_REGISTER_MS = 2000;

    /** True once focusInit has registered both edges since the camera last connected. */
    private volatile boolean focusInitialised = false;
    private volatile Long focusNear;
    private volatile Long focusFar;

    private void forgetFocusEdges() {
        if (focusInitialised) {
            logger.info("Focus edges forgotten: the camera disconnected, so they must be registered again");
        }
        focusInitialised = false;
        focusNear = null;
        focusFar = null;
    }

    /**
     * Open the session with the lens properties enabled.
     * <p>
     * The manual: "If you do the following before an open session, the properties
     * are enabled". canon-sdk-java's ordinary open finds the camera and opens it in
     * one step, so there is no gap to write them in. Here the camera ref is fetched
     * first, the enables are written to it, and then the session is opened on that
     * ref ("open session only"), which is what the ordinary open would have done.
     * <p>
     * Should any of this not work, the ordinary open runs instead: the lens ops then
     * fail, but everything that worked before still works.
     */
    private EdsCameraRef openSessionWithLensProperties() throws Exception {
        final EdsCameraRef ref;
        try {
            ref = submit(CanonSdkDriverWrapper::firstCameraRef);
        } catch (Exception e) {
            logger.warn("Could not fetch the camera ref ahead of the session ({}); "
                    + "opening without the lens properties", describe(e));
            return await(camera.openSession());
        }

        submit(() -> {
            enableLensProperties(ref);
            return null;
        });

        try {
            await(camera.openSession(new OpenSessionOptionBuilder()
                    .setOpenSessionOnly(true)
                    .setCameraRef(ref)
                    .setRegisterObjectEvent(false)
                    .setRegisterPropertyEvent(false)
                    .setRegisterStateEvent(false)
                    .build()));
        } catch (Exception e) {
            logger.warn("Opening the session on the prepared camera ref failed ({}); "
                    + "falling back to the ordinary open, without the lens properties", describe(e));
            try {
                submit(() -> {
                    ReleaseUtil.release(ref);
                    return null;
                });
            } catch (Exception releaseFailure) {
                logger.debug("Releasing the unused camera ref failed", releaseFailure);
            }
            return await(camera.openSession());
        }

        // What the ordinary open does after EdsOpenSession: hand the ref to the
        // CanonCamera (its shoot/property commands use it) and register the
        // framework's event handlers.
        camera.setCameraRef(ref);
        submit(() -> {
            CanonFactory.cameraObjectEventLogic().registerCameraObjectEvent(ref);
            CanonFactory.cameraPropertyEventLogic().registerCameraPropertyEvent(ref);
            CanonFactory.cameraStateEventLogic().registerCameraStateEvent(ref);
            return null;
        });
        logger.info("Camera session opened with the lens properties enabled");
        return ref;
    }

    /** The first camera on the bus, retained; runs on the EDSDK thread. */
    private static EdsCameraRef firstCameraRef() {
        final EdsdkLibrary lib = CanonFactory.edsdkLibrary();
        final EdsdkLibrary.EdsCameraListRef.ByReference listRef = new EdsdkLibrary.EdsCameraListRef.ByReference();
        throwIfError(lib.EdsGetCameraList(listRef), "EdsGetCameraList");
        try {
            final IntByReference count = new IntByReference();
            throwIfError(lib.EdsGetChildCount(listRef.getValue(), count), "EdsGetChildCount");
            if (count.getValue() <= 0) {
                throw EdsdkError.EDS_ERR_DEVICE_NOT_FOUND.getException();
            }
            final EdsCameraRef.ByReference cameraRef = new EdsCameraRef.ByReference();
            throwIfError(lib.EdsGetChildAtIndex(listRef.getValue(), 0, cameraRef), "EdsGetChildAtIndex");
            return cameraRef.getValue();
        } finally {
            ReleaseUtil.release(listRef);
        }
    }

    private static void throwIfError(final int code, final String what) {
        if (code != OK) {
            final EdsdkError error = edsdkErrorOrNull(code);
            if (error != null) {
                throw error.getException();
            }
            throw new IllegalStateException(what + " failed: " + codeText(code));
        }
    }

    /**
     * Write the enables for the focus position properties. Each is logged
     * with its EDSDK result so the first run on a body shows which it accepts; a
     * rejected one is not fatal.
     */
    private static void enableLensProperties(final EdsCameraRef ref) {
        for (int[] enable : LENS_PROPERTY_ENABLES) {
            final IntByReference data = new IntByReference(enable[0]);
            final int code = CanonFactory.edsdkLibrary().EdsSetPropertyData(
                    ref, PROP_ENABLE, enable[1], 4, data.getPointer());
            if (code == OK) {
                logger.info("Enabled lens property {} (0x{})", propertyName(enable[0]),
                        Integer.toHexString(enable[0]));
            } else {
                logger.warn("Enabling lens property {} (0x{}) failed: {}", propertyName(enable[0]),
                        Integer.toHexString(enable[0]), codeText(code));
            }
        }
        for (long[] enable : extraEnables(System.getProperty(EXTRA_ENABLES_PROPERTY))) {
            final IntByReference data = new IntByReference((int) enable[0]);
            final int code = CanonFactory.edsdkLibrary().EdsSetPropertyData(
                    ref, PROP_ENABLE, (int) enable[1], 4, data.getPointer());
            logger.info("Enable from -D{} for property 0x{}: {}", EXTRA_ENABLES_PROPERTY,
                    Long.toHexString(enable[0]), code == OK ? "ok" : codeText(code));
        }
    }

    /**
     * JVM property with further enables to write before the session opens, for
     * properties whose manual section gives the same instruction as the focus
     * position ones: {@code -Dmohican.camera.enable=0x01000457:0x1234ABCD,...}
     * (property id, then the inParam the manual prints for it).
     */
    static final String EXTRA_ENABLES_PROPERTY = "mohican.camera.enable";

    /** {@code {propertyId, inParam}} pairs; a malformed entry is logged and skipped. */
    static List<long[]> extraEnables(final String value) {
        final List<long[]> out = new ArrayList<>();
        if (value == null || value.trim().isEmpty()) {
            return out;
        }
        for (String entry : value.split(",")) {
            final String[] parts = entry.trim().split(":");
            try {
                if (parts.length != 2) {
                    throw new NumberFormatException();
                }
                out.add(new long[]{Long.decode(parts[0].trim()), Long.decode(parts[1].trim())});
            } catch (NumberFormatException e) {
                logger.warn("Ignoring '{}' in -D{}: expected <property id>:<inParam>", entry,
                        EXTRA_ENABLES_PROPERTY);
            }
        }
        return out;
    }

    private static String propertyName(final int propertyId) {
        switch (propertyId) {
            case PROP_REGISTER_FOCUS_EDGE:
                return "RegisterFocusEdge";
            case PROP_DRIVE_FOCUS_TO_EDGE:
                return "DriveFocusToEdge";
            case PROP_FOCUS_POSITION:
                return "FocusPosition";
            case (int) PROP_FOCUS_SHIFT_SETTING:
                return "FocusShiftSetting";
            case (int) PROP_EVF_ROLLING_PITCHING:
                return "Evf_RollingPitching";
            case PROP_SHUTTER_TYPE:
                return "ShutterType";
            default:
                return "0x" + Integer.toHexString(propertyId);
        }
    }

    @Override
    public Map<String, Object> focusInit() throws Exception {
        requireSessionForLens();
        forgetFocusEdges();
        final List<Map<String, Object>> moves = new ArrayList<>();

        moves.add(driveToEdge(EDGE_NEAR));
        writeUInt32(PROP_REGISTER_FOCUS_EDGE, EDGE_NEAR, "register near edge");
        final long near = readFocusPositionPatiently("after registering the near edge");
        logger.info("Near focus edge registered at {}", near);

        moves.add(driveToEdge(EDGE_FAR));
        writeUInt32(PROP_REGISTER_FOCUS_EDGE, EDGE_FAR, "register far edge");
        final long far = readFocusPositionPatiently("after registering the far edge");
        logger.info("Far focus edge registered at {}", far);

        final long position = readFocusPositionPatiently("at the end of focusInit");
        focusNear = near;
        focusFar = far;
        focusInitialised = true;

        final Map<String, Object> result = new LinkedHashMap<>();
        result.put("near", near);
        result.put("far", far);
        result.put("position", position);
        result.put("moves", moves);
        return result;
    }

    @Override
    public Map<String, Object> getFocusPosition() throws Exception {
        requireSessionForLens();
        final Map<String, Object> result = new LinkedHashMap<>();
        result.put("position", readFocusPosition());
        result.put("initialised", focusInitialised);
        result.put("near", focusNear);
        result.put("far", focusFar);
        return result;
    }

    @Override
    public Map<String, Object> setFocusPosition(final long position, final Approach approach,
                                                final double overshoot) throws Exception {
        requireSessionForLens();
        if (position < 0 || position > MAX_FOCUS_POSITION) {
            throw new IllegalArgumentException("position must be 0.." + MAX_FOCUS_POSITION + ", got " + position);
        }
        if (!focusInitialised) {
            logger.warn("setFocusPosition({}) before focusInit: the position may not mean anything yet", position);
        }
        final List<Map<String, Object>> moves = new ArrayList<>();
        if (approach != Approach.NONE) {
            final boolean fromFar = approach == Approach.FAR;
            final Long via = FocusMotion.approachPoint(position, fromFar, focusNear, focusFar, overshoot);
            if (via == null) {
                moves.add(driveToEdge(fromFar ? EDGE_FAR : EDGE_NEAR));
            } else {
                moves.add(moveTo(via));
            }
        }
        final Map<String, Object> last = moveTo(position);
        moves.add(last);

        final Map<String, Object> result = new LinkedHashMap<>();
        result.put("position", last.get("position"));
        result.put("target", position);
        result.put("approach", approach.name().toLowerCase());
        result.put("initialised", focusInitialised);
        result.put("moves", moves);
        return result;
    }

    private void requireSessionForLens() {
        if (!requireSession()) {
            throw new CameraOpException("NO_SESSION", "No camera session open");
        }
    }

    /**
     * Drive to an edge and wait for the lens to stop. The position is often not
     * readable before or during the drive (0x50); that is waited through, and if it
     * never becomes readable the wait is a fixed {@link FocusMotion#EDGE_TIMEOUT_MS}.
     */
    private Map<String, Object> driveToEdge(final int edge) throws Exception {
        final String name = edge == EDGE_NEAR ? "near edge" : "far edge";
        final Long start = tryReadFocusPosition();
        writeUInt32(PROP_DRIVE_FOCUS_TO_EDGE, edge, "drive to " + name);
        final FocusMotion.Still still = watchLens("drive to " + name, start, FocusMotion.EDGE_TIMEOUT_MS);

        final Map<String, Object> move = new LinkedHashMap<>();
        move.put("move", name);
        move.put("from", start);
        move.put("position", still.position);
        move.put("settleMs", still.elapsedMs);
        move.put("timedOut", still.timedOut);
        move.put("readable", still.everReadable);
        return move;
    }

    /** Write a focus position and wait for the lens to stop. */
    private Map<String, Object> moveTo(final long target) throws Exception {
        final Long start = tryReadFocusPosition();
        writeUInt32(PROP_FOCUS_POSITION, target, "set FocusPosition " + target);
        final FocusMotion.Still still = watchLens("move to " + target, start, FocusMotion.TIMEOUT_MS);
        final Map<String, Object> move = new LinkedHashMap<>();
        move.put("move", "position");
        move.put("target", target);
        move.put("from", start);
        move.put("position", still.position);
        move.put("settleMs", still.elapsedMs);
        move.put("timedOut", still.timedOut);
        move.put("readable", still.everReadable);
        return move;
    }

    /**
     * Wait for the lens to stop after a move, logging each change in what the
     * poll reads (position, or unavailable) with the time since the command.
     */
    private FocusMotion.Still watchLens(final String what, final Long start, final long timeoutMs)
            throws Exception {
        final FocusMotion.Still still = FocusMotion.waitUntilStill(this::tryReadFocusPosition, start,
                Thread::sleep, timeoutMs, (elapsedMs, position) -> logger.info("Lens {} +{} ms: {}", what,
                        elapsedMs, position == null ? "position unavailable (0x50)" : position));
        if (!still.everReadable) {
            logger.warn("Lens {}: position never became readable within {} ms; treated as a fixed wait of {} ms",
                    what, timeoutMs, still.elapsedMs);
        } else if (still.timedOut) {
            logger.warn("Lens {}: still not settled after {} ms; last position {}", what, timeoutMs,
                    still.position);
        } else {
            logger.info("Lens {}: {} -> {} settled in {} ms", what, start, still.position, still.elapsedMs);
        }
        return still;
    }

    private long readFocusPosition() throws Exception {
        return readUInt32(PROP_FOCUS_POSITION, "read FocusPosition");
    }

    /**
     * The focus position, or {@code null} while EDSDK answers 0x50 (not readable
     * now). Any other error fails as usual.
     */
    private Long tryReadFocusPosition() throws Exception {
        final int[] code = new int[1];
        final long value = submit(() -> {
            final IntByReference out = new IntByReference();
            code[0] = CanonFactory.edsdkLibrary().EdsGetPropertyData(
                    cameraRef, PROP_FOCUS_POSITION, 0, 4, out.getPointer());
            return Integer.toUnsignedLong(out.getValue());
        });
        if (code[0] == ERR_PROPERTIES_UNAVAILABLE) {
            return null;
        }
        failIfError(code[0], "read FocusPosition");
        return value;
    }

    /** Read the position, giving it up to {@link #READABLE_AFTER_REGISTER_MS} to become readable. */
    private long readFocusPositionPatiently(final String when) throws Exception {
        long waited = 0;
        while (true) {
            final Long position = tryReadFocusPosition();
            if (position != null) {
                if (waited > 0) {
                    logger.info("FocusPosition readable {} after {} ms", when, waited);
                }
                return position;
            }
            if (waited >= READABLE_AFTER_REGISTER_MS) {
                // Fails with the 0x50 code and its name, which is what the caller should see.
                return readFocusPosition();
            }
            Thread.sleep(FocusMotion.POLL_MS);
            waited += FocusMotion.POLL_MS;
        }
    }

    /** Read a UInt32 property on the EDSDK thread, as an unsigned long. */
    private long readUInt32(final int propertyId, final String what) throws Exception {
        final int[] code = new int[1];
        final long value = submit(() -> {
            final IntByReference out = new IntByReference();
            code[0] = CanonFactory.edsdkLibrary().EdsGetPropertyData(
                    cameraRef, propertyId, 0, 4, out.getPointer());
            return Integer.toUnsignedLong(out.getValue());
        });
        failIfError(code[0], what);
        return value;
    }

    /** Write a UInt32 property on the EDSDK thread. */
    private void writeUInt32(final int propertyId, final long value, final String what) throws Exception {
        final int code = submit(() -> {
            final IntByReference in = new IntByReference((int) value);
            return CanonFactory.edsdkLibrary().EdsSetPropertyData(
                    cameraRef, propertyId, 0, 4, in.getPointer());
        });
        failIfError(code, what);
    }

    /**
     * Turn a non-zero EDSDK result into a {@link CameraOpException} carrying the
     * code, logged with its name and hex so a first run on new hardware says
     * exactly what the camera refused.
     */
    private void failIfError(final int code, final String what) {
        if (code == OK) {
            return;
        }
        final String text = codeText(code);
        logger.error("Camera command '{}' failed: {}", what, text);
        final EdsdkError error = edsdkErrorOrNull(code);
        if (error != null && isConnectionLost(error)) {
            handleCameraLost(what + " -> " + error);
        }
        throw new CameraOpException("EDSDK_" + code, what + " failed: " + text);
    }

    private static EdsdkError edsdkErrorOrNull(final int code) {
        for (EdsdkError error : EdsdkError.values()) {
            if (error.value() == code) {
                return error;
            }
        }
        return null;
    }

    /** {@code EDS_ERR_NOT_SUPPORTED (0x00000007)}, or the bare hex if EDSDK's table lacks it. */
    private static String codeText(final int code) {
        final EdsdkError error = edsdkErrorOrNull(code);
        final String hex = String.format("0x%08X", code);
        return error == null ? "unknown EDSDK error " + hex : error.name() + " (" + hex + ")";
    }

    private static String describe(final Exception e) {
        final int code = codeOf(e);
        return code >= 0 ? codeText(code) : String.valueOf(e.getMessage());
    }

    // --- temperature ------------------------------------------------------

    private static final int PROP_TEMP_STATUS = EdsPropertyID.kEdsPropID_TempStatus.value();

    /** So a body that does not report the status says so once, not per photo. */
    private volatile boolean tempStatusRefusalLogged = false;

    @Override
    public Long getTempStatus() {
        if (!sessionOpen || cameraRef == null) {
            return null;
        }
        try {
            final int[] code = new int[1];
            final long value = submit(() -> {
                final IntByReference out = new IntByReference();
                code[0] = CanonFactory.edsdkLibrary().EdsGetPropertyData(cameraRef, PROP_TEMP_STATUS, 0, 4,
                        out.getPointer());
                return Integer.toUnsignedLong(out.getValue());
            });
            if (code[0] == OK) {
                return value;
            }
            if (!tempStatusRefusalLogged) {
                tempStatusRefusalLogged = true;
                logger.info("The camera does not report its temperature status now: {}", codeText(code[0]));
            }
        } catch (Exception e) {
            logger.debug("Reading the temperature status failed", e);
        }
        return null;
    }

    // --- photos straight to a file ------------------------------------------
    //
    // takePhoto saves to the card, and reading that photo back costs a fixed wait,
    // a session rebuild, a card listing and a download. Here the camera is told to
    // save to the host instead: after the shutter it offers the image with
    // kEdsObjectEvent_DirItemRequestTransfer, and that one item is downloaded into
    // the caller's file. No wait, no session rebuild, no listing.

    private static final int PROP_SAVE_TO = EdsPropertyID.kEdsPropID_SaveTo.value();

    /** How long a busy camera is retried before a host-capture command gives up. */
    private static final long BUSY_RETRY_TIMEOUT_MS = 15_000;
    private static final long BUSY_RETRY_START_MS = 100;
    private static final long BUSY_RETRY_MAX_STEP_MS = 500;

    /** How long after the shutter command the camera may take to offer the image. */
    private static final long TRANSFER_OFFER_TIMEOUT_MS = 30_000;

    /**
     * Where transfer offers go while a host capture runs; null otherwise. Guarded by
     * {@link #transferLock} so an offer can never slip in behind the final drain.
     */
    private volatile BlockingQueue<EdsDirectoryItemRef> pendingTransfers;
    private final Object transferLock = new Object();

    /** While set, nothing but the host capture itself starts live view. */
    private volatile boolean liveViewHold = false;

    /** One takePhotoToFile or captureStack, from SaveTo Host to SaveTo restored. */
    private static final class HostCapture {
        final LiveViewMode liveView;
        final SaveTo saveTo;
        final BlockingQueue<EdsDirectoryItemRef> transfers = new LinkedBlockingQueue<>();
        Long previousSaveTo;
        boolean saveToChanged;
        boolean liveViewStopped;
        int shots;

        HostCapture(final LiveViewMode liveView, final SaveTo saveTo) {
            this.liveView = liveView;
            this.saveTo = saveTo;
        }
    }

    /** Called from the EDSDK event handler; must not wait on the EDSDK thread. */
    private void onTransferOffered(final EdsDirectoryItemRef item) {
        synchronized (transferLock) {
            if (pendingTransfers != null) {
                pendingTransfers.offer(item);
                return;
            }
        }
        // Nobody is waiting (a photo offered after its op gave up). Unanswered, the
        // camera would keep waiting for the host.
        RECONNECT.execute(() -> cancelTransfer(item));
    }

    private void cancelTransfer(final EdsDirectoryItemRef item) {
        try {
            submit(() -> {
                CanonSdkStorage.cancelTransfer(item);
                return null;
            });
        } catch (Exception e) {
            logger.warn("Could not cancel an unexpected transfer request", e);
        }
    }

    @Override
    public Map<String, Object> takePhotoToFile(final File file, final LiveViewMode liveView, final SaveTo saveTo)
            throws Exception {
        requireSessionForLens();
        final long started = System.nanoTime();
        final HostCapture capture = beginHostCapture(liveView, saveTo);
        try {
            final long prepareMs = msSince(started);
            final Map<String, Object> shot = shootToFile(capture, file);
            logger.info("Photo to file: prepare {} ms, shoot {} ms, transfer {} ms, {} bytes, temp status {} -> {}",
                    prepareMs, shot.get("shootMs"), shot.get("transferMs"), shot.get("bytes"),
                    shot.get("tempStatus"), file);
            final Map<String, Object> result = new LinkedHashMap<>();
            result.put("file", file.getPath());
            result.putAll(shot);
            return result;
        } finally {
            endHostCapture(capture);
        }
    }

    @Override
    public Map<String, Object> captureStack(final StackRequest request) throws Exception {
        requireSessionForLens();
        if (!request.options.isDefault()) {
            return captureStackTuned(request);
        }
        final long started = System.nanoTime();
        final int count = request.positions.size();
        final List<Map<String, Object>> files = new ArrayList<>();
        final HostCapture capture = beginHostCapture(request.liveView, request.saveTo);
        try {
            logger.info("Stack of {} photos: prepared in {} ms (live view {}, save to {})", count, msSince(started),
                    request.liveView.name().toLowerCase(), request.saveTo.name().toLowerCase());
            for (int i = 0; i < count; i++) {
                final long position = request.positions.get(i);
                final File file = request.files.get(i);
                try {
                    final long focusStarted = System.nanoTime();
                    final Long reached = moveFocusForStack(position,
                            i == 0 ? request.approach : Approach.NONE, request.overshoot,
                            request.liveView == LiveViewMode.MOVE);
                    if (request.settleMs > 0) {
                        Thread.sleep(request.settleMs);
                    }
                    final long focusMs = msSince(focusStarted);
                    final Map<String, Object> shot = shootToFile(capture, file);

                    final Map<String, Object> entry = new LinkedHashMap<>();
                    entry.put("file", file.getPath());
                    entry.put("position", position);
                    entry.put("reachedPosition", reached);
                    entry.put("focusMs", focusMs);
                    entry.putAll(shot);
                    files.add(entry);
                    logger.info("Stack photo {}/{}: position {} (reached {}), focus {} ms, shoot {} ms, "
                                    + "transfer {} ms, {} bytes, temp status {} -> {}", i + 1, count, position,
                            reached, focusMs, shot.get("shootMs"), shot.get("transferMs"), shot.get("bytes"),
                            shot.get("tempStatus"), file.getName());
                } catch (Exception e) {
                    if (e instanceof InterruptedException) {
                        Thread.currentThread().interrupt();
                    }
                    final String message = "photo " + (i + 1) + " of " + count + " (position " + position + "): "
                            + e.getMessage();
                    logger.error("Stack failed at {}", message);
                    throw new CameraOpException(opCodeOf(e), message);
                }
            }
        } finally {
            endHostCapture(capture);
        }
        final long totalMs = msSince(started);
        logger.info("Stack of {} photos done in {} ms ({} ms per photo)", count, totalMs, totalMs / count);
        final Map<String, Object> result = new LinkedHashMap<>();
        result.put("files", files);
        result.put("totalMs", totalMs);
        return result;
    }

    /**
     * captureStack with any of the optional speed arguments. Kept apart from the
     * loop above so that a stack without them runs exactly the code it always did.
     * <p>
     * What differs: the poll interval and the number of equal readings that count as
     * "lens stopped" are the caller's; the next lens move can be commanded as soon as
     * the camera offers the photo (or a fixed time after the shutter), so the download
     * runs while the lens travels; the shutter mode can be set for the stack; and
     * every photo reports where its time went.
     */
    private Map<String, Object> captureStackTuned(final StackRequest request) throws Exception {
        final StackOptions options = request.options;
        final long started = System.nanoTime();
        final int count = request.positions.size();
        final List<Map<String, Object>> files = new ArrayList<>();
        final Map<String, Object> result = new LinkedHashMap<>();
        final HostCapture capture = beginHostCapture(request.liveView, request.saveTo);
        Long previousShutter = null;
        boolean shutterChanged = false;
        // The photo a failure is reported against: the next one while the lens moves to it.
        int failing = 0;
        try {
            try {
                if (options.shutterType != null) {
                    previousShutter = readUInt32(PROP_SHUTTER_TYPE, "read ShutterType");
                    if (previousShutter.longValue() != options.shutterType) {
                        shutterChanged = true;
                        commandWhenNotBusy("set ShutterType " + options.shutterType,
                                () -> writeUInt32Now(PROP_SHUTTER_TYPE, options.shutterType));
                    }
                    result.put("shutterType", options.shutterType);
                    result.put("previousShutterType", previousShutter);
                }
                logger.info("Stack of {} photos (tuned: poll {} ms, {} equal readings, overlap {}, move after "
                                + "shutter {}, shutter type {}): prepared in {} ms", count, options.pollMs,
                        options.stillReads, options.overlap,
                        options.moveAfterShutterMs == null ? "off" : options.moveAfterShutterMs + " ms",
                        options.shutterType == null ? "as set" : options.shutterType, msSince(started));

                long focusStarted = System.nanoTime();
                Long reached = moveFocusForStack(request.positions.get(0), request.approach, request.overshoot,
                        false);
                if (request.settleMs > 0) {
                    Thread.sleep(request.settleMs);
                }
                long focusMs = msSince(focusStarted);
                Map<String, Object> moveDetail = null;
                // With downloadDuringNext: the previous photo, offered but not yet downloaded.
                EdsDirectoryItemRef pendingItem = null;
                Map<String, Object> pendingEntry = null;
                File pendingFile = null;

                final int command = EdsCameraCommand.kEdsCameraCommand_PressShutterButton.value();
                for (int i = 0; i < count; i++) {
                    failing = i;
                    final long position = request.positions.get(i);
                    final File file = request.files.get(i);
                    final boolean hasNext = i + 1 < count;
                    final long next = hasNext ? request.positions.get(i + 1) : 0;

                    final List<EdsDirectoryItemRef> stale = new ArrayList<>();
                    capture.transfers.drainTo(stale);
                    for (EdsDirectoryItemRef item : stale) {
                        logger.warn("Discarding an extra file the camera offered for the previous photo "
                                + "(image quality set to RAW+JPEG?)");
                        cancelTransfer(item);
                    }

                    // Without the wait for the lens: where it was when the shutter command went out.
                    final Long atPress = options.settle ? null : tryReadFocusPosition();
                    final long pressStarted = System.nanoTime();
                    commandWhenNotBusy("press shutter", () -> {
                        final EdsdkLibrary lib = CanonFactory.edsdkLibrary();
                        final int pressed = lib.EdsSendCommand(cameraRef, command,
                                EdsShutterButton.kEdsCameraCommand_ShutterButton_Completely_NonAF.value());
                        final int released = lib.EdsSendCommand(cameraRef, command,
                                EdsShutterButton.kEdsCameraCommand_ShutterButton_OFF.value());
                        if (pressed == OK && released != OK) {
                            logger.warn("Releasing the shutter button failed: {}", codeText(released));
                        }
                        return pressed;
                    });
                    final long pressMs = msSince(pressStarted);

                    long moveStarted = 0;
                    long moveCommandMs = 0;
                    if (hasNext && options.moveAfterShutterMs != null) {
                        final long wait = options.moveAfterShutterMs - (msSince(pressStarted) - pressMs);
                        if (wait > 0) {
                            Thread.sleep(wait);
                        }
                        moveStarted = System.nanoTime();
                        commandWhenNotBusy("set FocusPosition " + next,
                                () -> writeUInt32Now(PROP_FOCUS_POSITION, next));
                        moveCommandMs = msSince(moveStarted);
                    }

                    if (pendingItem != null) {
                        // The camera is taking this photo; fetch the previous one meanwhile.
                        failing = i - 1;
                        downloadStackPhoto(capture, pendingItem, pendingFile, pendingEntry);
                        failing = i;
                        pendingItem = null;
                    }

                    final EdsDirectoryItemRef item = capture.transfers.poll(TRANSFER_OFFER_TIMEOUT_MS,
                            TimeUnit.MILLISECONDS);
                    if (item == null) {
                        throw new CameraOpException("NO_TRANSFER", "the camera did not offer the photo for "
                                + "transfer within " + TRANSFER_OFFER_TIMEOUT_MS / 1000 + " s of the shutter command");
                    }
                    final long shootMs = msSince(pressStarted);
                    if (!options.settle) {
                        // Where the lens is now that the photo exists, before it is sent on.
                        reached = tryReadFocusPosition();
                    }

                    if (hasNext && options.overlap && moveStarted == 0) {
                        moveStarted = System.nanoTime();
                        commandWhenNotBusy("set FocusPosition " + next,
                                () -> writeUInt32Now(PROP_FOCUS_POSITION, next));
                        moveCommandMs = msSince(moveStarted);
                    }

                    final Map<String, Object> entry = new LinkedHashMap<>();
                    entry.put("file", file.getPath());
                    entry.put("position", position);
                    entry.put("reachedPosition", reached);
                    entry.put("focusMs", focusMs);
                    entry.put("shootMs", shootMs);
                    entry.put("transferMs", null);
                    entry.put("bytes", null);
                    if (options.temp) {
                        final long tempStarted = System.nanoTime();
                        entry.put("tempStatus", getTempStatus());
                        entry.put("tempMs", msSince(tempStarted));
                    }
                    entry.put("pressMs", pressMs);
                    if (!options.settle) {
                        entry.put("positionAtPress", atPress);
                    }
                    if (moveDetail != null) {
                        entry.putAll(moveDetail);
                    }
                    files.add(entry);
                    if (options.downloadDuringNext && hasNext) {
                        pendingItem = item;
                        pendingFile = file;
                        pendingEntry = entry;
                    } else {
                        downloadStackPhoto(capture, item, file, entry);
                    }
                    logger.info("Stack photo {}/{}: position {} (reached {}), focus {} ms {}, press {} ms, "
                                    + "shoot {} ms -> {}", i + 1, count, position, reached,
                            focusMs, moveDetail == null ? "" : moveDetail, pressMs, shootMs, file.getName());

                    if (hasNext) {
                        failing = i + 1;
                        if (moveStarted == 0) {
                            moveStarted = System.nanoTime();
                            commandWhenNotBusy("set FocusPosition " + next,
                                    () -> writeUInt32Now(PROP_FOCUS_POSITION, next));
                            moveCommandMs = msSince(moveStarted);
                        }
                        final int[] polls = new int[1];
                        long settleWaitMs = 0;
                        if (options.settle) {
                            final long settleStarted = System.nanoTime();
                            final FocusMotion.Still still = FocusMotion.waitUntilStill(() -> {
                                polls[0]++;
                                return tryReadFocusPosition();
                            }, reached, Thread::sleep, options.pollMs, options.stillReads, FocusMotion.TIMEOUT_MS,
                                    FocusMotion.MIN_WAIT_IF_UNMOVED_MS, FocusMotion.NO_LISTENER);
                            if (!still.everReadable) {
                                logger.warn("Stack: the focus position was not readable after the move to {}; "
                                        + "cannot tell whether the lens moved", next);
                            } else if (still.timedOut) {
                                logger.warn("Stack: the lens had not settled {} ms after the move to {}; last position {}",
                                        FocusMotion.TIMEOUT_MS, next, still.position);
                            } else if (still.position.equals(reached) && still.position != next) {
                                logger.warn("Stack: the lens did not move (still at {}, asked for {})", reached, next);
                            }
                            settleWaitMs = msSince(settleStarted);
                            reached = still.position;
                        }
                        if (request.settleMs > 0) {
                            Thread.sleep(request.settleMs);
                        }
                        focusMs = msSince(moveStarted);
                        moveDetail = new LinkedHashMap<>();
                        moveDetail.put("moveCommandMs", moveCommandMs);
                        moveDetail.put("settleWaitMs", settleWaitMs);
                        moveDetail.put("polls", polls[0]);
                    }
                }
            } catch (Exception e) {
                if (e instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
                final String message = "photo " + (failing + 1) + " of " + count + " (position "
                        + request.positions.get(failing) + "): " + e.getMessage();
                logger.error("Stack failed at {}", message);
                throw new CameraOpException(opCodeOf(e), message);
            } finally {
                if (shutterChanged && sessionOpen && cameraRef != null) {
                    final long restoreTo = previousShutter;
                    try {
                        commandWhenNotBusy("restore ShutterType " + restoreTo,
                                () -> writeUInt32Now(PROP_SHUTTER_TYPE, restoreTo));
                    } catch (Exception e) {
                        logger.error("Could not restore ShutterType to {}", restoreTo, e);
                        result.put("shutterRestoreError", String.valueOf(e.getMessage()));
                    }
                }
            }
        } finally {
            endHostCapture(capture);
        }
        final long totalMs = msSince(started);
        logger.info("Stack of {} photos done in {} ms ({} ms per photo)", count, totalMs, totalMs / count);
        result.put("files", files);
        result.put("totalMs", totalMs);
        return result;
    }

    /** Fetches one stack photo to its file and completes its result entry. */
    private void downloadStackPhoto(final HostCapture capture, final EdsDirectoryItemRef item, final File file,
                                    final Map<String, Object> entry) throws Exception {
        final long transferStarted = System.nanoTime();
        final long bytes;
        try {
            bytes = submit(() -> CanonSdkStorage.downloadTo(item, file));
        } catch (Exception e) {
            final int code = codeOf(e);
            if (code >= 0) {
                failIfError(code, "download to " + file);
            }
            throw e;
        }
        capture.shots++;
        entry.put("transferMs", msSince(transferStarted));
        entry.put("bytes", bytes);
    }

    /**
     * One lens move of a stack.
     *
     * @param withLiveView bring live view up for the move and down again before the shot
     * @return the position read back once the lens stopped, or null if it was never readable
     */
    private Long moveFocusForStack(final long position, final Approach approach, final double overshoot,
                                   final boolean withLiveView) throws Exception {
        if (withLiveView) {
            commandWhenNotBusy("start live view for the lens move", () -> {
                try {
                    CanonFactory.liveViewLogic().beginLiveView(cameraRef, EdsEvfOutputDevice.kEdsEvfOutputDevice_PC);
                    return OK;
                } catch (EdsdkErrorException e) {
                    return e.getEdsdkError().value();
                }
            });
            liveViewRunning = true;
        }
        final Map<String, Object> moved;
        try {
            moved = setFocusPosition(position, approach, overshoot);
        } finally {
            if (withLiveView) {
                synchronized (this) {
                    stopLiveView();
                }
            }
        }
        @SuppressWarnings("unchecked")
        final List<Map<String, Object>> moves = (List<Map<String, Object>>) moved.get("moves");
        final Map<String, Object> last = moves.get(moves.size() - 1);
        final Long reached = (Long) last.get("position");
        final Object from = last.get("from");
        if (reached == null) {
            logger.warn("Stack: the focus position was not readable after the move to {}; "
                    + "cannot tell whether the lens moved", position);
        } else if (reached.equals(from) && reached != position) {
            logger.warn("Stack: the lens did not move (still at {}, asked for {})", reached, position);
        }
        return reached;
    }

    /** Live view down (unless kept), SaveTo to the host, capacity set. Undone by {@link #endHostCapture}. */
    private HostCapture beginHostCapture(final LiveViewMode liveView, final SaveTo saveTo) throws Exception {
        final HostCapture capture = new HostCapture(liveView, saveTo);
        try {
            if (liveView != LiveViewMode.KEEP) {
                synchronized (this) {
                    liveViewHold = true;
                    if (liveViewRunning) {
                        stopLiveView();
                        capture.liveViewStopped = true;
                    }
                }
            }
            synchronized (transferLock) {
                pendingTransfers = capture.transfers;
            }

            capture.previousSaveTo = readSaveTo();
            final EdsSaveTo target = saveTo == SaveTo.BOTH ? EdsSaveTo.kEdsSaveTo_Both : EdsSaveTo.kEdsSaveTo_Host;
            capture.saveToChanged = true;
            commandWhenNotBusy("set SaveTo " + target, () -> writeUInt32Now(PROP_SAVE_TO, target.value()));

            // Host saving needs this: the camera refuses to shoot while it believes
            // the host has no room. The numbers are Canon's sample values ("plenty").
            commandWhenNotBusy("set host capacity", () -> {
                final EdsCapacity.ByValue capacity = new EdsCapacity.ByValue();
                capacity.numberOfFreeClusters = 0x7FFFFFFF;
                capacity.bytesPerSector = 0x1000;
                capacity.reset = 1;
                return CanonFactory.edsdkLibrary().EdsSetCapacity(cameraRef, capacity);
            });
            return capture;
        } catch (Exception e) {
            endHostCapture(capture);
            throw e;
        }
    }

    /** Leave the camera as takePhoto expects it: SaveTo restored, live view back for whoever watches. */
    private void endHostCapture(final HostCapture capture) {
        final List<EdsDirectoryItemRef> unclaimed = new ArrayList<>();
        synchronized (transferLock) {
            if (pendingTransfers == capture.transfers) {
                pendingTransfers = null;
            }
            capture.transfers.drainTo(unclaimed);
        }
        final boolean usable = sessionOpen && cameraRef != null;
        if (usable) {
            for (EdsDirectoryItemRef item : unclaimed) {
                cancelTransfer(item);
            }
        }
        if (capture.saveToChanged && usable) {
            final long restoreTo = capture.previousSaveTo != null
                    ? capture.previousSaveTo
                    : EdsSaveTo.kEdsSaveTo_Camera.value();
            try {
                commandWhenNotBusy("restore SaveTo", () -> writeUInt32Now(PROP_SAVE_TO, restoreTo));
                logger.info("SaveTo restored to {}", restoreTo);
            } catch (Exception e) {
                // takePhoto sets SaveTo itself on every shot, so the card flow recovers anyway.
                logger.error("Could not restore SaveTo to {}", restoreTo, e);
            }
        }
        if (capture.saveTo == SaveTo.BOTH && capture.shots > 0) {
            cardDirty = true;
        }
        if (capture.liveView != LiveViewMode.KEEP) {
            liveViewHold = false;
            if (sessionOpen && liveViewConsumers.get() > 0) {
                restoreLiveViewAsync();
            }
        }
    }

    /**
     * Press the shutter, wait for the camera to offer the image, download it.
     *
     * @return {@code bytes}, {@code shootMs}, {@code transferMs}
     */
    private Map<String, Object> shootToFile(final HostCapture capture, final File file) throws Exception {
        // Anything still queued belongs to an earlier shot (a second file of a
        // RAW+JPEG pair); it must not be taken for this one.
        final List<EdsDirectoryItemRef> stale = new ArrayList<>();
        capture.transfers.drainTo(stale);
        for (EdsDirectoryItemRef item : stale) {
            logger.warn("Discarding an extra file the camera offered for the previous photo "
                    + "(image quality set to RAW+JPEG?)");
            cancelTransfer(item);
        }

        final long shootStarted = System.nanoTime();
        commandWhenNotBusy("press shutter", () -> {
            final EdsdkLibrary lib = CanonFactory.edsdkLibrary();
            final int command = EdsCameraCommand.kEdsCameraCommand_PressShutterButton.value();
            final int pressed = lib.EdsSendCommand(cameraRef, command,
                    EdsShutterButton.kEdsCameraCommand_ShutterButton_Completely_NonAF.value());
            // Always let go, also after a refused press: a held shutter keeps the camera busy.
            final int released = lib.EdsSendCommand(cameraRef, command,
                    EdsShutterButton.kEdsCameraCommand_ShutterButton_OFF.value());
            if (pressed == OK && released != OK) {
                logger.warn("Releasing the shutter button failed: {}", codeText(released));
            }
            return pressed;
        });

        final EdsDirectoryItemRef item = capture.transfers.poll(TRANSFER_OFFER_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        if (item == null) {
            throw new CameraOpException("NO_TRANSFER", "the camera did not offer the photo for transfer within "
                    + TRANSFER_OFFER_TIMEOUT_MS / 1000 + " s of the shutter command");
        }
        final long shootMs = msSince(shootStarted);

        final long transferStarted = System.nanoTime();
        final long bytes;
        try {
            bytes = submit(() -> CanonSdkStorage.downloadTo(item, file));
        } catch (Exception e) {
            final int code = codeOf(e);
            if (code < 0) {
                throw e;
            }
            failIfError(code, "download to " + file);
            throw e;
        }
        capture.shots++;

        final Map<String, Object> shot = new LinkedHashMap<>();
        shot.put("shootMs", shootMs);
        shot.put("transferMs", msSince(transferStarted));
        shot.put("bytes", bytes);
        shot.put("tempStatus", getTempStatus());
        return shot;
    }

    /**
     * Run an EDSDK call that returns its result code, reissuing it while the camera
     * answers {@code EDS_ERR_DEVICE_BUSY}: 100 ms, then 200, … up to 500 ms apart,
     * for at most {@link #BUSY_RETRY_TIMEOUT_MS}. Canon's remedy for busy is "reissue
     * after a while"; polling replaces a fixed wait sized for the worst case.
     */
    private void commandWhenNotBusy(final String what, final CallableCommand<Integer> call) throws Exception {
        final int busy = EdsdkError.EDS_ERR_DEVICE_BUSY.value();
        long waited = 0;
        long step = BUSY_RETRY_START_MS;
        while (true) {
            final int code = submit(call);
            if (code != busy || waited >= BUSY_RETRY_TIMEOUT_MS) {
                if (code == OK && waited > 0) {
                    logger.info("Camera was busy for {} ms before '{}' was accepted", waited, what);
                }
                failIfError(code, what);
                return;
            }
            Thread.sleep(step);
            waited += step;
            step = Math.min(step + BUSY_RETRY_START_MS, BUSY_RETRY_MAX_STEP_MS);
        }
    }

    /** The current SaveTo, or null if the camera will not say. */
    private Long readSaveTo() {
        try {
            final int[] code = new int[1];
            final long value = submit(() -> {
                final IntByReference out = new IntByReference();
                code[0] = CanonFactory.edsdkLibrary().EdsGetPropertyData(cameraRef, PROP_SAVE_TO, 0, 4,
                        out.getPointer());
                return Integer.toUnsignedLong(out.getValue());
            });
            if (code[0] == OK) {
                return value;
            }
            logger.warn("Could not read SaveTo ({}); it will be restored to Camera", codeText(code[0]));
        } catch (Exception e) {
            logger.warn("Could not read SaveTo; it will be restored to Camera", e);
        }
        return null;
    }

    /** Write a UInt32 property; must already be on the EDSDK thread. */
    private int writeUInt32Now(final int propertyId, final long value) {
        final IntByReference in = new IntByReference((int) value);
        return CanonFactory.edsdkLibrary().EdsSetPropertyData(cameraRef, propertyId, 0, 4, in.getPointer());
    }

    /** The v2 error code for a failure inside a stack. */
    private static String opCodeOf(final Exception e) {
        if (e instanceof CameraOpException) {
            return ((CameraOpException) e).getCode();
        }
        final int code = codeOf(e);
        return code >= 0 ? "EDSDK_" + code : "CAMERA_ERROR";
    }

    private static long msSince(final long startedNanos) {
        return (System.nanoTime() - startedNanos) / 1_000_000;
    }

    // --- focus bracketing by the camera, frames straight to a folder ---------
    //
    // The camera's own bracket: one shutter press, the body steps the lens and
    // shoots the whole series. With SaveTo Host every frame is offered through
    // kEdsObjectEvent_DirItemRequestTransfer like a single photo, so the frames
    // are collected from the same queue captureStack uses.
    //
    // Nothing here has been confirmed on a camera yet; it reports what the camera
    // did (which reads worked, how many frames came) rather than assume.

    /** How long the focus position may stay unreadable after a bracket before that is reported. */
    private static final long POSITION_AFTER_BRACKET_MS = 3000;

    /** One raw property read on the EDSDK thread. */
    private static final class RawProperty {
        int code;
        String stage;
        int dataType;
        int size;
        byte[] data;
    }

    private RawProperty readRaw(final long id, final int param) throws Exception {
        return submit(() -> {
            final RawProperty raw = new RawProperty();
            final EdsdkLibrary lib = CanonFactory.edsdkLibrary();
            final IntByReference type = new IntByReference();
            final IntByReference size = new IntByReference();
            raw.stage = "EdsGetPropertySize";
            raw.code = lib.EdsGetPropertySize(cameraRef, (int) id, param, type, size);
            if (raw.code != OK) {
                return raw;
            }
            raw.dataType = type.getValue();
            raw.size = size.getValue();
            if (raw.size <= 0 || raw.size > 1 << 20) {
                raw.data = new byte[0];
                return raw;
            }
            final Memory memory = new Memory(raw.size);
            memory.clear();
            raw.stage = "EdsGetPropertyData";
            raw.code = lib.EdsGetPropertyData(cameraRef, (int) id, param, raw.size, memory);
            raw.data = raw.code == OK ? memory.getByteArray(0, raw.size) : new byte[0];
            return raw;
        });
    }

    private int writeRaw(final long id, final int param, final byte[] data) throws Exception {
        return submit(() -> writeRawNow(id, param, data));
    }

    /** Must already be on the EDSDK thread. */
    private int writeRawNow(final long id, final int param, final byte[] data) {
        final Memory memory = new Memory(Math.max(data.length, 1));
        memory.write(0, data, 0, data.length);
        return CanonFactory.edsdkLibrary().EdsSetPropertyData(cameraRef, (int) id, param, data.length, memory);
    }

    private static String propertyText(final long id, final int param) {
        return String.format("property 0x%08X", id) + (param == 0 ? "" : " param " + param);
    }

    @Override
    public Map<String, Object> getProperty(final long id, final int param) throws Exception {
        requireSessionForLens();
        final RawProperty raw = readRaw(id, param);
        failIfError(raw.code, raw.stage + " of " + propertyText(id, param));
        final Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", String.format("0x%08X", id));
        result.put("param", param);
        result.put("dataType", raw.dataType);
        result.put("size", raw.size);
        result.put("hex", CanonBracketSource.hex(raw.data));
        if (raw.data.length > 0 && raw.data.length % 4 == 0 && raw.data.length <= 1024) {
            final java.nio.ByteBuffer buffer = java.nio.ByteBuffer.wrap(raw.data)
                    .order(java.nio.ByteOrder.LITTLE_ENDIAN);
            final List<Long> values = new ArrayList<>();
            for (int i = 0; i < raw.data.length; i += 4) {
                values.add(Integer.toUnsignedLong(buffer.getInt(i)));
            }
            result.put("values", values);
        }
        if (raw.dataType == 2) {
            // kEdsDataType_String
            result.put("text", new String(raw.data, java.nio.charset.StandardCharsets.UTF_8)
                    .replace("\0", ""));
        }
        logger.info("Read {}: type {}, {} bytes, {}", propertyText(id, param), raw.dataType, raw.size,
                result.get("hex"));
        return result;
    }

    @Override
    public Map<String, Object> setProperty(final long id, final int param, final byte[] data) throws Exception {
        requireSessionForLens();
        final int code = writeRaw(id, param, data);
        logger.info("Write {} = {} ({} bytes): {}", propertyText(id, param), CanonBracketSource.hex(data),
                data.length, code == OK ? "ok" : codeText(code));
        failIfError(code, "write " + propertyText(id, param));
        final Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", String.format("0x%08X", id));
        result.put("param", param);
        result.put("size", data.length);
        result.put("hex", CanonBracketSource.hex(data));
        return result;
    }

    @Override
    public Map<String, Object> sendCommand(final long command, final int param) throws Exception {
        requireSessionForLens();
        final int code = submit(() -> CanonFactory.edsdkLibrary().EdsSendCommand(cameraRef, (int) command, param));
        final String what = String.format("command 0x%08X param 0x%08X", command, param);
        logger.info("Send {}: {}", what, code == OK ? "ok" : codeText(code));
        failIfError(code, what);
        final Map<String, Object> result = new LinkedHashMap<>();
        result.put("command", String.format("0x%08X", command));
        result.put("param", param);
        return result;
    }

    // --- electronic level --------------------------------------------------

    /** {@code kEdsCameraCommand_RequestRollPitchLevel}: param 0 starts the angle output, 1 stops it. */
    private static final int COMMAND_ROLL_PITCH_LEVEL = 0x109;
    /** The level output, and live view if it was started for it, stop this long after the last getLevel. */
    private static final long LEVEL_IDLE_MS = 10_000;
    /** How long one getLevel waits for a live-view frame that carries angles. */
    private static final long LEVEL_WAIT_MS = 4_000;

    private final Object levelLock = new Object();
    /** The start command was sent and no stop since. */
    private boolean levelOutputOn = false;
    /** getLevel holds a live-view consumer of its own. */
    private boolean levelHoldsLiveView = false;
    private long levelLastAskedNanos = 0;
    private boolean levelWatchScheduled = false;

    @Override
    public Map<String, Object> getLevel() throws Exception {
        requireSessionForLens();
        final long started = System.nanoTime();
        synchronized (levelLock) {
            if (liveViewHold) {
                throw new CameraOpException("CAMERA_BUSY", "a capture has live view switched off; "
                        + "the level is read from live view");
            }
            levelLastAskedNanos = started;
            if (levelHoldsLiveView && liveViewConsumers.get() <= 0) {
                // The session was reopened in between: the hold and the output are gone.
                levelHoldsLiveView = false;
                levelOutputOn = false;
            }
            boolean startedLiveView = false;
            if (!levelHoldsLiveView) {
                startedLiveView = !liveViewRunning;
                acquireLiveView();
                levelHoldsLiveView = true;
            }
            if (!levelWatchScheduled) {
                levelWatchScheduled = true;
                LINGER.schedule(this::stopLevelWhenIdle, 1000, TimeUnit.MILLISECONDS);
            }
            boolean startedLevel = false;
            byte[] data = null;
            int code = OK;
            while (true) {
                if (!levelOutputOn) {
                    commandWhenNotBusy("start level output", () -> CanonFactory.edsdkLibrary()
                            .EdsSendCommand(cameraRef, COMMAND_ROLL_PITCH_LEVEL, 0));
                    levelOutputOn = true;
                    startedLevel = true;
                    logger.info("Level output started");
                }
                final int[] codeOut = new int[1];
                try {
                    data = liveViewRunning ? submit(() -> readLevelNow(codeOut)) : null;
                    code = liveViewRunning ? codeOut[0] : EdsdkError.EDS_ERR_OBJECT_NOTREADY.value();
                } catch (Exception e) {
                    // No frame yet: live view takes about 2 s to give its first one.
                    code = codeOf(e);
                    if (code < 0) {
                        throw e;
                    }
                    data = null;
                }
                final boolean stopped = data != null && data.length >= 4
                        && java.nio.ByteBuffer.wrap(data).order(java.nio.ByteOrder.LITTLE_ENDIAN).getInt(0) == 1;
                final boolean refused = data == null && code != EdsdkError.EDS_ERR_OBJECT_NOTREADY.value();
                if ((stopped || refused) && !startedLevel) {
                    // Live view was restarted (a photo was taken) and the camera dropped the output.
                    levelOutputOn = false;
                    continue;
                }
                final boolean detecting = data != null && data.length >= 4
                        && java.nio.ByteBuffer.wrap(data).order(java.nio.ByteOrder.LITTLE_ENDIAN).getInt(0) == 2;
                // Right after a start the first frames have no angles yet; give those a moment.
                if (detecting || (data != null && !startedLevel && !startedLiveView)
                        || msSince(started) >= LEVEL_WAIT_MS) {
                    break;
                }
                Thread.sleep(50);
            }
            if (data == null) {
                failIfError(code, "read the level from a live-view frame");
                throw new CameraOpException("NO_LIVE_VIEW", "no live-view frame within " + LEVEL_WAIT_MS + " ms");
            }
            final Map<String, Object> result = CanonBracketSource.decodeLevel(data);
            result.put("startedLiveView", startedLiveView);
            result.put("startedLevel", startedLevel);
            result.put("ms", msSince(started));
            return result;
        }
    }

    /** One live-view frame's {@code EdsCameraPos} bytes; must already be on the EDSDK thread. */
    private byte[] readLevelNow(final int[] codeOut) {
        final EdsdkLibrary lib = CanonFactory.edsdkLibrary();
        try (LiveViewReference lv = CanonFactory.liveViewLogic().getLiveViewImageReference(cameraRef)) {
            final IntByReference type = new IntByReference();
            final IntByReference size = new IntByReference();
            // The size the DLL holds may differ from the header this was written against.
            int bytes = CanonBracketSource.CAMERA_POS_SIZE;
            if (lib.EdsGetPropertySize(lv.getImageRef().getValue(), (int) PROP_EVF_ROLLING_PITCHING, 0, type, size)
                    == OK && size.getValue() > 0 && size.getValue() <= 1024) {
                bytes = size.getValue();
            }
            final Memory memory = new Memory(bytes);
            memory.clear();
            codeOut[0] = lib.EdsGetPropertyData(lv.getImageRef().getValue(), (int) PROP_EVF_ROLLING_PITCHING, 0,
                    bytes, memory);
            return codeOut[0] == OK ? memory.getByteArray(0, bytes) : null;
        }
    }

    /** Runs every second while the level is in use; stops the output once nobody asks any more. */
    private void stopLevelWhenIdle() {
        try {
            synchronized (levelLock) {
                final boolean idle = msSince(levelLastAskedNanos) >= LEVEL_IDLE_MS;
                if (!idle && sessionOpen) {
                    LINGER.schedule(this::stopLevelWhenIdle, 1000, TimeUnit.MILLISECONDS);
                    return;
                }
                levelWatchScheduled = false;
                if (levelOutputOn && sessionOpen && cameraRef != null && !liveViewHold) {
                    try {
                        final int code = submit(() -> CanonFactory.edsdkLibrary()
                                .EdsSendCommand(cameraRef, COMMAND_ROLL_PITCH_LEVEL, 1));
                        logger.info("Level output stopped after {} s without getLevel: {}", LEVEL_IDLE_MS / 1000,
                                codeText(code));
                    } catch (Exception e) {
                        logger.warn("Could not stop the level output", e);
                    }
                }
                levelOutputOn = false;
                if (levelHoldsLiveView) {
                    levelHoldsLiveView = false;
                    releaseLiveView();
                }
            }
        } catch (RuntimeException e) {
            logger.warn("Level watch failed", e);
        }
    }

    @Override
    public Map<String, Object> getShutter() throws Exception {
        requireSessionForLens();
        final long type = readUInt32(PROP_SHUTTER_TYPE, "read ShutterType");
        final Map<String, Object> result = new LinkedHashMap<>();
        result.put("shutter", CanonBracketSource.shutterName(type));
        result.put("shutterType", type);
        return result;
    }

    @Override
    public Map<String, Object> setShutter(final long shutterType) throws Exception {
        requireSessionForLens();
        final long previous = readUInt32(PROP_SHUTTER_TYPE, "read ShutterType");
        if (previous != shutterType) {
            commandWhenNotBusy("set ShutterType " + shutterType,
                    () -> writeUInt32Now(PROP_SHUTTER_TYPE, shutterType));
        }
        // Read back: a camera may accept a value its mode does not allow and keep the old one.
        final Map<String, Object> result = getShutter();
        result.put("previousShutterType", previous);
        final long now = (Long) result.get("shutterType");
        if (now != shutterType) {
            throw new CameraOpException("SHUTTER_NOT_SET", "the camera accepted ShutterType " + shutterType
                    + " but still reports " + now);
        }
        logger.info("ShutterType {} -> {}", previous, now);
        return result;
    }

    /** Frames held back with {@code download: after}; an R8 stops its burst at 19 undelivered frames. */
    private static final int BRACKET_HELD_LIMIT = 8;

    @Override
    public Map<String, Object> sendStatusCommand(final long command, final int param) throws Exception {
        requireSessionForLens();
        final int code = submit(() -> CanonFactory.edsdkLibrary()
                .EdsSendStatusCommand(cameraRef, (int) command, param));
        final String what = String.format("status command 0x%08X param 0x%08X", command, param);
        logger.info("Send {}: {}", what, code == OK ? "ok" : codeText(code));
        failIfError(code, what);
        final Map<String, Object> result = new LinkedHashMap<>();
        result.put("command", String.format("0x%08X", command));
        result.put("param", param);
        return result;
    }

    /**
     * The single-value bracketing properties of EDSDK 13.21.10, by the field of
     * {@code EdsFocusShiftSet} they stand for. Canon's reference lists them for the
     * EOS R8 Mark II only; they are the second route when the struct is refused.
     */
    private static final Object[][] BRACKET_SUB_PROPERTIES = {
            {"focusShiftFunction", 0x000004f9L},
            {"shootingNumber", 0x001004faL},
            {"stepWidth", 0x000004fbL},
            {"exposureSmoothing", 0x000004fcL},
            {"focusStackingFunction", 0x000004fdL},
            {"focusStackingTrimming", 0x000004feL},
    };

    /** The bracketing setting as read: through the struct, or field by field. */
    private static final class BracketSetting {
        /** The struct's bytes, or null when read through the single-value properties. */
        byte[] raw;
        int dataType;
        /** Why the struct was not used, when it was not. */
        String structError;
        final Map<String, Object> fields = new LinkedHashMap<>();

        boolean on() {
            return Integer.valueOf(1).equals(fields.get("focusShiftFunction"));
        }
    }

    /**
     * @param codeOut receives the EDSDK code that made the setting unreadable
     * @return the setting, or null when neither route can read it
     */
    private BracketSetting readBracketSetting(final int[] codeOut) throws Exception {
        final BracketSetting setting = new BracketSetting();
        final RawProperty struct = readRaw(PROP_FOCUS_SHIFT_SETTING, 0);
        if (struct.code == OK && struct.data.length >= 20) {
            setting.raw = struct.data;
            setting.dataType = struct.dataType;
            setting.fields.putAll(CanonBracketSource.decodeFocusStacking(struct.data));
            return setting;
        }
        setting.structError = struct.code == OK ? "only " + struct.size + " bytes" : codeText(struct.code);
        for (Object[] sub : BRACKET_SUB_PROPERTIES) {
            final RawProperty value = readRaw((Long) sub[1], 0);
            if (value.code != OK || value.data.length < 4) {
                // The struct's refusal is the one worth reporting: it is the documented route.
                codeOut[0] = struct.code != OK ? struct.code : value.code;
                return null;
            }
            setting.fields.put((String) sub[0], java.nio.ByteBuffer.wrap(value.data)
                    .order(java.nio.ByteOrder.LITTLE_ENDIAN).getInt());
        }
        return setting;
    }

    private static Map<String, Object> bracketSettingResult(final BracketSetting setting) {
        final Map<String, Object> result = new LinkedHashMap<>();
        if (setting.raw != null) {
            result.put("source", "struct");
            result.put("size", setting.raw.length);
            result.put("dataType", setting.dataType);
            result.put("hex", CanonBracketSource.hex(setting.raw));
        } else {
            result.put("source", "properties");
            result.put("structError", setting.structError);
        }
        result.putAll(setting.fields);
        return result;
    }

    /**
     * Write the fields that differ from {@code current}; a busy camera is retried.
     *
     * @return the setting as it now is, or {@code current} itself when nothing differed
     */
    private BracketSetting writeBracketSetting(final BracketSetting current, final Map<String, Integer> changes)
            throws Exception {
        final Map<String, Integer> differing = new LinkedHashMap<>();
        for (Map.Entry<String, Integer> change : changes.entrySet()) {
            if (!change.getValue().equals(current.fields.get(change.getKey()))) {
                differing.put(change.getKey(), change.getValue());
            }
        }
        if (differing.isEmpty()) {
            return current;
        }
        final BracketSetting next = new BracketSetting();
        next.dataType = current.dataType;
        next.structError = current.structError;
        if (current.raw != null) {
            final byte[] wanted = CanonBracketSource.applyFocusStacking(current.raw, differing);
            commandWhenNotBusy("write FocusShiftSetting " + CanonBracketSource.hex(wanted) + " (was "
                    + CanonBracketSource.hex(current.raw) + ")", () -> writeRawNow(PROP_FOCUS_SHIFT_SETTING, 0, wanted));
            next.raw = wanted;
            next.fields.putAll(CanonBracketSource.decodeFocusStacking(wanted));
        } else {
            next.fields.putAll(current.fields);
            for (Map.Entry<String, Integer> change : differing.entrySet()) {
                Long id = null;
                for (Object[] sub : BRACKET_SUB_PROPERTIES) {
                    if (sub[0].equals(change.getKey())) {
                        id = (Long) sub[1];
                    }
                }
                if (id == null) {
                    throw new IllegalArgumentException("'" + change.getKey()
                            + "' cannot be set on this camera: it has no property of its own");
                }
                final long property = id;
                final byte[] data = java.nio.ByteBuffer.allocate(4).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                        .putInt(change.getValue()).array();
                commandWhenNotBusy("write " + change.getKey() + " = " + change.getValue()
                        + String.format(" (property 0x%08X)", property), () -> writeRawNow(property, 0, data));
                next.fields.put(change.getKey(), change.getValue());
            }
        }
        logger.info("Focus bracketing setting written: {} (now {})", differing, next.fields);
        return next;
    }

    @Override
    public Map<String, Object> getFocusStacking() throws Exception {
        requireSessionForLens();
        final int[] code = new int[1];
        final BracketSetting setting = readBracketSetting(code);
        if (setting == null) {
            failIfError(code[0], "read FocusShiftSetting");
            throw new CameraOpException("BRACKET_SETTING", "the focus bracketing setting is not readable");
        }
        logger.info("Focus bracketing setting ({}): {}", setting.raw != null ? "struct" : "properties",
                setting.fields);
        return bracketSettingResult(setting);
    }

    @Override
    public Map<String, Object> setFocusStacking(final Map<String, Integer> changes) throws Exception {
        requireSessionForLens();
        final int[] code = new int[1];
        final BracketSetting before = readBracketSetting(code);
        if (before == null) {
            failIfError(code[0], "read FocusShiftSetting");
            throw new CameraOpException("BRACKET_SETTING", "the focus bracketing setting is not readable");
        }
        final BracketSetting written = writeBracketSetting(before, changes);
        final BracketSetting after = readBracketSetting(code);
        final Map<String, Object> result = bracketSettingResult(after != null ? after : written);
        result.put("previous", new LinkedHashMap<>(before.fields));
        if (before.raw != null && written.raw != null) {
            result.put("previousHex", CanonBracketSource.hex(before.raw));
            result.put("writtenHex", CanonBracketSource.hex(written.raw));
        }
        return result;
    }

    /** The focus position, or why it cannot be read; never throws for an EDSDK refusal. */
    private void probeFocusPosition(final Map<String, Object> into, final String key, final long patienceMs)
            throws Exception {
        long waited = 0;
        while (true) {
            final int[] code = new int[1];
            final long value = submit(() -> {
                final IntByReference out = new IntByReference();
                code[0] = CanonFactory.edsdkLibrary().EdsGetPropertyData(
                        cameraRef, PROP_FOCUS_POSITION, 0, 4, out.getPointer());
                return Integer.toUnsignedLong(out.getValue());
            });
            if (code[0] == OK) {
                into.put(key, value);
                if (waited > 0) {
                    into.put(key + "WaitMs", waited);
                }
                return;
            }
            if (waited >= patienceMs) {
                into.put(key, null);
                into.put(key + "Error", codeText(code[0]));
                return;
            }
            Thread.sleep(FocusMotion.POLL_MS);
            waited += FocusMotion.POLL_MS;
        }
    }

    private static Object positionOrError(final Map<String, Object> result, final String key) {
        return result.get(key) == null ? result.get(key + "Error") : result.get(key);
    }

    @Override
    public Map<String, Object> captureBracket(final BracketRequest request) throws Exception {
        requireSessionForLens();
        final long started = System.nanoTime();
        final Map<String, Object> result = new LinkedHashMap<>();

        // The setting first, with the camera still in its ordinary state.
        final int[] settingCode = new int[1];
        final BracketSetting found = readBracketSetting(settingCode);
        if (found == null) {
            if (request.shots != null || request.increment != null || request.position != null) {
                failIfError(settingCode[0], "read FocusShiftSetting");
                throw new CameraOpException("BRACKET_SETTING", "the focus bracketing setting is not readable");
            }
            logger.warn("Bracket: the bracketing setting is not readable ({}); shooting with whatever the "
                    + "camera holds", codeText(settingCode[0]));
            result.put("settingError", codeText(settingCode[0]));
        }
        BracketSetting active = found;

        final List<Map<String, Object>> frames = new ArrayList<>();
        final List<long[]> readings = java.util.Collections.synchronizedList(new ArrayList<>());
        final java.util.concurrent.atomic.AtomicBoolean sampling =
                new java.util.concurrent.atomic.AtomicBoolean(request.samplePosition);
        Thread sampler = null;
        long shutterAtNanos = 0;
        final List<EdsDirectoryItemRef> held = new ArrayList<>();
        final List<Long> heldOfferedMs = new ArrayList<>();
        int expected = -1;
        try {
            if (request.position != null) {
                if (request.approach != Approach.NONE && !focusInitialised) {
                    // Without registered edges the approach is a drive to the lens edge, and waits
                    // of 34 s were seen in that state on an R8.
                    throw new CameraOpException("FOCUS_NOT_INITIALISED", "the lens edges are not registered: "
                            + "run focusInit first, or pass approach none");
                }
                // The focus position is only available with bracketing off (measured on an R8).
                final long offStarted = System.nanoTime();
                active = writeBracketSetting(active, java.util.Collections.singletonMap("focusShiftFunction", 0));
                final long moveStarted = System.nanoTime();
                final Map<String, Object> moved = setFocusPosition(request.position, request.approach,
                        request.overshoot);
                result.put("startPosition", moved.get("position"));
                // Each move with its wait, so a slow start shows which move waited and why.
                result.put("startMoves", moved.get("moves"));
                result.put("switchOffMs", (moveStarted - offStarted) / 1_000_000);
                result.put("startMoveMs", msSince(moveStarted));
            }
            if (found != null) {
                probeFocusPosition(result, "positionBefore", 0);
                final long onStarted = System.nanoTime();
                active = writeBracketSetting(active, request.settingChanges());
                result.put("switchOnMs", msSince(onStarted));
                result.put("setting", new LinkedHashMap<>(active.fields));
                result.put("settingSource", active.raw != null ? "struct" : "properties");
                result.put("settingWritten", active != found);
                expected = (Integer) active.fields.get("shootingNumber");
            } else if (request.expect != null) {
                expected = request.expect;
            }
            result.put("shots", expected < 0 ? null : expected);
            final int expectedFrames = expected;

            final HostCapture capture = beginHostCapture(LiveViewMode.OFF, request.saveTo);
            try {
                if (found == null) {
                    probeFocusPosition(result, "positionBefore", 0);
                }
                logger.info("Bracket: prepared in {} ms; {} frames expected, increment {}, autofocus {}, "
                                + "save to {}, position before {}", msSince(started),
                        expected < 0 ? "unknown" : String.valueOf(expected),
                        active == null ? "unknown" : active.fields.get("stepWidth"),
                        request.autoFocus, request.saveTo.name().toLowerCase(),
                        positionOrError(result, "positionBefore"));

                final int command = EdsCameraCommand.kEdsCameraCommand_PressShutterButton.value();
                final int press = (request.autoFocus
                        ? EdsShutterButton.kEdsCameraCommand_ShutterButton_Completely
                        : EdsShutterButton.kEdsCameraCommand_ShutterButton_Completely_NonAF).value();
                final int off = EdsShutterButton.kEdsCameraCommand_ShutterButton_OFF.value();
                if (request.samplePosition) {
                    // Its own thread: the readings must not wait for frames to be offered.
                    sampler = new Thread(() -> {
                        try {
                            while (sampling.get()) {
                                final long asked = System.nanoTime();
                                final int[] code = new int[1];
                                final long value = submit(() -> {
                                    final IntByReference out = new IntByReference();
                                    code[0] = CanonFactory.edsdkLibrary().EdsGetPropertyData(
                                            cameraRef, PROP_FOCUS_POSITION, 0, 4, out.getPointer());
                                    return Integer.toUnsignedLong(out.getValue());
                                });
                                // Stamped at the middle of the reading.
                                readings.add(new long[] {asked / 2 + System.nanoTime() / 2, value, code[0]});
                                if (request.sampleMs > 0) {
                                    Thread.sleep(request.sampleMs);
                                }
                            }
                        } catch (Exception e) {
                            logger.warn("Bracket: position sampling stopped: {}", e.toString());
                        }
                    }, "bracket-position-sampler");
                    sampler.setDaemon(true);
                    sampler.start();
                }
                final long pressStarted = System.nanoTime();
                commandWhenNotBusy("press shutter", () -> {
                    final EdsdkLibrary lib = CanonFactory.edsdkLibrary();
                    final int pressed = lib.EdsSendCommand(cameraRef, command, press);
                    if (pressed != OK || request.holdMs <= 0) {
                        // Always let go, also after a refused press: a held shutter keeps the camera busy.
                        final int released = lib.EdsSendCommand(cameraRef, command, off);
                        if (pressed == OK && released != OK) {
                            logger.warn("Releasing the shutter button failed: {}", codeText(released));
                        }
                    }
                    return pressed;
                });
                final long shutterAt = System.nanoTime();
                shutterAtNanos = shutterAt;
                result.put("pressMs", msSince(pressStarted));
                if (request.holdMs > 0) {
                    Thread.sleep(request.holdMs);
                    final int released = submit(() -> CanonFactory.edsdkLibrary()
                            .EdsSendCommand(cameraRef, command, off));
                    if (released != OK) {
                        logger.warn("Releasing the shutter button failed: {}", codeText(released));
                    }
                }

                long lastActivity = System.nanoTime();
                int offered = 0;
                while (expectedFrames < 0 || offered < expectedFrames) {
                    final EdsDirectoryItemRef item = capture.transfers.poll(200, TimeUnit.MILLISECONDS);
                    if (item == null) {
                        final long idle = msSince(lastActivity);
                        if (offered == 0 && idle > TRANSFER_OFFER_TIMEOUT_MS) {
                            throw new CameraOpException("NO_TRANSFER", "the camera did not offer a frame within "
                                    + TRANSFER_OFFER_TIMEOUT_MS / 1000 + " s of the shutter command");
                        }
                        if (offered > 0 && idle > request.idleMs) {
                            logger.warn("Bracket: no new frame for {} ms after frame {}; taking the bracket as over",
                                    idle, offered);
                            break;
                        }
                        continue;
                    }
                    offered++;
                    final long offeredMs = msSince(shutterAt);
                    if (request.downloadAfter) {
                        held.add(item);
                        heldOfferedMs.add(offeredMs);
                        if (held.size() > BRACKET_HELD_LIMIT) {
                            // The camera stops shooting when too many frames wait; fetch the oldest.
                            frames.add(downloadBracketFrame(capture, held.remove(0), request.file(frames.size()),
                                    heldOfferedMs.remove(0), expectedFrames));
                        }
                    } else {
                        frames.add(downloadBracketFrame(capture, item, request.file(frames.size()), offeredMs,
                                expectedFrames));
                    }
                    lastActivity = System.nanoTime();
                }
                result.put("burstMs", msSince(shutterAt));
                sampling.set(false);
                if (sampler != null) {
                    sampler.join(2000);
                }
                while (!held.isEmpty()) {
                    final EdsDirectoryItemRef item = held.remove(0);
                    frames.add(downloadBracketFrame(capture, item, request.file(frames.size()),
                            heldOfferedMs.remove(0), expectedFrames));
                }
            } catch (Exception e) {
                if (e instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
                for (EdsDirectoryItemRef item : held) {
                    cancelTransfer(item);
                }
                final String message = "bracket frame " + (frames.size() + 1)
                        + (expected < 0 ? "" : " of " + expected) + ": " + e.getMessage();
                logger.error("Bracket failed at {}", message);
                throw new CameraOpException(opCodeOf(e), message);
            } finally {
                sampling.set(false);
                if (sampler != null) {
                    sampler.join(2000);
                }
                endHostCapture(capture);
            }
        } finally {
            if (found != null && active != found && sessionOpen && cameraRef != null) {
                // Leave the setting as it was found: left on, the next takePhotoToFile or
                // captureStack photo would be a whole bracket. With a start position the
                // caller works with bracketing off, so it is left off.
                final Map<String, Integer> back = new LinkedHashMap<>();
                for (String field : request.settingChanges().keySet()) {
                    back.put(field, (Integer) found.fields.get(field));
                }
                if (request.position != null) {
                    back.put("focusShiftFunction", 0);
                }
                final long offStarted = System.nanoTime();
                try {
                    writeBracketSetting(active, back);
                    result.put("restoreMs", msSince(offStarted));
                } catch (Exception e) {
                    logger.error("Could not restore the bracketing setting to {}: bracketing may still be on",
                            back, e);
                    result.put("settingRestoreError", String.valueOf(e.getMessage()));
                }
            }
        }
        // With bracketing on the position is unavailable, so this is read last.
        final long afterStarted = System.nanoTime();
        probeFocusPosition(result, "positionAfter", POSITION_AFTER_BRACKET_MS);
        result.put("positionAfterMs", msSince(afterStarted));

        final long totalMs = msSince(started);
        if (request.samplePosition) {
            final List<BracketPositions.Sample> samples = new ArrayList<>();
            synchronized (readings) {
                for (long[] reading : readings) {
                    samples.add(new BracketPositions.Sample((reading[0] - shutterAtNanos) / 1_000_000,
                            reading[2] == OK ? reading[1] : null, (int) reading[2]));
                }
            }
            final List<String> times = new ArrayList<>();
            for (Map<String, Object> frame : frames) {
                times.add((String) frame.get("exifTime"));
            }
            final BracketPositions.Derived derived = BracketPositions.derive(samples, times);
            for (int i = 0; i < frames.size(); i++) {
                frames.get(i).put("position", derived.positions.get(i));
                frames.get(i).put("positionSource", derived.source);
            }
            final List<Map<String, Object>> runs = new ArrayList<>();
            for (BracketPositions.Run run : BracketPositions.runs(samples)) {
                final Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("ms", run.fromMs);
                entry.put("untilMs", run.untilMs);
                entry.put("reads", run.reads);
                entry.put("position", run.position);
                if (run.position == null) {
                    entry.put("positionError", codeText(run.code));
                }
                runs.add(entry);
            }
            result.put("positionSource", derived.source);
            result.put("plateaus", derived.plateaus);
            result.put("positionReads", samples.size());
            result.put("positionSamples", runs);
            logger.info("Bracket: {} position readings, {} plateaus for {} frames, frame positions {}",
                    samples.size(), derived.plateaus, frames.size(), derived.source);
        }
        final boolean orderChecked;
        try {
            orderChecked = CanonBracketSource.checkFrames(frames, expected);
        } catch (CameraOpException e) {
            logger.error("Bracket refused: {} (position {} -> {}, burst {} ms)", e.getMessage(),
                    positionOrError(result, "positionBefore"), positionOrError(result, "positionAfter"),
                    result.get("burstMs"));
            throw e;
        }
        result.put("orderChecked", orderChecked);
        result.put("frames", frames);
        result.put("complete", expected < 0 ? null : frames.size() == expected);
        result.put("totalMs", totalMs);
        logger.info("Bracket of {} frames{} done in {} ms (burst {} ms); position {} -> {}", frames.size(),
                expected < 0 || frames.size() == expected ? "" : " (expected " + expected + ")", totalMs,
                result.get("burstMs"), positionOrError(result, "positionBefore"),
                positionOrError(result, "positionAfter"));
        return result;
    }

    private Map<String, Object> downloadBracketFrame(final HostCapture capture, final EdsDirectoryItemRef item,
                                                     final File file, final long offeredMs, final int expected)
            throws Exception {
        final long transferStarted = System.nanoTime();
        final long bytes;
        try {
            bytes = submit(() -> CanonSdkStorage.downloadTo(item, file));
        } catch (Exception e) {
            final int code = codeOf(e);
            if (code >= 0) {
                failIfError(code, "download to " + file);
            }
            throw e;
        }
        capture.shots++;
        final Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("file", file.getPath());
        frame.put("bytes", bytes);
        frame.put("offeredMs", offeredMs);
        frame.put("transferMs", msSince(transferStarted));
        frame.put("exifTime", ExifTime.read(file));
        logger.info("Bracket frame {}{}: offered {} ms after the shutter, transfer {} ms, {} bytes, taken {} -> {}",
                capture.shots, expected < 0 ? "" : "/" + expected, offeredMs, frame.get("transferMs"), bytes,
                frame.get("exifTime"), file.getName());
        return frame;
    }

    // --- live view --------------------------------------------------------

    @Override
    public void acquireLiveView() throws Exception {
        if (!requireSession()) {
            throw new IllegalStateException("No camera session open");
        }
        synchronized (this) {
            // Invalidates any pending linger-stop so a re-acquire keeps EVF up.
            liveViewGeneration.incrementAndGet();
            if (liveViewConsumers.incrementAndGet() == 1 && !liveViewRunning && !liveViewHold) {
                try {
                    submit(() -> {
                        CanonFactory.liveViewLogic().beginLiveView(cameraRef,
                                EdsEvfOutputDevice.kEdsEvfOutputDevice_PC);
                        return null;
                    });
                    liveViewRunning = true;
                    logger.info("Live view started");
                } catch (Exception e) {
                    liveViewConsumers.decrementAndGet();
                    throw e;
                }
            }
        }
    }

    @Override
    public void releaseLiveView() {
        synchronized (this) {
            // Guard against an unbalanced release dropping the count below zero and
            // then never reaching 0 again for the tabs that are genuinely streaming.
            if (liveViewConsumers.get() <= 0) {
                return;
            }
            if (liveViewConsumers.decrementAndGet() == 0) {
                scheduleLingerStop();
            }
        }
    }

    /**
     * Stop live view only if nobody re-acquires within {@link #LIVE_VIEW_LINGER_MS}.
     * <p>
     * The iOS fallback polls {@code /liveview.jpg} at ~5 Hz, and each poll is its
     * own acquire/release pair — so the consumer count legitimately hits zero
     * between polls. Stopping immediately made every poll flip the camera out of
     * and back into EVF mode, and since EDSDK needs ~2s to produce a first frame,
     * every poll returned 204 while physically cycling the camera at 5 Hz. The
     * linger keeps EVF up across the gap; a genuinely finished session still stops
     * one linger-interval later.
     */
    private void scheduleLingerStop() {
        final int generation = liveViewGeneration.incrementAndGet();
        LINGER.schedule(() -> {
            synchronized (CanonSdkDriverWrapper.this) {
                // Someone acquired (or released again) since we were scheduled.
                if (liveViewGeneration.get() != generation || liveViewConsumers.get() > 0) {
                    return;
                }
                stopLiveView();
            }
        }, LIVE_VIEW_LINGER_MS, TimeUnit.MILLISECONDS);
    }

    private void stopLiveView() {
        if (!liveViewRunning) {
            return;
        }
        try {
            submit(() -> {
                CanonFactory.liveViewLogic().endLiveView(cameraRef);
                return null;
            });
            logger.info("Live view stopped");
        } catch (Exception e) {
            logger.warn("Failed to stop live view cleanly", e);
        } finally {
            liveViewRunning = false;
        }
    }

    @Override
    public byte[] nextLiveViewFrame() {
        if (!liveViewRunning || !sessionOpen) {
            return null;
        }
        try {
            // EDSDK returns the EVF stream as a ready-made JPEG, so no decode/encode
            // round trip is needed to feed the browser's <img>.
            return submit(() -> CanonFactory.liveViewLogic().getLiveViewImageBuffer(cameraRef));
        } catch (Exception e) {
            // OBJECT_NOTREADY is the normal answer while the camera spins live view
            // up, and between frames if we poll faster than it produces them.
            logger.debug("Live view frame not ready", e);
            return null;
        }
    }

    // --- helpers ----------------------------------------------------------

    /**
     * How long any single EDSDK call may take before we give up on it.
     * <p>
     * Generous: a focus-stacked capture legitimately takes many seconds. The point
     * is not to be tight, it is to be finite — see {@link #await}.
     */
    private static final long CAMERA_CALL_TIMEOUT_SECONDS = 45;

    /**
     * Run {@code callable} on the EDSDK command thread and wait, bounded.
     */
    private <R> R submit(final CallableCommand<R> callable) throws Exception {
        return await(camera.sendGenericCommandAsync(callable));
    }

    /**
     * Wait for a canon-sdk-java command with a deadline.
     * <p>
     * Unbounded {@code get()} was a single point of total failure. canon-sdk-java's
     * dispatcher applies no timeout of its own, so one hung native call (a USB
     * flake — the classic EDSDK failure) wedged the shared camera worker forever,
     * and because {@code CameraDriverRegistry.activate} stops the outgoing driver
     * while holding its lock, the operator's escape hatch — switching drivers —
     * hung too. A deadline turns "mohican's camera is dead until restart" into a
     * failed command the operator can act on.
     */
    private <R> R await(final CanonCommand<R> command) throws Exception {
        final CompletableFuture<R> future = CompletableFuture.supplyAsync(() -> {
            try {
                return command.get();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new CompletionException(e);
            } catch (ExecutionException e) {
                throw new CompletionException(e.getCause() == null ? e : e.getCause());
            }
        }, TIMEOUT_WAITER);
        try {
            return future.get(CAMERA_CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            // The EDSDK thread is still stuck; we simply stop waiting on it. The
            // session is now of unknown validity, so force a re-open next time.
            sessionInvalidated();
            throw new IllegalStateException("Camera call timed out after "
                    + CAMERA_CALL_TIMEOUT_SECONDS + "s — the camera or USB link is unresponsive", e);
        } catch (ExecutionException e) {
            final Throwable cause = e.getCause();
            if (cause instanceof Exception) {
                throw (Exception) cause;
            }
            throw new IllegalStateException(cause);
        } finally {
            future.cancel(true);
        }
    }

    /**
     * Waiter pool for {@link #await}. Threads here only block on a command that is
     * already queued on EDSDK's own dispatcher, so they are cheap and short-lived
     * except when a call has genuinely hung — in which case one is deliberately
     * abandoned rather than blocking the camera worker.
     */
    private static final ExecutorService TIMEOUT_WAITER = Executors.newCachedThreadPool(r -> {
        final Thread t = new Thread(r, "camera-call-waiter");
        t.setDaemon(true);
        return t;
    });

    /**
     * Mark the session unusable after a timeout so the next command re-opens it
     * instead of piling onto a connection we no longer trust.
     */
    private void sessionInvalidated() {
        sessionOpen = false;
        liveViewRunning = false;
        liveViewConsumers.set(0);
    }

    private boolean requireSession() {
        if (sessionOpen && cameraRef != null) {
            return true;
        }
        return openSession() == OK;
    }

    // --- reconnection -----------------------------------------------------

    /**
     * Give up the current session and start trying to get it back.
     * <p>
     * Safe to call from anywhere, including the EDSDK event threads: it only flips
     * flags and hands the actual reopen to {@link #RECONNECT}. Reopening inline
     * would deadlock — {@code openSession()} is synchronized and blocks on the
     * EDSDK dispatcher, which is the very thread delivering the event.
     */
    private void handleCameraLost(final String reason) {
        final boolean wasOpen;
        synchronized (this) {
            wasOpen = sessionOpen;
            sessionInvalidated();
            cameraRef = null;
        }
        forgetFocusEdges();
        if (wasOpen) {
            logger.warn("Camera session lost ({}), will try to reconnect", reason);
            handleDisconnect();
        }
        scheduleReconnect(reason);
    }

    /**
     * Try to reopen the session, retrying with backoff until it works or the driver
     * is stopped.
     * <p>
     * Coalesced: a disconnect typically produces a state event, a camera-added
     * event and a failing command all at once, and they must not each start their
     * own retry loop.
     */
    private void scheduleReconnect(final String reason) {
        if (!sdkInitialised || stopped) {
            return;
        }
        if (!reconnecting.compareAndSet(false, true)) {
            return; // an attempt is already in flight
        }
        RECONNECT.execute(() -> {
            try {
                long delayMs = RECONNECT_START_MS;
                while (!stopped && sdkInitialised && !sessionOpen) {
                    try {
                        Thread.sleep(delayMs);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    if (stopped || sessionOpen) {
                        return;
                    }
                    logger.info("Attempting to reconnect to the camera ({})", reason);
                    // openSession() fires onCameraConnect on success, so the UI and
                    // the v2 CAMERA_EVENT stream recover on their own.
                    if (openSession() == OK) {
                        logger.info("Camera reconnected");
                        return;
                    }
                    delayMs = Math.min(delayMs * 2, RECONNECT_MAX_MS);
                }
            } finally {
                reconnecting.set(false);
            }
        });
    }

    /**
     * Format an option list the way the frontend expects: {@code "<edsdkValue>:<label>"}.
     * {@code CanonManager.js} shows the whole string and posts back the leading int.
     */
    private String[] options(final Function<EdsCameraRef, List<? extends NativeEnum<Integer>>> lookup) {
        if (!requireSession()) {
            return new String[0];
        }
        try {
            final List<? extends NativeEnum<Integer>> values = submit(() -> lookup.apply(cameraRef));
            final String[] result = new String[values.size()];
            for (int i = 0; i < values.size(); i++) {
                result[i] = format(values.get(i));
            }
            return result;
        } catch (Exception e) {
            logger.error("Failed to read property options", e);
            return new String[0];
        }
    }

    /**
     * Current value in the same {@code "<edsdkValue>:<label>"} shape as the option
     * list, so the {@code <select>} in CanonManager matches an entry.
     * <p>
     * On failure returns a string starting with {@code "camera"} — {@code Mohican}'s
     * {@code CANON_GET_ALL_CURRENT_SETTINGS} treats that prefix as "no value" and
     * skips the push, which is the behaviour the JNI driver had.
     */
    private String current(final Function<EdsCameraRef, NativeEnum<Integer>> lookup) {
        if (!requireSession()) {
            return "camera: no session";
        }
        try {
            return format(submit(() -> lookup.apply(cameraRef)));
        } catch (Exception e) {
            logger.warn("Failed to read current property", e);
            return "camera: " + e.getMessage();
        }
    }

    private static String format(final NativeEnum<Integer> value) {
        return value.value() + ":" + value.description();
    }

    private int setProperty(final String name, final int value,
                            final Function<Integer, CanonCommand<Void>> setter) {
        if (!requireSession()) {
            return ERR_DEVICE_NOT_FOUND;
        }
        try {
            await(setter.apply(value));
            return OK;
        } catch (Exception e) {
            return errorOf(e, "set " + name + " to " + value);
        }
    }

    /**
     * Collapse any failure into the EDSDK error code the {@code CANON_*} protocol
     * expects. Non-EDSDK failures become a generic internal error rather than 0,
     * so callers never read a crash as success.
     */
    private int errorOf(final Exception e, final String what) {
        Throwable cause = e;
        while (cause != null) {
            if (cause instanceof EdsdkErrorException) {
                final EdsdkError error = ((EdsdkErrorException) cause).getEdsdkError();
                logger.error("{} failed: {}", what, error);
                // A comm/device-class error means the handle is dead, not that this
                // one call failed. Without invalidating here the fast-fail path
                // latched: sessionOpen stayed true, requireSession() kept returning
                // the stale ref, and every subsequent command failed the same way
                // until mohican was restarted.
                if (isConnectionLost(error)) {
                    handleCameraLost(what + " -> " + error);
                }
                return error.value();
            }
            cause = cause.getCause();
        }
        logger.error("{} failed", what, e);
        return EdsdkError.EDS_ERR_INTERNAL_ERROR.value();
    }

    /** Errors that mean the camera handle is gone, not that one call misfired. */
    private static boolean isConnectionLost(final EdsdkError error) {
        switch (error) {
            case EDS_ERR_COMM_DISCONNECTED:
            case EDS_ERR_DEVICE_NOT_FOUND:
            case EDS_ERR_DEVICE_INVALID:
            case EDS_ERR_DEVICE_NOT_INSTALLED:
                return true;
            default:
                return false;
        }
    }
}
