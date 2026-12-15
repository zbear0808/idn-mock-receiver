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
clj -M:dev:mac-arm -m idn-mock.main --unit acme/thing:Bench --unit Left

clj -M:dev:mac-arm:test              # the add-on's tests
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
| `:status` | yes | The unit's line in the window and in `--headless`, read once a second. Keep it cheap |
| `:defaults` | no | The options a unit has when its spec doesn't give them. Give each default once, here |
| `:stream-label` | no | The first line of a stream's caption. The default is `(pr-str key)` |
| `:brief` | no | A shorter status, shown in the simulator preview's line. The default is `:status` |
| `:totals` | no | `(fn [units] "…")`: your kind's part of the window's top line when there are several units |
| `:waiting` | no | The text on a unit's canvas before any stream arrives. The default is "Waiting for frames" |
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

`key` is any vector that is unique within the unit: `[host port]` for a
sender's session, say. For an IDN unit it is `[address port channel]`.
`state` is a map:

| Key | What |
|---|---|
| `:points` | The newest frame, `[[x y r g b] …]`. x and y are in −1..1, +x right and +y up; the colours are in 0..1. nil once the output is dark |
| `:service-id` | The service (the laser) the stream feeds |
| `:closed?` | nil while it's live; `:closed` after a graceful close, `:timed-out` after silence |
| `:frames`, `:fps` | A frame count, and frames a second, smoothed |
| `:duration-us` | How long the frame takes to draw |
| `:problems` | The last few rule breaks, `[{:rule :detail} …]`, shown on the canvas |

`api/with-frame` updates a state for a new frame (`:points`, `:frames`,
`:fps`, `:closed?`), `api/darken` turns it dark, and `api/add-problems`
keeps the last 20 problems.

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
  that has either.
- Don't bundle libraries either. Clojure namespaces are global to the
  process, so two add-ons that bundle one library at different versions
  would clash. The JDK is fine.

Each jar gets a classloader of its own, whose parent is the mock's. So the
mock's Clojure and `idn-mock.unit.api` are always the ones used.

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
- Take `:ns` from `System/nanoTime`. Every unit uses that clock, so the
  arrivals at different units line up.

The file (`IDNREC02`, `idn-mock.record`) lists each unit's `:kind` in its
header. Replay (`idn-mock.sim.playback/events`, and the live preview's
feed) hands each record to its unit's kind's `:replay` functions, which
turn records into the simulator's events:

```clojure
{:type :frame :fixture [unit-name service-id] :ns arrival
 :points [[x y r g b] …] :duration-us d :once? false :channel key}
{:type :dark :fixture [unit-name service-id] :ns when}
```

| Function | What |
|---|---|
| `(step ustate unit-header record)` → `[ustate events]` | One record. `ustate` starts as `{}`. `unit-header` is the header's entry for the unit, `{:kind :name :host :port :services}`. `record` is `{:tag :address :port :ns :bytes}` |
| `(idle ustate now-ns)` → `[ustate events]` | Nothing has arrived by `now-ns`. The live preview calls it every 100 ms, so that an output that times out goes dark on time |
| `(finish ustate)` → `events` | The recording has ended: anything still lit goes dark when its timeout would have passed |

A fixture is the projector a scene places: `[unit-name service-id]`.
`:duration-us` is how long the frame takes to draw at the device's point
rate, and the simulator's scanner plays it at that rate. `:once?` is true
for a frame drawn once and not repeated.

Make the replay functions pure, over the same decoder the live unit uses.
Then the window, the recording and the render agree. A recording made with
an add-on still opens without it: replay skips that unit's records.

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
preview`, `sim render`) loads add-ons the same way.

Start units of your kind with `--unit KIND:NAME[@PORT][=A,B]`:

```bash
clj -M:mac-arm:run --unit acme/thing:Bench@4000 --unit Left     # an Acme Thing and an IDN unit
```

or name the kind in a scene's `:unit`:

```clojure
{:name "Bench" :unit {:name "Bench" :kind :acme/thing :port 4000 :service 1} …}
```

To remove an add-on, delete its jar.

### What the mock says

At start, the mock prints a line for each add-on it tried:

```
Add-on Acme mock units 0.1.0 loaded from /Users/me/IdnMock/addons/acme.jar: kinds :acme/thing
Add-on :acme/broken from /Users/me/IdnMock/addons/broken.jar failed: Kind :acme/broken: missing :start!
```

A failed add-on registers nothing, and the mock still starts. A unit of a
kind that didn't load stops it with `Unknown unit kind :acme/thing
(known: :idn)`.

| Failure | What to do |
|---|---|
| `No idn-mock-addon.edn in x.jar` | Put the descriptor at the jar's root (`resources/`) |
| `Can't read idn-mock-addon.edn in x.jar: …` | Fix the EDN |
| `Bad idn-mock-addon.edn in x.jar: …` | Fix its shape: `:id must be a qualified keyword`, `:kinds must be a vector of qualified symbols`, `it is empty` |
| `x.jar bundles Clojure; …` | Make Clojure a provided dependency (§1) |
| `x.jar has files under idn_mock/: …` | Use a namespace root of your own, and leave the mock out of `:deps` |
| `Add-on :a/b is already loaded from …` | Two jars have one `:id`. Remove one of them |
| `Could not load acme.mock.unit: …` | The namespace threw while it loaded; the message is the exception's |
| `Kind var acme.mock.unit/kind is not defined` | The descriptor names a var that isn't there |
| `Kind :acme/thing: missing :start!, …` | The map breaks §2's contract (`api/kind-problems`) |
| `Kind id :acme/thing is already taken by :other/addon` | Another add-on, or the built-in kind, has that id |
| `No add-on file …` | An `--addon` path that isn't a file |

## 6. Testing an add-on

- Start your units through `idn-mock.units/start!`, so the rig's planning
  and port checks run as well. Use loopback and free ports (port 0).
- Wait with deadlines (`api/wait-for!`), never fixed sleeps.
- Check the window on JavaFX's headless platform, as the mock's own tests
  do: `-Dglass.platform=headless -Dprism.order=sw` (`idn-mock.fx` in the
  mock's tests reads the canvases' pixels). Each stream should get a
  canvas under its unit's status line.
- Check replay: record a session (`idn-mock.record/recorder`, `hook`,
  `start!`, `close!`), replay it (`idn-mock.sim.playback/events`), and
  compare the frames with the ones the live unit showed.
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
  "A datagram's quintets as LaserPoints."
  [^bytes b]
  (let [bb (ByteBuffer/wrap b)]
    (vec (repeatedly (quot (alength b) 20)
                     (fn [] (vec (repeatedly 5 #(double (.getFloat bb)))))))))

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
            (doto s (.setSoTimeout 50) (.bind (InetSocketAddress. address (int port))))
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
clj -M:mac-arm:run --addon target/acme-mock-addon-0.1.0.jar --unit acme/thing:Bench@4000
```

Then send it a frame:

```bash
python3 -c "import socket,struct; socket.socket(socket.AF_INET,socket.SOCK_DGRAM).sendto(struct.pack('>10f',-.5,-.5,0,0,0,.5,.5,1,0,0),('127.0.0.1',4000))"
```

A red line appears on Bench's canvas.
