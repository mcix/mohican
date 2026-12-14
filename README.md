# Mohican

The client either connects over 3 serial ports over USB to the DeltaProto microPlacer, to the DeltaProto hybrid placer using the Teknic Clearpath driver, or to the PCB scanner's Duet 3 gantry over USB.

The client starts a socket on port 8008 which is used by the protoflow webinterface to control the microPlacer or hybridPlacer

## Which machine

The client finds the machine by itself. A Teknic ClearPath-SC hub among the serial ports selects the hybrid placer's Teknic driver (`deltateknic.dll` + `sFoundation20.dll` next to the jar); otherwise every serial port is probed for the microPlacer's motor boards. While nothing answers it keeps looking (5 s, 10 s, … up to a minute) and the window's *Motors* panel says what it found; *Reconnect* starts the search over. `motor.driver=teknic|duet|serial` in `configuration.properties` pins the choice, `teknic.hub.match` widens how the hub is recognised.

The operator pages at https://deltaproto.com and https://mohican.deltaproto.com (and any `*.deltaproto.com` host, and `localhost` on any port) are allowed to drive the client; `allowed.origins` overrides that list.

## The Duet gantry (PCB scanner)

A third machine: an XY gantry on a Duet 3 (RepRapFirmware), spoken to in G-code over USB serial. It is found by its USB id (vendor 1D50, product 60E0–60EF) or by the name of its serial port ("Duet", `duet.match`; Windows names it "USB Serial Device", so there the id tells) after the Teknic hub and before the microPlacer probe, and confirmed with `M115`; `motor.driver=duet` looks for nothing else, `duet.port` names the port. Connecting only asks questions: Mohican never homes or moves the gantry by itself, and refuses moves until the operator has pressed Home.

The web page is unchanged and talks to it as to the microPlacer boards:

| From the page | On the Duet |
|---|---|
| `GOTO`, `GOTO_PCB` (mm) | `G1 X… Y… F…`, clamped to the Duet's travel limits |
| `SET_SPEED` (the slider, 10–800) | mapped linearly onto the minimum..maximum speed below, never above the Duet's `M203` |
| `HOME` | `G28 X Y` (the Duet's `homex.g` and `homey.g`; never the Z axis the firmware has and the gantry lacks); current and directions sent with it are ignored |
| `ZERO`, `SET_POSITION` | an offset in the driver; the Duet's coordinates and limits are not touched; cleared by Home |
| `SET_CURRENT`, `SET_ACCELERATION`, `SET_MIN_MAX_POSITION`, `BRAKE`, `MESSAGE` | ignored (the Duet's configuration rules; releasing the motors would un-home it; no vacuum, lights or pump) |

**Settings** (the *Settings* button in the *Motors* panel, shown while the Duet is the machine): the end each axis homes at, and the minimum and maximum speed in mm/s. They are stored on the Duet (`0:/sys/mohican.g`, loaded by `config.g` as globals), so they belong to the machine. Positions mean the same place whichever end is used for homing; the high end relies on the travel configured in `M208`. After changing a homing end the machine must be homed again before it moves. The dialog's *Home* button homes both axes, as the page's `HOME` does, and shows the result.

**Machine files**: `src/main/resources/duet/sys/` holds the Duet's `config.g` and homing files and is their source of truth. *Install machine files…* in the settings dialog writes them to the SD card over USB, replacing what is there, and checks each against the checksum the Duet reports (`M38`); choosing the homing end needs them. Raise `DuetController.FILES_VERSION` when they change.

`duet.simulate=true` runs a simulated Duet (`DuetSimulator`) instead: no port is opened and nothing moves. The tests use the same simulator.

## The default branch has been renamed!
master is now named **main**

If you have a local clone, you can update it by running the following commands.

```
git branch -m master main
git fetch origin
git branch -u origin/main main
git remote set-head origin -a
```
