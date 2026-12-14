package nl.bytesoflife.duet;

import java.io.IOException;

/** The bytes to and from a Duet: its USB serial port, or the simulator. */
public interface DuetTransport {

    void write(byte[] data) throws IOException;

    /**
     * Whatever has arrived, without waiting.
     *
     * @return the number of bytes put in {@code buffer}, 0 when there is nothing yet
     * @throws IOException when the port is gone
     */
    int read(byte[] buffer) throws IOException;

    void close();
}
