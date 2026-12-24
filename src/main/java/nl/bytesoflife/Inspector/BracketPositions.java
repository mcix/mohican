package nl.bytesoflife.inspector;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

/**
 * Gives every frame of a focus bracket a focus position, from position readings
 * taken while the bracket ran.
 * <p>
 * The camera does not report a position per frame. Two derivations, in order:
 * <ol>
 * <li>{@code plateau}: the lens stands still for each exposure, so readings taken
 * fast enough show one run of equal values per frame. When there are exactly as
 * many such runs as frames (or one more: the start position before the first
 * step), frame k is run k.</li>
 * <li>{@code interpolated}: the frames' EXIF times give their spacing (10 ms
 * resolution); the last frame is placed where the lens reached its final
 * position, and each earlier frame is read off the readings at its own time.</li>
 * </ol>
 */
public final class BracketPositions {

    public static final String PLATEAU = "plateau";
    public static final String INTERPOLATED = "interpolated";
    public static final String NONE = "none";

    /** One position reading: when (ms after the shutter command, may be negative) and what. */
    public static final class Sample {
        public final long ms;
        /** The position, or null when it was not readable. */
        public final Long position;
        /** The EDSDK code of the reading; 0 when readable. */
        public final int code;

        public Sample(final long ms, final Long position, final int code) {
            this.ms = ms;
            this.position = position;
            this.code = code;
        }
    }

    /** Readings in a row with the same outcome. */
    public static final class Run {
        public final Long position;
        public final int code;
        public final long fromMs;
        public long untilMs;
        public int reads;

        Run(final Sample first) {
            this.position = first.position;
            this.code = first.code;
            this.fromMs = first.ms;
            this.untilMs = first.ms;
            this.reads = 1;
        }

        boolean holds(final Sample sample) {
            return code == sample.code && (position == null ? sample.position == null
                    : position.equals(sample.position));
        }

        /** The lens stood still here: the same position read at least twice in a row. */
        public boolean plateau() {
            return position != null && reads >= 2;
        }
    }

    /** The positions of the frames and how they were found. */
    public static final class Derived {
        /** One per frame; null where none could be derived. */
        public final List<Long> positions;
        public final String source;
        /** Runs of equal readings that count as the lens standing still. */
        public final int plateaus;

        Derived(final List<Long> positions, final String source, final int plateaus) {
            this.positions = positions;
            this.source = source;
            this.plateaus = plateaus;
        }
    }

    private BracketPositions() {
    }

    public static List<Run> runs(final List<Sample> samples) {
        final List<Run> runs = new ArrayList<>();
        Run current = null;
        for (Sample sample : samples) {
            if (current != null && current.holds(sample)) {
                current.untilMs = sample.ms;
                current.reads++;
            } else {
                current = new Run(sample);
                runs.add(current);
            }
        }
        return runs;
    }

    /**
     * @param exifTimes the frames' capture times as {@link ExifTime} gives them, in
     *                  shooting order; entries may be null
     */
    public static Derived derive(final List<Sample> samples, final List<String> exifTimes) {
        final int frames = exifTimes.size();
        final List<Run> plateaus = new ArrayList<>();
        Run last = null;
        for (Run run : runs(samples)) {
            if (run.plateau()) {
                plateaus.add(run);
            }
            if (run.position != null) {
                last = run;
            }
        }
        final List<Long> positions = new ArrayList<>();
        if (frames > 0 && (plateaus.size() == frames || plateaus.size() == frames + 1)) {
            for (Run run : plateaus.subList(plateaus.size() - frames, plateaus.size())) {
                positions.add(run.position);
            }
            return new Derived(positions, PLATEAU, plateaus.size());
        }
        final List<Long> times = new ArrayList<>();
        for (String exif : exifTimes) {
            final Long ms = exifMs(exif);
            if (ms == null) {
                times.clear();
                break;
            }
            times.add(ms);
        }
        if (last == null || times.isEmpty()) {
            for (int i = 0; i < frames; i++) {
                positions.add(null);
            }
            return new Derived(positions, NONE, plateaus.size());
        }
        final long lastFrame = times.get(frames - 1);
        for (long time : times) {
            positions.add(at(samples, last.fromMs - (lastFrame - time)));
        }
        return new Derived(positions, INTERPOLATED, plateaus.size());
    }

    /** The position at {@code ms}, linear between the readable readings around it. */
    static Long at(final List<Sample> samples, final long ms) {
        Sample before = null;
        for (Sample sample : samples) {
            if (sample.position == null) {
                continue;
            }
            if (sample.ms >= ms) {
                if (before == null || sample.ms == before.ms) {
                    return sample.position;
                }
                final double part = (ms - before.ms) / (double) (sample.ms - before.ms);
                return Math.round(before.position + part * (sample.position - before.position));
            }
            before = sample;
        }
        return before == null ? null : before.position;
    }

    /** {@code 2026:12:23 16:44:01.23} as milliseconds on some fixed scale, or null. */
    static Long exifMs(final String exif) {
        if (exif == null || exif.length() < 19) {
            return null;
        }
        try {
            final LocalDateTime time = LocalDateTime.parse(exif.substring(0, 19),
                    DateTimeFormatter.ofPattern("yyyy:MM:dd HH:mm:ss"));
            long ms = Duration.between(LocalDateTime.of(2000, 1, 1, 0, 0), time).toMillis();
            if (exif.length() > 20 && exif.charAt(19) == '.') {
                ms += Math.round(Double.parseDouble("0." + exif.substring(20).trim()) * 1000);
            }
            return ms;
        } catch (RuntimeException e) {
            return null;
        }
    }
}
