---
name: deslop
description: Clean agent slop (comments that say what, copied defaults, dead code, copies, needless nesting) out of a diff, or out of named files, without changing behaviour. Use when a piece of work finishes, before it lands on main, or when asked to deslop or clean up.
---

# Deslop

Adapted from laser-idn-project's `deslop`. The code should read as if someone who knows it wrote it. Several things that look like slop elsewhere are required here: read **Keep** before you remove anything.

## Scope

- By default, only what the work added: `git diff $(git merge-base origin/main HEAD)..HEAD`. Whole files or the whole repo only when the user asks for it.
- Behaviour stays the same, including error messages, output bytes and what is allocated on a hot path. A bug you find goes in your reply, not in this pass.
- Never the outside oracles (AGENTS.md): `test-resources/idn-reference/` and the literals in `idn-mock.reference-test`.
- A change must make the code plainly better. If it is a matter of taste, leave it: a small diff, or none, is a good result.

## Remove

1. **Comments that say what** the next line does, that narrate a change ("now uses", "no longer"), or that are a TODO.
2. **Docstrings** that only restate the name and arguments. Keep units, ranges, byte order, threads, what blocks and for how long, and invariants.
3. **Copied defaults:** `(or x 0.0)` or `:or {}` where every caller passes the value, or the same default in two places. Make the argument required, or give the default once in the namespace that owns the data. Check every caller first, with those in `dev/`, `test/`, `gpu-test/` and `interop/`.
4. **Literals for named values:** a bare number where a constant exists, or a repeated magic number that deserves a `def`.
5. **Dead code:** unused bindings, arguments, requires, private fns, and public fns nothing calls. kondo leaves `:unused-binding` off:
   `clj -M:kondo --lint <files> --config '{:linters {:unused-binding {:level :warning :exclude-destructured-keys-in-fn-args true :exclude-destructured-as true}}}'`
   For a public var, `rg` its name across the whole repo, docs and `deps.edn` included, before you delete it.
6. **Nesting** that `cond`, `when-let`, `some->` or `cond->` flattens. A form six or more levels deep gets a named helper, unless it is on a hot path.
7. **Copies:** the same check, reader or calculation in two or more places becomes one helper in the namespace that owns the data. If the copies disagree, that may be a bug: report it.
8. **Pass-throughs:** a fn that only calls one other fn with the same arguments.
9. **Tests:** `(is true)`, assertions that restate the setup, private helpers copied from another test namespace. Never delete or loosen an assertion that checks something.

## Keep

- Hot paths (AGENTS.md Latency): type hints, `(long x)` and `(double x)`, `unchecked-*`, primitive arrays, index loops, and code written out by hand to avoid a closure, a map or a boxed number. Two copied hot loops may be deliberate.
- `*warn-on-reflection*` and `*unchecked-math*` in every file, and comparisons split in two (three-argument ones box).
- `idn-mock.wire`'s and `idn-mock.hello`'s own constants (AGENTS.md Own words). Don't share them with each other or with test literals: the tests are independent on purpose.
- Spec citations (`Hello §6.3.3`), and comments with a measurement or the reason for an odd choice.
- `idn-mock.unit.api`'s public names, the kind contract, the descriptor, the recording hook and the replay events: add-ons outside this repo use them, so no caller here proves nothing. The same goes for `test/idn_mock/toy_kind.clj`, which `docs/ADDONS.md` §7 prints.
- Bounded waits, and catches that keep a thread or a `close!` going.
- Lazy `requiring-resolve`: `src/` must load without the GPU code or an add-on.
- `or` as a real fallback chain, where the value may come from more than one source, or where an outside file or add-on may leave it out.

## Then

1. kondo as above, `clj -M:<platform>:sim:reflection`, `clj -M:<platform>:test`, and `clj -M:<platform>:sim:gpu-test` if `gpu/`, `gpu-test/`, `src/idn_mock/sim/` or a shader changed.
2. If a file AGENTS.md Latency names changed, `clj -M:<platform>:latency` before and after on a quiet machine, with the result in the commit.
3. Commit as `Deslop <what>`.
4. Reply with what you changed, by kind, what you left alone and why, and any bug you found.
