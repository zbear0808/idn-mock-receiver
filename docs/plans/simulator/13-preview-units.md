# Step 13: the preview follows the scene's units

`sim preview` starts the scene's units once. A scene saved with a new unit,
a unit renamed, a service added or a port changed shows those projectors
dark until it's started again. It should start, stop and change units as
the scene does, like the projectors' poses.

## What changes when

Comparing the old scene's `unit-specs` with the new one's, by unit name:

| Change | What happens |
|---|---|
| A unit name that wasn't there | start a unit (next free port after the others', or its `:port`) |
| A unit name that's gone | stop it; its projectors are gone too |
| The same name, another `:port` | stop it and start it on the new one (its senders lose their connection: as with a real DAC readdressed) |
| The same name and port, other services | change the unit's services in place: the service map answers from the new list |
| Nothing | nothing; connections and channels carry on |

A service a channel is routed to that's no longer there: the channel stays
open (the mock doesn't refuse routing today), its frames go to a fixture
no projector has, and are dropped.

## The pieces

- `receiver`: the unit's `:services` become an atom read by the Hello
  replies, so they can change while it runs (`receiver/set-services!`).
- `idn-mock.units`: `units/reconcile!` takes the running units and new
  specs, does the table above, and returns the new units map, in the new
  specs' order. Failures (a port taken) leave that unit stopped, and are
  returned as problems for the status line, not thrown.
- `idn-mock.sim.live`: units are keyed by name, not by index. A hook is
  made for a unit name; the feed's decoder state is per name, dropped when
  the unit stops, so a unit started again begins clean. The header entry
  (name, services) it decodes with is updated when the services change
  (`live/set-unit!`).
- The recorder (`--record`): its header lists the units at the start. A
  unit added later gets the next index, and the recorder writes a
  "units changed" record: unit index 255, the new header as EDN in the
  datagram's place. `record/records` returns it as `{:units ...}`,
  `replay` switches to it. Old readers stop at it, so the version goes to
  `IDNREC02` (a reader takes both).
- `sim preview`: on a saved scene, `reconcile!`, then the film's
  `with-scene` (as now). The status line shows the units' problems with
  the scene's.

## Tests

`test/`:
- `units/reconcile!` for each row of the table: ports, names, services,
  and that untouched units keep their socket (the same `:socket` object)
  and their streams.
- `receiver/set-services!`: a service map request after it lists the new
  services.
- `live`: a unit stopped and started again under the same name decodes
  from a fresh state (its first frame needs a configuration again).
- `record`: a recording with a units-changed record replays with each
  part's units; an `IDNREC01` file still reads.

`gpu-test/` (preview): a scene saved with a second unit; a sender
streaming to that unit's port lights its projector in the view.

## Done when

The tests pass, and in the preview, adding a projector on a new unit to
the scene file and saving it makes the unit answer a scan (on its port)
and its beam show when laser-show streams to it.
