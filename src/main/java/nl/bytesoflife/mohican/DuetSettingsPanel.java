package nl.bytesoflife.mohican;

import nl.bytesoflife.duet.DuetController;
import nl.bytesoflife.duet.DuetSettings;

import javax.swing.*;
import java.awt.*;
import java.math.BigDecimal;

/**
 * The settings of the Duet gantry: the end each axis homes at and the speed
 * range the web page's speed slider covers. They are kept on the Duet, so they
 * belong to the machine and not to this computer.
 * <p>
 * Everything that talks to the Duet runs off the Swing thread.
 */
public class DuetSettingsPanel extends JPanel {

    private static final String[] ENDS = {"low end", "high end"};

    private final DuetController duet;
    private final JComboBox<String> homeX = new JComboBox<>(ENDS);
    private final JComboBox<String> homeY = new JComboBox<>(ENDS);
    private final JSpinner minSpeed = new JSpinner(new SpinnerNumberModel(5.0, 0.5, 500.0, 1.0));
    private final JSpinner maxSpeed = new JSpinner(new SpinnerNumberModel(60.0, 0.5, 500.0, 1.0));
    private final JLabel filesLabel = new JLabel();
    private final JLabel message = new JLabel(" ");
    private final JButton apply = new JButton("Apply");
    private final JButton install = new JButton("Install machine files…");
    private final JButton home = new JButton("Home");

    public DuetSettingsPanel(DuetController duet) {
        this.duet = duet;
        setLayout(new GridBagLayout());
        setBorder(BorderFactory.createEmptyBorder(10, 12, 10, 12));
        final GridBagConstraints c = new GridBagConstraints();
        c.gridx = 0;
        c.gridy = 0;
        c.anchor = GridBagConstraints.WEST;
        c.insets = new Insets(3, 3, 3, 3);
        c.fill = GridBagConstraints.HORIZONTAL;

        c.gridwidth = 2;
        add(note("<b>" + duet.getFirmware() + "</b><br>on " + duet.getWhere() + ", travel " + duet.getTravel()), c);

        row(c, "Home X at the", homeX);
        row(c, "Home Y at the", homeY);
        c.gridy++;
        c.gridwidth = 1;
        add(new JLabel("Home both axes now"), c);
        c.gridx = 1;
        add(home, c);
        c.gridx = 0;
        c.gridy++;
        c.gridwidth = 2;
        add(note("Positions mean the same place whichever end is used. Homing at the high end relies on the "
                + "travel configured on the Duet (" + duet.getTravel() + ", measured by hand). After a change the "
                + "machine must be homed again before it moves."), c);

        row(c, "Minimum speed (mm/s)", minSpeed);
        row(c, "Maximum speed (mm/s)", maxSpeed);
        c.gridy++;
        c.gridwidth = 2;
        add(note("The web page's speed slider runs from the minimum to the maximum. The Duet's own limit is "
                + plain(duet.getFirmwareMaxSpeed()) + " mm/s; a higher maximum is capped at that."), c);

        c.gridy++;
        c.gridwidth = 1;
        add(filesLabel, c);
        c.gridx = 1;
        add(install, c);
        c.gridx = 0;

        c.gridy++;
        c.gridwidth = 2;
        message.setFont(message.getFont().deriveFont(Font.PLAIN));
        add(message, c);

        c.gridy++;
        c.gridwidth = 1;
        c.gridx = 1;
        c.fill = GridBagConstraints.NONE;
        c.anchor = GridBagConstraints.EAST;
        add(apply, c);

        apply.addActionListener(e -> apply());
        install.addActionListener(e -> install());
        home.addActionListener(e -> home());
        show(duet.getSettings());
    }

    private void row(GridBagConstraints c, String label, JComponent field) {
        c.gridy++;
        c.gridwidth = 1;
        c.gridx = 0;
        add(new JLabel(label), c);
        c.gridx = 1;
        add(field, c);
        c.gridx = 0;
    }

    private static JLabel note(String html) {
        final JLabel label = new JLabel("<html><div style='width:300px'>" + html + "</div></html>");
        label.setFont(label.getFont().deriveFont(Font.PLAIN, 11f));
        return label;
    }

    private static String escape(String text) {
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    private static String plain(double v) {
        return BigDecimal.valueOf(v).stripTrailingZeros().toPlainString();
    }

    /** Put the Duet's values in the fields. */
    private void show(DuetSettings s) {
        homeX.setSelectedIndex(s.homeHighX ? 1 : 0);
        homeY.setSelectedIndex(s.homeHighY ? 1 : 0);
        minSpeed.setValue(s.minSpeed);
        maxSpeed.setValue(s.maxSpeed);
        final boolean files = s.filesVersion >= DuetController.FILES_VERSION;
        // The homing files from before this Mohican always home at the low end.
        homeX.setEnabled(files);
        homeY.setEnabled(files);
        filesLabel.setText(files ? "Machine files: version " + s.filesVersion
                : s.filesVersion > 0 ? "Machine files: version " + s.filesVersion + " (older)" : "Machine files: not installed");
        if (!files) {
            message.setText("Install the machine files to choose the homing end.");
        } else if (!s.stored) {
            message.setText("These are the defaults; nothing is stored on the Duet yet.");
        }
    }

    private DuetSettings fromFields() {
        final DuetSettings s = duet.getSettings();
        s.homeHighX = homeX.getSelectedIndex() == 1;
        s.homeHighY = homeY.getSelectedIndex() == 1;
        s.minSpeed = ((Number) minSpeed.getValue()).doubleValue();
        s.maxSpeed = ((Number) maxSpeed.getValue()).doubleValue();
        return s;
    }

    private void apply() {
        final DuetSettings wanted = fromFields();
        final String problem = wanted.problem();
        if (problem != null) {
            message.setText(problem);
            return;
        }
        final DuetSettings before = duet.getSettings();
        final boolean direction = wanted.homeHighX != before.homeHighX || wanted.homeHighY != before.homeHighY;
        run("Storing on the Duet…", () -> duet.applySettings(wanted),
                direction ? "Stored. Home the machine before the next move." : "Stored on the Duet.");
    }

    private void install() {
        final int answer = JOptionPane.showConfirmDialog(this,
                "This writes config.g, homex.g, homey.g, homeall.g and mohican.g to the Duet's SD card,\n"
                        + "replacing the files that are there. Continue?",
                "Install machine files", JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE);
        if (answer == JOptionPane.OK_OPTION) {
            run("Writing the machine files…", duet::installFiles, "Machine files installed.");
        }
    }

    /** What the page's HOME does: the Duet's own homing files, at the ends stored on the Duet. */
    private void home() {
        final DuetSettings stored = duet.getSettings();
        final DuetSettings shown = fromFields();
        if (shown.homeHighX != stored.homeHighX || shown.homeHighY != stored.homeHighY) {
            message.setText("The homing end shown is not stored yet: press Apply first.");
            return;
        }
        run("Homing… the machine is moving.", () -> {
            final String problem = duet.homeNow();
            if (problem != null) {
                throw new IllegalStateException(problem);
            }
        }, "Homed (X at the " + ENDS[stored.homeHighX ? 1 : 0] + ", Y at the " + ENDS[stored.homeHighY ? 1 : 0] + ").");
    }

    private interface DuetAction {
        void run() throws Exception;
    }

    private void run(String busy, DuetAction action, String done) {
        apply.setEnabled(false);
        install.setEnabled(false);
        home.setEnabled(false);
        message.setText(busy);
        final Thread worker = new Thread(() -> {
            String result = done;
            try {
                action.run();
            } catch (Throwable t) {
                result = "<html><div style='width:300px'>Failed: " + escape(String.valueOf(t.getMessage())) + "</div></html>";
            }
            final String text = result;
            SwingUtilities.invokeLater(() -> {
                apply.setEnabled(true);
                install.setEnabled(true);
                home.setEnabled(true);
                show(duet.getSettings());
                message.setText(text);
            });
        }, "duet-settings");
        worker.setDaemon(true);
        worker.start();
    }

    /** Open the panel in a dialog over {@code owner}. */
    public static void open(Frame owner, DuetController duet) {
        final JDialog dialog = new JDialog(owner, "Duet settings", false);
        dialog.setContentPane(new DuetSettingsPanel(duet));
        dialog.pack();
        dialog.setLocationRelativeTo(owner);
        dialog.setDefaultCloseOperation(WindowConstants.DISPOSE_ON_CLOSE);
        dialog.setVisible(true);
    }
}
