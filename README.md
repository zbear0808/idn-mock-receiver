# IDN Mock Receiver

A mock ILDA Digital Network (IDN) laser DAC in Clojure. It answers IDN-Hello
discovery like a real unit, receives IDN-RT streams, checks them against the
IDN-Hello and IDN-Stream rules, and shows each channel's newest frame in a
window.

![The viewer: two channels from one sender, after a scan](docs/images/viewer.png)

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
clj -M:<platform>:run                       # 0.0.0.0:7255, a window per channel
clj -M:<platform>:run --name "Bench" --services Left,Right
clj -M:<platform>:run --headless            # no window: a status line a second
```

`<platform>` is `mac`, `mac-arm`, `win` or `linux` (the JavaFX build). The
packaged app takes the same options.

In laser-show, **Scan** finds it (on macOS the broadcast scan reaches a mock on
the same machine), or add an IDN projector at its address and port 7255.

## What it does

Following [IDN-Hello](docs/IDN-Hello-2022-03-27-draft.pdf) (draft 2022-03-27)
and [IDN-Stream](docs/ILDA-IDN-Stream-rev002.pdf) (revision 002):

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
  (`idn-mock.wire/check`). The viewer shows each channel's last problems.

![A sender breaking the rules beside one that fell silent](docs/images/viewer-problems.png)

*Right: a sender whose frames start on a lit sample. Left: a sender that
stopped; a second later its link timed out and its channel went dark.*

## Test

```bash
clj -M:<platform>:test                      # decoder, rules, Hello replies, receiver, the viewer (headless)
clj -M:<platform>:test -n idn-mock.viewer-test   # just the UI tests
clj -M:<platform>:test:screenshots          # retake the README's screenshots into docs/images
clj -M:<platform>:test:interop              # laser-show's driver and Scan against the mock
clj -M:<platform>:test:interop:dev:snapshot out.png   # the viewer, headless, as a PNG
clj -M:kondo --lint src test interop dev --parallel --fail-level warning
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
  `b1e9aa6a`; `fragmented-frames-arrive-whole-test` keeps it so.
- Names from discovery keep their zero padding, and a unit reached on two
  interfaces is listed twice.

laser-idn-project's tests use this receiver as their loopback DAC, through a
git dependency pinned to a commit.

## Layout

| Namespace | What | From laser-idn-project |
|---|---|---|
| `idn-mock.wire` | IDN-RT and IDN-Stream decoding, connections and channels, the rules, `points` → `[x y r g b]` | grew from `test/laser_show/idn/fake_dac.clj` |
| `idn-mock.hello` | Ping, client group, scan, service map and acknowledgement replies | new: the app has only the client side |
| `idn-mock.receiver` | The UDP socket, the replies, the link timeout, the newest frame per `[address port channel]` | `fake_dac.clj` (receiver, waits), extended |
| `idn-mock.render` | Draw a frame on a JavaFX Canvas | `src/laser_show/views/components/preview.clj` (`draw-preview`) |
| `idn-mock.viewer` | The cljfx window, a canvas per channel on the FX pulse | after `views/components/clock_view.clj` |
| `idn-mock.main` | The command line | new |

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
