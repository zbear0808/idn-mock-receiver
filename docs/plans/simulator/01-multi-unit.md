# Step 1: several units

A rig has several projectors, each with its own IDN DAC. The mock hosts
any number of units in one process: each is a receiver of its own (socket,
thread, Hello replies, decoder state, `:streams`), with its own name, unit
ID and services, on its own port.

## Why ports, not addresses

Hello §7.1: servers SHALL listen on 7255 so that scan broadcasts find
them, but hosts may run servers on other ports for custom applications.
Several units on one machine can't all have 7255 on one address, and a
socket bound to a single unicast address (an alias such as 127.0.0.2)
doesn't see broadcasts. So the units go on consecutive ports from the
first (7255, 7256, ...), on one address; `:host` per unit is still
honoured, for whoever has address aliases.

Consequences, written in the README:
- A broadcast scan finds the unit on 7255 only. The others are added to
  the sender by address and port; laser-show's projectors take a port.
- laser-show's Scan sends its scan and its service map request to port
  7255 (`laser-show.idn.hello`), as an IDN-Hello compliant server listens
  there: units on other ports are added to it by address and port.
- `receiver/start!` no longer sets SO_REUSEADDR: on macOS Java sets
  SO_REUSEPORT with it, and a second unit on a taken port bound too and
  shared its datagrams. Now it fails.

## The API: `idn-mock.units`

```clojure
(units/start! [{:name "Left" :port 7255 :services [...]} {:name "Right"} ...]
              {:host "0.0.0.0" :port 7255 :keep 1000 :respond? true})
;; => {:units [rx rx ...]}   ; in the order given
(units/stop! u)
(units/unit u "Left")        ; one receiver by name
(units/streams u)            ; {[unit-name [address port channel]] stream} of every unit
```

- A unit spec is `receiver/start!`'s options; the second argument gives
  their defaults. A unit without `:port` takes the next one after the
  previous unit's (port 0 stays 0: each gets a free port, for tests).
- Names are unique (the scene refers to units by name, step 4), and so are
  `[host port]`; `start!` refuses duplicates with an `ex-info` before it
  binds anything. If a bind fails part way, the ones already started are
  stopped before it throws.
- Unit IDs stay `hello/unit-id` of `"name:port"`, so every unit has its own
  (laser-show tells projectors apart by unit ID).
- `receiver/start!` and every query on one receiver stay as they are: the
  existing tests, and laser-idn-project's use of the mock as its fake DAC,
  don't change.

## Command line

```
--units N            N units on consecutive ports from --port, named "<--name> 1" ... "<--name> N"
--unit NAME[@PORT][=A,B]   one unit: its name, port, laser services (repeatable)
```

`--unit` and `--units` don't mix. Without either it's one unit as today
(`--name`, `--port`, `--services`). `--headless` prints a status block per
unit.

## The viewer

`viewer/show!` takes a receiver or a `units` map. With one unit, the
window is as it is now. With several:
- the top status line sums them up ("3 units, 127.0.0.1:7255-7257, ...");
- each unit has a heading (its status line, style class `unit-status`) and
  its channels' canvases below it;
- a canvas's user data is `[unit-name stream-key]`, so a test can find a
  channel of a given unit. With one unit it stays the stream key.

Frames still go from each receiver's `:streams` atom to the canvases on the
FX pulse; cljfx state holds only which units and channels there are.

## Tests

`test/idn_mock/units_test.clj`, on loopback, free ports, `wait-for!`:
- three units answer scan requests from their own ports with their own
  names and unit IDs, and service maps with their own services;
- three senders stream to three units at once; each unit's `:streams` has
  only its own sender's frames, and every frame arrives (count by
  deadline);
- one sender streaming to all three (as one laser-show does) gets three
  separate connections, and closing one unit's channel leaves the others
  lit;
- duplicate names or ports are refused, and a bind that fails stops the
  units already started (a port held by another socket);
- `units/streams` keys by unit name.

`viewer_test`: a units map of two shows two headings, and each canvas
draws its own unit's frame (pixel checks, as now). The screenshots test
adds `docs/images/viewer-units.png`.

`interop`: laser-show's driver streams to three units on three ports at
once; each unit sees only its projector's frames, with no violations.

## Done when

All of the above pass, the README documents `--units`/`--unit`, the port
consequences and the laser-show Scan finding, and `clj -M:kondo` is clean.
