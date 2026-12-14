package nl.bytesoflife.mohican;

import lombok.Builder;
import lombok.Data;
import nl.bytesoflife.*;
import nl.bytesoflife.duet.DuetController;
import nl.bytesoflife.duet.DuetFinder;
import nl.bytesoflife.duet.DuetSimulator;
import nl.bytesoflife.duet.DuetTransport;
import nl.bytesoflife.duet.SerialDuetTransport;
import nl.bytesoflife.inspector.CanonDriverListener;
import nl.bytesoflife.inspector.CanonDriverWrapperInterface;
import nl.bytesoflife.inspector.CanonDriver;
import nl.bytesoflife.inspector.CanonDriverConfiguration;
import nl.bytesoflife.inspector.CameraDriver;
import nl.bytesoflife.inspector.CameraDriverRegistry;
import nl.bytesoflife.inspector.protocol.CameraCommandService;
import nl.bytesoflife.mohican.spring.SslCertificateInitializer;
import nl.bytesoflife.mohican.spring.WebSocketConfiguration;
import nl.bytesoflife.mohican.spring.WebEventListener;
import nl.bytesoflife.mohican.spring.WebSocketController;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Component;
import org.springframework.context.event.EventListener;

import java.awt.*;
import java.math.BigDecimal;
import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.util.*;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;


@Component
@SpringBootApplication
public class Mohican implements ReduxEventListener, WebsocketProviderListener, InitializingBean, Runnable, CanonDriverListener {

    private static final Logger logger = LoggerFactory.getLogger(Mohican.class);
    public Boolean runningX;
    public Boolean runningY;
    @Value("${info.app.version:unknown}")
    String version;
    int posX, posY;
    BigDecimal toMMx;
    BigDecimal toMMy;
    ScheduledExecutorService executor = null;
    private MohicanFrame mohicanFrame;
    private String positionX;
    private String positionY;
    private volatile ErosController erosController;
    private EncoderListener encoderListenerX;
    private EncoderListener encoderListenerY;

    /** Guards connectMotors(): startup, the Reconnect button and the retry must not interleave. */
    private final Object motorLock = new Object();
    /** "teknic", "duet", "serial" or "none" — what drives the head right now. */
    private volatile String motorDriver = "none";
    /** What the motor panel shows; also sent with GET_VERSION and pushed on change. */
    private volatile String motorStatus = "looking for the machine\u2026";
    private volatile boolean motorReady = false;
    private final ScheduledExecutorService motorConnect = Executors.newSingleThreadScheduledExecutor(r -> {
        final Thread t = new Thread(r, "motor-connect");
        t.setDaemon(true);
        return t;
    });
    private ScheduledFuture<?> motorRetryTask;
    private int motorRetryDelay = 0;
    /** Runs the pump on the machines without an integrated vacuum controller; null elsewhere. */
    private VacuumPumpController vacuumPump;
    private boolean sessionOpen = false;
    private int canonError;
    

    @Autowired
    private CanonDriverWrapperInterface canonDriverWrapper;

    @Autowired
    private CameraDriverRegistry cameraDriverRegistry;

    /**
     * Routes every command to a per-category worker so nothing runs on the thread
     * that delivered it. Motion, camera and device each get their own queue.
     */
    private final MessageDispatcher messageDispatcher = new MessageDispatcher();

    /** v2 camera protocol. Shares the dispatcher's camera queue with the v1 CANON_* cases. */
    private CameraCommandService cameraCommandService;

    //private CanonDriver canonDriver;

    @Autowired
    private WebEventListener eventListener;

    @Autowired
    private WebSocketController webSocketController;

    @Autowired
    private SimpMessagingTemplate websocket;

    public Mohican() throws ExecutionException, InterruptedException {

    }

    @Override
    public void afterPropertiesSet() throws Exception {
        eventListener.addReduxEventListener(this);
        eventListener.addWebsocketProviderListener(this);

        webSocketController.addReduxEventListener(this);

        canonDriverWrapper.addListener(this);

        cameraCommandService = new CameraCommandService(
                cameraDriverRegistry, canonDriverWrapper, this::sendMessage,
                messageDispatcher.cameraExecutor(),
                () -> MessageDispatcher.isOn(MessageDispatcher.Category.CAMERA));

        // Keep the UI selector honest when the driver changes from anywhere other
        // than the selector itself — startup, or a CAMERA_COMMAND selectDriver.
        cameraDriverRegistry.addChangeListener(driver ->
                withUi(ui -> ui.setCameraDriverStatus(driver, canonDriverWrapper.isReady())));
    }

    /**
     * Drop the command workers on shutdown. Queued-but-unstarted commands are
     * discarded rather than drained — on the way down there is nobody left to
     * receive their results, and draining a camera queue could block the shutdown
     * behind a slow capture.
     */
    @javax.annotation.PreDestroy
    public void shutdownDispatcher() {
        messageDispatcher.shutdown();
        motorConnect.shutdownNow();
    }

    /**
     * Switch the active camera driver. Called by the UI selector and mirrored by
     * the {@code selectDriver} op of the v2 protocol.
     *
     * @return true if the driver came up ready
     */
    public boolean selectCameraDriver(CameraDriver driver) {
        logger.info("Switching camera driver to {}", driver.getId());
        return cameraDriverRegistry.activate(driver);
    }

    @EventListener(ApplicationReadyEvent.class)
    public synchronized void runAfterStartup() {


        try {
            intiDeltaProtoDriver();
        } catch (ExecutionException e) {
            throw new RuntimeException(e);
        } catch (InterruptedException e) {
            throw new RuntimeException(e);
        }
    }

    @Autowired
    public Mohican(ApplicationArguments args) throws ExecutionException, InterruptedException {

        boolean headless = false;

        for (String sourceArg : args.getSourceArgs()) {
            switch (sourceArg) {
                case "-h":
                case "-headless":
                    headless = true;
                    break;
                default:
                    //stub
                    break;
            }
        }

        //intiDeltaProtoDriver();

        if (!headless) {
            try {
                mohicanFrame = new MohicanFrame(this);
            } catch (HeadlessException e) {
                logger.error("Mohican HeadlessException: Run the application with -h or -headless to run without a UI");
                logger.error("Mohican HeadlessException: Start de applicatie met -h of -headless om zonder userinterface te draaien");
                throw e;
            }
        }
    }

    public static void main(String[] args) {

        boolean headless = false;

        for (String arg : args) {
            switch (arg) {
                case "-h":
                case "-headless":
                    headless = true;
                    break;
                default:
                    //stub
                    break;
            }
        }

        ConfigurableApplicationContext ctx = new SpringApplicationBuilder(Mohican.class)
                .headless(headless)
                .addCommandLineProperties(true)
                .initializers(new SslCertificateInitializer())
                .sources(Mohican.class, CanonDriverConfiguration.class)
                .run(args);
    }

    public void canonSendAll() throws ExecutionException, InterruptedException {
        sendMessage("CANON_APERTURE_OPTIONS", canonDriverWrapper.getListOfApertureOptions());
        sendMessage("CANON_ISO_OPTIONS", canonDriverWrapper.getListOfIsoOptions());
        sendMessage("CANON_SHUTTERSPEED_OPTIONS", canonDriverWrapper.getShutterSpeedOptions());
        sendMessage("CANON_GET_IMAGE_INFO", canonDriverWrapper.getAllImageInfo());
    }

    private void intiDeltaProtoDriver() throws ExecutionException, InterruptedException {
        //if (Configuration.getInstance().getTeknicPort() != null) {

        DecimalFormatSymbols otherSymbols = new DecimalFormatSymbols();
        otherSymbols.setDecimalSeparator('.');
        otherSymbols.setGroupingSeparator(',');

        DecimalFormat df = new DecimalFormat();
        df.setDecimalFormatSymbols(otherSymbols);
        df.setGroupingUsed(false);
        toMMx = Configuration.getInstance().getposToMMx();
        toMMy = Configuration.getInstance().getposToMMy();

        encoderListenerX = new EncoderListener() {

            public void newPos(int value) {
                posX = (value);
                String val = df.format(toMMx.multiply(new BigDecimal(posX)));
                positionX = val;

                //System.out.println(posX);

                if (mohicanFrame != null) {
                    mohicanFrame.setPostionLabelX(val);
                }

                if (positionX != null && positionY != null) {
                    //sendMessage("MOHICAN_POSITION", Position.builder().x(new BigDecimal(positionX)).y(new BigDecimal(positionY)).xRun(runningX).yRun(runningY).build());

                }

                    /*if( postionLabelX != null ) {
                        SwingUtilities.invokeLater(new Runnable() {
                            public void run() {
                                String val = df.format(toMMx.multiply(new BigDecimal(posX)));

                                postionLabelX.setText(val);
                                postionLabelX.paintImmediately(postionLabelX.getVisibleRect());
                                positionX = val;
                            }
                        });
                    }*/
            }

            @Override
            public void newPos(int value, boolean running) {
                posX = (value);
                String val = df.format(toMMx.multiply(new BigDecimal(posX)));
                positionX = val;
                runningX = running;


                if (mohicanFrame != null) {
                    mohicanFrame.setPostionLabelX(val);
                }

                if (positionX != null && positionY != null) {
                    //sendMessage("MOHICAN_POSITION", Position.builder().x(new BigDecimal(positionX)).y(new BigDecimal(positionY)).xRun(runningX).yRun(runningY).build());
                }
            }

            @Override
            public void homingFinished() {
                withUi(ui -> ui.setTitleLabel("Homing X axis finished"));
            }
        };

        encoderListenerY = new EncoderListener() {
            public void newPos(final int value) {
                posY = (value);
                String val = df.format(toMMy.multiply(new BigDecimal(posY)));
                positionY = val;

                //System.out.println(posY);

                if (mohicanFrame != null) {
                    mohicanFrame.setPostionLabelY(val);
                }

                //sendMessage("MOHICAN_POSITION", Position.builder().x(new BigDecimal(positionX)).y(new BigDecimal(positionY)).build());

                    /*if( postionLabelY != null ) {
                        SwingUtilities.invokeLater(new Runnable() {
                            public void run() {
                                String val = df.format(toMMy.multiply(new BigDecimal(posY)));

                                postionLabelY.setText(val);
                                postionLabelY.paintImmediately(postionLabelY.getVisibleRect());
                            }
                        });
                    }*/
            }

            @Override
            public void newPos(int value, boolean running) {
                posY = (value);
                String val = df.format(toMMy.multiply(new BigDecimal(posY)));
                positionY = val;
                runningY = running;

                //System.out.println(posY);

                if (mohicanFrame != null) {
                    mohicanFrame.setPostionLabelY(val);
                }
            }

            @Override
            public void homingFinished() {
                withUi(ui -> ui.setTitleLabel("Homing Y axis finished"));
            }
        };

        // canonDriverWrapper = new canonDriverWrapper();
        // canonError = canonDriverWrapper.init();
        // if (canonError != 0) {
        //     logger.error("canonDriverWrapper init error: " + canonError);
        // } else {
        //     logger.info("canonDriverWrapper init success");
        // }

        erosController = new NoMachineController("starting");
        endLegacyMohican();
        connectMotors();
        startVacuumControl();
    }

    /**
     * The legacy Mohican ran the vacuum pump itself on the machines whose
     * controller does not: {@code vacuum.port} set means such a machine. The
     * loop lives in this process, not on the web page, which only gets told
     * what it is doing (and shows it next to the motor status).
     */
    private void startVacuumControl() {
        final Configuration cfg = Configuration.getInstance();
        final String port = cfg.getVacuumPort();
        if (port == null || port.trim().isEmpty() || vacuumPump != null) {
            return;
        }
        final java.util.List<String> reserved = new ArrayList<>();
        reserved.add(cfg.getPortX());
        reserved.add(cfg.getPortY());
        reserved.add(cfg.getPortXenc());
        reserved.add(cfg.getPortYenc());
        final TeknicHubFinder.HubPort hub = TeknicHubFinder.find(cfg.getTeknicHubMatch());
        if (hub != null) {
            reserved.add(hub.systemName);
        }
        reserved.addAll(DuetFinder.names(DuetFinder.find(cfg.getDuetMatch(), cfg.getDuetPort())));
        vacuumPump = new VacuumPumpController(port.trim(), cfg.getVacuumRelayPort(), cfg.getVacuumRelayMatch(), reserved,
                cfg.getVacuumTop(), cfg.getVacuumBottom(), cfg.getVacuumIntervalMs(), cfg.getVacuumMissedMax(),
                this::onVacuum);
        vacuumPump.start();
    }

    private void onVacuum(VacuumPumpController.State state) {
        withUi(ui -> ui.setVacuumStatus(state.status, state.ok));
        sendMessage("MOHICAN_VACUUM", VacuumStatus.of(state));
    }

    /** Pump off and its ports released before the process goes. */
    @javax.annotation.PreDestroy
    public void closeVacuumControl() {
        final VacuumPumpController pump = vacuumPump;
        vacuumPump = null;
        if (pump != null) {
            pump.close();
        }
    }

    /**
     * The legacy Mohican holds the machine's port and crashes when it finds it
     * busy, so an operator who switches to the web page with the old window
     * still open gets nothing. End it first (Windows; see LegacyProcessKiller).
     */
    private void endLegacyMohican() {
        final Configuration cfg = Configuration.getInstance();
        if (!cfg.getLegacyKill()) {
            return;
        }
        try {
            final String done = LegacyProcessKiller.killLegacy(cfg.getLegacyKillMatch());
            if (done != null) {
                logger.warn(done);
                setMotorStatus(motorDriver, done, false);
            }
        } catch (Throwable t) {
            logger.warn("Looking for a legacy Mohican failed", t);
        }
    }

    /**
     * Release the machine on the way down: sFoundation closes the hub port and
     * the serial ports are closed, so the next program (this client again, or
     * the legacy one) can open them straight away instead of waiting for the
     * process to be gone. Bounded: a driver that hangs in its close must not
     * keep the process alive, that would hold the port for good.
     */
    @javax.annotation.PreDestroy
    public void closeMotorPorts() {
        final ErosController current;
        synchronized (motorLock) {
            cancelMotorRetry();
            current = erosController;
            erosController = new NoMachineController("shutting down");
        }
        if (current == null || current instanceof NoMachineController) {
            return;
        }
        final Thread closer = new Thread(() -> {
            try {
                current.closePorts();
                logger.info("Motor ports closed");
            } catch (Throwable t) {
                logger.warn("Closing the motor ports failed", t);
            }
        }, "motor-close");
        closer.setDaemon(true);
        closer.start();
        try {
            closer.join(5000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (closer.isAlive()) {
            logger.warn("Closing the motor ports did not finish in 5 s; exiting anyway");
        }
    }

    /**
     * QUIT from the web page: leave, releasing the machine and the camera, so
     * the operator can hand the computer to the legacy application (or restart
     * this client) without hunting for the process. A headless instance has no
     * other way out. The reply goes first, then the exit runs off this thread
     * so the command worker returns normally.
     */
    private void quit() {
        logger.warn("QUIT received, exiting");
        final Thread exit = new Thread(() -> {
            try {
                Thread.sleep(300);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            System.exit(0);
        }, "quit");
        exit.setDaemon(true);
        exit.start();
    }

    /**
     * Find the machine and bring up its driver.
     * <p>
     * The legacy rule was "Teknic if {@code teknic.port} is set, serial otherwise",
     * and a Teknic failure (no DLL, no hub) left the motors dead until a restart.
     * Now, with {@code motor.driver=auto} (the default), the Teknic hub is looked
     * for among the serial ports first; found, the Teknic driver is used. Next a
     * Duet (the PCB scanner's gantry) is looked for, and failing that the serial
     * microPlacer driver probes the remaining ports. Whatever fails falls through to the next option,
     * and when nothing answers the search runs again after a growing delay, so a
     * machine switched on after Mohican is picked up without a Reconnect. The same
     * shape as the camera driver registry: lazy, guarded, retried, and reported in
     * the window and to the web client.
     */
    private void connectMotors() {
        synchronized (motorLock) {
            cancelMotorRetry();
            final Configuration cfg = Configuration.getInstance();
            final String mode = cfg.getMotorDriver();

            final ErosController previous = erosController;
            if (previous != null && !(previous instanceof NoMachineController)) {
                try {
                    previous.closePorts();
                } catch (Throwable t) {
                    logger.warn("Closing the previous motor driver failed", t);
                }
            }
            motorReady = false;

            TeknicHubFinder.HubPort hub = null;
            if (!"serial".equals(mode)) {
                hub = TeknicHubFinder.find(cfg.getTeknicHubMatch());
            }

            if ("teknic".equals(mode) || hub != null) {
                final String port = cfg.getTeknicPort() != null ? cfg.getTeknicPort()
                        : (hub != null && hub.comNumber >= 0 ? String.valueOf(hub.comNumber) : "0");
                final String where = hub != null ? hub.toString() : "COM" + port;
                setMotorStatus("teknic", "Teknic hub " + where + ": connecting\u2026", false);
                try {
                    final DeltaProtoDriver teknic = new DeltaProtoDriver(port, encoderListenerX, encoderListenerY);
                    teknic.setOnLost(() -> {
                        setMotorStatus("teknic", "Teknic hub " + where + ": lost, looking again\u2026", false);
                        scheduleMotorRetry();
                    });
                    teknic.reInitialize();
                    erosController = teknic;
                    motorRetryDelay = 0;
                    setMotorStatus("teknic", "Teknic hub " + where + " \u25cf ready", true);
                    return;
                } catch (Throwable t) {
                    logger.error("Teknic driver failed on {}", where, t);
                    final String why = "Teknic hub " + where + ": " + rootMessage(t);
                    if ("teknic".equals(mode)) {
                        erosController = new NoMachineController(why);
                        setMotorStatus("none", why, false);
                        scheduleMotorRetry();
                        return;
                    }
                    // auto: a hub is there but cannot be driven (no DLL on this
                    // machine, ClearView holding the port). Try the serial motors.
                    logger.warn("Falling back to the serial microPlacer driver");
                }
            }

            // The Duet's ports are found by name only (nothing is opened) and are
            // kept away from the serial probe below, which writes to every port.
            final java.util.List<com.fazecast.jSerialComm.SerialPort> duets =
                    DuetFinder.find(cfg.getDuetMatch(), cfg.getDuetPort());
            if ("auto".equals(mode) || "duet".equals(mode)) {
                final String failure = connectDuet(cfg, duets);
                if (failure == null) {
                    return;
                }
                if ("duet".equals(mode)) {
                    erosController = new NoMachineController(failure);
                    setMotorStatus("none", failure, false);
                    scheduleMotorRetry();
                    return;
                }
                if (!duets.isEmpty()) {
                    logger.warn("{}; trying the serial microPlacer driver", failure);
                }
            }

            final ErosControllerImpl serial = new ErosControllerImpl(encoderListenerX, encoderListenerY);
            final Set<String> excluded = new HashSet<>(DuetFinder.names(duets));
            if (hub != null) {
                excluded.add(hub.systemName);
            }
            serial.setExcludedPorts(excluded);
            try {
                serial.reInitialize();
            } catch (Throwable t) {
                logger.error("Serial motor driver failed", t);
                final String why = "microPlacer: " + rootMessage(t);
                erosController = new NoMachineController(why);
                setMotorStatus("none", why, false);
                scheduleMotorRetry();
                return;
            }
            erosController = serial;
            final String probing = serial.getProbedPorts();
            setMotorStatus("serial", probing.isEmpty() ? "no serial ports found" : "microPlacer: probing " + probing + "\u2026", false);
            // The boards identify themselves asynchronously; look again shortly.
            motorRetryTask = motorConnect.schedule(() -> settleSerial(serial), 4, TimeUnit.SECONDS);
        }
    }

    /**
     * Bring up the Duet driver on the first candidate port that answers M115 as
     * RepRapFirmware (the board shows two serial interfaces; one answers).
     * Connecting only asks questions: the machine is not homed or moved.
     *
     * @return null when the Duet is now the machine, else why not
     */
    private String connectDuet(Configuration cfg, java.util.List<com.fazecast.jSerialComm.SerialPort> candidates) {
        final java.util.List<Object[]> transports = new ArrayList<>();
        if (cfg.getDuetSimulate()) {
            transports.add(new Object[]{"simulator", null});
        } else {
            for (com.fazecast.jSerialComm.SerialPort port : candidates) {
                transports.add(new Object[]{port.getSystemPortName(), port});
            }
        }
        if (transports.isEmpty()) {
            return "no Duet among the serial ports";
        }
        String failure = null;
        for (Object[] candidate : transports) {
            final String where = (String) candidate[0];
            setMotorStatus("duet", "Duet " + where + ": connecting\u2026", false);
            DuetTransport transport = null;
            try {
                transport = candidate[1] == null ? new DuetSimulator()
                        : new SerialDuetTransport((com.fazecast.jSerialComm.SerialPort) candidate[1]);
                final DuetController duet = new DuetController(transport, where, encoderListenerX, encoderListenerY);
                duet.setOnLost(() -> {
                    setMotorStatus("duet", "Duet " + where + ": lost, looking again\u2026", false);
                    scheduleMotorRetry();
                });
                duet.setOnStatus(status -> {
                    if (erosController == duet) {
                        setMotorStatus("duet", status, true);
                    }
                });
                duet.connect();
                erosController = duet;
                motorRetryDelay = 0;
                setMotorStatus("duet", duet.getStatus(), true);
                return null;
            } catch (Throwable t) {
                logger.warn("No Duet on {}: {}", where, t.toString());
                failure = "Duet " + where + ": " + rootMessage(t);
                if (transport != null) {
                    transport.close();
                }
            }
        }
        return failure;
    }

    /** The Duet driver when that is the machine, for the settings panel; else null. */
    public DuetController getDuet() {
        final ErosController current = erosController;
        return current instanceof DuetController ? (DuetController) current : null;
    }

    /** Four seconds after a serial probe: did both axes answer? */
    private void settleSerial(ErosControllerImpl serial) {
        synchronized (motorLock) {
            if (erosController != serial) {
                return;
            }
            if (serial.isReady()) {
                motorRetryDelay = 0;
                setMotorStatus("serial", "microPlacer on " + serial.getProbedPorts() + " \u25cf ready", true);
                return;
            }
            final String probed = serial.getProbedPorts();
            setMotorStatus("serial", probed.isEmpty() ? "no serial ports found" : "no machine on " + probed, false);
            scheduleMotorRetry();
        }
    }

    /** Look again after 5, 10, 20, 40, then every 60 seconds. */
    private void scheduleMotorRetry() {
        synchronized (motorLock) {
            cancelMotorRetry();
            final int base = Math.max(1, Configuration.getInstance().getMotorRetrySeconds());
            motorRetryDelay = motorRetryDelay == 0 ? base : Math.min(60, motorRetryDelay * 2);
            logger.info("Looking for the machine again in {} s", motorRetryDelay);
            try {
                motorRetryTask = motorConnect.schedule(this::connectMotors, motorRetryDelay, TimeUnit.SECONDS);
            } catch (java.util.concurrent.RejectedExecutionException e) {
                // Shutting down.
            }
        }
    }

    private void cancelMotorRetry() {
        if (motorRetryTask != null) {
            motorRetryTask.cancel(false);
            motorRetryTask = null;
        }
    }

    private static String rootMessage(Throwable t) {
        Throwable cause = t;
        while (cause.getCause() != null && cause.getCause() != cause) {
            cause = cause.getCause();
        }
        final String message = cause.getMessage();
        return message == null || message.isEmpty() ? cause.getClass().getSimpleName() : message;
    }

    /** The packages whose level the page may switch; the native driver's lines are in nl.bytesoflife. */
    private static final String OUR_LOGGER = "nl.bytesoflife";

    private void sendVersion() {
        String javaVersion = System.getProperty("java.version");
        Map<String, String> versions = new HashMap<>(erosController.getVersion());
        versions.put("driver", motorDriver);
        versions.put("motorStatus", motorStatus);
        versions.put("motorReady", String.valueOf(motorReady));
        versions.put("logLevel", logLevel());
        versions.put("logFile", logFile());
        versions.put("os", System.getProperty("os.name") + " " + System.getProperty("os.version"));
        versions.put("user", System.getProperty("user.name"));
        // Which machine this is, as chosen on the page (an id on the site's Machines page).
        final Configuration cfg = Configuration.getInstance();
        versions.put("machineId", cfg.getMachineId() == null ? "" : cfg.getMachineId());
        versions.put("machineName", cfg.getMachineName() == null ? "" : cfg.getMachineName());
        sendMessage("MOHICAN_CLIENT_VERSION", VersionMessage.builder().javaVersion(javaVersion).version(version).versions(versions).build());
    }

    private static String logLevel() {
        final org.slf4j.Logger l = LoggerFactory.getLogger(OUR_LOGGER);
        if (l instanceof ch.qos.logback.classic.Logger) {
            return ((ch.qos.logback.classic.Logger) l).getEffectiveLevel().toString();
        }
        return l.isTraceEnabled() ? "TRACE" : l.isDebugEnabled() ? "DEBUG" : "INFO";
    }

    private static void setLogLevel(String level) {
        final org.slf4j.Logger l = LoggerFactory.getLogger(OUR_LOGGER);
        if (!(l instanceof ch.qos.logback.classic.Logger)) {
            logger.warn("Cannot change the log level: not logback");
            return;
        }
        final ch.qos.logback.classic.Level lv = ch.qos.logback.classic.Level.toLevel(level == null ? "INFO" : level.trim().toUpperCase(), ch.qos.logback.classic.Level.INFO);
        ((ch.qos.logback.classic.Logger) l).setLevel(lv);
        logger.info("Log level of {} set to {}", OUR_LOGGER, lv);
    }

    /** Where this client writes its log (logging.file.name in application.properties), for the info panel. */
    private String logFile() {
        final String f = System.getProperty("LOG_FILE");
        if (f != null) {
            return f;
        }
        return System.getProperty("user.home") + java.io.File.separator + "mohican" + java.io.File.separator + "mohican.log";
    }

    private void setMotorStatus(String driver, String status, boolean ready) {
        motorDriver = driver;
        motorStatus = status;
        motorReady = ready;
        logger.info("Motors: {}", status);
        withUi(ui -> ui.setMotorStatus(status, ready));
        withUi(ui -> ui.setDuetSettingsAvailable("duet".equals(driver) && ready));
        sendMessage("MOHICAN_MOTOR_STATUS", MotorStatus.builder().driver(driver).status(status).ready(ready).build());
    }

    public String getMotorStatus() {
        return motorStatus;
    }

    public String getMotorDriver() {
        return motorDriver;
    }

    public boolean isMotorReady() {
        return motorReady;
    }

    private BigDecimal getNumber(Object value) {
        if (value instanceof String) {

            return BigDecimal.valueOf(Double.parseDouble((String) value));

        } else if (value instanceof Integer) {

            return BigDecimal.valueOf(Double.parseDouble(String.valueOf((Integer) value)));

        } else {
            return BigDecimal.valueOf((Double) value);
        }
    }

    private Position parsePosition(Object object) {
        LinkedHashMap<String, Object> val = (LinkedHashMap<String, Object>) object;

        return Position.builder().x(getNumber(val.get("x"))).y(getNumber(val.get("y"))).build();
    }

    private Integer parseIntValue(Object object) {
        LinkedHashMap<String, Integer> val = (LinkedHashMap<String, Integer>) object;
        return val.get("value");
    }

    @Override
    public void onMessage(ReduxAction action) {
        // Hand off to the worker for this command's category and return, so no
        // command runs on the thread that delivered it (a Tomcat request thread,
        // or the STOMP message thread). See MessageDispatcher for why the
        // categories are separate single threads rather than one pool.
        messageDispatcher.dispatch(action, this::handleMessage);
    }

    private void handleMessage(ReduxAction action) {
        logger.info("onMessage " + action.getType());

        try {
            switch (action.getType()) {
                // --- v2 camera protocol -------------------------------------
                // One envelope for every camera operation, answered by a
                // CAMERA_RESULT carrying the caller's request id. Queued to a
                // worker so this method returns straight away; see
                // docs/CAMERA_PROTOCOL.md.
                case CameraCommandService.COMMAND_TYPE: {
                    cameraCommandService.submit(action.getValue());
                    break;
                }
                // --- v1 protocol (CANON_*, motors, …) ------------------------
                case "POSITION_TIMEOUT": {
                    Integer delayMs = asInt(action.getValue(), "POSITION_TIMEOUT");
                    setPositionTimeOut(delayMs);
                    break;
                }
                case "SET_POSITION": {
                    Position pos = parsePosition(action.getValue());
                    IntPosition intPosition = pos.getInt();
                    erosController.setPosition(intPosition.getX(), intPosition.getY());
                    break;
                }
                case "GOTO_PCB": {
                    Position pos = parsePosition(action.getValue());
                    IntPosition intPosition = pos.getInt();
                    erosController.goToPcb(intPosition.getX(), intPosition.getY());
                    break;
                }
                case "GOTO": {
                    Position pos = parsePosition(action.getValue());
                    IntPosition intPosition = pos.getInt();
                    logger.info(String.valueOf(intPosition));
                    erosController.goTo(intPosition.getX(), intPosition.getY());
//                    erosController.disableBrake();
                    break;
                }
                case "BRAKE": {
                    boolean status = asBool(action.getValue(), "BRAKE");
                    if (status) {
                        erosController.enableBrake();
//                        erosController.message("X", "b1");
//                        erosController.message("Y", "b1");
                    } else {
                        erosController.disableBrake();
//                        erosController.message("X", "b0");
//                        erosController.message("Y", "b0");
                    }
                    break;
                }
                case "SET_PCB_POSITION": {
                    sendPosition("MOHICAN_PCB_POSITION");
                    break;
                }
                case "SET_PLANKJE_POSITION": {
                    sendPosition("MOHICAN_PLANKJE_POSITION");
                    break;
                }
                case "SET_ACCELERATION": {
                    Integer value = asInt(action.getValue(), "SET_ACCELERATION");
                    erosController.setAccelerationInPercentage(value);
                    break;
                }
                case "SET_SPEED": {
                    Integer value = asInt(action.getValue(), "SET_SPEED");
                    erosController.setSpeedInPercentage(value);
                    break;
                }
                case "SET_CURRENT": {
                    Integer value = asInt(action.getValue(), "SET_CURRENT");
                    erosController.setCurrent(value);
                    break;
                }
                case "SET_MIN_MAX_POSITION": {
                    String[] values = String.valueOf(action.getValue()).split(" ");
                    Integer minX = Integer.valueOf(values[0]);
                    Integer maxX = Integer.valueOf(values[1]);
                    Integer minY = Integer.valueOf(values[2]);
                    Integer maxY = Integer.valueOf(values[3]);

                    Position minPosition = Position.builder().x(BigDecimal.valueOf(minX)).y(BigDecimal.valueOf(minY)).build();
                    Position maxPosition = Position.builder().x(BigDecimal.valueOf(maxX)).y(BigDecimal.valueOf(maxY)).build();
                    IntPosition minIntPosition = minPosition.getInt();
                    IntPosition maxIntPosition = maxPosition.getInt();
                    erosController.setMinMaxPosition(minIntPosition.getX(), maxIntPosition.getX(), minIntPosition.getY(), maxIntPosition.getY());
                    break;
                }
                case "ZERO": {
                    erosController.setZero();
                    break;
                }
                case "HOME": {
                    /**
                     * Home the motors
                     * <p>
                     * current: 400
                     * directionX: 0
                     * directionY: 1
                     *
                     * directions will flip if you change the direction from 0 to 1 or vice versa
                     * <p>
                     * string format: "current directionX directionY"
                     * example: "400 0 1"
                     *
                     * spaces in between are mandatory
                     */

                    // Before the call: the Duet homes synchronously and reports
                    // "finished" before it returns.
                    withUi(ui -> ui.setTitleLabel("Homing..."));
                    if (action.getValue() != null) {
                        Integer[] parsedString = Arrays.stream(String.valueOf(action.getValue()).split(" ", 3))
                                                       .map(Integer::parseInt)
                                                       .toArray(Integer[]::new);
                        Integer current = parsedString[0];
                        Integer directionX = parsedString[1];
                        Integer directionY = parsedString[2];
                        erosController.home(current, directionX, directionY);
                    } else {
                        erosController.home(null, 0, 0);
                    }
                    break;
                }
                case "MESSAGE": {
                    if (action.getValue() != null && action.getValue() instanceof LinkedHashMap) {
                        try {
                            LinkedHashMap<String, String> hashMap = (LinkedHashMap<String, String>) action.getValue();
                            DeviceMessage deviceMessage = DeviceMessage.fromLinkedHashMap(hashMap);
                            erosController.message(deviceMessage.getDevice(), deviceMessage.getMessage());
                        } catch (Exception e) {
                            logger.error("Error casting action value: " + e.getMessage(), e);
                        }
                    }
                    // Was missing: MESSAGE fell through GET_VERSION into
                    // CANON_REINITIALIZE, so every device message also re-opened
                    // the camera session.
                    break;
                }
                case "QUIT": {
                    sendMessage("MOHICAN_QUIT", "bye");
                    quit();
                    break;
                }

                case "SET_MACHINE": {
                    // The page's client info panel: {id, name} of this machine's entry on
                    // the site, or null to forget it. Kept in configuration.properties so
                    // every browser on this computer reports as the same machine.
                    final Object v = action.getValue();
                    String id = null, name = null;
                    if (v instanceof Map) {
                        final Object i = ((Map<?, ?>) v).get("id");
                        final Object n = ((Map<?, ?>) v).get("name");
                        id = i == null ? null : String.valueOf(i);
                        name = n == null ? null : String.valueOf(n);
                    }
                    Configuration.getInstance().setMachine(id, name);
                    logger.info("This machine is now '{}' ({})", name, id);
                    final String label = name == null ? "Machine not chosen" : "Machine: " + name;
                    withUi(ui -> ui.setTitleLabel(label));
                    sendVersion();
                    break;
                }
                case "SET_LOG_LEVEL": {
                    // The page's info panel: TRACE / DEBUG / INFO for our own
                    // packages (Spring stays where it is). Not persisted: the
                    // client starts at INFO again.
                    setLogLevel(String.valueOf(action.getValue()));
                    sendVersion();
                    break;
                }
                case "GET_VERSION": {
                    sendVersion();
                    // The web client asks for the version right after connecting;
                    // give it the motor state at the same moment.
                    sendMessage("MOHICAN_MOTOR_STATUS", MotorStatus.builder().driver(motorDriver).status(motorStatus).ready(motorReady).build());
                    if (vacuumPump != null) {
                        sendMessage("MOHICAN_VACUUM", VacuumStatus.of(vacuumPump.getState()));
                    }
                    break;
                }

                case "CANON_REINITIALIZE": {
                    canonDriverWrapper.closeSession();
                    canonDriverWrapper.openSession();
                    break;
                }

                case "CANON_FORMAT": {
                    logger.error(String.valueOf(canonDriverWrapper.formatAll()));
                    break;
                }

                case "CANON_GET_ALL_SETTINGS": {
                    sendMessage("CANON_APERTURE_OPTIONS", canonDriverWrapper.getListOfApertureOptions());
                    sendMessage("CANON_ISO_OPTIONS", canonDriverWrapper.getListOfIsoOptions());
                    sendMessage("CANON_SHUTTERSPEED_OPTIONS", canonDriverWrapper.getShutterSpeedOptions());
                    sendMessage("CANON_QUALITY_OPTIONS", canonDriverWrapper.getImageQualityOptions());
                    // Was missing: fell through into CANON_GET_ALL_CURRENT_SETTINGS.
                    break;
                }

                case "CANON_GET_ALL_CURRENT_SETTINGS": {
                    String apertureSetting = canonDriverWrapper.getApertureSetting();
                    String isoSetting = canonDriverWrapper.getIsoSetting();
                    String shutterSpeed = canonDriverWrapper.getCurrentShutterSpeed();
                    String quality = canonDriverWrapper.getCurrentImageQuality();

                    // Send messages only if they don't start with "camera"
                    if (!apertureSetting.startsWith("camera")) {
                        sendMessage("CANON_APERTURE_CURRENT", apertureSetting);
                    }

                    if (!isoSetting.startsWith("camera")) {
                        sendMessage("CANON_ISO_CURRENT", isoSetting);
                    }

                    if (!shutterSpeed.startsWith("camera")) {
                        sendMessage("CANON_SHUTTERSPEED_CURRENT", shutterSpeed);
                    }

                    if (!quality.startsWith("camera")) {
                        sendMessage("CANON_QUALITY_CURRENT", quality);
                    }
                    break;

                }


                case "INIT_CAMERA": {
                    canonDriverWrapper.initCamera();
                    break;
                }

                case "CANON_OPEN_SESSION": {
                    logger.warn(String.valueOf(canonDriverWrapper.openSession()));
                    break;
                }
                case "CANON_CLOSE_SESSION": {
                    canonDriverWrapper.closeSession();
                    break;
                }
                case "CANON_TAKE_PHOTO": {
                    int err = canonDriverWrapper.takePhoto();
                    if (err == 0) {
                        logger.info("CANON_PHOTO_STATUS: OK");
                        sendMessage("CANON_PHOTO_STATUS", "OK");
                    } else {
                        logger.error("CANON_PHOTO_STATUS: " + err);
                        sendMessage("CANON_PHOTO_STATUS", "ERROR: " + err);
                        err = canonDriverWrapper.init();
                        err = canonDriverWrapper.takePhoto();
                        if (err == 0) {
                            logger.info("CANON_PHOTO_STATUS: OK");
                            sendMessage("CANON_PHOTO_STATUS", "OK");
                        } else {
                            logger.error("CANON_PHOTO_STATUS: "+ err);
                            sendMessage("CANON_PHOTO_STATUS", "ERROR: " + err);}

                    }
                    break;
                }

                case "CANON_GET_CURRENT_QUALITY": {
                    sendMessage("CANON_QUALITY_CURRENT", canonDriverWrapper.getCurrentImageQuality());
                    break;
                }

                case "CANON_SET_QUALITY": {
                    canonDriverWrapper.setImageQuality(asInt(action.getValue(), "CANON_SET_QUALITY"));
                    break;
                }
                case "CANON_GET_ALL_QUALITY": {
                    sendMessage("CANON_QUALITY_OPTIONS", canonDriverWrapper.getImageQualityOptions());
                    break;
                }

                case "CANON_GET_CURRENT_APERTURE": {
                    sendMessage("CANON_APERTURE_CURRENT", canonDriverWrapper.getApertureSetting());
                    break;
                }

                case "CANON_SET_APERTURE": {
                    int err = canonDriverWrapper.setAperture(asInt(action.getValue(), "CANON_SET_APERTURE"));
                    break;
                }
                case "CANON_GET_ALL_APERTURE": {
                    sendMessage("CANON_APERTURE_OPTIONS", canonDriverWrapper.getListOfApertureOptions());
                    break;
                }

                // iso settings
                case "CANON_GET_CURRENT_ISO": {
                    sendMessage("CANON_ISO_CURRENT", canonDriverWrapper.getIsoSetting());
                    break;
                }
                case "CANON_SET_ISO": {
                    int err = canonDriverWrapper.setIso(asInt(action.getValue(), "CANON_SET_ISO"));
                    break;
                }
                case "CANON_GET_ALL_ISO": {
                    sendMessage("CANON_ISO_OPTIONS", canonDriverWrapper.getListOfIsoOptions());
                    break;
                }

                // shutterspeed settings
                case "CANON_GET_CURRENT_SHUTTERSPEED": {
                    sendMessage("CANON_SHUTTERSPEED_CURRENT", canonDriverWrapper.getCurrentShutterSpeed());
                    break;
                }
                case "CANON_GET_ALL_SHUTTERSPEED": {
                    sendMessage("CANON_SHUTTERSPEED_OPTIONS", canonDriverWrapper.getShutterSpeedOptions());
                    break;
                }
                case "CANON_SET_SHUTTERSPEED": {
                    canonDriverWrapper.setShutterSpeed(asInt(action.getValue(), "CANON_SET_SHUTTERSPEED"));
                    break;
                }
                case "CANON_GET_IMAGE_INFO": {
                    // No explicit close/open here: every driver's getAllImageInfo
                    // already rebuilds the session itself, because EDSDK snapshots
                    // the card's directory tree when the session opens. Doing it
                    // here as well meant two full rebuilds per listing.
                    String[] allImageInfo = canonDriverWrapper.getAllImageInfo();
                    sendMessage("CANON_GET_IMAGE_INFO", allImageInfo);
                    break;
                }

                case "CANON_GET_IMAGE": {
                    // Get the image data from canonDriverWrapper based on the action value
                    String imageName = (String) action.getValue();
                    String[] imageInfoArray = canonDriverWrapper.getAllImageInfo();

                    boolean imageFound = false;

                    for (String info : imageInfoArray) {
                        if (info.equals(imageName)) {
                            imageFound = true;
                            break;
                        }
                    }
                    if (imageFound) {
                        byte[] imageData = canonDriverWrapper.getImage(imageName);
                        logger.info("length: " + String.valueOf(imageData.length));

                        // Check if imageData is not null and has content
                        if (imageData.length != 0) {


                            // Send the Base64 encoded image as a message
                            CanonImage canonImage = CanonImage.builder().name(imageName).data(Base64.getEncoder().encodeToString(imageData)).build();
                            sendMessage("CANON_GET_IMAGE", canonImage);
                        } else {
                            logger.error("Image length: " + String.valueOf(imageData.length) + ", trying again...");
                            imageData = canonDriverWrapper.getImage(imageName);
                            if (imageData.length > 1) {
                                CanonImage canonImage = CanonImage.builder().name(imageName).data(Base64.getEncoder().encodeToString(imageData)).build();
                                sendMessage("CANON_GET_IMAGE", canonImage);
                            } else {
                                logger.error("failed to get image: " + imageName);
                                // Handle the case where no image data is returned
                                sendMessage("CANON_GET_IMAGE_ERROR", "No image data found.");
                            }
                        }
                    } else {
                        sendMessage("CANON_GET_IMAGE_ERROR", "Image with " + imageName + " not found.");
                        sendMessage("CANON_GET_IMAGE_INFO", canonDriverWrapper.getAllImageInfo());
                    }
                    break;
                }
                case "CANON_GET_LAST_IMAGE": {
                    // Get all image info from canonDriverWrapper
                    String[] imageInfoArray = canonDriverWrapper.getAllImageInfo();

                    // Ensure imageInfoArray is not empty before proceeding
                    if (imageInfoArray.length == 0) {
                        sendMessage("CANON_GET_IMAGE_ERROR", "No images found.");
                        break;
                    }

                    // Get the last image in the array
                    String lastImageName = imageInfoArray[imageInfoArray.length - 1];
                    byte[] imageData = canonDriverWrapper.getImage(lastImageName);

                    logger.info("length: " + imageData.length);

                    // Check if imageData is not null and has content
                    if (imageData.length != 0) {
                        // Encode the image data to Base64
                        String base64Image = Base64.getEncoder().encodeToString(imageData);

                        // Send the Base64 encoded image as a message
                        CanonImage canonImage = CanonImage.builder().name(lastImageName).data(base64Image).build();
                        sendMessage("CANON_GET_IMAGE", canonImage);
                    } else {
                        logger.error("Image length: " + imageData.length + ", trying again...");
                        imageData = canonDriverWrapper.getImage(lastImageName);
                        if (imageData.length > 1) {
                            // Encode the image data to Base64
                            String base64Image = Base64.getEncoder().encodeToString(imageData);
                            // Send the Base64 encoded image as a message
                            CanonImage canonImage = CanonImage.builder().name(lastImageName).data(base64Image).build();
                            sendMessage("CANON_GET_IMAGE", canonImage);
                        } else {
                            logger.error("Failed to get image: " + lastImageName);
                            // Handle the case where no image data is returned
                            sendMessage("CANON_GET_IMAGE_ERROR", "No image data found.");
                        }
                    }
                    break;
                }

                case "CANON_SET_FOCUS_STACKING": {
                    try {
                        // Extract settings from action value
                        LinkedHashMap<String, Object> settings = (LinkedHashMap<String, Object>) action.getValue();

                        // Create and populate EdsFocusShiftSet
                        CanonDriver.EdsFocusShiftSet edsFocusShiftSet = new CanonDriver.EdsFocusShiftSet();
                        edsFocusShiftSet.setAll(
                                (Integer) settings.get("version"),
                                (Integer) settings.get("focusShiftFunction"),
                                (Integer) settings.get("shootingNumber"),
                                (Integer) settings.get("stepWidth"),
                                (Integer) settings.get("exposureSmoothing"),
                                (Integer) settings.get("focusStackingFunction"),
                                (Integer) settings.get("focusStackingTrimming"),
                                (Integer) settings.get("reserved")
                        );

                        logger.error(String.valueOf(edsFocusShiftSet.getFocusStackingFunction()));

                        // Call the native method to set focus bracketing
                        int result = canonDriverWrapper.setFocusBracketing(edsFocusShiftSet);
                        if (result != 0) {
                            logger.error("Error setting focus bracketing: " + result);
                        } else {
                            logger.info("Focus bracketing set successfully.");
                        }
                    } catch (ClassCastException e) {
                        logger.error("Error casting action value: " + e.getMessage(), e);
                    } catch (Exception e) {
                        logger.error("Unexpected error: " + e.getMessage(), e);
                    }
                    break;
                }


            }

        } catch (Exception e) {
            // Log the cause, not just the message. Without the stack this swallowed
            // every handler failure identically — a cast error and a dead camera
            // looked the same in the log.
            logger.warn("Failed to handle message " + action.getType() + " " + action.getValue(), e);
        }
    }

    @Override
    public void onConnect() {
        logger.info("onConnect");
//        if (canonDriverWrapper.findCamera()) {
//            canonDriverWrapper.reInitialize();
//            canonDriverWrapper.openSession();
//            sendMessage("CANON_GET_IMAGE_INFO", canonDriverWrapper.getAllImageInfo());
//            sendMessage("CANON_APERTURE_OPTIONS", canonDriverWrapper.getListOfApertureOptions());
//            sendMessage("CANON_ISO_OPTIONS", canonDriverWrapper.getListOfIsoOptions());
//            sendMessage("CANON_SHUTTERSPEED_OPTIONS", canonDriverWrapper.getShutterSpeedOptions());
//
//        }

        withUi(ui -> ui.setWebsocketStatus(true));
    }

    @Override
    public void onDisconnect() {
        logger.info("onDisconnect");

        if (executor != null) {
            executor.shutdown();
        }

        withUi(ui -> ui.setWebsocketStatus(false));
    }

    @Override
    public void onCameraConnect() {
        logger.info("onCameraConnect");
        withUi(ui -> ui.setTitleLabel("Camera connected"));
        publishCameraEvent("connected");
    }

    @Override
    public void onCameraDisconnect() {
        logger.info("onCameraDisconnect");
        withUi(ui -> ui.setTitleLabel("Camera disconnected"));
        publishCameraEvent("disconnected");
    }

    @Override
    public void onCameraPictureTaken() {
        logger.info("onCameraPictureTaken");
        publishCameraEvent("pictureTaken");
    }

    /**
     * Coerce a Redux action value to an int, whether it arrived as a JSON number
     * or a JSON string.
     * <p>
     * The two transports disagree: {@code POST /mohicanreq} binds through Jackson
     * and yields an Integer, while {@code ReduxAction.fromJson} (the STOMP path)
     * casts everything to String. A handler that hard-casts either way therefore
     * breaks on the other. SET_SPEED, SET_ACCELERATION and SET_CURRENT did exactly
     * that — they cast to String, the frontend sent numbers, and the resulting
     * ClassCastException was swallowed by the catch-all, so the motors silently ran
     * on firmware defaults instead of the configured values.
     */
    private static int asInt(Object value, String what) {
        if (value instanceof Number) {
            return ((Number) value).intValue();
        }
        if (value == null) {
            throw new IllegalArgumentException(what + " requires a value");
        }
        return Integer.parseInt(String.valueOf(value).trim());
    }

    /** As {@link #asInt}, for booleans sent either as JSON true/false or "true"/"false". */
    private static boolean asBool(Object value, String what) {
        if (value instanceof Boolean) {
            return (Boolean) value;
        }
        if (value == null) {
            throw new IllegalArgumentException(what + " requires a value");
        }
        return Boolean.parseBoolean(String.valueOf(value).trim());
    }

    /**
     * Run a UI update if there is a UI.
     * <p>
     * mohican runs headless on the shop-floor boxes ({@code -h}), where
     * {@code mohicanFrame} is null. Several call sites used to dereference it
     * unguarded — including inside {@code onMessage} (the HOME command) and
     * {@code onCameraConnect} — so a headless instance would NPE mid-message and
     * drop the command. Message handling must never depend on a window existing.
     * <p>
     * MohicanFrame's own setters already hop to the EDT, so this only guards
     * presence, not thread affinity.
     */
    private void withUi(java.util.function.Consumer<MohicanFrame> update) {
        final MohicanFrame frame = mohicanFrame;
        if (frame == null) {
            return;
        }
        try {
            update.accept(frame);
        } catch (Exception e) {
            // A broken UI update must never fail the command that triggered it.
            logger.warn("UI update failed", e);
        }
    }

    private void publishCameraEvent(String event) {
        if (cameraCommandService != null) {
            cameraCommandService.publishEvent(event, null);
        }
    }

    /** The Reconnect button: look for the machine again, off the Swing thread. */
    void reInitialize() {
        synchronized (motorLock) {
            motorRetryDelay = 0;
        }
        motorConnect.execute(this::connectMotors);
    }

    private void setPositionTimeOut(Integer ms) {

        logger.info("setPositionTimeOut " + ms);

        if (executor != null) {
            executor.shutdown();
        }

        if (ms != null && ms != 0) {
            executor = Executors.newScheduledThreadPool(1);

            executor.scheduleWithFixedDelay(this, 0, ms, TimeUnit.MILLISECONDS);
        }
    }

    @Override
    public Position getPosition() {
        BigDecimal x = BigDecimal.valueOf(0);
        BigDecimal y = BigDecimal.valueOf(0);

        if (erosController != null) {
            if (positionX != null && positionY != null) {
                String xi = positionX.replace(",", ".");
                String yi = positionY.replace(",", ".");

                x = new BigDecimal(xi);
                y = new BigDecimal(yi);
            }
        } else if (mohicanFrame != null) {
            x = mohicanFrame.getPostionLabelX();
            y = mohicanFrame.getPostionLabelY();
        }
        return Position.builder().x(x).y(y).xRun(runningX).yRun(runningY).build();
    }

    void sendPosition() {
        sendPosition("MOHICAN_POSITION");
    }

    void sendPosition(String type) {

        Position position = getPosition();

        ReduxAction reduxAction = new ReduxAction();
        reduxAction.setType(type);
        reduxAction.setValue(position);

        if (websocket != null) {
            websocket.convertAndSend(WebSocketConfiguration.MESSAGE_PREFIX + "/mohican/", reduxAction);
        }
    }

    public void sendMessage(String type, Object value) {

        ReduxAction reduxAction = new ReduxAction();
        reduxAction.setType(type);
        reduxAction.setValue(value);

        if (websocket != null) {
            websocket.convertAndSend(WebSocketConfiguration.MESSAGE_PREFIX + "/mohican/", reduxAction);
        }
    }

    @Override
    public void run() {
        sendPosition();
    }

    @Data
    @Builder
    public static class MotorStatus {
        String driver;
        String status;
        boolean ready;
    }

    /** What the pump loop is doing, for the web page's status line (display only). */
    @Data
    @Builder
    public static class VacuumStatus {
        Integer value;
        Boolean pumpOn;
        boolean ok;
        String status;

        static VacuumStatus of(VacuumPumpController.State s) {
            return VacuumStatus.builder().value(s.value).pumpOn(s.pumpOn).ok(s.ok).status(s.status).build();
        }
    }

    @Data
    @Builder
    public static class VersionMessage {
        String version;
        String javaVersion;

        Map<String, String> versions = new HashMap<>();
    }

    @Data
    @Builder
    public static class Position {
        BigDecimal x;
        BigDecimal y;
        Boolean xRun;
        Boolean yRun;

        IntPosition getInt() {
            BigDecimal toMMx = Configuration.getInstance().getposToMMx();
            BigDecimal toMMy = Configuration.getInstance().getposToMMy();

            BigDecimal x = getX().divide(toMMx, BigDecimal.ROUND_HALF_UP);
            BigDecimal y = getY().divide(toMMy, BigDecimal.ROUND_HALF_UP);
            int xi = x.intValue();
            int yi = y.intValue();
            Boolean runx = xRun;
            Boolean runy = yRun;

            return IntPosition.builder().x(xi).y(yi).xRunning(runx).yRunning(runy).build();
        }
    }

    @Data
    @Builder
    static class IntPosition {
        int x;
        int y;
        Boolean xRunning;
        Boolean yRunning;

    }

    @Data
    @Builder
    static class CanonImage {
        String name;
        String data;
    }
}