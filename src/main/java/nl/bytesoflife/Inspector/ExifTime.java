package nl.bytesoflife.inspector;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

/**
 * The capture time of a JPEG from its EXIF block: {@code DateTimeOriginal} with
 * {@code SubSecTimeOriginal}, as {@code 2026:12:23 14:03:11.42}.
 * <p>
 * Only what a bracket needs to order and space its frames; no dependency on an
 * EXIF library for two tags.
 */
public final class ExifTime {

    private static final int TAG_EXIF_IFD = 0x8769;
    private static final int TAG_DATE_TIME_ORIGINAL = 0x9003;
    private static final int TAG_SUB_SEC_TIME_ORIGINAL = 0x9291;
    /** EXIF sits at the start of the file; a camera's APP1 block is at most 64 KB. */
    private static final int HEAD_BYTES = 256 * 1024;

    private ExifTime() {
    }

    /** @return the time, or {@code null} if the file has no readable EXIF capture time */
    public static String read(final File file) {
        try (RandomAccessFile in = new RandomAccessFile(file, "r")) {
            final byte[] head = new byte[(int) Math.min(HEAD_BYTES, in.length())];
            in.readFully(head);
            return read(head);
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    static String read(final byte[] jpeg) {
        try {
            final int tiff = findTiff(jpeg);
            if (tiff < 0) {
                return null;
            }
            final ByteBuffer buffer = ByteBuffer.wrap(jpeg);
            buffer.order(jpeg[tiff] == 'I' ? ByteOrder.LITTLE_ENDIAN : ByteOrder.BIG_ENDIAN);
            final int ifd0 = tiff + buffer.getInt(tiff + 4);
            final int[] exifPointer = entry(buffer, ifd0, TAG_EXIF_IFD);
            if (exifPointer == null) {
                return null;
            }
            final int exifIfd = tiff + buffer.getInt(exifPointer[0] + 8);
            final String time = ascii(buffer, tiff, entry(buffer, exifIfd, TAG_DATE_TIME_ORIGINAL));
            if (time == null) {
                return null;
            }
            final String subSec = ascii(buffer, tiff, entry(buffer, exifIfd, TAG_SUB_SEC_TIME_ORIGINAL));
            return subSec == null || subSec.isEmpty() ? time : time + "." + subSec;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** Offset of the TIFF header inside the APP1 "Exif" segment, or -1. */
    private static int findTiff(final byte[] jpeg) {
        if (jpeg.length < 4 || (jpeg[0] & 0xFF) != 0xFF || (jpeg[1] & 0xFF) != 0xD8) {
            return -1;
        }
        int at = 2;
        while (at + 4 <= jpeg.length && (jpeg[at] & 0xFF) == 0xFF) {
            final int marker = jpeg[at + 1] & 0xFF;
            if (marker == 0xDA || marker == 0xD9) {
                return -1;
            }
            final int length = ((jpeg[at + 2] & 0xFF) << 8) | (jpeg[at + 3] & 0xFF);
            if (marker == 0xE1 && at + 10 <= jpeg.length
                    && "Exif".equals(new String(jpeg, at + 4, 4, StandardCharsets.US_ASCII))) {
                return at + 10;
            }
            at += 2 + length;
        }
        return -1;
    }

    /** {@code {offset of the 12-byte entry}} for a tag in an IFD, or null. */
    private static int[] entry(final ByteBuffer buffer, final int ifd, final int tag) {
        final int count = buffer.getShort(ifd) & 0xFFFF;
        for (int i = 0; i < count; i++) {
            final int at = ifd + 2 + i * 12;
            if ((buffer.getShort(at) & 0xFFFF) == tag) {
                return new int[]{at};
            }
        }
        return null;
    }

    private static String ascii(final ByteBuffer buffer, final int tiff, final int[] entry) {
        if (entry == null) {
            return null;
        }
        final int count = buffer.getInt(entry[0] + 4);
        final int at = count <= 4 ? entry[0] + 8 : tiff + buffer.getInt(entry[0] + 8);
        final byte[] bytes = new byte[count];
        for (int i = 0; i < count; i++) {
            bytes[i] = buffer.get(at + i);
        }
        return new String(bytes, StandardCharsets.US_ASCII).replace("\0", "").trim();
    }
}
