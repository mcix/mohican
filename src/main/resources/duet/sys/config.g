; config.g - PCB scanner XY gantry (Duet 3 MB6HC, RRF 3.7.1)
; Motors: Fuyan 57BYG250B-D8 (NEMA23, 1.8 deg, 4.2 A rated), lead screws 5 mm/rev
; Low motor current on purpose. Sensorless homing against the hard stops.
G90
M550 P"pcb-scanner"
M552 S0
; Drivers: spreadCycle (needed for stall detection)
M569 P0.0 S1 D2
M569 P0.1 S1 D2
; Axes
M584 X0.0 Y0.1
M350 X16 Y16 I1
M92 X640 Y640
M906 X800 Y800 I30
M84 S30
M203 X3600 Y3600         ; max travel speed 60 mm/s (tested lossless to 60; stalled above 70); homing runs at 10 mm/s
M201 X100 Y100
M566 X30 Y30
; Travel: 0 = 2 mm off the home stop; far end keeps 2 mm clear (total X 305, Y 205)
M208 X0:301 Y0:201
; Sensorless homing: stall endstops at the low end
M574 X1 S3
M574 Y1 S3
; threshold 3, no filter, only checked above 320 full steps/s (8 mm/s), no action
M915 X Y S3 F0 H320 R0
; Settings owned by Mohican (homing end per axis, speed range), written by its Duet settings panel
M98 P"mohican.g"
