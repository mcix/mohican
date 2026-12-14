package nl.bytesoflife.duet;

import com.fazecast.jSerialComm.SerialPort;

import java.io.IOException;

/** The Duet's USB serial port. The baud rate is irrelevant (USB CDC) but must be set to something. */
public class SerialDuetTransport implements DuetTransport {

    private final SerialPort port;

    public SerialDuetTransport(SerialPort port) throws IOException {
        this.port = port;
        port.setComPortParameters(115200, 8, SerialPort.ONE_STOP_BIT, SerialPort.NO_PARITY);
        port.setComPortTimeouts(SerialPort.TIMEOUT_NONBLOCKING, 0, 0);
        if (!port.openPort()) {
            throw new IOException("could not open " + port.getSystemPortName() + " (in use by another program?)");
        }
    }

    @Override
    public void write(byte[] data) throws IOException {
        if (port.writeBytes(data, data.length) != data.length) {
            throw new IOException("write to " + port.getSystemPortName() + " failed");
        }
    }

    @Override
    public int read(byte[] buffer) throws IOException {
        final int available = port.bytesAvailable();
        if (available < 0) {
            throw new IOException(port.getSystemPortName() + " is gone");
        }
        if (available == 0) {
            return 0;
        }
        final int n = port.readBytes(buffer, Math.min(available, buffer.length));
        if (n < 0) {
            throw new IOException("read from " + port.getSystemPortName() + " failed");
        }
        return n;
    }

    @Override
    public void close() {
        port.closePort();
    }
}
