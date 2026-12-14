package nl.bytesoflife.duet;

import com.fazecast.jSerialComm.SerialPort;
import nl.bytesoflife.TeknicHubFinder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Finds the Duet among the serial ports, by the name its USB port carries
 * ("Duet"; {@code duet.match} in configuration.properties). Enumeration only:
 * nothing is opened here. The board shows two serial interfaces under the same
 * name, so every match is a candidate and the driver asks each for {@code M115}.
 */
public final class DuetFinder {

    private static final Logger logger = LoggerFactory.getLogger(DuetFinder.class);

    public static final String DEFAULT_MATCH = "(?i)\\bduet\\b";

    private DuetFinder() {
    }

    /**
     * @param match regular expression on the port's description; blank means {@link #DEFAULT_MATCH}
     * @param forced a port name ({@code duet.port}) that is a candidate whatever it is called, or null
     * @return the candidates, lowest port name first
     */
    public static List<SerialPort> find(String match, String forced) {
        Pattern pattern;
        try {
            pattern = Pattern.compile(match == null || match.trim().isEmpty() ? DEFAULT_MATCH : match.trim());
        } catch (Exception e) {
            logger.warn("duet.match '{}' is not a valid pattern, using the default", match);
            pattern = Pattern.compile(DEFAULT_MATCH);
        }
        final String wanted = forced == null || forced.trim().isEmpty() ? null : forced.trim();
        final List<SerialPort> found = new ArrayList<>();
        for (SerialPort port : TeknicHubFinder.ports()) {
            final String name = port.getPortDescription() + " / " + port.getDescriptivePortName();
            final boolean isForced = wanted != null
                    && (wanted.equalsIgnoreCase(port.getSystemPortName()) || wanted.equalsIgnoreCase(port.getSystemPortPath()));
            if (isForced || (wanted == null && pattern.matcher(name).find())) {
                found.add(port);
            }
        }
        found.sort(Comparator.comparing(SerialPort::getSystemPortName));
        return found;
    }

    /** Every spelling of these ports' names, lower case, for the probes that must leave them alone. */
    public static Set<String> names(List<SerialPort> ports) {
        final Set<String> names = new LinkedHashSet<>();
        for (SerialPort port : ports) {
            for (String n : new String[]{port.getSystemPortName(), port.getSystemPortPath()}) {
                if (n != null && !n.isEmpty()) {
                    names.add(n.toLowerCase());
                    // macOS lists each port twice (cu.* and tty.*)
                    names.add(n.toLowerCase().replace("cu.", "tty."));
                    names.add(n.toLowerCase().replace("tty.", "cu."));
                }
            }
        }
        return names;
    }
}
