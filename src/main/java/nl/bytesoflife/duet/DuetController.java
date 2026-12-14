package nl.bytesoflife.duet;

import nl.bytesoflife.Configuration;
import nl.bytesoflife.EncoderListener;
import nl.bytesoflife.ErosController;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.CRC32;

/**
 * The PCB scanner's XY gantry: a Duet 3 running RepRapFirmware, spoken to in
 * G-code over USB serial.
 * <p>
 * The web page is not told anything new. It sends the same messages as to the
 * serial microPlacer boards, and this driver adapts:
 * <ul>
 * <li>positions arrive in the counts Mohican makes of the page's millimetres
 *     ({@code encoder.to.mm.x/y}) and are turned back into millimetres here;</li>
 * <li>speed arrives on the serial boards' scale (the page's slider, 10-800,
 *     because the page knows no "duet" driver) and is mapped linearly onto the
 *     minimum..maximum speed kept on the Duet;</li>
 * <li>HOME runs the Duet's own homing files; the current and directions the old
 *     page sends with it are ignored, the homing end is a setting on the Duet;</li>
 * <li>ZERO and SET_POSITION shift an offset in this driver, never the Duet's
 *     coordinates, so its travel limits keep meaning the same place;</li>
 * <li>current, acceleration, min/max position, brake and the device messages
 *     (vacuum, lights, pump) have nothing to act on and are dropped.</li>
 * </ul>
 * Moves are refused while an axis is not homed. The driver never homes by
 * itself: nobody may be watching the machine.
 */
public class DuetController implements ErosController {

    private static final Logger logger = LoggerFactory.getLogger(DuetController.class);

    /** Version of the files in resources/duet/sys; raise it when they change. */
    public static final int FILES_VERSION = 1;
    /** Installed in this order: the settings first, config.g (which runs them at start-up) last. */
    static final String[] FILES = {"homex.g", "homey.g", "homeall.g", "config.g"};
    static final String SETTINGS_FILE = "0:/sys/mohican.g";

    /** The ends of the web page's speed slider for the serial boards. */
    static final int SLIDER_MIN = 10;
    static final int SLIDER_MAX = 800;
    /** The page's own start value, used until it sends one. */
    static final int SLIDER_DEFAULT = 300;

    private static final long SHORT_TIMEOUT_MS = 3000;
    private static final long MOVE_TIMEOUT_MS = 30000;
    /** Homing touches each stop several times at 10 mm/s and may retry up to 25 times. */
    private static final long HOME_TIMEOUT_MS = 300000;
    /** The homing reply comes in pieces (a large dump, then the result). */
    private static final long HOME_SETTLE_MS = 300;
    private static final int MAX_POLL_FAILURES = 5;
    private static final long POLL_MS = 100;
    private static final long POLL_TIMEOUT_MS = 1000;

    private final DuetLink link;
    private final String where;
    private final EncoderListener listenerX;
    private final EncoderListener listenerY;
    private final double toMMx;
    private final double toMMy;

    private volatile String firmware = "unknown";
    private volatile double minX, maxX, minY, maxY;
    /** The Duet's own speed limit (M203), mm/s, the lower of the two axes. */
    private volatile double firmwareMaxSpeed = DuetSettings.DEFAULT_MAX_SPEED;
    private volatile DuetSettings settings = new DuetSettings();
    private volatile int slider = SLIDER_DEFAULT;

    /** Machine position in mm, as last read. */
    private volatile double x, y;
    private volatile boolean homedX, homedY, moving;
    private volatile String state = "?";
    /** Set by ZERO / SET_POSITION: page position = machine position - offset. */
    private volatile double offsetX, offsetY;
    /** The homing end was changed: no moves until the operator has homed with it. */
    private volatile boolean rehomeNeeded;
    private volatile boolean homing;
    private volatile String lastProblem = "";

    private volatile boolean ready;
    private volatile int pollFailures;
    private volatile Runnable onLost;
    private volatile Consumer<String> onStatus;
    private volatile String lastStatus = "";

    private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(r -> {
        final Thread t = new Thread(r, "duet-position");
        t.setDaemon(true);
        return t;
    });
    private ScheduledFuture<?> poll;

    /**
     * @param where what to call the port in the status line ("COM5", "ttyACM0", "simulator")
     */
    public DuetController(DuetTransport transport, String where, EncoderListener listenerX, EncoderListener listenerY) {
        this.link = new DuetLink(transport);
        this.where = where;
        this.listenerX = listenerX;
        this.listenerY = listenerY;
        this.toMMx = Configuration.getInstance().getposToMMx().doubleValue();
        this.toMMy = Configuration.getInstance().getposToMMy().doubleValue();
    }

    /** Called (once) from the poll thread when the Duet stops answering. */
    public void setOnLost(Runnable onLost) {
        this.onLost = onLost;
    }

    /** Called with the status line whenever it changes (homed, homing, a refused move). */
    public void setOnStatus(Consumer<String> onStatus) {
        this.onStatus = onStatus;
    }

    /**
     * Ask the board who it is and read its limits, settings and position. Sends
     * nothing that moves.
     *
     * @throws IOException when this port is not a Duet or does not answer
     */
    public synchronized void connect() throws IOException {
        final String id = link.command("M115", SHORT_TIMEOUT_MS);
        if (!id.contains("RepRapFirmware")) {
            throw new IOException("not a Duet: answered '" + DuetLink.lastLine(id) + "' to M115");
        }
        firmware = DuetLink.lastLine(id).replace("FIRMWARE_NAME: ", "");
        checked("G90", SHORT_TIMEOUT_MS);
        final double[] limits = numbers(echo("move.axes[0].min", "move.axes[0].max", "move.axes[1].min", "move.axes[1].max",
                "move.axes[0].speed", "move.axes[1].speed"));
        minX = limits[0];
        maxX = limits[1];
        minY = limits[2];
        maxY = limits[3];
        // The object model gives speeds in mm/min.
        firmwareMaxSpeed = Math.min(limits[4], limits[5]) / 60.0;
        settings = readSettings();
        readState(link.command(POLL_COMMAND, SHORT_TIMEOUT_MS));
        logger.info("Duet on {}: {}", where, firmware);
        logger.info("Duet travel X {}..{} Y {}..{} mm, firmware speed limit {} mm/s, settings: {}", minX, maxX, minY, maxY,
                firmwareMaxSpeed, settings);
        ready = true;
        pollFailures = 0;
        fireStatus();
        poll = executor.scheduleWithFixedDelay(this::pollPosition, 0, POLL_MS, TimeUnit.MILLISECONDS);
    }

    @Override
    public void reInitialize() {
        // Mohican opens a new driver on Reconnect; there is nothing to redo here.
    }

    @Override
    public synchronized void closePorts() {
        ready = false;
        if (poll != null) {
            poll.cancel(false);
            poll = null;
        }
        executor.shutdownNow();
        link.close();
    }

    public boolean isReady() {
        return ready;
    }

    // ------------------------------------------------------------------ status

    /** "Duet ttyACM0 ● ready", or what stands in the way of a move. */
    public String getStatus() {
        final String base = "Duet " + where + " ● ";
        if (homing) {
            return base + "homing…";
        }
        if (!homedX || !homedY) {
            return base + "not homed: press Home";
        }
        if (rehomeNeeded) {
            return base + "homing end changed: press Home";
        }
        return base + "ready";
    }

    private void fireStatus() {
        final String status = getStatus();
        if (status.equals(lastStatus)) {
            return;
        }
        lastStatus = status;
        final Consumer<String> listener = onStatus;
        if (listener != null) {
            listener.accept(status);
        }
    }

    // ------------------------------------------------------------------ polling

    private static final String POLL_COMMAND =
            "echo move.axes[0].machinePosition, move.axes[1].machinePosition, state.status, move.axes[0].homed, move.axes[1].homed";

    private void pollPosition() {
        if (!ready) {
            return;
        }
        try {
            final String reply = link.tryCommand(POLL_COMMAND, POLL_TIMEOUT_MS);
            if (reply == null) {
                return; // a long command (homing) has the port
            }
            readState(reply);
            pollFailures = 0;
            fireStatus();
        } catch (Throwable t) {
            pollFailures++;
            if (pollFailures == 1) {
                logger.warn("Duet position poll failed: {}", t.toString());
            }
            if (pollFailures >= MAX_POLL_FAILURES && ready) {
                logger.error("The Duet stopped answering ({} polls failed), giving it up", pollFailures);
                ready = false;
                if (poll != null) {
                    poll.cancel(false);
                }
                link.close();
                final Runnable lost = onLost;
                if (lost != null) {
                    lost.run();
                }
            }
        }
    }

    private void readState(String reply) throws IOException {
        final String[] v = values(reply, 5);
        x = Double.parseDouble(v[0]);
        y = Double.parseDouble(v[1]);
        state = v[2];
        homedX = Boolean.parseBoolean(v[3]);
        homedY = Boolean.parseBoolean(v[4]);
        moving = !"idle".equals(state);
        listenerX.newPos((int) Math.round((x - offsetX) / toMMx), moving);
        listenerY.newPos((int) Math.round((y - offsetY) / toMMy), moving);
    }

    // ------------------------------------------------------------------ motion

    @Override
    public void goTo(Integer posX, Integer posY) {
        moveTo("goTo", posX * toMMx + offsetX, posY * toMMy + offsetY);
    }

    /** The serial boards make no difference between GOTO and GOTO_PCB; neither does this. */
    @Override
    public void goToPcb(Integer posX, Integer posY) {
        moveTo("goToPcb", posX * toMMx + offsetX, posY * toMMy + offsetY);
    }

    @Override
    public void moveX(int i) {
        moveTo("moveX", x + i * toMMx, y);
    }

    @Override
    public void moveY(int i) {
        moveTo("moveY", x, y + i * toMMy);
    }

    /** @param tx,ty target in machine millimetres */
    private void moveTo(String what, double tx, double ty) {
        if (homing || !homedX || !homedY || rehomeNeeded) {
            lastProblem = what + " refused: " + (homing ? "homing" : rehomeNeeded && homedX && homedY ? "homing end changed, home first" : "not homed");
            logger.warn("Duet {}", lastProblem);
            fireStatus();
            return;
        }
        final double cx = Math.max(minX, Math.min(maxX, tx));
        final double cy = Math.max(minY, Math.min(maxY, ty));
        if (cx != tx || cy != ty) {
            logger.warn("Duet {} to ({}, {}) mm is outside the travel, going to ({}, {})", what, fmt(tx), fmt(ty), fmt(cx), fmt(cy));
        }
        final double speed = getSpeed();
        final String command = String.format(Locale.ROOT, "G1 X%.3f Y%.3f F%.0f", cx, cy, speed * 60.0);
        logger.info("Duet {}: {} ({} mm/s, slider {})", what, command, fmt(speed), slider);
        try {
            final String reply = link.command(command, MOVE_TIMEOUT_MS);
            final String error = DuetLink.errorIn(reply);
            if (error != null) {
                lastProblem = what + ": " + error;
                logger.warn("Duet refused the move: {}", error);
            } else {
                moving = true;
            }
        } catch (IOException e) {
            lastProblem = what + ": " + e.getMessage();
            throw new IllegalStateException("Duet move failed: " + e.getMessage(), e);
        }
    }

    /**
     * HOME from the page. The current and the directions the old page sends are
     * not used: the current stays what the Duet's configuration says and the
     * end to home at is the setting on the Duet.
     */
    @Override
    public void home(Integer current, Integer directionX, Integer directionY) {
        homeNow();
    }

    /**
     * Home both axes, as HOME from the page does.
     *
     * @return null when both axes are homed, otherwise what the Duet said went wrong
     * @throws IllegalStateException when the Duet did not answer
     */
    public String homeNow() {
        synchronized (homeLock) {
            return runHoming();
        }
    }

    private final Object homeLock = new Object();

    /**
     * X and Y by name. A plain G28 also homes every other axis the firmware has,
     * and it always has a Z: the gantry has none, so that ended in
     * "Homing file homez.g not found" after X and Y had homed.
     */
    static final String HOME_COMMAND = "G28 X Y";

    private String runHoming() {
        homing = true;
        fireStatus();
        final long t0 = System.nanoTime();
        boolean ok = false;
        String problem = null;
        try {
            logger.info("Duet homing (X at the {} end, Y at the {} end)", settings.homeHighX ? "high" : "low", settings.homeHighY ? "high" : "low");
            final String reply = link.command(HOME_COMMAND, HOME_TIMEOUT_MS, HOME_SETTLE_MS);
            final String error = DuetLink.errorIn(reply);
            final long ms = (System.nanoTime() - t0) / 1_000_000;
            if (error != null) {
                lastProblem = "homing: " + error;
                problem = error;
                logger.warn("Duet homing failed after {} ms: {}", ms, error);
            } else {
                ok = true;
                logger.info("Duet homed in {} ms: {}", ms, DuetLink.lastLine(reply));
            }
            readState(link.command(POLL_COMMAND, SHORT_TIMEOUT_MS));
        } catch (IOException e) {
            lastProblem = "homing: " + e.getMessage();
            throw new IllegalStateException("Duet homing failed: " + e.getMessage(), e);
        } finally {
            homing = false;
            if (ok && homedX && homedY) {
                offsetX = 0;
                offsetY = 0;
                rehomeNeeded = false;
                listenerX.homingFinished();
                listenerY.homingFinished();
            }
            fireStatus();
        }
        if (problem == null && !(homedX && homedY)) {
            problem = "the Duet reports the axes as not homed";
        }
        return problem;
    }

    @Override
    public void setZero() {
        offsetX = x;
        offsetY = y;
        logger.info("Duet: page zero is now machine ({}, {}) mm", fmt(x), fmt(y));
    }

    @Override
    public void setPosition(Integer posX, Integer posY) {
        offsetX = x - posX * toMMx;
        offsetY = y - posY * toMMy;
        logger.info("Duet: page position set, offset now ({}, {}) mm", fmt(offsetX), fmt(offsetY));
    }

    // ------------------------------------------------------------------ speed

    /**
     * SET_SPEED. The value is on the page's serial scale (10-800); its ends are
     * the minimum and maximum speed of the settings.
     */
    @Override
    public void setSpeedInPercentage(Integer value) {
        if (value == null) {
            logger.warn("Duet: no speed value");
            return;
        }
        slider = Math.max(SLIDER_MIN, Math.min(SLIDER_MAX, value));
        logger.info("Duet: speed {} of {}..{} is {} mm/s", value, SLIDER_MIN, SLIDER_MAX, fmt(getSpeed()));
    }

    /** The speed of the next move, mm/s. */
    public double getSpeed() {
        final DuetSettings s = settings;
        final double high = Math.min(s.maxSpeed, firmwareMaxSpeed);
        final double low = Math.min(s.minSpeed, high);
        final double fraction = (slider - SLIDER_MIN) / (double) (SLIDER_MAX - SLIDER_MIN);
        return low + fraction * (high - low);
    }

    // ------------------------------------------------------------------ nothing to act on

    @Override
    public void setAccelerationInPercentage(Integer value) {
        logger.debug("Duet: SET_ACCELERATION {} ignored, the Duet's configuration sets the acceleration", value);
    }

    @Override
    public void setCurrent(int current) {
        logger.debug("Duet: SET_CURRENT {} ignored, the Duet's configuration sets the motor current", current);
    }

    @Override
    public void setMinMaxPosition(int minX, int maxX, int minY, int maxY) {
        logger.debug("Duet: SET_MIN_MAX_POSITION ignored, the Duet's travel limits apply");
    }

    /** Releasing the motors would un-home the axes; they drop to idle current by themselves. */
    @Override
    public void disableBrake() {
        logger.debug("Duet: BRAKE false ignored");
    }

    @Override
    public void enableBrake() {
        logger.debug("Duet: BRAKE true ignored");
    }

    @Override
    public void setUpdateSpeed(int updateSpeed) {
    }

    @Override
    public void message(String device, String value) {
        logger.debug("Duet: MESSAGE to {} '{}' ignored, this gantry has no such device", device, value);
    }

    // ------------------------------------------------------------------ settings

    public DuetSettings getSettings() {
        return settings.copy();
    }

    public double getFirmwareMaxSpeed() {
        return firmwareMaxSpeed;
    }

    public String getFirmware() {
        return firmware;
    }

    public String getWhere() {
        return where;
    }

    /** "X 0..301 mm, Y 0..201 mm" */
    public String getTravel() {
        return "X " + fmt(minX) + ".." + fmt(maxX) + " mm, Y " + fmt(minY) + ".." + fmt(maxY) + " mm";
    }

    private static final String G_HIGH_X = "mohicanHomeHighX";
    private static final String G_HIGH_Y = "mohicanHomeHighY";
    private static final String G_MIN = "mohicanMinSpeed";
    private static final String G_MAX = "mohicanMaxSpeed";
    private static final String G_FILES = "mohicanFiles";
    private static final String[] GLOBALS = {G_HIGH_X, G_HIGH_Y, G_MIN, G_MAX, G_FILES};

    private boolean[] globalsPresent() throws IOException {
        final String[] names = new String[GLOBALS.length];
        for (int i = 0; i < GLOBALS.length; i++) {
            names[i] = "exists(global." + GLOBALS[i] + ")";
        }
        final String[] v = echo(names);
        final boolean[] present = new boolean[v.length];
        for (int i = 0; i < v.length; i++) {
            present[i] = Boolean.parseBoolean(v[i]);
        }
        return present;
    }

    /** What the Duet holds; defaults for whatever it does not. */
    private DuetSettings readSettings() throws IOException {
        final DuetSettings s = new DuetSettings();
        final boolean[] present = globalsPresent();
        final List<String> wanted = new ArrayList<>();
        for (int i = 0; i < GLOBALS.length; i++) {
            if (present[i]) {
                wanted.add("global." + GLOBALS[i]);
            }
        }
        if (wanted.isEmpty()) {
            return s;
        }
        final String[] v = echo(wanted.toArray(new String[0]));
        int n = 0;
        if (present[0]) {
            s.homeHighX = Boolean.parseBoolean(v[n++]);
        }
        if (present[1]) {
            s.homeHighY = Boolean.parseBoolean(v[n++]);
        }
        if (present[2]) {
            s.minSpeed = Double.parseDouble(v[n++]);
        }
        if (present[3]) {
            s.maxSpeed = Double.parseDouble(v[n++]);
        }
        if (present[4]) {
            s.filesVersion = (int) Double.parseDouble(v[n]);
        }
        s.stored = present[0] && present[1] && present[2] && present[3];
        return s;
    }

    /** The lines of 0:/sys/mohican.g for these settings. */
    static List<String> settingsFile(DuetSettings s) {
        return Arrays.asList(
                "; mohican.g - settings owned by Mohican, written by its Duet settings panel. Run from config.g.",
                "; Do not edit by hand: Mohican rewrites this file.",
                "global " + G_FILES + " = " + s.filesVersion,
                "global " + G_HIGH_X + " = " + s.homeHighX,
                "global " + G_HIGH_Y + " = " + s.homeHighY,
                "global " + G_MIN + " = " + num(s.minSpeed),
                "global " + G_MAX + " = " + num(s.maxSpeed));
    }

    /**
     * Store the settings on the Duet (its SD card and the running globals).
     * Changing a homing end needs the homing files of this version on the card
     * and blocks moves until the operator has homed again.
     *
     * @throws IOException on a refused value or a failed write; nothing is changed then, or the message says what was
     */
    public synchronized void applySettings(DuetSettings wanted) throws IOException {
        final String problem = wanted.problem();
        if (problem != null) {
            throw new IOException(problem);
        }
        final DuetSettings current = settings;
        final boolean directionChanged = wanted.homeHighX != current.homeHighX || wanted.homeHighY != current.homeHighY;
        if (directionChanged && current.filesVersion < FILES_VERSION) {
            throw new IOException("the homing files on the Duet do not know the homing end setting: install the machine files first");
        }
        if (directionChanged && (moving || homing)) {
            throw new IOException("the machine is moving");
        }
        final DuetSettings s = wanted.copy();
        s.filesVersion = current.filesVersion;
        s.stored = true;
        store(s);
        if (directionChanged) {
            rehomeNeeded = true;
        }
        logger.info("Duet settings stored: {}", s);
        fireStatus();
    }

    /**
     * Write the homing files and config.g of this Mohican to the Duet's SD card,
     * together with the settings file config.g runs. Overwrites what is there.
     * The homing files apply from the next homing, config.g from the next restart
     * of the Duet (it only gained the line that loads the settings).
     */
    public synchronized void installFiles() throws IOException {
        if (moving || homing) {
            throw new IOException("the machine is moving");
        }
        final DuetSettings s = settings.copy();
        s.filesVersion = FILES_VERSION;
        s.stored = true;
        store(s);
        for (String name : FILES) {
            writeFile("0:/sys/" + name, resourceLines("/duet/sys/" + name));
        }
        logger.info("Duet machine files v{} installed", FILES_VERSION);
    }

    private void store(DuetSettings s) throws IOException {
        writeFile(SETTINGS_FILE, settingsFile(s));
        final boolean[] present = globalsPresent();
        final String[] values = {String.valueOf(s.homeHighX), String.valueOf(s.homeHighY), num(s.minSpeed), num(s.maxSpeed),
                String.valueOf(s.filesVersion)};
        for (int i = 0; i < GLOBALS.length; i++) {
            checked(present[i] ? "set global." + GLOBALS[i] + " = " + values[i] : "global " + GLOBALS[i] + " = " + values[i],
                    SHORT_TIMEOUT_MS);
        }
        settings = s;
    }

    /**
     * A file is written line by line: {@code echo >"file" "first"}, {@code echo >>"file" "next"},
     * then checked against the checksum the Duet computes of what is on the card.
     */
    private void writeFile(String path, List<String> lines) throws IOException {
        logger.info("Duet: writing {} ({} lines)", path, lines.size());
        boolean first = true;
        for (String line : lines) {
            checked("echo " + (first ? ">" : ">>") + "\"" + path + "\" \"" + quoted(line) + "\"", SHORT_TIMEOUT_MS);
            first = false;
        }
        verifyFile(path, lines);
    }

    /**
     * The inside of a quoted string for the Duet. A double quote is doubled, and
     * so is a single quote: on its own it is an escape that lower-cases the next
     * letter and disappears ("Mohican's" arrived as "Mohicans").
     */
    static String quoted(String text) {
        return text.replace("\"", "\"\"").replace("'", "''");
    }

    private static final Pattern CRC = Pattern.compile("(?<![0-9a-fA-F])[0-9a-fA-F]{8}(?![0-9a-fA-F])");

    /**
     * {@code M38 "file"} answers the CRC32 of the file on the card (RepRapFirmware
     * 3.7). A different checksum fails the write; a reply without one (older
     * firmware) only leaves the file unchecked.
     */
    private void verifyFile(String path, List<String> lines) throws IOException {
        final String reply;
        try {
            reply = link.command("M38 \"" + path + "\"", SHORT_TIMEOUT_MS);
        } catch (DuetLink.TimeoutException e) {
            logger.warn("Duet: {} written but not checked: no answer to M38", path);
            return;
        }
        final String error = DuetLink.errorIn(reply);
        final Matcher m = CRC.matcher(error != null ? "" : reply);
        if (!m.find()) {
            logger.warn("Duet: {} written but not checked: M38 answered '{}'", path, reply.trim());
            return;
        }
        final long onCard = Long.parseLong(m.group(), 16);
        // The Duet ends each echoed line itself; accept either line ending.
        if (onCard != crc(lines, "\n") && onCard != crc(lines, "\r\n")) {
            throw new IOException(path + " on the Duet differs from what was written (checksum " + m.group()
                    + ", expected " + String.format("%08x", crc(lines, "\n")) + ")");
        }
        logger.info("Duet: {} verified (crc {})", path, m.group().toLowerCase());
    }

    static long crc(List<String> lines, String ending) {
        final CRC32 crc = new CRC32();
        for (String line : lines) {
            crc.update((line + ending).getBytes(StandardCharsets.UTF_8));
        }
        return crc.getValue();
    }

    static List<String> resourceLines(String resource) throws IOException {
        try (InputStream in = DuetController.class.getResourceAsStream(resource)) {
            if (in == null) {
                throw new IOException(resource + " is not in this Mohican");
            }
            final BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
            final List<String> lines = new ArrayList<>();
            String line;
            while ((line = reader.readLine()) != null) {
                lines.add(line);
            }
            return lines;
        }
    }

    // ------------------------------------------------------------------ helpers

    /** Send a command whose reply must not report an error. */
    private String checked(String command, long timeoutMs) throws IOException {
        final String reply = link.command(command, timeoutMs);
        final String error = DuetLink.errorIn(reply);
        if (error != null) {
            throw new IOException("'" + command + "': " + error);
        }
        return reply;
    }

    /** Read object-model values in one round trip: {@code echo a, b, c} answers "1.0 2.0 idle". */
    private String[] echo(String... expressions) throws IOException {
        final String command = "echo " + String.join(", ", expressions);
        return values(checked(command, SHORT_TIMEOUT_MS), expressions.length);
    }

    private static String[] values(String reply, int count) throws IOException {
        final String error = DuetLink.errorIn(reply);
        if (error != null) {
            throw new IOException(error);
        }
        final String line = DuetLink.lastLine(reply);
        final String[] v = line.isEmpty() ? new String[0] : line.split("\\s+");
        if (v.length != count) {
            throw new IOException("expected " + count + " values from the Duet, got '" + line + "'");
        }
        return v;
    }

    private static double[] numbers(String[] values) throws IOException {
        final double[] d = new double[values.length];
        try {
            for (int i = 0; i < values.length; i++) {
                d[i] = Double.parseDouble(values[i]);
            }
        } catch (NumberFormatException e) {
            throw new IOException("not a number from the Duet: " + Arrays.toString(values));
        }
        return d;
    }

    private static String num(double v) {
        return BigDecimal.valueOf(v).stripTrailingZeros().toPlainString();
    }

    private static String fmt(double v) {
        return BigDecimal.valueOf(Math.round(v * 1000.0) / 1000.0).stripTrailingZeros().toPlainString();
    }

    @Override
    public Map<String, String> getVersion() {
        final Map<String, String> version = new LinkedHashMap<>();
        version.put("driver", "duet");
        version.put("port", where);
        version.put("firmware", firmware);
        version.put("limits", getTravel() + ", firmware speed limit " + fmt(firmwareMaxSpeed) + " mm/s");
        version.put("settings", settings.toString());
        version.put("speed", fmt(getSpeed()) + " mm/s (slider " + slider + ")");
        version.put("status", state + ", X " + (homedX ? "homed" : "not homed") + ", Y " + (homedY ? "homed" : "not homed"));
        if (!lastProblem.isEmpty()) {
            version.put("lastProblem", lastProblem);
        }
        return version;
    }
}
