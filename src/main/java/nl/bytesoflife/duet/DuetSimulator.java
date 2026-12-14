package nl.bytesoflife.duet;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.LongSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A Duet that is not there: answers the G-code this driver sends the way the
 * PCB scanner's board does, so the driver, the settings panel and the web page
 * can be tried without the machine ({@code duet.simulate=true}) and tested.
 * <p>
 * It keeps what matters to the driver: homed state, position (moves take the
 * time their feed rate says), globals, files written with {@code echo >}, and
 * it refuses moves on unhomed axes. It does not run the homing files; G28 puts
 * the axis where the real files would, by the homing-end global.
 */
public class DuetSimulator implements DuetTransport {

    public static final String FIRMWARE =
            "FIRMWARE_NAME: RepRapFirmware for Duet 3 MB6HC FIRMWARE_VERSION: 3.7.1 ELECTRONICS: Duet 3 MB6HC v1.02 (simulated)";

    private final LongSupplier nanos;
    private final StringBuilder input = new StringBuilder();
    private final ByteArrayOutputStream output = new ByteArrayOutputStream();
    private boolean closed;

    /** Every line received, for tests. */
    public final List<String> received = new ArrayList<>();
    public final Map<String, List<String>> files = new LinkedHashMap<>();
    public final Map<String, String> globals = new LinkedHashMap<>();
    public final boolean[] homed = {false, false};
    public final double[] min = {0, 0};
    public final double[] max = {301, 201};
    /** M203, mm/s. */
    public double speedLimit = 60;
    /** Make the next G28 fail the way the homing files abort. */
    public boolean failHoming;
    /** Stop answering, as a pulled cable does. */
    public boolean silent;

    private final double[] from = {0, 0};
    private final double[] target = {0, 0};
    private long moveStart;
    private long moveNanos;
    private double feed = 600; // mm/min, sticky like the firmware's
    /** Feed rate of the last accepted travel move, mm/min. */
    public double lastFeed;

    public DuetSimulator() {
        this(System::nanoTime);
    }

    public DuetSimulator(LongSupplier nanos) {
        this.nanos = nanos;
    }

    // ------------------------------------------------------------------ transport

    @Override
    public synchronized void write(byte[] data) throws IOException {
        if (closed) {
            throw new IOException("simulated port is closed");
        }
        input.append(new String(data, StandardCharsets.ISO_8859_1));
        int nl;
        while ((nl = input.indexOf("\n")) >= 0) {
            final String line = input.substring(0, nl).trim();
            input.delete(0, nl + 1);
            if (line.isEmpty()) {
                continue;
            }
            received.add(line);
            if (silent) {
                continue;
            }
            final String reply = handle(line);
            final String text = (reply.isEmpty() ? "" : reply + "\n") + "ok\n";
            final byte[] bytes = text.getBytes(StandardCharsets.ISO_8859_1);
            output.write(bytes, 0, bytes.length);
        }
    }

    @Override
    public synchronized int read(byte[] buffer) throws IOException {
        if (closed) {
            throw new IOException("simulated port is closed");
        }
        final byte[] all = output.toByteArray();
        final int n = Math.min(all.length, buffer.length);
        System.arraycopy(all, 0, buffer, 0, n);
        output.reset();
        output.write(all, n, all.length - n);
        return n;
    }

    @Override
    public synchronized void close() {
        closed = true;
    }

    /** Plug the cable back in: the machine's state is kept. */
    public synchronized void reopen() {
        closed = false;
        output.reset();
        input.setLength(0);
    }

    // ------------------------------------------------------------------ state

    public synchronized double position(int axis) {
        if (moveNanos <= 0) {
            return target[axis];
        }
        final double f = Math.min(1.0, (nanos.getAsLong() - moveStart) / (double) moveNanos);
        return from[axis] + f * (target[axis] - from[axis]);
    }

    public synchronized boolean busy() {
        return moveNanos > 0 && nanos.getAsLong() - moveStart < moveNanos;
    }

    /** Power cycle or M999: unhomed, globals gone, then config.g loads mohican.g if it says so. */
    public synchronized void restart() {
        homed[0] = homed[1] = false;
        globals.clear();
        from[0] = target[0] = 0;
        from[1] = target[1] = 0;
        moveNanos = 0;
        final List<String> config = files.get("0:/sys/config.g");
        final List<String> settings = files.get("0:/sys/mohican.g");
        if (config != null && settings != null && config.contains("M98 P\"mohican.g\"")) {
            for (String line : settings) {
                if (!line.trim().isEmpty() && !line.trim().startsWith(";")) {
                    handle(line.trim());
                }
            }
        }
    }

    // ------------------------------------------------------------------ G-code

    private static final Pattern WRITE = Pattern.compile("^echo (>>?)\"([^\"]+)\" \"(.*)\"$");
    private static final Pattern DECLARE = Pattern.compile("^global (\\w+) = (.+)$");
    private static final Pattern ASSIGN = Pattern.compile("^set global\\.(\\w+) = (.+)$");
    private static final Pattern PARAM = Pattern.compile("([A-Z])(-?[0-9.]+)");

    /** Make M38 answer a checksum that fits no file, as a card that kept something else would. */
    public volatile boolean corruptChecksum;

    /**
     * A quoted string the way the firmware reads it: a doubled quote is one
     * quote, and a single quote on its own lower-cases the next character and
     * disappears.
     */
    static String unquote(String quoted) {
        final StringBuilder out = new StringBuilder();
        for (int i = 0; i < quoted.length(); i++) {
            final char c = quoted.charAt(i);
            final boolean more = i + 1 < quoted.length();
            if (c == '"' && more && quoted.charAt(i + 1) == '"') {
                out.append('"');
                i++;
            } else if (c == '\'' && more && quoted.charAt(i + 1) == '\'') {
                out.append('\'');
                i++;
            } else if (c == '\'' && more) {
                out.append(Character.toLowerCase(quoted.charAt(++i)));
            } else if (c != '\'') {
                out.append(c);
            }
        }
        return out.toString();
    }

    private String handle(String line) {
        Matcher m = WRITE.matcher(line);
        if (m.matches()) {
            final String text = unquote(m.group(3));
            if (">".equals(m.group(1))) {
                files.put(m.group(2), new ArrayList<String>());
            }
            List<String> file = files.get(m.group(2));
            if (file == null) {
                file = new ArrayList<>();
                files.put(m.group(2), file);
            }
            file.add(text);
            return "";
        }
        if (line.startsWith("echo ")) {
            final StringBuilder out = new StringBuilder();
            for (String expression : line.substring(5).split(",")) {
                final String v = evaluate(expression.trim());
                if (v == null) {
                    return "Error: in GCode file line 1: unknown value '" + expression.trim() + "'";
                }
                out.append(out.length() > 0 ? " " : "").append(v);
            }
            return out.toString();
        }
        m = DECLARE.matcher(line);
        if (m.matches()) {
            if (globals.containsKey(m.group(1))) {
                return "Error: variable '" + m.group(1) + "' already exists";
            }
            globals.put(m.group(1), m.group(2).trim());
            return "";
        }
        m = ASSIGN.matcher(line);
        if (m.matches()) {
            if (!globals.containsKey(m.group(1))) {
                return "Error: unknown variable '" + m.group(1) + "'";
            }
            globals.put(m.group(1), m.group(2).trim());
            return "";
        }
        final String code = line.split("\\s+")[0];
        switch (code) {
            case "M115":
                return FIRMWARE;
            case "M38": {
                final Matcher file = Pattern.compile("\"([^\"]+)\"").matcher(line);
                final List<String> lines = file.find() ? files.get(file.group(1)) : null;
                if (lines == null) {
                    return "Error: M38: Cannot open file";
                }
                return corruptChecksum ? "00000000" : String.format("%08x", DuetController.crc(lines, "\n"));
            }
            case "G28":
                return home(line);
            case "G0":
            case "G1":
                return move(line);
            case "M999":
                restart();
                return "";
            case "G90":
            case "G91":
            case "G4":
            case "M400":
                return "";
            default:
                return "Error: " + code + ": command is not supported";
        }
    }

    private String evaluate(String e) {
        if (e.startsWith("exists(global.") && e.endsWith(")")) {
            return String.valueOf(globals.containsKey(e.substring(14, e.length() - 1)));
        }
        if (e.startsWith("global.")) {
            return globals.get(e.substring(7));
        }
        if ("state.status".equals(e)) {
            return busy() ? "busy" : "idle";
        }
        final Matcher m = Pattern.compile("^move\\.axes\\[([01])\\]\\.(\\w+)$").matcher(e);
        if (m.matches()) {
            final int axis = Integer.parseInt(m.group(1));
            switch (m.group(2)) {
                case "machinePosition":
                    return String.format(Locale.ROOT, "%.3f", position(axis));
                case "homed":
                    return String.valueOf(homed[axis]);
                case "min":
                    return String.format(Locale.ROOT, "%.1f", min[axis]);
                case "max":
                    return String.format(Locale.ROOT, "%.1f", max[axis]);
                case "speed":
                    return String.format(Locale.ROOT, "%.1f", speedLimit * 60);
                default:
                    return null;
            }
        }
        return null;
    }

    private String home(String line) {
        final boolean all = !line.matches(".*[XYZ].*");
        final StringBuilder out = new StringBuilder("{\"key\":\"\",\"flags\":\"\",\"result\":{\"boards\":[{\"name\":\"simulated\"}]}}");
        final String[] letters = {"X", "Y"};
        for (int axis = 0; axis < 2; axis++) {
            if (!all && !line.contains(letters[axis])) {
                continue;
            }
            if (failHoming) {
                failHoming = false;
                homed[axis] = false;
                return out + "\nError: " + letters[axis] + " homing failed: stop not confirmed";
            }
            final boolean high = "true".equals(globals.get("mohicanHomeHigh" + letters[axis]));
            final double other = position(1 - axis);
            from[1 - axis] = target[1 - axis] = other;
            from[axis] = target[axis] = high ? max[axis] : min[axis];
            moveNanos = 0;
            homed[axis] = true;
            out.append('\n').append(letters[axis]).append(" homed, touches used: 2");
        }
        // The firmware has a Z axis the gantry lacks: homing "everything" goes on to Z.
        if ((all || line.substring(3).contains("Z")) && !files.containsKey("0:/sys/homez.g")) {
            return out + "\nError: Homing file homez.g not found";
        }
        return out.toString();
    }

    private String move(String line) {
        final double[] to = {position(0), position(1)};
        final double[] start = {to[0], to[1]};
        final boolean[] named = {false, false};
        final Matcher m = PARAM.matcher(line.substring(2));
        while (m.find()) {
            final double v = Double.parseDouble(m.group(2));
            switch (m.group(1).charAt(0)) {
                case 'X':
                    to[0] = v;
                    named[0] = true;
                    break;
                case 'Y':
                    to[1] = v;
                    named[1] = true;
                    break;
                case 'F':
                    feed = v;
                    break;
                default:
                    break;
            }
        }
        for (int axis = 0; axis < 2; axis++) {
            if (named[axis] && !homed[axis]) {
                return "Error: G1: insufficient axes homed";
            }
            to[axis] = Math.max(min[axis], Math.min(max[axis], to[axis]));
        }
        lastFeed = feed;
        final double distance = Math.hypot(to[0] - start[0], to[1] - start[1]);
        final double speed = Math.min(feed / 60.0, speedLimit);
        from[0] = start[0];
        from[1] = start[1];
        target[0] = to[0];
        target[1] = to[1];
        moveStart = nanos.getAsLong();
        moveNanos = (long) (distance / speed * 1e9);
        return "";
    }
}
