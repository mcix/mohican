package nl.bytesoflife.duet;

import nl.bytesoflife.Configuration;
import nl.bytesoflife.EncoderListener;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

class DuetControllerTest {

    static class Axis implements EncoderListener {
        volatile int pos;
        volatile boolean running;
        volatile int homings;

        public void newPos(int value) {
            pos = value;
        }

        public void newPos(int value, boolean running) {
            pos = value;
            this.running = running;
        }

        public void homingFinished() {
            homings++;
        }
    }

    final AtomicLong clock = new AtomicLong();
    final DuetSimulator sim = new DuetSimulator(clock::get);
    final Axis ax = new Axis();
    final Axis ay = new Axis();
    final List<String> statuses = new ArrayList<>();
    final double toMMx = Configuration.getInstance().getposToMMx().doubleValue();
    final double toMMy = Configuration.getInstance().getposToMMy().doubleValue();
    DuetController duet;

    DuetController connect() throws IOException {
        duet = new DuetController(sim, "sim", ax, ay);
        duet.setOnStatus(s -> {
            synchronized (statuses) {
                statuses.add(s);
            }
        });
        duet.connect();
        return duet;
    }

    @AfterEach
    void close() {
        if (duet != null) {
            duet.closePorts();
        }
    }

    int countsX(double mm) {
        return (int) Math.round(mm / toMMx);
    }

    int countsY(double mm) {
        return (int) Math.round(mm / toMMy);
    }

    List<String> moves() {
        final List<String> moves = new ArrayList<>();
        synchronized (sim) {
            for (String line : sim.received) {
                if (line.startsWith("G1") || line.startsWith("G28")) {
                    moves.add(line);
                }
            }
        }
        return moves;
    }

    void seconds(double s) {
        clock.addAndGet((long) (s * 1e9));
    }

    @Test
    void connectingAsksQuestionsOnly() throws IOException {
        connect();
        assertTrue(duet.getFirmware().contains("RepRapFirmware"));
        assertEquals("X 0..301 mm, Y 0..201 mm", duet.getTravel());
        assertEquals(60.0, duet.getFirmwareMaxSpeed(), 1e-9);
        assertFalse(duet.getSettings().stored);
        assertEquals("Duet sim ● not homed: press Home", duet.getStatus());
        assertTrue(moves().isEmpty(), "connecting must not move or home");
        assertTrue(sim.files.isEmpty(), "connecting must not write to the SD card");
    }

    @Test
    void aPortThatIsNotADuetIsRefused() {
        final DuetTransport other = new DuetTransport() {
            boolean asked;

            public void write(byte[] data) {
                asked = true;
            }

            public int read(byte[] buffer) {
                if (!asked) {
                    return 0;
                }
                asked = false;
                final byte[] b = "invalid command\nok\n".getBytes();
                System.arraycopy(b, 0, buffer, 0, b.length);
                return b.length;
            }

            public void close() {
            }
        };
        duet = new DuetController(other, "x", ax, ay);
        assertThrows(IOException.class, () -> duet.connect());
    }

    @Test
    void movesAreRefusedUntilHomed() throws IOException {
        connect();
        duet.goTo(countsX(10), countsY(10));
        assertTrue(moves().isEmpty());
        duet.home(400, 1, 0); // what the old page sends; current and directions are not used
        assertEquals("G28 X Y", moves().get(0)); // never the Z axis the firmware has and the gantry lacks
        assertEquals(1, ax.homings);
        assertEquals(1, ay.homings);
        assertEquals("Duet sim ● ready", duet.getStatus());
        duet.goTo(countsX(10), countsY(20));
        assertTrue(moves().get(1).startsWith("G1 X10.000 Y20.000 F"), moves().toString());
    }

    @Test
    void theSliderRunsFromMinimumToMaximumSpeed() throws IOException {
        connect();
        duet.home(null, 0, 0);
        duet.setSpeedInPercentage(10);
        assertEquals(5.0, duet.getSpeed(), 1e-9);
        duet.setSpeedInPercentage(800);
        assertEquals(60.0, duet.getSpeed(), 1e-9);
        duet.setSpeedInPercentage(405); // halfway
        assertEquals(32.5, duet.getSpeed(), 1e-9);
        duet.setSpeedInPercentage(5000);
        assertEquals(60.0, duet.getSpeed(), 1e-9);
        duet.setSpeedInPercentage(0);
        assertEquals(5.0, duet.getSpeed(), 1e-9);
        duet.setSpeedInPercentage(800);
        duet.goTo(countsX(100), countsY(50));
        assertEquals(3600.0, sim.lastFeed, 1e-9);
    }

    @Test
    void aMaximumAboveTheFirmwareLimitIsCapped() throws IOException {
        connect();
        final DuetSettings s = duet.getSettings();
        s.maxSpeed = 200;
        duet.applySettings(s);
        duet.setSpeedInPercentage(800);
        assertEquals(60.0, duet.getSpeed(), 1e-9);
        sim.speedLimit = 40;
        duet.closePorts();
        sim.reopen();
        connect();
        duet.setSpeedInPercentage(800);
        assertEquals(40.0, duet.getSpeed(), 1e-9);
    }

    @Test
    void targetsOutsideTheTravelAreClamped() throws IOException {
        connect();
        duet.home(null, 0, 0);
        duet.goTo(countsX(500), countsY(-20));
        assertTrue(moves().get(1).startsWith("G1 X301.000 Y0.000 "), moves().toString());
    }

    @Test
    void positionAndRunningFollowTheMove() throws Exception {
        connect();
        duet.home(null, 0, 0);
        duet.setSpeedInPercentage(800); // 60 mm/s
        duet.goTo(countsX(120), countsY(0));
        seconds(1);
        Thread.sleep(400);
        assertEquals(countsX(60), ax.pos, 2);
        assertTrue(ax.running);
        seconds(2);
        Thread.sleep(400);
        assertEquals(countsX(120), ax.pos);
        assertFalse(ax.running);
        assertFalse(ay.running);
    }

    @Test
    void settingsLiveOnTheDuet() throws IOException {
        connect();
        final DuetSettings s = duet.getSettings();
        s.minSpeed = 8;
        s.maxSpeed = 45.5;
        duet.applySettings(s);
        assertEquals("global mohicanMinSpeed = 8", sim.files.get("0:/sys/mohican.g").get(5));
        assertEquals("45.5", sim.globals.get("mohicanMaxSpeed"));
        // applying twice sets the existing globals instead of declaring them again
        s.minSpeed = 9;
        duet.applySettings(s);
        assertEquals("9", sim.globals.get("mohicanMinSpeed"));

        // another computer, same machine
        duet.closePorts();
        sim.reopen();
        connect();
        assertTrue(duet.getSettings().stored);
        assertEquals(9.0, duet.getSettings().minSpeed, 1e-9);
        assertEquals(45.5, duet.getSettings().maxSpeed, 1e-9);
    }

    @Test
    void badSpeedsAreRefused() throws IOException {
        connect();
        final DuetSettings s = duet.getSettings();
        s.minSpeed = 70;
        s.maxSpeed = 60;
        assertThrows(IOException.class, () -> duet.applySettings(s));
        s.minSpeed = 0;
        assertThrows(IOException.class, () -> duet.applySettings(s));
        assertTrue(sim.files.isEmpty());
    }

    @Test
    void theHomingEndNeedsTheMachineFilesAndAReHome() throws IOException {
        connect();
        duet.home(null, 0, 0);
        final DuetSettings s = duet.getSettings();
        s.homeHighX = true;
        assertThrows(IOException.class, () -> duet.applySettings(s), "old homing files only home low");

        duet.installFiles();
        assertEquals(DuetController.FILES_VERSION, duet.getSettings().filesVersion);
        duet.applySettings(s);
        assertEquals("true", sim.globals.get("mohicanHomeHighX"));
        assertEquals("Duet sim ● homing end changed: press Home", duet.getStatus());
        final int before = moves().size();
        duet.goTo(countsX(10), countsY(10));
        assertEquals(before, moves().size(), "no move before the re-home");

        duet.home(null, 0, 0);
        assertEquals(301.0, sim.position(0), 1e-9, "homed at the high end, X is the axis maximum");
        assertEquals(0.0, sim.position(1), 1e-9);
        assertEquals("Duet sim ● ready", duet.getStatus());
        duet.goTo(countsX(10), countsY(10));
        assertEquals(before + 2, moves().size());
    }

    @Test
    void installedFilesArriveUnchangedAndSurviveARestart() throws IOException {
        connect();
        final DuetSettings s = duet.getSettings();
        s.maxSpeed = 50;
        duet.applySettings(s);
        duet.installFiles();
        for (String name : DuetController.FILES) {
            assertEquals(DuetController.resourceLines("/duet/sys/" + name), sim.files.get("0:/sys/" + name), name);
        }
        synchronized (sim) {
            for (String line : sim.received) {
                assertTrue(line.length() <= 200, "line too long for the firmware: " + line);
            }
        }
        assertTrue(sim.files.get("0:/sys/homex.g").contains("  abort \"X homing failed: stop not confirmed\""));

        sim.restart();
        assertEquals("50", sim.globals.get("mohicanMaxSpeed"), "config.g loads mohican.g at start-up");
        assertEquals(String.valueOf(DuetController.FILES_VERSION), sim.globals.get("mohicanFiles"));
    }

    @Test
    void zeroAndSetPositionShiftThePageNotTheMachine() throws Exception {
        connect();
        duet.home(null, 0, 0);
        duet.setSpeedInPercentage(800);
        duet.goTo(countsX(50), countsY(40));
        seconds(10);
        Thread.sleep(300);
        duet.setZero();
        Thread.sleep(300);
        assertEquals(0, ax.pos);
        assertEquals(0, ay.pos);
        duet.goTo(countsX(10), countsY(5));
        assertTrue(moves().get(2).startsWith("G1 X60.000 Y45.000 "), moves().toString());
        seconds(10);
        Thread.sleep(300);
        duet.setPosition(countsX(100), countsY(100));
        duet.goToPcb(countsX(101), countsY(99));
        assertTrue(moves().get(3).startsWith("G1 X61.000 Y44.000 "), moves().toString());
        // homing puts the page back on the machine's coordinates
        seconds(10);
        duet.home(null, 0, 0);
        duet.goTo(countsX(1), countsY(1));
        assertTrue(moves().get(5).startsWith("G1 X1.000 Y1.000 "), moves().toString());
    }

    @Test
    void aFailedHomingLeavesTheMachineUnhomed() throws IOException {
        connect();
        sim.failHoming = true;
        duet.home(null, 0, 0);
        assertEquals(0, ax.homings);
        assertEquals("Duet sim ● not homed: press Home", duet.getStatus());
        assertTrue(duet.getVersion().get("lastProblem").contains("X homing failed"));
        duet.goTo(countsX(10), countsY(10));
        assertEquals(1, moves().size());
    }

    @Test
    void whatTheGantryDoesNotHaveIsDropped() throws IOException {
        connect();
        duet.home(null, 0, 0);
        final int before;
        synchronized (sim) {
            before = sim.received.size();
        }
        duet.setCurrent(1500);
        duet.setAccelerationInPercentage(500);
        duet.setMinMaxPosition(0, 1, 0, 1);
        duet.disableBrake();
        duet.enableBrake();
        duet.message("MAIN", "T100");
        synchronized (sim) {
            for (String line : sim.received.subList(before, sim.received.size())) {
                assertTrue(line.startsWith("echo move.axes"), "only the position poll may be sent, got: " + line);
            }
        }
    }

    @Test
    void aDuetThatGoesAwayIsReportedLost() throws Exception {
        connect();
        final CountDownLatch lost = new CountDownLatch(1);
        duet.setOnLost(lost::countDown);
        sim.close();
        assertTrue(lost.await(5, TimeUnit.SECONDS));
        assertFalse(duet.isReady());
    }

    @Test
    void quotesSurviveTheTripToTheCard() throws Exception {
        connect();
        duet.installFiles();
        // What is on the card is what is in this Mohican, apostrophes and quotes included.
        for (String name : new String[]{"config.g", "homex.g", "homey.g", "homeall.g"}) {
            assertEquals(DuetController.resourceLines("/duet/sys/" + name), sim.files.get("0:/sys/" + name), name);
        }
        assertTrue(String.join("\n", sim.files.get("0:/sys/homex.g")).contains("Mohican's"));
        assertEquals("say \"\"it''s\"\"", DuetController.quoted("say \"it's\""));
        assertEquals("say \"it's\"", DuetSimulator.unquote(DuetController.quoted("say \"it's\"")));
        // The firmware's own reading of a lone apostrophe, which the escaping avoids.
        assertEquals("Mohicans", DuetSimulator.unquote("Mohican'S"));
    }

    @Test
    void aFileThatDiffersOnTheCardFailsTheInstall() throws Exception {
        connect();
        sim.corruptChecksum = true;
        final IOException e = assertThrows(IOException.class, () -> duet.installFiles());
        assertTrue(e.getMessage().contains("differs"), e.getMessage());
    }

    @Test
    void homeNowReportsTheResult() throws Exception {
        connect();
        sim.failHoming = true;
        assertNotNull(duet.homeNow());
        assertEquals(0, ax.homings);
        sim.failHoming = false;
        assertNull(duet.homeNow());
        assertEquals(1, ax.homings);
        assertTrue(duet.getStatus().endsWith("ready"));
    }

    @Test
    void homingLeavesTheZAxisTheGantryLacksAlone() throws Exception {
        connect();
        assertNull(duet.homeNow());
        assertTrue(duet.getStatus().endsWith("ready"));
        // What a plain G28 does on this board: X and Y home, then it looks for homez.g.
        final String everything = new DuetLink(sim).command("G28", 1000);
        assertEquals("Homing file homez.g not found", DuetLink.errorIn(everything).replace("Error: ", ""));
    }

    @Test
    void theDuetIsKnownByItsUsbId() {
        assertTrue(DuetFinder.isDuetUsb(0x1D50, 0x60EE)); // RepRapFirmware 3.5
        assertTrue(DuetFinder.isDuetUsb(0x1D50, 0x60EF)); // RepRapFirmware 3.7
        assertFalse(DuetFinder.isDuetUsb(0x1D50, 0x6015));
        assertFalse(DuetFinder.isDuetUsb(0x0403, 0x60EE));
        assertFalse(DuetFinder.isDuetUsb(-1, -1));
        assertTrue(DuetFinder.comparePortNames("COM3", "COM10") < 0);
        assertTrue(DuetFinder.comparePortNames("COM3", "COM4") < 0);
    }
}
