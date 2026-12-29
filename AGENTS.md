# IDN Mock Receiver: agent instructions

A mock IDN laser DAC with a viewer, in Clojure 1.12 and cljfx. See README.md for
the layout and commands. Always add a platform alias (`:mac`, `:mac-arm`, `:win`,
`:linux`) to any command that loads JavaFX.

- **Specs:** `docs/IDN-Hello-2022-03-27-draft.pdf` and `docs/ILDA-IDN-Stream-rev002.pdf`,
  with Markdown copies beside them (`.md`) to read and search; `#sec-6-3-3` is
  §6.3.3. The PDF is authoritative.
  A rule or field cites its section ("Hello §6.3.3", "Stream §2.2"); check the
  section says it before you cite it.
- **Outside oracles:** `test-resources/idn-reference/` and the literals in
  `idn-mock.reference-test` come from other people's IDN software and hardware.
  Don't edit, regenerate or loosen them to make a test pass: stop and report.
- **Own words:** `idn-mock.wire` and `idn-mock.hello` read and write with their
  own constants, as the specs give them, never laser-show's. That keeps the mock
  an independent check on laser-show's encoder. `:interop` may require
  laser-show; `src/` and `test/` never do.
- **The window** (`idn-mock.viewer`) shows an `idn-mock.session`, which holds
  the rig, the scene and the recording without any UI: put behaviour there,
  and test it there. It reads each unit's `:streams` atom on the FX pulse;
  cljfx state holds the units, the scene and which streams exist. Don't put
  frames through cljfx state, and call what waits for threads (starting and
  stopping units) with `session/do!`, never on the FX thread.
- **Tests** on loopback, free ports, waits bounded by deadlines (`wait-for!`,
  `quiet?`), never fixed sleeps. The viewer is checked with the `:snapshot` PNG.
- **Comments** say why, not what.
- **Add-ons:** `idn-mock.unit.api` is the only namespace an add-on's code may
  require. A change to it, to the kind contract, the descriptor, the
  recording hook or the replay events updates `docs/ADDONS.md` in the same
  commit. §7 of the guide is `test/idn_mock/toy_kind.clj` (`addons-test`
  checks it). Device-specific kinds live in add-ons, not here.
- **Latency:** a unit's receiving path (packet → reply → `:streams`) and
  the live feed are hot: no per-sample laziness, closures, map
  destructuring, reflection or boxed maths, nothing slow under a lock,
  nothing waiting on a timer that a socket or queue could wake. Measure with
  `clj -M:<platform>:latency` before and after a change to `wire`,
  `receiver`, `units`, `unit.api`, `sim.live` or the viewer's watch, and say
  what it showed in the commit, with the allocation scorecard
  (`idn-mock.scorecard-test`): lower a baseline in the commit that claims
  the gain, never raise one without saying why.
- **Boxing:** every file in `src/` and `gpu/` sets `*warn-on-reflection*`
  and `*unchecked-math* :warn-on-boxed` after its `ns` form, and
  `clj -M:<platform>:sim:reflection` passes: no reflection, no boxed maths,
  no `bit-test` and no comparison of three numbers (both box silently).
