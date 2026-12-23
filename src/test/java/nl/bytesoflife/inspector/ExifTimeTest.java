package nl.bytesoflife.inspector;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

class ExifTimeTest {

    /** A JPEG head with one APP1 Exif block: IFD0 -> Exif IFD -> DateTimeOriginal (+ SubSecTimeOriginal). */
    private static byte[] jpeg(final ByteOrder order, final String time, final String subSec) {
        final ByteBuffer tiff = ByteBuffer.allocate(128).order(order);
        tiff.put(order == ByteOrder.LITTLE_ENDIAN ? new byte[]{'I', 'I'} : new byte[]{'M', 'M'});
        tiff.putShort((short) 42).putInt(8);
        // IFD0 at 8: one entry, the pointer to the Exif IFD at 26.
        tiff.putShort((short) 1);
        tiff.putShort((short) 0x8769).putShort((short) 4).putInt(1).putInt(26);
        tiff.putInt(0);
        // Exif IFD at 26.
        tiff.position(26);
        tiff.putShort((short) (subSec == null ? 1 : 2));
        tiff.putShort((short) 0x9003).putShort((short) 2).putInt(20).putInt(64);
        if (subSec != null) {
            final byte[] sub = (subSec + "\0").getBytes(StandardCharsets.US_ASCII);
            tiff.putShort((short) 0x9291).putShort((short) 2).putInt(sub.length);
            tiff.put(sub).put(new byte[4 - sub.length]);
        }
        tiff.position(64);
        tiff.put((time + "\0").getBytes(StandardCharsets.US_ASCII));

        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(0xFF);
        out.write(0xD8);
        // An APP0 block first, as cameras and encoders often write.
        out.write(new byte[]{(byte) 0xFF, (byte) 0xE0, 0, 4, 0, 0}, 0, 6);
        final int length = 2 + 6 + tiff.capacity();
        out.write(0xFF);
        out.write(0xE1);
        out.write(length >> 8);
        out.write(length & 0xFF);
        out.write(new byte[]{'E', 'x', 'i', 'f', 0, 0}, 0, 6);
        out.write(tiff.array(), 0, tiff.capacity());
        out.write(0xFF);
        out.write(0xDA);
        return out.toByteArray();
    }

    @Test
    void readsTheCaptureTimeWithSubSeconds() {
        assertEquals("2026:12:23 14:03:11.42",
                ExifTime.read(jpeg(ByteOrder.LITTLE_ENDIAN, "2026:12:23 14:03:11", "42")));
        assertEquals("2026:12:23 14:03:11.07",
                ExifTime.read(jpeg(ByteOrder.BIG_ENDIAN, "2026:12:23 14:03:11", "07")));
    }

    @Test
    void withoutSubSecondsTheTimeAlone() {
        assertEquals("2026:12:23 14:03:11", ExifTime.read(jpeg(ByteOrder.LITTLE_ENDIAN, "2026:12:23 14:03:11", null)));
    }

    @Test
    void noExifOrNoJpegIsNull() {
        assertNull(ExifTime.read(new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xDA, 0, 2}));
        assertNull(ExifTime.read(new byte[]{1, 2, 3}));
        assertNull(ExifTime.read(new byte[0]));
        final byte[] cut = jpeg(ByteOrder.LITTLE_ENDIAN, "2026:12:23 14:03:11", "42");
        assertNull(ExifTime.read(java.util.Arrays.copyOf(cut, 40)), "a truncated block");
    }
}
