; homey.g - sensorless homing of Y with verification, then back off 2 mm, then quiet mode
; The end to home at is a setting kept in mohican.g (global.mohicanHomeHighY, written by
; Mohican's Duet settings panel). Without it Y homes at the low end.
; Coordinates are the same either way: the low end sets Y to the axis minimum, the high
; end to the axis maximum, which relies on the travel configured in M208 (measured by hand).
; A touch only counts if, after backing off 3 mm, the stop is found again about 3 mm later.
var high = false
if exists(global.mohicanHomeHighY)
  set var.high = global.mohicanHomeHighY
; d: direction of the approach, 1 towards the high end, -1 towards the low end
var d = var.high ? 1 : -1
M574 Y{var.high ? 2 : 1} S3
; stall detection needs spreadCycle
M569 P0.1 S1 D2
G4 P200
G91
G1 H2 Y{-3 * var.d} F600
G1 H4 Y{210 * var.d} F600
M400
var ok = 0
var n = 0
while var.ok < 2 && var.n < 25
  set var.n = var.n + 1
  G1 H2 Y{-3 * var.d} F600
  G4 P200
  var p = move.axes[1].machinePosition
  G1 H4 Y{10 * var.d} F600
  M400
  var t = (move.axes[1].machinePosition - var.p) * var.d
  if var.t > 2.8 && var.t < 3.7
    set var.ok = var.ok + 1
  else
    set var.ok = 0
    if var.t > 9.9
      G1 H4 Y{210 * var.d} F600
      M400
G90
if var.ok < 2
  abort "Y homing failed: stop not confirmed"
G91
G1 H2 Y{-2 * var.d} F600
G90
G92 Y{var.high ? move.axes[1].max : move.axes[1].min}
; quiet mode (stealthChop) for normal travel; V10 keeps it on up to about 110 mm/s
M569 P0.1 S1 D3 V10
echo "Y homed, touches used:", var.n
