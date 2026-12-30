# Add-ons

An add-on is a `.jar` that adds **unit kinds** to the mock: kinds of DAC
other than IDN. The mock loads every add-on in its add-ons folder when it
starts. Their units then run in the same rig as the IDN ones. They show in
the same window, are recorded to the same file, and the simulator replays
and renders them.

The mock checks the software that streams to it. So a kind should decode
what it receives with its own code, written from the device's
documentation, not by reusing the sender's encoder: a decoder copied from
the encoder shares the encoder's bugs.

A worked example is in the mock's own tests: `test/idn_mock/toy_kind.clj`,
§7 below.

## 1. Quick start

```
acme-mock-addon/
├── deps.edn
├── build.clj
├── resources/idn-mock-addon.edn     ; the descriptor (§3)
├── src/acme/mock/unit.clj           ; the kind (§2, §7)
└── test/acme/mock/unit_test.clj
```

`deps.edn` keeps the mock out of `:deps`. The mock provides Clojure and
itself at run time:

```clojure
{:paths ["src" "resources"]
 :deps {}
 :aliases
 {:dev {:extra-deps {org.clojure/clojure {:mvn/version "1.12.4"}
                     idn-mock/idn-mock {:local/root "../idn-mock-receiver"}}
        :jvm-opts ["-Djavafx.enablePreview=true" "-Djavafx.suppressPreviewWarning=true"
                   "--enable-native-access=ALL-UNNAMED"]}
  ;; one per platform, copied from the mock's deps.edn: JavaFX for the window
  :mac-arm {:extra-deps {org.openjfx/javafx-base$mac-aarch64 {:mvn/version "28-ea+11"}
                         org.openjfx/javafx-controls$mac-aarch64 {:mvn/version "28-ea+11"}
                         org.openjfx/javafx-graphics$mac-aarch64 {:mvn/version "28-ea+11"}
                         org.openjfx/javafx-swing$mac-aarch64 {:mvn/version "28-ea+11"}}}
  :test {:extra-paths ["test"]
         :extra-deps {io.github.cognitect-labs/test-runner {:git/tag "v0.5.1" :git/sha "dfb30dd"}}
         :main-opts ["-m" "cognitect.test-runner"]}
  :build {:deps {io.github.clojure/tools.build {:mvn/version "0.10.6"}}
          :ns-default build}}}
```

`:dev` puts the mock on the classpath, for running the add-on from its
sources and for its tests. `:local/root` can be a checkout of
idn-mock-receiver, as here, or the mock's standalone jar
(`{:local/root "path/to/idn-mock-receiver-1.0.0-standalone.jar"}`, from the
releases). Building the add-on's jar needs only `:build`.

`build.clj` copies the sources into a jar. It doesn't compile them, and it
doesn't build an uberjar:

```clojure
(ns build
  (:require [clojure.tools.build.api :as b]))

(def jar-file "target/acme-mock-addon-0.1.0.jar")

(defn jar [_]
  (b/delete {:path "target"})
  (b/copy-dir {:src-dirs ["src" "resources"] :target-dir "target/classes"})
  (b/jar {:class-dir "target/classes" :jar-file jar-file}))
```

```bash
# The mock with the add-on straight from its sources, no jar: the mock
# finds the descriptor on the classpath
clj -M:dev:mac-arm -m idn-mock.main --unit acme/thing:Bench@4000 --unit Left

clj -M:dev:mac-arm:test              # the add-on's tests (§6)
clj -T:build jar                     # target/acme-mock-addon-0.1.0.jar
```

Then install the jar (§5) and run the packaged mock.

## 2. The kind

A kind is a map held in a var. **The only mock namespace an add-on's
`src/` may require is `idn-mock.unit.api`.** Its docstring is the contract,
in short, and the rest of the mock can change at any time. Your tests may
use more of the mock (§6).

```clojure
(def kind
  {:id :acme/thing                   ; qualified, unique; :idn is the built-in
   :name "Acme Thing"                ; in the window and in errors
   :defaults {:port 4000}            ; under each unit's own options
   :ports (fn [opts] [[:udp (:port opts)]])
   :start! start!                    ; (fn [opts] unit)
   :stop! stop!                      ; (fn [unit])
   :status status                    ; (fn [unit] "one line")
   :stream-label stream-label        ; (fn [key state] "a caption's first line")
   :replay {:step step :idle idle :finish finish}})   ; §4
```

| Key | Needed | What |
|---|---|---|
| `:id` | yes | A qualified keyword that no other kind has. `:idn` is taken |
| `:name` | yes | The kind's name. An unnamed unit is named after it: "Acme Thing 1", "Acme Thing 2" |
| `:start!` | yes | Binds the unit's sockets, starts its threads and returns the unit (below). It throws if it can't, for example when a port is taken. The rig then stops the units it has already started and reports `Unit "Bench" didn't start on port 4000: …` |
| `:stop!` | yes | Closes the unit's sockets and joins its threads, with bounded joins |
| `:ports` | yes | Every `[:udp n]` or `[:tcp n]` the unit will bind, worked out from its options. The rig checks the whole plan for clashes before anything binds. Port 0 means a free port, which can't clash |
| `:status` | yes | The unit's line in the window's Details and in `--headless`. The window calls it on every frame it draws while they show (about 60 times a second), `--headless` once a second: keep it cheap, reading atoms, not decoding |
| `:defaults` | no | The options a unit has when its spec doesn't give them. Give each default once, here |
| `:stream-label` | no | The first line about a stream in Details. The default is `(pr-str key)` |
| `:brief` | no | A shorter status, shown in the simulator preview's line. The default is `:status` |
| `:totals` | no | `(fn [units] "…")`: your kind's part of `--headless`'s first line when there are several units |
| `:waiting` | no | The text on a unit's canvas before any stream arrives. The default is "Waiting for frames" |
| `:options` | no | Your kind's own options, for the window to show as fields (below). Without it they can still be given in a spec |
| `:set-option!` | with a `:live?` option | `(fn [unit key value])`: change a `:live?` option of a running unit. Called on the window's thread: set an atom, don't wait |
| `:replay` | for recordings | §4. Without it, recordings keep your units' records but replay none of them |

`idn-mock.unit.api/kind-problems` gives what's wrong with a kind map, and
the loader reports the same problems (§5).

### The options `:start!` gets

A unit's options are its spec merged over your `:defaults`. They come from
`--unit` (§5) or a scene. They include:

| Key | What |
|---|---|
| `:name` | The unit's name, unique in the rig |
| `:host` | The address to bind: the mock's `--host`, `0.0.0.0` by default |
| `:port` | The spec's port. Otherwise the port after the previous unit of your kind, or `:defaults`' `:port` for the first. Port 0 stays 0 |
| `:services` | The unit's laser outputs, `[{:id 1 :name "Laser" :default? true} …]` |
| `:on-record` | The recording hook (§4), or nil |
| `:kind` | Your `:id` |

A spec can carry any other key, such as `:serial`, for your kind to read.
On the command line they follow the unit, as an EDN map
(`--unit acme/thing:Bench --unit-options '{:serial 512345}'`); in a scene
they are the `:unit`'s `:options` (§5).

`:options` describes them, in the order the window shows them:

```clojure
:options [{:key :serial :label "Serial" :type :int :min 1 :default 391234 :unique? true}
          {:key :key-table :label "Key table" :type :file :hint "A table file; the mock's own without one"}
          {:key :timeout-ms :label "Timeout" :type :int :min 1 :unit "ms" :default 1000}]
```

| Key | What |
|---|---|
| `:key`, `:label`, `:type` | Needed. `:type` is `:int`, `:text`, `:bool`, `:choice` (with `:choices`, a vector of strings) or `:file` (a path) |
| `:min`, `:max` | An `:int`'s bounds. The rig refuses a value outside them |
| `:default` | What the unit uses when its spec has none; shown in the field |
| `:unit`, `:hint` | "ms", and a sentence under the pointer |
| `:unique?` | An `:int` no two units of your kind may share, such as a serial number: a unit added in the window gets the next one free |
| `:live?` | It can change while the unit runs, through `:set-option!`. Any other option restarts the unit, and its senders have to connect again |

The IDN options (`--port`, `--name`, `--services`) apply only to IDN units.
Of the IDN options, only `--host` reaches your units.

### The unit

`:start!` returns a map. The mock reads these keys and leaves the others to
you:

| Key | What |
|---|---|
| `:kind` | Your `:id`. The rig sets it if you don't |
| `:unit` | `{:name :services}` |
| `:host`, `:port` | What the unit bound (its main port, if it has several) |
| `:streams` | An atom, `{key state}`, with an entry per output the window shows |
| `:record-options` | Optional, an EDN map: whatever replay needs of how the unit was started (a key table's path and hash, say). A recording keeps it in its header entry for the unit as `:options` (§4) |

`key` is any vector that is unique within the unit: `[host port]` for a
sender's session, say. For an IDN unit it is `[address port channel]`.
`state` is a map:

| Key | What |
|---|---|
| `:points` | The newest frame, `[[x y r g b] …]`. x and y are in −1..1, +x right and +y up; the colours are in 0..1. nil once the output is dark |
| `:service-id` | The service (the laser) the stream feeds |
| `:closed?` | nil while it's live; `:closed` after a graceful close, `:timed-out` after silence |
| `:dark-reason` | Optional: what made it dark, shown after "closed: " or "timed out: " ("stop record", "nothing for 2 s"). A timeout without one says IDN's "nothing for 1 s" |
| `:frames`, `:fps` | A frame count, and frames a second, smoothed |
| `:duration-us` | How long the frame takes to draw |
| `:problems` | The last few rule breaks, `[{:rule :detail} …]`, shown on the canvas |

`api/with-frame` updates a state for a new frame (`:points`, `:frames`,
`:fps`, `:closed?`), `(api/darken s why reason)` turns it dark (`reason`
optional, the `:dark-reason`), and `api/add-problems` keeps the last 20
problems.

**Frames never go through the window's state.** The viewer reads
`:streams` on each FX pulse and redraws a canvas only when its state isn't
`identical?` to the one it drew last. So swap in a new state for each
frame, and don't swap when nothing has changed.

### Threads

A unit's threads are daemons, named after your kind (`acme-thing-rx`).
They start in `:start!` and stop in `:stop!`, and they never touch JavaFX.
A receive loop uses a socket timeout, so that it notices when its socket
closes. Use no fixed sleeps. A malformed packet is a problem on its stream,
and the loop carries on.

## 3. The descriptor: `idn-mock-addon.edn`

The descriptor goes at the jar's root, from `resources/`:

```clojure
{:id :acme/mock-addon                ; required, qualified, unique across add-ons
 :name "Acme mock units"             ; optional, in messages
 :version "0.1.0"                    ; optional, in messages
 :kinds [acme.mock.unit/kind]}       ; required: the vars that hold kind maps
```

It is read as EDN and never evaluated. For each symbol in `:kinds`, the
mock requires the namespace through the jar's own classloader, then reads
the var. An add-on loads **all or nothing**: if any of its kinds is wrong,
none of them is registered.

### What goes in the jar

- Your namespaces, under a root of your own (`acme.mock.`), as sources.
- **Never Clojure, and nothing under `idn_mock/`.** The mock refuses a jar
  with any entry under `clojure/` (stricter than laser-show, which looks
  for `clojure/core__init.class` only), or under `idn_mock/`.
- Don't bundle libraries either. Clojure namespaces are global to the
  process, so two add-ons that bundle one library at different versions
  would clash. The JDK is fine.

Each jar gets a classloader of its own, whose parent is the mock's. So the
mock's Clojure and `idn-mock.unit.api` are always the ones used. Every
function of your kind runs with that classloader as the thread's context
classloader: the mock sets it around each call of `:ports`, `:start!`,
`:stop!`, `:status`, `:brief`, `:totals`, `:stream-label` and, in
playback, `:replay`'s functions, and the live preview's thread for your
unit has it from the start. So threads your `:start!` starts inherit it,
and `(clojure.java.io/resource "acme/mock/table.bin")` finds your jar's
resources from any of them. (Setting it costs about 10 ns a call on an M1,
nothing beside a status line built 60 times a second.)

The loader reads the jar through uncached connections, so that closing it
when the add-on fails closes the file too: Windows doesn't keep a failed
jar locked, and a fixed jar copied over it is read afresh.

laser-show's add-on loader has more, which the mock leaves out on purpose:
it is a test tool, run from a terminal, whose add-ons are a developer's.

- **`:platforms`**: laser-show skips an add-on whose descriptor lists
  other OSes or architectures. The mock loads every add-on; one that can't
  run here fails as its namespace does.
- **Installing as `.jar.new`**: laser-show copies a new jar in beside the
  loaded one, which Windows locks, and swaps it in at the next start. The
  mock has no install step: copy the jar into the folder while the mock
  isn't running.
- **Per-OS folders**: laser-show's add-ons sit in its app folder, which is
  each OS's own. The mock's are in `IdnMock/addons` in the home folder on
  every OS (§5).

## 4. Recording and replay

When the mock records (`--record FILE`), it gives each unit an
`:on-record` function. Call it on the receiving thread with whatever
replay needs to decode the unit's traffic again:

```clojure
(when on-record
  (on-record {:tag 0 :address "10.0.0.5" :port 51000 :ns (System/nanoTime) :bytes data}))
```

- `:tag` (0–255) is yours. Use one per socket or direction: 0 for UDP
  datagrams and 1 for TCP bytes from the sender, say.
- For TCP, record the bytes in the order you read them, and replay
  reframes them.
- Call the hook before you decode. Then a packet that breaks your decoder
  is still in the file. The hook only queues, so it never blocks.
- `:bytes` is queued as it is, not copied: give it an array of its own, of
  the exact length, that you never write again (`Arrays/copyOf` of the
  receive buffer, as §7 does).
- Take `:ns` from `System/nanoTime`. Every unit uses that clock, so the
  arrivals at different units line up.

The file (`IDNREC02`, `idn-mock.record`) lists each unit's `:kind` in its
header. Replay (`idn-mock.sim.playback/events`, and the live preview's
feed) hands each record to its unit's kind's `:replay` functions, which
turn records into the simulator's events:

```clojure
{:type :frame :fixture [unit-name service-id] :ns arrival
 :points [[x y r g b] …] :duration-us d :once? false :channel key
 :seq n}
{:type :dark :fixture [unit-name service-id] :ns when}
```

(`:idn`'s frames have a `:timestamp` too, for its buffer. Yours needn't: a
device with a FIFO of its own gives `:ns` as when the frame plays.)

`:seq` is optional: the packet's sequence number, a long, when the protocol
has one. A trace (`idn-mock.trace`) matches the frame to its sender with it.

| Function | What |
|---|---|
| `(step ustate unit-header record)` → `[ustate events]` | One record. `ustate` starts as `{}`. `unit-header` is the header's entry for the unit, `{:kind :name :host :port :services :options}`, `:options` being the unit's `:record-options`. `record` is `{:tag :address :port :ns :bytes}` |
| `(idle ustate now-ns)` → `[ustate events]` | Nothing has arrived by `now-ns`. The live preview calls it every 100 ms, so that an output that times out goes dark on time |
| `(finish ustate)` → `events` | The recording has ended: anything still lit goes dark when its timeout would have passed |
| `(due ustate)` → ns or nil | Optional: when `idle` next has something to do, a FIFO running dry or a timeout, by the records' clock (`System/nanoTime`). The live preview calls `idle` then, instead of on its 100 ms tick, so the frame shows when it would have |
| `(finish-at ustate end-ns)` → `events` | Optional; used instead of `finish` when given. `end-ns` is the last record's arrival (any unit's), for a kind whose output would have played on past its own last record, a FIFO's say |

If `:step` or `:idle` throws in the live preview, that unit's replay stops
(the preview prints why) and the other units go on.

Replay needs the kind registered. The mock's command line and the
simulator load add-ons themselves; anywhere else, load them first:

```clojure
(require '[idn-mock.addons :as addons] '[idn-mock.sim.playback :as playback])
(run! (comp println addons/describe) (addons/load-all! {:files ["acme-mock-addon-0.1.0.jar"]}))
(playback/events "show.idnrec")      ; [{:type :frame :fixture ["Bench" 1] …} … {:type :dark …}]
```

A unit whose kind isn't loaded replays nothing. `playback/events` prints
`Replay skips unit "Bench": its kind :acme/thing isn't loaded` on stderr,
and replays the other units.

Stop a recording mock with Ctrl-C. The file needs no ending: one cut short
(the process killed) reads up to its last whole record.

A fixture is the projector a scene places: `[unit-name service-id]`.
`:duration-us` is how long the frame takes to draw at the device's point
rate, and the simulator's scanner plays it at that rate. `:once?` is true
for a frame drawn once and not repeated.

Make the replay functions pure, over the same decoder the live unit uses.
Then the window, the recording and the render agree.

## 5. Installing and running

| OS | Add-ons folder |
|---|---|
| macOS, Linux | `~/IdnMock/addons` |
| Windows | `%USERPROFILE%\IdnMock\addons` |

Copy the jar into the folder; the mock doesn't create it. Every file
ending in `.jar` (in any case) loads, in file-name order. Dot files, such
as macOS's `._x.jar`, are skipped. You can also pass
`-Didn-mock.addons-dir=PATH` to use another folder, or
`--addon FILE.jar` (repeated) for jars outside it. The simulator (`sim
preview`, `sim render`, run from a mock checkout: `clj -M:<platform>:sim …`)
loads add-ons the same way.

Start units of your kind with `--unit KIND:NAME[@PORT][=A,B]`. KIND is
your kind's id without its colon (`acme/thing`); `idn` is the built-in:

```bash
# The packaged mock (the app takes the same options)
java -jar idn-mock-receiver-1.0.0-standalone.jar --addon acme-mock-addon-0.1.0.jar \
     --unit acme/thing:Bench@4000 --unit Left
# From a mock checkout
clj -M:mac-arm:run --addon acme-mock-addon-0.1.0.jar --unit acme/thing:Bench@4000 --unit Left
```

The JVM property goes before `-jar`:
`java -Didn-mock.addons-dir=addons -jar idn-mock-receiver-1.0.0-standalone.jar …`.

or name the kind in a scene's `:unit`:

```clojure
{:name "Bench" :unit {:name "Bench" :kind :acme/thing :port 4000 :service 1
                      :options {:serial 512345}} …}
```

`:options` are your kind's own (§2), merged into the unit's spec.

To remove an add-on, delete its jar.

### What the mock says

At start, the mock prints a line for each add-on it tried:

```
Add-on Acme mock units 0.1.0 loaded from /Users/me/IdnMock/addons/acme.jar: kinds :acme/thing
Add-on Broken units from /Users/me/IdnMock/addons/broken.jar failed: Kind :acme/broken: missing :start!
Add-on from /Users/me/IdnMock/addons/odd.jar failed: No idn-mock-addon.edn in odd.jar
```

A failure names the add-on by its `:name`, or its `:id` when it has no
`:name`, or not at all when the descriptor couldn't be read.

A failed add-on registers nothing, and the mock still starts. A unit of a
kind that didn't load stops it with `Unknown unit kind :acme/thing
(known: :idn)`, and so does a mistyped kind (`--unit thing:Bench`). Two
units that would bind one port stop it before anything binds:
`Units on the same address and port: [["0.0.0.0" :udp 4000]]`.

| Failure | What to do |
|---|---|
| `No idn-mock-addon.edn in x.jar` | Put the descriptor at the jar's root (`resources/`) |
| `Can't read idn-mock-addon.edn in x.jar: …` | Fix the EDN |
| `Bad idn-mock-addon.edn in x.jar: …` | Fix its shape: `:id must be a qualified keyword`, `:kinds must be a vector of qualified symbols`, `:kinds is empty: …`, `it isn't a map`, `it is empty` |
| `x.jar bundles Clojure; …` | Make Clojure a provided dependency (§1) |
| `x.jar has files under idn_mock/: …` | Use a namespace root of your own, and leave the mock out of `:deps` |
| `Add-on :a/b is already loaded from …` | Two jars have one `:id`. Remove one of them |
| `Could not load acme.mock.unit: …` | The namespace threw while it loaded; the message is the exception's |
| `Kind var acme.mock.unit/kind is not defined` | The descriptor names a var that isn't there |
| `Kind var acme.mock.unit/kind holds nil, not a kind map` | The var is there, but isn't a kind |
| `Kind id :acme/thing appears twice in this add-on` | Two of `:kinds` have one `:id` |
| `Kind :acme/thing: missing :start!, …` | The map breaks §2's contract (`api/kind-problems`) |
| `Kind id :acme/thing is already taken by :other/addon` | Another add-on, or the built-in kind, has that id |
| `No add-on file …` | An `--addon` path that isn't a file |

## 6. Testing an add-on

In tests nothing loads add-ons for you: register your kind in a fixture.
Then start your units through `idn-mock.units/start!`, so that the rig's
planning and port checks run too:

```clojure
(ns acme.mock.unit-test
  (:require [clojure.test :refer [deftest is use-fixtures]]
            [acme.mock.unit :as unit]
            [idn-mock.kinds :as kinds]
            [idn-mock.record :as record]
            [idn-mock.sim.playback :as playback]
            [idn-mock.unit.api :as api]
            [idn-mock.units :as units])
  (:import [java.io File]))

(use-fixtures :each (fn [t]
                      (kinds/register! unit/kind nil)
                      (try (t) (finally (kinds/unregister! (:id unit/kind))))))

(deftest draws-and-replays-test
  (let [file (File/createTempFile "acme" ".idnrec")
        rec (record/recorder file)
        ;; specs as --unit gives them; port 0 is a free port
        u (units/start! [{:name "Bench" :kind :acme/thing :host "127.0.0.1" :port 0
                          :on-record (record/hook rec 0)}])   ; 0: the unit's place in u
        bench (first (:units u))]
    (record/start! rec (:units u))
    (try
      ;; send bench a frame on (:port bench) here
      (is (api/wait-for! #(some-> @(:streams bench) first val :points seq) 3000))
      (finally (units/stop! u) (record/close! rec)))
    (is (= [:frame :dark] (map :type (playback/events file))))))
```

| Function | What |
|---|---|
| `(units/start! specs)` | Starts `{:units [unit …]}` from specs: maps of `:name :kind :host :port :services`, plus your kind's own options. `(units/start! specs defaults)` takes the IDN units' defaults too |
| `(units/stop! u)` | Stops them all |
| `(record/recorder path)`, `(record/hook rec i)` | A recording, and the `:on-record` hook for the unit at index `i` of the units passed to `record/start!` |
| `(record/start! rec units)`, `(record/close! rec)` | Write the header and start writing; write what's queued and close |
| `(playback/events path)` | The recording's events, in order (§4) |
| `(api/wait-for! pred ms)` | `pred`'s value, once truthy, or nil after `ms` |

- Use loopback and free ports, and wait with deadlines (`api/wait-for!`),
  never fixed sleeps.
- Read what the window would draw from `:streams`. To check the window
  itself, run on JavaFX's headless platform (`-Dglass.platform=headless
  -Dprism.order=sw`) and open it with `idn-mock.viewer/show!`. The mock's
  own UI tests read its canvases' pixels with `idn-mock.fx`, which is in
  the mock checkout's `test/`, not in the jar.
- Keep bytes that came from the device's own software or hardware in
  `test-resources/`, with a README naming their source. A failing test
  changes the add-on, never those bytes.
- Only an interop alias may put a real sender on the classpath. `src/`
  and `test/` never require it.

Your tests may use mock namespaces besides `idn-mock.unit.api`, because
they run against the mock version you pin. `src/` may not.

## 7. A minimal kind

A unit that takes UDP datagrams of float32 `x y r g b` quintets, each
datagram a frame. This is the mock's `test/idn_mock/toy_kind.clj`, renamed.
Its tests start it beside IDN units, show it in the window, record and
replay it, and load it from a jar (`kinds-test`, `addons-test`), and
`addons-test` checks that this copy matches the file.

```clojure
(ns acme.mock.unit
  "A unit kind with no IDN in it, as an add-on would bring one: UDP
   datagrams of big-endian float32 x y r g b quintets, each a frame for
   service 1. It uses only idn-mock.unit.api from the mock."
  (:require [idn-mock.unit.api :as api])
  (:import [java.net DatagramPacket DatagramSocket InetAddress InetSocketAddress
            SocketException SocketTimeoutException]
           [java.nio ByteBuffer]
           [java.util Arrays]))

(set! *warn-on-reflection* true)

(defn points
  "A datagram's quintets as LaserPoints. A loop over the buffer: this runs
   for every frame, on the receiving thread (docs/ADDONS.md §8)."
  [^bytes b]
  (let [bb (ByteBuffer/wrap b)
        n (quot (alength b) 20)]
    (loop [i 0 out (transient [])]
      (if (< i n)
        (recur (inc i) (conj! out [(double (.getFloat bb)) (double (.getFloat bb)) (double (.getFloat bb))
                                   (double (.getFloat bb)) (double (.getFloat bb))]))
        (persistent! out)))))

(defn datagram
  "LaserPoints as a datagram, for tests."
  ^bytes [pts]
  (let [bb (ByteBuffer/allocate (* 20 (count pts)))]
    (doseq [p pts v p] (.putFloat bb (float v)))
    (.array bb)))

(def ^:private frame-us
  ;; Every frame takes 1 ms to draw: the toy has no point rate
  1000)

(defn- start! [{:keys [host port on-record] :as opts}]
  (let [address (if host (InetAddress/getByName host) (InetAddress/getLoopbackAddress))
        s (DatagramSocket. nil)
        _ (try
            ;; A large receive buffer, so a burst isn't dropped while a frame
            ;; is decoded; the timeout only lets the loop see the socket close
            (doto s (.setSoTimeout 50) (.setReceiveBufferSize (* 4 1024 1024))
                    (.bind (InetSocketAddress. address (int port))))
            (catch Exception e (.close s) (throw e)))
        streams (atom {})
        arrived (atom 0)
        t (doto (Thread.
                 (fn []
                   (let [buf (byte-array 65536) pkt (DatagramPacket. buf (alength buf))]
                     (while (not (.isClosed s))
                       (try
                         (.setLength pkt (alength buf))
                         (.receive s pkt)
                         (let [b (Arrays/copyOf buf (.getLength pkt))
                               ns (System/nanoTime)
                               k [(.getHostAddress (.getAddress pkt)) (.getPort pkt)]]
                           (when on-record
                             (on-record {:tag 0 :address (first k) :port (second k) :ns ns :bytes b}))
                           (swap! arrived inc)
                           (swap! streams update k api/with-frame (points b) ns {:service-id 1 :duration-us frame-us}))
                         (catch SocketTimeoutException _)
                         (catch SocketException _)))))
                 "acme-thing-rx")
            (.setDaemon true)
            (.start))]
    {:kind :acme/thing :unit (select-keys opts [:name :services])
     :host (.getHostAddress address) :port (.getLocalPort s)
     :streams streams :arrived arrived :socket s :thread t}))

(defn- stop! [{:keys [^DatagramSocket socket ^Thread thread]}]
  (.close socket)
  (.join thread 1000))

(defn- step [ustate unit {:keys [address port ns bytes]}]
  (let [f [(:name unit) 1]]
    [(assoc-in ustate [:last-ns f] ns)
     [{:type :frame :fixture f :ns ns :points (points bytes) :duration-us frame-us
       :once? false :channel [address port]}]]))

(def kind
  {:id :acme/thing
   :name "Toy"
   :defaults {:port 0 :services [{:id 1 :name "Laser" :default? true}]}
   :ports (fn [{:keys [port]}] [[:udp port]])
   :start! start!
   :stop! stop!
   :status (fn [u] (str "Toy on " (:host u) ":" (:port u) "   " @(:arrived u) " datagrams"))
   :stream-label (fn [[address port] _] (str "toy from " address ":" port))
   :waiting "Waiting for toy frames"
   :replay {:step step
            :idle (fn [ustate _] [ustate []])
            :finish (fn [ustate] (for [[f ns] (:last-ns ustate)] {:type :dark :fixture f :ns (+ (long ns) 1)}))}})
```

To try it: put this in `src/acme/mock/unit.clj`, with the descriptor from
§3 and the files from §1. Build the jar and start the mock:

```bash
clj -T:build jar
java -jar idn-mock-receiver-1.0.0-standalone.jar --addon target/acme-mock-addon-0.1.0.jar --unit acme/thing:Bench@4000
```

Then send it a frame:

```bash
python3 -c "import socket,struct; socket.socket(socket.AF_INET,socket.SOCK_DGRAM).sendto(struct.pack('>10f',-.5,-.5,0,0,0,.5,.5,1,0,0),('127.0.0.1',4000))"
```

A red line appears on Bench's canvas.

## 8. Performance

A unit sits between a sender and what it is checking: time the mock spends
is latency the sender sees, in its replies and its pacing, and time before
a frame reaches `:streams` is time before the window shows it. Keep the
path from a packet arriving to its frame in `:streams`, and to any reply
the sender waits on, short and free of waits.

**The receiving thread**

- Block in `receive` or `read`. The socket timeout is only for noticing
  that the socket closed: data wakes the thread at once, so 50 ms is fine.
  Never poll on a timer for work that arrives on a socket or a queue.
- Give a UDP socket a large receive buffer
  (`.setReceiveBufferSize`, 4 MB as §7 does), so a burst isn't dropped
  while a frame is decoded.
- Set `TCP_NODELAY` on TCP sockets, and flush after each reply. Without
  it, a small reply can wait tens of milliseconds for the sender's
  delayed ACK.
- Reply before anything the reply doesn't need: decode, check and
  `swap!` after the reply has gone, when the protocol allows.
- Nothing slow under a lock that the receiving thread takes: no I/O, no
  logging, no decoding that could happen outside it.
- Call the recording hook (§4) and go on: it only queues.

**Decoding**

The contract's points are vectors of doubles, `[[x y r g b] …]`: that is
the one allocation a frame needs. Build them with a `loop` and a transient
vector, as §7 does. On a per-sample path, avoid:

- lazy sequences, `map`/`map-indexed` with closures, `repeatedly`;
- destructuring a map per sample (read arrays or record fields instead);
- a `loop` as a `let` binding's value: Clojure compiles it to a function
  and boxes its result; make it the body, or a function of its own;
- reflection and boxed maths: set `*warn-on-reflection*` and
  `(set! *unchecked-math* :warn-on-boxed)` after every file's `ns` form,
  and keep both free of warnings. The mock does this in every file, and
  its `:reflection` alias fails on a warning
  (`test/idn_mock/reflection_check.clj`: copy it for your add-on);
- an unhinted number parameter on a function the loop calls,
  `(defn u8 [^bytes b i] …)`: the call boxes its argument every time, and
  neither warning reports it. Hint every number parameter on the per-sample
  path `^long` or `^double` (`(defn u8 ^long [^bytes b ^long i] …)`);
  an allocation profile (JFR's `jdk.ObjectAllocationSample`) shows any
  `java.lang.Long` or `Double` you didn't mean to make;
- two more that box with no warning: `bit-test`, which has no inline
  form (test a bit with `(not (zero? (bit-and x (bit-shift-left 1 n))))`),
  and a comparison of three numbers or more, `(< -1 slot 2)`, which goes
  through the variadic arity and makes a sequence and a boxed number each
  call (write `(and (<= 0 slot) (<= slot 1))`). The mock's decoder lost
  more than half of its garbage to these two; its `:reflection` check
  looks for both;
- `format` and `str` unless there is a problem to report.

Work out what depends on a configuration once per configuration, not per
packet: a sample layout, a cipher, a key.

**What the mock calls**

| Call | How often | Keep it |
|---|---|---|
| `:status` | Every frame the window draws, about 60 a second | Reading atoms and counters; no decoding, no locks the receiving thread holds |
| `:stream-label` | When a stream's state changes | Cheap |
| Watches on `:streams` | Every `swap!`, on your receiving thread | The viewer's checks the streams' keys, and does more only when they changed |
| `:replay` `:step` | Every record, on the live preview's thread for the unit (one per unit) and in `sim render` | As fast as your live decoder: it is the same work again |

Swap `:streams` once per frame, not once per packet of it, and not at all
when nothing changed: the viewer redraws a canvas whenever its state isn't
`identical?` to the last one it drew.

**Measuring**

[performance.md](performance.md) has the mock's own numbers.
`clj -M:<platform>:latency` in the mock's checkout (`dev/latency.clj`)
sends frames to an IDN unit and to §7's kind on loopback and reports, for
each, the time from a datagram leaving the sender to its frame in
`:streams` and to its event in the live feed (p50, p99, p99.9, max), the
frames a second a unit takes, and the bytes each of the mock's threads
allocates per frame. Copy it for your kind: start the unit through
`units/start!`, watch `:streams`, and send what your sender sends. Measure
before and after a change, on a quiet machine.

Latency on a shared machine is noisy; the bytes a call allocates aren't.
The mock's allocation scorecard (`test/idn_mock/scorecard_test.clj`)
counts them for its receiving and replay paths, and for §7's kind
(`toy-receive`, `toy-replay`), in a JVM of its own with escape analysis
off, and fails when a count moves more than 15% from
`test/idn_mock/scorecard.edn`. The same shape works for a kind: build the
datagrams first, then count your decoder and `:replay` `:step` over them.
To see *where* a path allocates or boxes, the mock's `:perf` alias
(`clj -M:<platform>:perf`) has clj-async-profiler (`(prof/profile {:event
:alloc} …)`) and clj-java-decompiler (`(decompile (defn …))` shows a
`Numbers.num` or `.invoke` where you expected primitives).

The mock runs with `-XX:+UseZGC -XX:+UseCompactObjectHeaders` and
`-XX:CompileThresholdScaling=0.1` (deps.edn `:run`, and the installers):
a point's vector, array and boxed doubles are smaller, a fifth less
garbage for §7's kind. ZGC keeps its pauses under 2 ms, where G1's made
frames up to 20 ms late, for 40 to 50% fewer frames a second at most
([performance.md](performance.md#zgc-after-all)).
