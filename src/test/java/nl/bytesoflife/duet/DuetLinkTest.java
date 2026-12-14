package nl.bytesoflife.duet;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Deque;

import static org.junit.jupiter.api.Assertions.*;

class DuetLinkTest {

    /** Hands out prepared chunks, one per read, after a write. */
    static class Scripted implements DuetTransport {
        final Deque<String> chunks = new ArrayDeque<>();
        String pending;
        String written = "";

        public void write(byte[] data) {
            written += new String(data);
        }

        public int read(byte[] buffer) {
            String next = pending != null ? pending : written.isEmpty() ? null : chunks.poll();
            pending = null;
            if (next == null) {
                return 0;
            }
            final byte[] b = next.getBytes();
            System.arraycopy(b, 0, buffer, 0, b.length);
            return b.length;
        }

        public void close() {
        }
    }

    @Test
    void theReplyEndsAtTheOkLine() throws IOException {
        final Scripted t = new Scripted();
        t.chunks.add("FIRMWARE_NAME: x\r\nok\r\n");
        assertEquals("FIRMWARE_NAME: x", new DuetLink(t).command("M115", 1000));
        assertEquals("M115\n", t.written);
    }

    @Test
    void aReplyInPiecesIsReadWhole() throws IOException {
        final Scripted t = new Scripted();
        t.chunks.add("{\"result\":\"look");
        t.chunks.add(" ok\"}\nX homed, tou");
        t.chunks.add("ches used: 2\no");
        t.chunks.add("k\n");
        final String reply = new DuetLink(t).command("G28", 1000);
        assertEquals("X homed, touches used: 2", DuetLink.lastLine(reply));
        assertNull(DuetLink.errorIn(reply));
    }

    @Test
    void whatTheBoardSaidUnaskedIsNotTheAnswer() throws IOException {
        final Scripted t = new Scripted();
        t.pending = "late reply\nok\n";
        t.chunks.add("fresh\nok\n");
        assertEquals("fresh", new DuetLink(t).command("M400", 1000));
    }

    @Test
    void noOkIsATimeout() {
        final Scripted t = new Scripted();
        t.chunks.add("still busy\n");
        assertThrows(DuetLink.TimeoutException.class, () -> new DuetLink(t).command("M400", 100));
    }

    @Test
    void errorsAreFound() {
        assertEquals("Error: G1: insufficient axes homed", DuetLink.errorIn("x\nError: G1: insufficient axes homed"));
        assertTrue(DuetLink.endsWithOk("ok\n"));
        assertFalse(DuetLink.endsWithOk("look\n"));
        assertFalse(DuetLink.endsWithOk("ok"));
    }
}
