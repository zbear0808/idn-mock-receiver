# IDN Mock Receiver

A mock ILDA Digital Network (IDN) laser DAC in Clojure, or a whole rig of
them. It answers IDN-Hello discovery like a real unit, receives IDN-RT
streams, checks them against the IDN-Hello and IDN-Stream rules, and shows
what each DAC draws: in 3D, as beams in haze, or flat, as a scope.

![The window in 3D: three DACs, one selected](docs/images/window-3d.png)

It grew out of [laser-idn-project](https://github.com/zbear0808/laser-idn-project)'s
loopback fake DAC (`test/laser_show/idn/fake_dac.clj`).

## Download

Each push to `main` builds, for Windows x64, macOS (Apple Silicon and Intel)
and Linux x64:

- a self-contained app with its own Java runtime (`.zip` or `.tar.gz`)
- a standalone JAR (`java -jar …`, Java 25)

They are under the Actions tab, and attached to a release for each `v*` tag.
The apps aren't signed: on macOS, right-click the app and choose Open the first
time.

## Run

```bash
clj -M:<platform>:run                       # the window, with the DACs it had last time
clj -M:<platform>:run --headless            # no window: a status line a second
```

`<platform>` is `mac`, `mac-arm`, `win` or `linux` (the JavaFX build). The
packaged app takes the same options.

### The window

The first time, it has eight IDN lasers, "Laser 1" to "Laser 8" on ports 7255
to 7262, in a row that is the same left and right. A broadcast scan finds
Laser 1 only (below); add the others in the sender by address and port.

- **DACs, on the left.** `+` adds one, of any kind that's loaded, on the next
  free port. Click one for its settings. Cmd/Ctrl-D duplicates it, Delete
  removes it. The dot is grey while it waits, green while it receives, amber
  when the sender breaks a rule, red when it couldn't start (its settings
  say why).
- **Settings, on the right.** The buffer changes at once. A name, a port or
  outputs apply with Enter, and restart that DAC only. Projector places it in
  the 3D view; Details has the counts, formats and rule breaks.
- **3D or Scope.** Every output has a projector in 3D, in a row turned in
  towards the middle to begin with.
  Drag one to move it, with Alt along the floor, with the right button to aim
  it; Cmd/Ctrl-Z undoes. Drag anywhere else to orbit, with Shift to pan, and
  scroll to zoom. It draws as many frames as the GPU can, up to 60 a
  second. Without a GPU it can use, the window shows Scope. In Scope,
  double-click a picture to see it alone.
- **Record** writes what the DACs receive to `~/IdnMock/recordings`, and then
  offers to render it to a video from where the 3D view looks (with ffmpeg;
  PNGs without). The DACs are fixed while it records.

The window keeps its DACs, projectors and haze in `~/IdnMock/rig.edn`, a
[scene file](docs/scenes/example.edn) with the units added; "⋯" opens and
saves others. The options below that say which units there are, or change
them, are for one run and leave that file alone.

![Scope: two units, one with two channels](docs/images/viewer-units.png)

### Several units

A rig has a DAC per projector. One mock can be several units, each with its
own name, unit ID, services and port:

```bash
clj -M:<platform>:run --units 4                       # "IDN Mock 1" ... "IDN Mock 4" on 7255-7258
clj -M:<platform>:run --unit Left --unit Centre=Beam,Graphics --unit Right@7300
```

They share one address, on their own ports. IDN-Hello servers listen on
7255 so that scans find them, and may run on other ports too (Hello §7.1),
so a broadcast scan finds the unit on 7255 only. laser-show's Scan asks port
7255 (scan and service map), so add the other units as IDN projectors by
address and port. Its Check address (laser-idn-project `533c273e`,
`hello/check-unit`) unicasts the scan and service map requests to the
projector's own port, so a unit on another port does get Hello requests
once it is added.

A unit won't share a port: if another program has it, the unit says so in
the window and the others go on; `--headless` stops.

### Buffer

```bash
clj -M:<platform>:run --buffer 20
```

gives each IDN channel a buffer of 20 ms, as a DAC would have, and shows in
its Details (and with `--headless`) how much was left when the last frame
came, how often it has run dry, the share of the time it was dry, and the
frames dropped because it was full. The window's Buffer field changes the
size while a sender streams, and the counts start over;
`--unit-options '{:buffer-ms 50}'` sets one unit's.

The first frame waits that long, then the frames play one after another, so
a frame may come up to 20 ms late, at any frame rate. When nothing is left
to play it has run dry, and the next frame waits 20 ms again. The window
shows what the buffer plays (`idn-mock.buffer`), as a DAC would: too small a
buffer freezes on a frame and then jumps, one that is big enough is smooth
and that much later. The recording keeps each frame as it arrived, and
acknowledgements don't report the buffer.

`clj -M:<platform>:buffer-bench` measures the size a machine or a network
needs (`dev/buffer_bench.clj`).

### Recording

```bash
clj -M:<platform>:run --units 2 --record show.idnrec
```

writes every stream datagram each unit receives, with when it arrived, for
the simulator to replay (`idn-mock.record`, `idn-mock.sim.playback`). `--scene FILE` starts the units a
simulator scene names ([docs/scenes/example.edn](docs/scenes/example.edn)).

### Add-ons

Add-on jars bring other kinds of DAC: units that run beside the IDN ones,
in the same window, recordings and simulator. Put a jar in
`~/IdnMock/addons` (or pass `--addon FILE.jar`) and start its units with
`--unit KIND:NAME[@PORT]`:

```bash
clj -M:<platform>:run --addon acme.jar --unit acme/thing:Bench --unit Left
```

[docs/ADDONS.md](docs/ADDONS.md) is the guide to writing one: the kind
contract, the descriptor, recording and replay, installing, what each
failure message means, testing, a complete minimal kind, and how to keep a
kind fast.

In laser-show, **Scan** finds it (on macOS the broadcast scan reaches a mock on
the same machine), or add an IDN projector at its address and port 7255.

## What it does

Following [IDN-Hello](docs/IDN-Hello-2022-03-27-draft.md) (draft 2022-03-27)
and [IDN-Stream](docs/ILDA-IDN-Stream-rev002.md) (revision 002; the PDFs sit beside them):

- **Discovery and management:** answers ping, client group (get; set isn't
  supported), scan and service map requests from the port they came to
  (Hello §3, §4, §7.1).
- **IDN-RT:** channel messages with and without acknowledgement, graceful
  close with and without, and abort (Hello §6). Acknowledgements carry the
  result code, the input and pipeline events since the last one and the open
  channels (§6.3.3). A sender that is silent for a second loses its connection
  and its channels go dark (§7.2).
- **IDN-Stream:** channels opened by a routed configuration and closed by
  Close; the tag dictionary (Stream §3.4) including precision, void suffix
  words, modifiers, hints (colour scale, shutter) and intensity; frames, whole
  or reassembled from fragments (§2.1, §6.2).
- **Checks:** every datagram against the rules: sequence numbers, sizes,
  timestamps, configuration presence, resend and change rate, SDM/SCM, chunk
  types per service mode, fragments, frame contents and reserved bits
  (`idn-mock.wire/check`). The window shows each channel's last problems.
- **Queries for tests:** the decoded messages, the frames, the senders and
  which of them closed gracefully (`idn-mock.receiver/closed-senders`), and
  the violations, each optionally since a time.

![A sender breaking the rules beside one that fell silent](docs/images/viewer-problems.png)

*Right: a sender whose frames start on a lit sample. Left: a sender that
stopped; a second later its link timed out and its channel went dark.*

## Test

```bash
clj -M:<platform>:test                      # decoder, rules, Hello replies, receiver, units, the viewer (headless)
clj -M:<platform>:test -n idn-mock.viewer-test   # just the UI tests
clj -M:<platform>:test:screenshots          # retake the README's screenshots into docs/images
clj -M:<platform>:test:interop              # laser-show's driver and Scan against the mock
clj -M:<platform>:latency                   # the mock's own latency and throughput, IDN and an add-on kind
clj -M:<platform>:test -n idn-mock.scorecard-test   # bytes the hot path allocates a call, against its baseline
clj -M:<platform>:sim:reflection            # no reflection or boxed maths in src/ and gpu/
clj -M:<platform>:perf                      # a REPL with clj-async-profiler and clj-java-decompiler
clj -M:<platform>:test:interop:dev:snapshot out.png   # the viewer, headless, as a PNG
clj -M:kondo --lint src test gpu gpu-test interop dev --parallel --fail-level warning
clj -T:build uber :platform :<platform>     # target/idn-mock-receiver-<version>-standalone.jar
```

The UI tests run on JavaFX's headless platform (`-Dglass.platform=headless
-Dprism.order=sw`, set by `:test`): no window opens and no display is needed.
They drive the real viewer, read its canvases' pixels, and save the README's
screenshots to `target/screenshots` on every run (CI keeps them as an artifact).

`:interop` needs [laser-idn-project](https://github.com/zbear0808/laser-idn-project)
checked out next to this repo.

### What it found in laser-show

- With fragmentation on (off by default), laser-show wrote a frame chunk
  header into every sequel fragment as well as the first. The specs split the
  chunk (header and samples) across the fragments (Stream §2.1, §6, §6.2), so
  a receiver read those octets as samples. Fixed in laser-idn-project
  `b1e9aa6a`; laser-show has since dropped application-layer fragmentation
  (`d444f398`), as Stream §6.2 advises.
- Names from discovery kept their zero padding (fixed in `84582845`: a
  name ends at its first 0x00, Hello §4.1.2), and a unit reached on two
  interfaces was listed twice (fixed in `406cb4b5`: each unit and address
  once).

laser-idn-project's tests use this receiver as their loopback DAC, through a
git dependency pinned to a commit (`io.github.zbear0808/idn-mock-receiver`,
sha `67dfdc7` in its `deps.edn`). There the mock is an outside oracle: a
failing test is no reason to move the pin, and a deliberate move carries an
`Oracle-change:` commit trailer (its AGENTS.md, Outside Oracles).

## Layout

| Namespace | What | From laser-idn-project |
|---|---|---|
| `idn-mock.wire` | IDN-RT and IDN-Stream decoding, connections and channels, the rules, `points` → `[x y r g b]` | grew from `test/laser_show/idn/fake_dac.clj` |
| `idn-mock.hello` | Ping, client group, scan, service map and acknowledgement replies | new: the app has only the client side |
| `idn-mock.receiver` | The UDP socket, the replies, the link timeout, the newest frame per `[address port channel]` | `fake_dac.clj` (receiver, waits), extended |
| `idn-mock.buffer` | A channel's buffer, in ms: how much is in it, how often it runs dry | new |
| `idn-mock.units` | Several units as one rig, on consecutive ports | new |
| `idn-mock.rig` | The units while the app runs: added, changed and removed one at a time | new |
| `idn-mock.session` | What the window works on: the rig, its projectors, the recording, the kept setup ([the plan](docs/plans/window/00-overview.md)) | new |
| `idn-mock.unit.api`, `idn-mock.kinds`, `idn-mock.idn` | Unit kinds: the contract add-ons write to, the registry, the built-in `:idn` | new |
| `idn-mock.addons` | Add-on jars: the add-ons folder, `--addon`, the classpath ([docs/ADDONS.md](docs/ADDONS.md)) | new |
| `idn-mock.record` | The recording file: every unit's stream datagrams, as they arrived | new |
| `idn-mock.sim.replay`, `idn-mock.sim.playback` | An IDN unit's records back into each projector's frames, routed as the units routed them; a whole recording through each unit's kind | new |
| `idn-mock.sim.scene` | The simulator's scene file: haze, camera, projectors and the units that feed them | new |
| `idn-mock.sim.gizmo` | Taking hold of projectors in the 3D view | new |
| `idn-mock.sim.optics` | A sample's beam: zone, scan angles, pose; the camera's matrices | new |
| `idn-mock.sim.track`, `idn-mock.sim.beams` | Each shutter window's samples, cut into beam steps with their light | new |
| `idn-mock.sim.film` | A recording and a scene to each video frame's beams | new |
| `idn-mock.gpu`, `idn-mock.sim.render` (`gpu/`) | WebGPU without a window (jWebGPU), and the beams in haze on it | new |
| `idn-mock.sim.light` | Laser colours, the haze's phase function, the galvos' response | new |
| `idn-mock.sim.live` | What the units receive, as frame events, live | new |
| `idn-mock.sim.video`, `idn-mock.sim.preview`, `idn-mock.sim.main` (`gpu/`) | Frames to ffmpeg or PNGs; the live preview; `sim render`, `sim preview` | new |
| `idn-mock.sim.timeline` | A projector's scanner: which point it draws when (Stream §3.3, §6.2) | new |
| `idn-mock.render` | Draw a frame on a JavaFX Canvas | `src/laser_show/views/components/preview.clj` (`draw-preview`) |
| `idn-mock.viewer` | The cljfx window: the DACs, 3D or a canvas per channel on the FX pulse, the settings | after `views/components/clock_view.clj` |
| `idn-mock.main` | The command line | new |

## Simulator (in progress)

Lasers placed in 3D, drawing what was streamed to the mock, rendered in haze
on the GPU (WebGPU: Metal on macOS, DX12 or Vulkan elsewhere) to a video:

```bash
clj -M:<platform>:run --host 127.0.0.1 --scene docs/scenes/example.edn --record show.idnrec
clj -M:demo docs/scenes/example.edn 10        # or stream from laser-show; another terminal
clj -M:<platform>:sim render --scene docs/scenes/example.edn --recording show.idnrec --out show.mp4
clj -M:<platform>:sim:gpu-test                # the GPU's tests, on this machine
```

![Four projectors drawing circles: cones in the haze](docs/images/sim-cones.png)

The window's 3D view is the same renderer. To follow a scene file as you
edit it instead, watch it live while a sender streams:

```bash
clj -M:<platform>:sim preview --scene docs/scenes/example.edn --host 127.0.0.1
```

It starts the scene's units, and redraws the scene when its file is saved.
Drag to orbit, scroll to zoom, shift-drag to pan; C goes back to the
scene's camera, O hides the overlay, P copies the camera as EDN. It renders
at most 60 frames a second; `--max-fps 0` renders as fast as it can, and
the status line shows what a frame costs, the scanners' part and the GPU's.

![The live preview: beams, projector markers and their scan edges](docs/images/sim-preview.png)

The scene ([docs/scenes/example.edn](docs/scenes/example.edn)) places each
projector, says which unit and service feed it, its scan angles, zone,
power and beam, and the haze and the camera. Each projector's scanner plays
the frames as Stream §3.3 and §6.2 say (repeat, Once, hidden moves, sample
timing); each instant of its beam adds the light the haze scatters towards
the camera. `render` needs ffmpeg for a video (x264 veryfast by default;
`--encoder videotoolbox` uses macOS's hardware encoder), and writes PNGs
without it.
The haze drifts and scatters forward, the lines are their wavelengths'
colours, the galvos have a response time, the camera a shutter (rolling,
if wanted). The plans, and what's left, are in
[docs/plans/simulator](docs/plans/simulator/00-overview.md).

## Not yet

- Wave samples (chunk type 0x01, continuous mode) are accepted but not drawn.
- Colours other than the ISP-DB25 red, green and blue (638, 532, 460 nm) are
  read but not drawn; Break (multi-head) octets are skipped.
- Setting the client group mask; duplicate packets aren't discarded; link
  quality and latency are reported as unknown.
- Dynamic tags, chunk types and service modes (all disabled by default).

## Licence

GPL-3.0, the same as laser-idn-project: see [LICENSE](LICENSE).

`test-resources/idn-reference/` holds seven datagrams cut from the Uni Bonn
Wireshark traces, copied unchanged from laser-idn-project; its README gives
the source. `docs/` holds the IDN specifications, © International Laser Display
Association. Neither is covered by this repo's licence.
