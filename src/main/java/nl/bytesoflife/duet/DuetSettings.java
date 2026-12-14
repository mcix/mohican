package nl.bytesoflife.duet;

/**
 * What Mohican keeps on the Duet (0:/sys/mohican.g, as globals): the end each
 * axis homes at and the speed range the web page's speed slider is mapped onto.
 */
public class DuetSettings {

    public static final double DEFAULT_MIN_SPEED = 5;
    public static final double DEFAULT_MAX_SPEED = 60;

    /** Home X against the stop at the high end of the axis instead of the low end. */
    public boolean homeHighX = false;
    public boolean homeHighY = false;
    /** mm/s at the slider's low end. */
    public double minSpeed = DEFAULT_MIN_SPEED;
    /** mm/s at the slider's high end; the Duet's own limit (M203) still caps it. */
    public double maxSpeed = DEFAULT_MAX_SPEED;
    /** False while the Duet holds none of these yet and the values above are the defaults. */
    public boolean stored = false;
    /** Version of the homing files Mohican installed on the Duet, 0 when it did not. */
    public int filesVersion = 0;

    public DuetSettings copy() {
        final DuetSettings c = new DuetSettings();
        c.homeHighX = homeHighX;
        c.homeHighY = homeHighY;
        c.minSpeed = minSpeed;
        c.maxSpeed = maxSpeed;
        c.stored = stored;
        c.filesVersion = filesVersion;
        return c;
    }

    /** @return what is wrong with these values, or null */
    public String problem() {
        if (Double.isNaN(minSpeed) || Double.isNaN(maxSpeed) || minSpeed <= 0 || maxSpeed <= 0) {
            return "speeds must be above 0 mm/s";
        }
        if (minSpeed > maxSpeed) {
            return "the minimum speed is above the maximum";
        }
        return null;
    }

    @Override
    public String toString() {
        return "home X " + (homeHighX ? "high" : "low") + ", home Y " + (homeHighY ? "high" : "low")
                + ", speed " + minSpeed + ".." + maxSpeed + " mm/s"
                + (stored ? "" : " (defaults, not on the Duet yet)") + ", files v" + filesVersion;
    }
}
