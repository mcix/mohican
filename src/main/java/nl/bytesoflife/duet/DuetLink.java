package nl.bytesoflife.duet;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.locks.ReentrantLock;

/**
 * The G-code conversation with a Duet: one line out, text back that ends in a
 * line {@code ok}. One command at a time; the position poll uses
 * {@link #tryCommand} so it steps aside while a long command (homing) runs.
 */
public class DuetLink {

    private static final Logger logger = LoggerFactory.getLogger(DuetLink.class);

    /** How long the port must stay silent after an {@code ok} before the reply counts as complete. */
    public static final long SETTLE_MS = 20;

    /** The reply did not end in {@code ok} in time. */
    public static class TimeoutException extends IOException {
        public TimeoutException(String message) {
            super(message);
        }
    }

    private final DuetTransport transport;
    private final ReentrantLock lock = new ReentrantLock();

    public DuetLink(DuetTransport transport) {
        this.transport = transport;
    }

    /** Send {@code line} and return the reply without its closing {@code ok}. */
    public String command(String line, long timeoutMs) throws IOException {
        return command(line, timeoutMs, SETTLE_MS);
    }

    public String command(String line, long timeoutMs, long settleMs) throws IOException {
        lock.lock();
        try {
            return exchange(line, timeoutMs, settleMs);
        } finally {
            lock.unlock();
        }
    }

    /** As {@link #command}, or null without sending anything when another command is running. */
    public String tryCommand(String line, long timeoutMs) throws IOException {
        if (!lock.tryLock()) {
            return null;
        }
        try {
            return exchange(line, timeoutMs, SETTLE_MS);
        } finally {
            lock.unlock();
        }
    }

    public void close() {
        transport.close();
    }

    private String exchange(String line, long timeoutMs, long settleMs) throws IOException {
        final byte[] buffer = new byte[4096];
        // Anything the board said by itself since the last command (a late reply
        // after a timeout, a message) must not be taken for this command's answer.
        final StringBuilder stale = new StringBuilder();
        int n;
        while ((n = transport.read(buffer)) > 0) {
            stale.append(new String(buffer, 0, n, StandardCharsets.ISO_8859_1));
        }
        if (stale.length() > 0) {
            logger.debug("Duet said unasked: {}", stale.toString().trim());
        }

        logger.trace("> {}", line);
        transport.write((line + "\n").getBytes(StandardCharsets.ISO_8859_1));

        final StringBuilder reply = new StringBuilder();
        final long start = System.nanoTime();
        long okAt = -1;
        while (true) {
            n = transport.read(buffer);
            final long now = System.nanoTime();
            if (n > 0) {
                reply.append(new String(buffer, 0, n, StandardCharsets.ISO_8859_1).replace("\r", ""));
                okAt = endsWithOk(reply) ? now : -1;
                continue;
            }
            if (okAt >= 0 && now - okAt >= settleMs * 1_000_000L) {
                break;
            }
            if (now - start > timeoutMs * 1_000_000L) {
                throw new TimeoutException("no ok from the Duet within " + timeoutMs + " ms after '" + line + "'");
            }
            try {
                Thread.sleep(2);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted while waiting for the Duet");
            }
        }
        final String text = reply.substring(0, reply.length() - 3).trim();
        logger.trace("< {}", text);
        return text;
    }

    /** True when the last complete line is exactly {@code ok}. */
    static boolean endsWithOk(CharSequence text) {
        final int len = text.length();
        if (len < 3 || text.charAt(len - 1) != '\n' || text.charAt(len - 2) != 'k' || text.charAt(len - 3) != 'o') {
            return false;
        }
        return len == 3 || text.charAt(len - 4) == '\n';
    }

    /** The first line of a reply that reports an error, or null. */
    public static String errorIn(String reply) {
        if (reply == null) {
            return null;
        }
        for (String l : reply.split("\n")) {
            final String t = l.trim();
            if (t.startsWith("Error:")) {
                return t;
            }
        }
        return null;
    }

    /** The last line of a reply that is not empty, or "". */
    public static String lastLine(String reply) {
        if (reply == null) {
            return "";
        }
        final String[] lines = reply.split("\n");
        for (int i = lines.length - 1; i >= 0; i--) {
            if (!lines[i].trim().isEmpty()) {
                return lines[i].trim();
            }
        }
        return "";
    }
}
