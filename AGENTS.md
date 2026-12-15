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
- **The viewer** reads the receiver's `:streams` atom on the FX pulse; cljfx
  state holds only which streams exist. Don't put frames through cljfx state.
- **Tests** on loopback, free ports, waits bounded by deadlines (`wait-for!`,
  `quiet?`), never fixed sleeps. The viewer is checked with the `:snapshot` PNG.
- **Comments** say why, not what.
