# mohican camera protocol

How dp-3 drives the Canon camera through mohican, and how to read the live view.

Two protocols exist side by side:

- **v1 `CANON_*`** — what protofoto uses today. 25 message types, no request/response
  correlation. Unchanged and still supported.
- **v2 `CAMERA_*`** — one command envelope, correlated by request id, structured
  errors. Use this for anything new.

Both are dispatched onto workers — see [Threading](#7-threading) — so `POST /mohicanreq`
always returns immediately regardless of protocol.

Both drive the same camera through the same driver. Picking a protocol does not pick a driver.

---

## 1. Architecture

```
dp-3 frontend (browser)                    operator's PC
  ProtoFotoView.js         ──HTTPS POST──►  mohican
  CanonLiveView.jsx        ◄──STOMP/WS───     :8008 https  /  :8007 http
        │                                         │
        │  MJPEG (plain HTTP GET)                 ▼
        └────────────────────────────►   active camera driver
                                          ├── sdk       canon-sdk-java (JNA)
                                          ├── jni       InspectorCamera.dll
                                          └── simulate  no hardware
```

mohican runs on the operator's machine — the browser talks to `localhost`, not to
deltaproto.com. `MOHICAN_HOSTNAME` in `frontend/src/components/frontend/oldui/bom/BomMohican.js`.

### Only one driver holds the camera

EDSDK permits a single session per body, so the drivers are alternatives, not peers.
`CameraDriverRegistry` owns them, builds them lazily on first activation, and stops
the outgoing one before starting the incoming one.

| id | driver | live view | notes |
|---|---|---|---|
| `sdk` | canon-sdk-java (JNA) | yes | Pure Java, works on macOS and Windows |
| `jni` | InspectorCamera.dll | **no** | **Default.** Windows only. What production runs today |
| `simulate` | none | yes (synthetic) | no hardware needed |

Switch it three ways:

- `camera.driver=sdk\|jni\|simulate` in `configuration.properties`. **Defaults to `jni`**
  so a deploy never silently moves production onto a different driver; set `sdk`
  explicitly. `camera.simulate=true` still forces `simulate`.
- the **Camera driver** dropdown in the mohican window
- the `selectDriver` op of the v2 protocol

Switching is live — no restart.

---

## 2. Transport

Identical for both protocols.

**Send a command** — `POST` to `/mohicanreq`, body `{"type": ..., "value": ...}`:

```js
await fetch('https://localhost:8008/mohicanreq', {
  method: 'POST',
  headers: { 'Content-Type': 'application/json' },
  body: JSON.stringify({ type: 'CAMERA_COMMAND', value: { id: 'c-1', op: 'takePhoto' } }),
});
```

The HTTP response is **empty and meaningless** — it only confirms the command was
accepted. All results come back over the WebSocket.

**Receive results** — STOMP over WebSocket, endpoint `/mohican` (also `/sock`, `/`),
topic `/topic/mohican/`. Every push is `{type, value}` and dp-3 dispatches it straight
into Redux, which is why the reducer in `frontend/src/lib/reducers/bom.ts` has cases
named after message types.

---

## 3. v2 protocol — `CAMERA_*`

### Request

```json
{ "type": "CAMERA_COMMAND",
  "value": { "id": "c-17", "op": "setSetting", "args": { "setting": "iso", "value": 72 } } }
```

| field | required | meaning |
|---|---|---|
| `id` | recommended | echoed back on the result. Omit only for fire-and-forget |
| `op` | **yes** | operation name, see below |
| `args` | per-op | operation arguments |

### Result

Pushed as `CAMERA_RESULT`, always exactly one per command:

```json
{ "type": "CAMERA_RESULT",
  "value": { "id": "c-17", "op": "setSetting", "ok": true,
             "driver": "sdk", "data": { … }, "errorCode": null, "errorMessage": null } }
```

On failure `ok` is `false`, `data` is null, and `errorCode` is one of:

| code | meaning |
|---|---|
| `BAD_REQUEST` | malformed envelope, unknown op, missing/invalid argument |
| `UNSUPPORTED` | the active driver cannot do this (e.g. live view on `jni`) |
| `NO_IMAGES` | the card is empty |
| `IMAGE_UNAVAILABLE` | the file could not be read off the card |
| `EDSDK_<n>` | the camera returned EDSDK error `<n>` |
| `NO_SESSION` | no camera session could be opened (lens ops) |
| `NO_TRANSFER` | the camera did not offer a photo for transfer after the shutter command |
| `BRACKET_INCOMPLETE` / `BRACKET_ORDER` | `captureBracket` got fewer frames than asked for, or frames out of exposure order |
| `BRACKET_SETTING` | the focus bracketing setting is not readable |
| `FOCUS_NOT_INITIALISED` | `captureBracket` with a start position and an approach, but the lens edges are not registered |
| `SHUTTER_NOT_SET` | `setShutter`: the camera kept its old value |
| `CAMERA_BUSY` | `getLevel` while a capture has live view switched off |
| `NO_LIVE_VIEW` | `getLevel` got no live-view frame |
| `CAMERA_ERROR` | anything else; see `errorMessage` |

A non-zero EDSDK code is reported as a **failed** result, not a successful one carrying
an error number — the trap v1 fell into with `CANON_PHOTO_STATUS: "ERROR: 5"`.

### Events

Unsolicited, no `id`:

```json
{ "type": "CAMERA_EVENT", "value": { "event": "pictureTaken", "driver": "sdk" } }
```

`event` is one of `connected`, `disconnected`, `pictureTaken`, `driverChanged`.
`driverChanged` additionally carries `ready` (whether the newly-selected driver came up).

`/topic/mohican/` is a **broadcast** — every connected tab sees every `CAMERA_RESULT`,
including results for requests it did not send. Make request ids unique per client
(a random per-page prefix) so one tab cannot resolve another tab's promise.

### Operations

#### Introspection and drivers

| op | args | data |
|---|---|---|
| `status` | — | `{driver, drivers[], ready, tempStatus, liveViewSupported, liveViewMjpeg, liveViewJpeg}` where `drivers[]` is `[{id, label, active, liveView}]` |
| `listDrivers` | — | `{drivers: [{id, label, active, liveView}]}` |
| `selectDriver` | `driver` | full status plus `started` (did it come up ready) |

`tempStatus` is the camera's temperature status, EDSDK `kEdsPropID_TempStatus`: a level, not
degrees. `0` is normal; higher values mean the camera warns about heat or restricts itself
because of it. mohican passes the number on as the camera gives it; what each level above 0
means has not been checked against the EDSDK reference or an R8. It is `null` when there is
no session, when the camera does not report it (logged once), and on the `jni` driver; the
simulator always says `0`. `takePhotoToFile` and each photo of `captureStack` carry the same
field, read right after the photo.

`selectDriver` returns `ok: true` with `started: false` when the driver was selected but
could not come up — e.g. asking for `jni` on a Mac. That is a successful switch to a
non-working driver, which is exactly what the operator asked for and needs to see.

#### Session

| op | args | data |
|---|---|---|
| `openSession` / `closeSession` / `reinitialize` | — | `{code: 0}` |
| `findCamera` | — | `{found: true\|false}` |

#### Capture

| op | args | data |
|---|---|---|
| `takePhoto` | — | `{code: 0}` |
| `listImages` | — | `{images: ["IMG_0001.JPG", …]}` |
| `getImage` | `name` | `{name, bytes, data}` — `data` is base64 |
| `getLastImage` | — | same |
| `formatCard` | — | `{code: 0}` — **erases the card** |

#### Settings

`getSettings` returns all five properties at once:

```json
{ "iso":          { "current": {"value": 72, "label": "100"},
                    "options": [{"value": 72, "label": "100"}, …] },
  "aperture":     { … }, "shutterSpeed": { … },
  "quality":      { … }, "whiteBalance": { … } }
```

`setSetting` takes `{setting, value}` where `setting` is one of `iso`, `aperture`,
`shutterSpeed`, `quality`, `whiteBalance` and `value` is the **numeric `value`** from the
options list. Returns `{setting, current: {value, label}}` — the echoed setting name plus
the value read back from the camera afterwards.

> v1 encodes both the current value and the options as `"<n>:<label>"` strings and makes
> the client do `parseInt(v.split(':')[0])`. v2 splits them for you. The number means
> different things per driver — on `sdk` it is the real EDSDK property value, on `jni` an
> ordinal into a C++ lookup table — so **always** send back a `value` you received from
> `getSettings`, never a hard-coded constant.

#### Focus bracketing

`setFocusStacking`, all args optional with the defaults shown:

| arg | default | meaning |
|---|---|---|
| `version` | `3` | **must stay 3** — lower versions shoot the bracket but the camera does not composite it |
| `focusShiftFunction` | `1` | 0 = off, 1 = on |
| `shootingNumber` | `5` | frames in the bracket, 2–999 |
| `stepWidth` | `4` | focus step, 1–10 |
| `exposureSmoothing` | `1` | 0 = off, 1 = on |
| `focusStackingFunction` | `1` | in-camera depth compositing |
| `focusStackingTrimming` | `1` | crop the composite to the common area |
| `reserved` | `0` | flash interval |

The camera stacks the burst itself and writes **one composite JPEG** to the card. That is
why capture always reads back off the card rather than streaming to the host.

##### Reading and merging the setting (`getFocusStacking`, `setFocusStacking` with `merge`)

`getFocusStacking` reads `kEdsPropID_FocusShiftSetting` as the camera holds it and returns
`size`, `dataType`, `hex` (the raw bytes) and the fields of the table above that the size
covers (`reserved` is returned as `flashInterval`).

`setFocusStacking` with `merge: true` reads the setting, changes **only the fields given**,
writes it back at the size the camera reported and reads it again. The result is as
`getFocusStacking`, plus `previousHex` and `writtenHex`. A refused write fails with
`EDSDK_<n>` and both byte strings in the message. Without `merge` the op is unchanged: it
writes a whole 32-byte struct from the defaults above.

##### The camera's own bracket to a folder (`captureBracket`)

> Measured on an R8 with the RF 100 mm macro (EDSDK 13.18): with the enable below the
> setting is readable and writable from the PC, as the struct. The focus position is
> unavailable while bracketing is on. With the lens on AF the lens steps from the start
> position towards far; 33 frames at increment 1 take about 3 s of lens motion and about
> 5.4 s for the whole op. The step is not constant between runs (about 1.6-2.1 million
> position units per frame at increment 1), so use `startPosition` and `positionAfter`
> of each run rather than a fixed step. On MF the bracket is a plain burst: the lens does
> not move.

The setting is `kEdsPropID_FocusShiftSetting`. Canon's reference (6.16.2) requires an
enable written before the session opens, as for the focus position; the sdk driver
writes it. If the struct is still refused, the single-value properties of EDSDK 13.21.10
(`0x4f9`-`0x4fe`, listed by Canon for the EOS R8 Mark II only) are tried; `source` in the
results says which route was used (`struct` or `properties`).

`positionBefore` is read before bracketing is switched on and `positionAfter` after it is
switched back, because the position is unavailable in between. The result also carries
`switchOnMs`, `restoreMs`, `positionAfterMs` and, with `position`, `startPosition`,
`switchOffMs` and `startMoveMs`.

One shutter press with focus bracketing on; the camera steps the lens and shoots the whole
series, and every frame is downloaded straight into a folder (SaveTo Host, as
`captureStack`). The lens switch must be on **AF**: Canon's bracketing does not run in MF.

| arg | default | meaning |
|---|---|---|
| `folder` | required | absolute path on the machine running mohican; created |
| `prefix` | `frame_` | files are `<prefix>NN.jpg`, from `01`, in the order the camera offers them |
| `shots` | camera's setting | frames, 2-999 |
| `increment` | camera's setting | focus increment (step width), 1-10 |
| `af` | `false` | `true` presses the shutter with autofocus; `false` uses the non-AF press, so the bracket should start where the lens is |
| `saveTo` | `host` | `host` or `both` |
| `download` | `during` | `after` downloads only once the last frame was offered |
| `idleMs` | `3000` | the bracket is taken as over when no new frame came for this long (500-60000) |
| `holdMs` | `0` | how long the shutter button stays pressed |
| `samplePosition` | `false` | read the focus position continuously while the bracket runs, and give every frame a `position` (below) |
| `sampleMs` | `10` | pause between two readings (0-1000); the reading itself comes on top |
| `position` | none | start position: bracketing is switched off, the lens is moved there (`approach`, `overshoot` as for `setFocusPosition`), then bracketing is switched on. With it, bracketing is left **off** afterwards |
| `expect` | none | frames to wait for when the camera's setting cannot be read (not needed on the R8); without it the bracket ends on `idleMs` alone |

Before the shot the setting is merged with: bracketing on, depth compositing off, and
`shots`/`increment` if given. If that changes anything it is written, and **written back as
it was found after the bracket**, so a later `takePhotoToFile` is one photo again. If the
setting cannot be read, the bracket is shot with whatever the camera holds (and `shots` or
`increment` then fail).

Result:

```json
{ "setting": { "version": 3, "focusShiftFunction": 1, "shootingNumber": 10, "stepWidth": 1, "...": 0 },
  "settingWritten": true, "shots": 10,
  "positionBefore": 123456, "positionAfter": null, "positionAfterError": "EDS_ERR_PROPERTIES_UNAVAILABLE (0x00000050)",
  "pressMs": 12, "burstMs": 1310,
  "frames": [ { "file": "D:\\scan\\p01\\frame_01.jpg", "bytes": 10312345, "offeredMs": 180,
                "transferMs": 61, "exifTime": "2026:12:23 14:03:11.42" } ],
  "complete": true, "totalMs": 2950 }
```

`positionBefore`/`positionAfter` are null with a `...Error` text when the camera will not
give the focus position; that is not a failure of the op. `offeredMs` is when the camera
offered the frame, counted from the accepted shutter press. `exifTime` is
`DateTimeOriginal` with `SubSecTimeOriginal`, or null.

**A result is a whole stack.** When the frame count is known (`shots`, the camera's
setting, or `expect`), a result always has exactly that many frames, so `complete` is
true; fewer fail with `BRACKET_INCOMPLETE` (the lens reached the far end, or `idleMs` was
too short). The frames are in the order the camera offered them, and their EXIF times
must not go backwards, else the op fails with `BRACKET_ORDER`. `orderChecked` is true
when every frame had an EXIF time; false means the order rests on the offer order alone.
After either error the files already written stay on disk and are not a usable stack.
With `position` and an `approach` other than `none`, the lens edges must be registered
(`focusInit`), else `FOCUS_NOT_INITIALISED`. `download: after` holds back at most 8
frames and then fetches the oldest for each new one: an R8 stops its burst at 19
undelivered frames (that limit of 8 is simulator only so far). With `position`, `startMoves` lists each lens move of the start with its
`settleMs`, `timedOut` and `readable`. A failure names the frame:
`bracket frame 4 of 10: ...`.

**Position per frame** (with `samplePosition`). The camera reports no position per frame,
so it is derived from the readings; every frame gets `position` and `positionSource`:

- `plateau`: the same position read at least twice in a row counts as the lens standing
  still. With exactly as many such runs as frames (or one more, the start before the
  first step), frame k gets run k.
- `interpolated`: otherwise. The EXIF times give the spacing of the frames; the last
  frame is put at the moment the lens reached its final position, and each frame's
  position is read off the readings at its time, linear between two readings.
- `none`: no readable position, or a frame without EXIF time.

The result also has `positionSource`, `plateaus`, `positionReads`, and
`positionSamples`: `[{ms, untilMs, reads, position}]`, one entry per run of equal
readings, `ms` counted from the accepted shutter press (negative before it). On the R8
this is not usable: the camera gives a new position reading only about every 120 ms
while the frames are 90 ms apart, so every run came out as `interpolated` and wrong. A download
keeps the camera connection busy and leaves a gap in the readings, so use
`download: after` with it.

#### Electronic level (`getLevel`)

`getLevel {}` reads the camera body's level from a fresh live-view frame
(`kEdsPropID_Evf_RollingPitching`):

```json
{ "status": 2, "statusText": "detecting", "position": 0, "positionText": "horizontal",
  "rolling": 47, "pitching": -12, "rollDeg": 0.47, "pitchDeg": -0.12,
  "startedLiveView": false, "startedLevel": false, "ms": 35 }
```

- `status`: 0 starting, 1 stopped, 2 detecting (angles valid). `position`: 0 horizontal,
  1 grip on bottom, 2 grip on top, 3 unable to determine, 4 upside-down.
- `rolling`/`pitching` are in 1/100 degree as the camera gives them. Canon calls them a
  reference value, not a guaranteed one.
- The op starts live view (`startedLiveView`) and the camera's level output
  (`startedLevel`) when needed; that first call waits up to 4 s for a frame with angles.
  Both stop by themselves 10 s after the last `getLevel`. After a photo restarted live
  view, the output is started again on the next call.
- While a capture has live view switched off (`takePhotoToFile`, `captureStack`,
  `captureBracket` without `liveView: keep`) the op fails with `CAMERA_BUSY`.
- `size` and `hex` appear only when the camera's data is not the 16 bytes of
  `EdsCameraPos`.

Simulator only so far: not yet run on a camera, in particular not with the lens pointing
straight down.

#### Shutter mode (`getShutter`, `setShutter`)

Simulator only so far: not yet run on a camera.

| op | args | result |
|---|---|---|
| `getShutter` | none | `shutter` (`efcs`, `mechanical`, `electronic`, or null for a value Canon does not list), `shutterType` (`kEdsPropID_ShutterType`: 0, 2, 3) |
| `setShutter` | `shutter` | the same after the write, plus `previousShutterType`. Read back; `SHUTTER_NOT_SET` if the camera kept its old value |

The setting stays until changed; `captureBracket` does not touch it.

#### Raw EDSDK access (`getProperty`, `setProperty`, `sendCommand`)

Diagnostic ops for finding out what a camera body allows. They pass straight through to
EDSDK with no checks; ids and values are JSON numbers or hex strings (`"0x01000457"`).

| op | args | result |
|---|---|---|
| `getProperty` | `id`, `param?` (0) | `dataType`, `size`, `hex`, `values` (unsigned 32-bit words, when the size is a multiple of 4), `text` (strings) |
| `setProperty` | `id`, `param?`, and `value` (one UInt32) or `hex` (the exact bytes) | `size`, `hex` as written |
| `sendCommand` | `command`, `param?` | `EdsSendCommand(command, param)` |
| `sendStatusCommand` | `command`, `param?` | `EdsSendStatusCommand(command, param)`: 0 = UI lock, 1 = UI unlock |

Some properties answer `EDS_ERR_PROTECTION_VIOLATION` until they are enabled before the
session opens; Canon's manual prints the instruction per property (the focus position
ones are built in). Further ones can be given at start-up, as the manual prints them:
`-Dmohican.camera.enable=<property id>:<inParam>[,...]`. Each is logged with its result
when the session opens.

A refusal fails with `EDSDK_<n>` and the error's name in the message. `sendCommand` can
press the shutter button; a press must be followed by the release (`param` 0).

#### Auto focus

`autoFocus` focuses on a point of the live view.

| arg | meaning |
|---|---|
| `x` | horizontal position, **0..1** across the live view frame |
| `y` | vertical position, **0..1** down the frame |

Fractions, not pixels: the camera's EVF coordinate system is neither the JPEG's
pixel size nor the same across bodies, so mohican reads it and scales for you.
Out-of-range values are rejected rather than clamped.

**Live view must be running** — the AF frame is a live-view concept, and without
EVF there is no coordinate system to place it in. Otherwise you get
`Live view must be running to focus on a point`.

Returns:

```json
{ "focused": true, "code": 0, "reason": null,
  "x": 0.42, "y": 0.61,
  "afResultSignalled": true, "afResultRaw": 0,
  "coordinateSystem": { "width": 1024, "height": 680 },
  "point": { "x": 430, "y": 415 } }
```

Use **`focused`** to drive the UI. It comes from the return code of
`EdsSendCommand(DoEvfAf, ON)`, which is the only signal whose meaning EDSDK
documents. `afResultRaw` is the payload of the `kEdsStateEvent_AfResult` event,
reported verbatim because the API reference lists that event as "not specified" —
its polarity is unverified, so it is exposed rather than interpreted. If it turns
out to be reliable on our bodies, `focused` can start using it.

`status` reports `autoFocusSupported`. Only the `sdk` and `simulate` drivers can
do this; `jni` cannot.

> The simulator deliberately reports failure near the frame edges (outside
> 0.1–0.9) so the UI's failed-focus state is reachable without a camera.

#### Focus position

Record a focus setting as a number and return to it. EDSDK 13.20.10 "Focus Position
Memory"; Canon confirms it on the R8 (and R6 III, R7, R10, R50) with RF lenses. Tested on
an R8 with the RF 100mm F2.8 L MACRO IS USM: near 0, far 4294967295, moves settle in
about 200 ms, and a recorded number restores focus after a new `focusInit`.

| op | args | data |
|---|---|---|
| `focusInit` | — | `{near, far, position, moves[]}` |
| `getFocusPosition` | — | `{position, initialised, near, far}` |
| `setFocusPosition` | `position`, `approach?` (`far` \| `near` \| `none`, default `far`), `overshoot?` (default `0.05`) | `{position, target, approach, initialised, moves[]}` |

Positions are EDSDK's unsigned 32-bit `FocusPosition`, sent as plain JSON numbers
`0..4294967295` (never negative).

- **The lens switch must be on MF.** Canon supports focus position memory only in MF.
- **`focusInit` after every power-on and lens change**: it drives to the near edge and
  registers it, then to the far edge and registers it. `near`/`far` are the positions read
  right after each registration. mohican forgets the edges when the camera disconnects
  (`initialised` goes false); the session refresh after a capture keeps them.
- **`setFocusPosition` arrives from one side** (Canon recommends using it in one direction).
  With `approach: "far"` it first moves `overshoot` × (far − near) past the target on the
  far side, then back to the target; if that point would be past the edge, or the edges
  are not registered, or `overshoot >= 1`, it drives to the far edge itself. `"near"` is the
  mirror image, `"none"` goes straight there. `position` is read back once the lens stopped.
- EDSDK has no "lens finished" signal, so after every move mohican polls `FocusPosition`
  every 100 ms until it reads the same value three times in a row (an unmoved lens only
  after 1 s), up to 10 s (15 s for an edge drive). On an R8 the position reads
  `EDS_ERR_PROPERTIES_UNAVAILABLE` (0x50) before registration and while the lens drives to
  an edge; such a reading means "not yet" and never counts towards the three. If it never
  becomes readable, the wait is the full timeout, logged as a fixed wait, and the op
  carries on. Each change in what the poll reads is logged (`Lens drive to far edge +500 ms:
  …`). Each entry of `moves[]` has `from`, `position`, `settleMs`, `timedOut` and `readable`
  (`position` is null when it never was).

Camera refusals come back as `EDSDK_<n>` with the EDSDK name and hex code in
`errorMessage`; with no session open, `NO_SESSION`. `jni` answers `UNSUPPORTED`; the
simulator has a fake lens (near 0, far 4294967295). `status` reports `lensControlSupported`.

The `sdk` driver enables the focus position properties each time it opens a session, by writing
property `0x01000000` with Canon's magic numbers before `EdsOpenSession`. Each enable is
logged (`Enabled lens property …` or `Enabling lens property … failed: <EDSDK code>`), so
the log shows whether the body accepted them. If fetching the camera ahead of the session
fails, the session is opened the ordinary way and only the lens ops are affected.

#### Photos straight to a file (`takePhotoToFile`, `captureStack`)

For a client that runs on the same PC as mohican (the PCB scanner page). The photo is
written to a path on that PC and never travels over the WebSocket. `takePhoto` +
`getLastImage` save to the card and read it back, which costs a fixed 2.5 s wait, a session
rebuild, a card listing, a download and Base64; these ops skip all of that:

1. `SaveTo` is set to the host (`kEdsSaveTo_Host`) and `EdsSetCapacity` is called (the
   camera refuses to shoot when it thinks the host is full).
2. The shutter is pressed (`PressShutterButton` `Completely_NonAF`, then `OFF`).
3. The camera offers the image with `kEdsObjectEvent_DirItemRequestTransfer`; that item is
   downloaded into the file (`EdsDownload`, `EdsDownloadComplete`).
4. At the end `SaveTo` is set back to what it was, so `takePhoto` + `getLastImage` work as before.

Nothing waits a fixed time: a busy camera (`EDS_ERR_DEVICE_BUSY`) is asked again after
100, 200, … 500 ms, for at most 15 s per command.

| op | args | data |
|---|---|---|
| `takePhotoToFile` | `path`, `liveView?` (`off` \| `keep`, default `off`), `saveTo?` (`host` \| `both`, default `host`) | `{file, bytes, shootMs, transferMs, tempStatus}` |
| `captureStack` | `positions`, `folder`, `prefix?` (default `frame_`), `approach?` (`far` \| `near` \| `none`, default `far`), `settleMs?` (default `0`), `overshoot?` (default `0.05`), `liveView?` (`off` \| `move` \| `keep`, default `off`), `saveTo?` (`host` \| `both`, default `host`) | `{files: [{file, position, reachedPosition, focusMs, shootMs, transferMs, bytes, tempStatus}], totalMs}` |

```json
{ "id": "c-9", "op": "captureStack",
  "args": { "positions": [2147480000, 2147470000, 2147460000],
            "folder": "C:\\ScannerUI\\stacks\\20261221-112016" } }
```

- **`path` / `folder`** must be absolute paths on the PC running mohican. Missing folders are
  created; an existing file is replaced.
- **`captureStack` files** are named `<prefix>NN.jpg`, numbered from `01` in the order of
  `positions`. Per position: move the focus, wait `settleMs`, shoot, save. `approach` and
  `overshoot` (as for `setFocusPosition`) apply to the first move only; later moves go
  straight to their target, because a stack runs in one direction. The lens stays at the
  last position. At most 200 positions; `settleMs` at most 10000.
- **Timings**, all in ms: `focusMs` is the lens move including `settleMs`; `shootMs` runs from
  the shutter command until the camera offers the image (busy retries and exposure included);
  `transferMs` is the download into the file. `reachedPosition` is the focus position read
  back after the move (null if it was not readable). `totalMs` covers the whole op,
  including stopping live view and setting `SaveTo`. Each photo is also logged at INFO:
  `Stack photo 3/8: position … (reached …), focus … ms, shoot … ms, transfer … ms, … bytes, temp status … -> frame_03.jpg`.
- **Live view** (`liveView`): with `off`, live view is stopped before the first photo, stays
  off for the whole series and comes back once at the end, for whoever is still watching
  the stream (the stream itself stays open; it tolerates about 60 s without frames). `move`
  (stack only) brings live view up for each lens move and down again before each shot; use
  it if the lens does not move with live view off. `keep` leaves live view alone and shoots
  with it running.
- **`saveTo: "both"`** also writes each photo to the card.
- **Image quality must be a single JPEG.** The first file the camera offers for a shot is
  saved under the `.jpg` name; a second one (RAW+JPEG) is refused and logged.
- **Errors.** A failing stack reports the photo, e.g. `photo 3 of 8 (position 2147460000): …`;
  files of the photos before it stay on disk. Whatever happens, `SaveTo` is restored and
  live view comes back. Codes: `EDSDK_<n>` for a camera refusal, `NO_TRANSFER` when the
  camera did not offer the image within 30 s of the shutter command, `BAD_PATH` when a
  folder cannot be created, `NO_SESSION`, and `BAD_REQUEST` for bad arguments.

`jni` answers `UNSUPPORTED`. The simulator writes real JPEGs labelled with the focus
position and file name. `status` reports `hostCaptureSupported`.

> Measured on the R8: a stack of 33 photos takes about 42 s with the default arguments;
> per photo about 0.69 s for the focus move, 0.52 s to shoot and 0.06 s to transfer.

##### Faster stacks (optional `captureStack` arguments)

Without any of these, `captureStack` runs exactly as before. With any of them it runs a
second loop that also reports where each photo's time went.

| arg | default | meaning |
|---|---|---|
| `pollMs` | `100` | how often the focus position is read while waiting for the lens to stop (5-1000) |
| `stillReads` | `3` | equal readings in a row that count as stopped (2-10) |
| `overlap` | `false` | command the next lens move as soon as the camera offers the photo, and download while the lens travels |
| `moveAfterShutterMs` | none | command the next lens move this long after the shutter command was accepted, without waiting for the offer. Too short moves the lens during the exposure |
| `shutter` | as set | `efcs`, `mechanical` or `electronic` for the stack (`kEdsPropID_ShutterType`); restored afterwards. The result then has `shutterType` and `previousShutterType` |
| `detail` | `false` | run the second loop with every other value at its default, for a baseline with timing detail |
| `settle` | `true` | `false` sends each shutter command right after the lens move command, without waiting for the lens to stop. Canon's reference does not say whether the camera then waits for the lens, so check the frames. Not with `moveAfterShutterMs` |
| `temp` | `true` | `false` leaves `tempStatus` out and skips its read |
| `downloadDuringNext` | `false` | fetch each photo after the shutter command of the next one, while the camera takes it |

Extra fields per photo: `pressMs` (shutter command accepted), and from the second photo
on `moveCommandMs` (focus position write accepted), `settleWaitMs` (polling until the
lens was judged stopped) and `polls`. `focusMs` runs from the move command to the lens
judged stopped plus `settleMs`; with `overlap` or `moveAfterShutterMs` that span includes
the previous photo's download, so the per-photo sum is no longer the wall time (use
`totalMs`). `tempMs` is the time of the `tempStatus` read. With `settle: false`,
`reachedPosition` is one reading taken when the camera offered the photo,
`positionAtPress` one taken just before the shutter command, and `settleWaitMs` is 0.
With `downloadDuringNext`, `shootMs` of a photo includes the download of the one before.
`liveView: move` cannot be combined with these arguments.

#### Live view

`liveViewStatus` returns `{liveViewSupported, liveViewMjpeg, liveViewJpeg}`. The frames
themselves are **not** carried on this protocol — see below.

### Example: capture

```js
const send = (op, args) => fetch(`${MOHICAN}/mohicanreq`, {
  method: 'POST', headers: { 'Content-Type': 'application/json' },
  body: JSON.stringify({ type: 'CAMERA_COMMAND', value: { id: nextId(), op, args } }),
});

// with a Map<id, {resolve, reject}> filled in by your CAMERA_RESULT handler:
await call('takePhoto');
const { name, data } = await call('getLastImage');   // data is base64 JPEG
```

Compare with v1, which needs a five-state machine plus a watchdog because nothing
correlates a push to a request.

---

## 4. Live view

Live view is served over **plain HTTP**, not the WebSocket — a JSON channel cannot carry
15 fps of JPEG without wrecking it.

| endpoint | content type | use |
|---|---|---|
| `GET /api/camera/liveview.mjpg` | `multipart/x-mixed-replace; boundary=frame` | everything except iOS |
| `GET /api/camera/liveview.jpg` | `image/jpeg` | one frame; poll for iOS Safari |

### Reading the stream

The browser renders MJPEG natively — no decode loop, no canvas:

```jsx
<img src="https://localhost:8008/api/camera/liveview.mjpg"
     crossOrigin="anonymous" />
```

Setting `src` opens the stream and starts live view on the camera. Clearing it
(`img.src = ""`) closes the connection, which is what releases the session. There is no
"stop" command — the HTTP connection *is* the session handle.

`crossOrigin="anonymous"` is needed only if you want to sample pixels (the reference
component does, to detect a frozen feed). CORS is already open for the dp-3 origins.

### iOS Safari

iOS paints only the first frame of an MJPEG stream and never refreshes. Detect it and
poll the single-frame endpoint instead:

```js
const isIOS = /iPad|iPhone|iPod/.test(navigator.userAgent) && !window.MSStream;
setInterval(() => { img.src = `${base}/api/camera/liveview.jpg?t=${Date.now()}`; }, 200);
```

### Behaviour worth knowing

- **Sessions are ref-counted.** Several tabs share one EDSDK live view; the camera only
  leaves EVF mode when the last viewer disconnects.
- **~15 fps**, deliberately capped so one tab does not eat a core.
- **The first ~2 s produce nothing.** EDSDK needs a moment after EVF output flips to PC.
  The `.jpg` endpoint answers `204 No Content` during that window — not an error.
- **Capture interrupts it.** `takePhoto` pauses live view for the shot, and reading the
  card requires a session refresh, after which live view is restored automatically. Expect
  a visible blip.
- **`503` means the active driver has no live view** — i.e. `jni` is selected. Check
  `liveViewSupported` from `status` before offering the control.
  The `.mjpg` stream also answers `503` when the camera would not start live view.
- **The stream has no time limit.** It ends when the viewer disconnects, when the camera
  gives no frame for ~60 s, or when Mohican stops; reconnect when it ends. At most 16
  streams at once; one more is refused.
- **Stop the stream when the tab is hidden.** Otherwise a backgrounded tab keeps decoding
  frames and holding the session. The reference component does this on `visibilitychange`.

Reference implementation: `frontend/src/components/frontend/oldui/bom/CanonLiveView.jsx` in dp-3.

---

## 5. v1 protocol — `CANON_*` (legacy)

Still supported, unchanged. Documented so existing code stays readable.

**Commands** (client → mohican)

| type | value | effect |
|---|---|---|
| `INIT_CAMERA`, `CANON_OPEN_SESSION`, `CANON_CLOSE_SESSION`, `CANON_REINITIALIZE` | — | session lifecycle |
| `CANON_TAKE_PHOTO` | — | replies `CANON_PHOTO_STATUS` |
| `CANON_GET_IMAGE_INFO` | — | replies `CANON_GET_IMAGE_INFO` |
| `CANON_GET_IMAGE` | filename | replies `CANON_GET_IMAGE` or `CANON_GET_IMAGE_ERROR` |
| `CANON_GET_LAST_IMAGE` | — | same |
| `CANON_FORMAT` | — | erases the card |
| `CANON_GET_ALL_SETTINGS` | — | pushes all four `*_OPTIONS` |
| `CANON_GET_ALL_CURRENT_SETTINGS` | — | pushes all four `*_CURRENT` |
| `CANON_GET_ALL_{ISO,APERTURE,SHUTTERSPEED,QUALITY}` | — | pushes one `*_OPTIONS` |
| `CANON_GET_CURRENT_{…}` | — | pushes one `*_CURRENT` |
| `CANON_SET_{ISO,APERTURE,SHUTTERSPEED,QUALITY}` | int | no reply |
| `CANON_SET_FOCUS_STACKING` | object | no reply |

**Pushes** (mohican → client)

`CANON_PHOTO_STATUS` (`"OK"` / `"ERROR: <n>"`), `CANON_GET_IMAGE_INFO` (`String[]`),
`CANON_GET_IMAGE` (`{name, data}`), `CANON_GET_IMAGE_ERROR` (string),
`CANON_{ISO,APERTURE,SHUTTERSPEED,QUALITY}_OPTIONS` (`String[]` of `"<n>:<label>"`),
`CANON_{…}_CURRENT` (one `"<n>:<label>"`).

### Known sharp edges

- **No correlation.** A `CANON_GET_IMAGE` push cannot be tied to the request that caused
  it. Clients must run a state machine and time each step out.
- **`CANON_SET_*` never replies.** Success is indistinguishable from a dropped message.
- **A current-value string starting with `camera`** means the driver could not read the
  property. `CANON_GET_ALL_CURRENT_SETTINGS` silently skips those, so the client sees
  nothing at all rather than an error.
- **`CANON_SET_*` and friends are fire-and-forget.** Nothing tells you the camera accepted
  the value; you have to read it back with `CANON_GET_CURRENT_*`.

---

## 6. Threading

Every command is handed to a worker and the delivering thread returns immediately.
There is **one single-threaded worker per category**:

| worker | handles |
|---|---|
| `mohican-motion` | `GOTO`, `GOTO_PCB`, `BRAKE`, `HOME`, `ZERO`, `SET_POSITION`, `SET_SPEED`, `SET_ACCELERATION`, `SET_CURRENT`, `SET_MIN_MAX_POSITION`, `SET_PCB_POSITION`, `SET_PLANKJE_POSITION`, `POSITION_TIMEOUT` |
| `mohican-camera` | everything `CANON_*`, `CAMERA_*` and `INIT_CAMERA` |
| `mohican-device` | `MESSAGE`, `GET_VERSION`, anything unrecognised |

Two properties this buys, both of which matter:

- **Order is preserved within a category.** Each is a single thread, never a pool — a
  `GOTO` followed by a `BRAKE` executes in that order. Sending 30 motion commands
  concurrently still runs them one at a time, in arrival order.
- **Categories cannot block each other.** A capture takes seconds; motor commands run
  on their own thread and are unaffected.

`BRAKE` is safe to queue because motion handlers do not block on movement —
`MotorController.goTo()` appends a string to the serial writer's queue and returns.
**If a motion handler is ever made blocking, this has to be revisited**, since `BRAKE`
would then sit behind the move it is meant to stop.

v1 and v2 deliberately share the camera worker: they drive the same driver, and on
separate threads a `CANON_TAKE_PHOTO` could interleave with a v2 `getLastImage`
mid-operation.

Queues are unbounded — a command is never silently dropped. Depth past 50 is logged as
a warning, which in practice means a handler is wedged.

---

## 7. Integrating into dp-3

1. **Live view first — it is independent.** `CanonLiveView.jsx` already exists and is
   mounted in `ProjectStepTakeFoto.js` and `ProtoFotoView.js`. It needs no protocol work;
   it just needs mohican running with a driver that supports it.
2. **Gate the control on capability**, not on connection: `status` → `liveViewSupported`.
   With `jni` selected the endpoints answer `503`.
3. **New UI on v2.** Build a small client that keeps a `Map<id, promise>` and resolves it
   from the `CAMERA_RESULT` handler, then `await call('takePhoto')`. The existing
   `withImageTaking.js` state machine exists only to work around v1's lack of correlation.
4. **Leave v1 alone** while migrating. Both protocols hit the same driver, so a v2 screen
   and the current protofoto page can coexist against one mohican.
5. **Surface the driver.** `CAMERA_EVENT`/`driverChanged` fires whenever it changes,
   including from the mohican window, so dp-3 can show which driver is live without polling.

### Settings values are driver-specific

The integer in a settings option means different things on `sdk` and `jni`. Re-read
`getSettings` after `selectDriver` and never persist those integers as if they were
portable — store the label if you need to remember a choice across drivers.
