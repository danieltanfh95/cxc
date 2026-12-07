# hickey-cycle-317 — arm-head stream unification

2026-12-07. Retires the second shape cycle-315 shipped for racing
over multiple event sources. Bracket-list arm head
`[a.ev, b.ev] -> phase` was shipped as a parse-time N-arm desugar.
Trailing combinators `src.ev.first()` were shipped as a transducer
composition at the subscribe site. These are two mechanisms for one
semantic. `compiler/src/cxc/parse.clj:3135` refuses to let them
compose, which is the self-indictment: correct abstractions compose,
the rejection names the design error.

## Direction locked

Bracket-list stops being a parse-time N-arm sugar. It becomes an
event-stream expression, exactly the way `source.event` is one.
Combinators compose on either. Three surface entry points, one
semantic model, one subscribe path.

```
running <: source.died.first() -> done                      # single source
running <: workers.died(e: Worker).first() -> done          # List of T fan-in
running <: [f.died, t.died].first() -> done                 # inline event refs
running <: [f, t].died.first() -> done                      # inline atoms + uniform event
```

## Parse-time lift

For the inline-atom-list surface, the lift is a parse-pass rewrite
that runs before the arm-head combinator-chain pass sees anything:

```
input                               rewrite
──────────────────────────────────  ──────────────────────────────────
[a, b].event                        [a.event, b.event]
[a, b, c].event.first()             [a.event, b.event, c.event].first()
[a, b].event(x: Int).first()        [a.event(x: Int), b.event(x: Int)].first()
```

The lift conditions are mechanical. A bracket-list of expressions
followed by a `.ident` suffix (possibly with typed-params) distributes
the suffix across sources. Payload destructure `(x: T)` repeats on
every lifted element. Downstream payload-type uniformity check runs
after the lift against the lifted element types.

The lift does not need to know whether `.ident` names an event or a
method. It is a pure syntactic transform at the arm-head position.
Later passes resolve event-ness and reject non-event uses.

## What stays and what retires

Retires. `expand-bracket-list-arms` as a top-level arm-list rewrite.
Retires the parse.clj:3135 rejection of combinator-on-bracket-list.
Retires the N-arm-desugar reading in `expand-stream-combinators`.

Stays. The `:bracket-list` AST node shape itself. It becomes a legal
base in `strip-stream-combinator-chain`, carries sources forward into
the arm's combinator chain, and the subscribe-site emission walks N
sources attaching each to its own xf block.

## Combinator state across N subscriptions

For arms whose target is a new phase (the race pattern), per-sub xf
state is behaviorally equivalent to shared state. Phase transition
tears down every subscription anchored to the departed source phase,
so a `.first()` block only ever fires on the winner's xf; the others
never get the chance to look at their flag again.

For arms whose target is `self` with `.first()` composed, per-sub
state is wrong — the arm stays in the source phase and every
subscription would independently fire once. v1.0 of this cycle rejects
that combination at parse with a diagnostic naming the walk-vs-first
mismatch; if the user wants merged-walk semantics, bare bracket-list
(preserved for compat, see below) covers the common case and a
later cycle can add explicit `.each(...)` or shared-state `.first()`
on self-transitions.

## Bare bracket-list — compat path

`[a.ev, b.ev] -> phase` without a combinator chain stays legal at
v1.0. It desugars identically to the current cycle-315 shape (N
single-source arms sharing the body). This preserves the one shipped
example and the one shipped test while the unified `.first()` surface
lands beside it. A follow-on cycle can deprecate bare bracket-list in
favor of `.first()` once the explicit surface has carried uses for a
cycle or two.

## Compiler tax

```
step                                                            size  file(s)
──────────────────────────────────────────────────────────────  ────  ──────────────
A  Parse-pass lift `[e1, e2, ...].ident(args?)` →               small parse.clj
   `[e1.ident(args?), e2.ident(args?), ...]` at arm-head
   position
B1 Make `:bracket-list` a legal base in                         small parse.clj
   `strip-stream-combinator-chain`
B2 Remove parse.clj:3135 rejection                              small parse.clj
B3 Teach `expand-stream-combinators` to emit N subscriptions    small parse.clj
   each carrying the shared combinator chain when base is
   bracket-list
B4 Subscribe-site emission walks N sources, attaching the       medium emit.clj /
   same xf chain to each subscription record                          lower.clj
B5 Reject `<: bracket-list.combinator -> self` with a           small parse.clj
   walk-vs-first diagnostic
C  Tests + migrate example                                      medium test/, examples/
```

A, B1, B2, B3, B5 are parse-layer edits. B4 is the single
non-trivial piece: the current combinator-chain subscribe path
attaches to one subscription record; for bracket-list it must attach
to N. The xf chain itself is unchanged.

## Test matrix

```
case                                                   expectation
─────────────────────────────────────────────────────  ─────────────────────────
[a.died, b.died].first() -> done                       winner's body runs once,
                                                       both subs torn down
[a, b].died.first() -> done                            lift produces identical
                                                       AST to the above
[a, b].died -> done                                    bare bracket-list compat
                                                       path, unchanged from 315
[a, b].died.first() -> self                            parse error: walk-vs-first
[a, b].event(x: Int).first() -> done                   payload destructure lifts
                                                       across sources
[a.died, b.started] -> done                            heterogeneous events,
                                                       bare bracket-list compat
[a.died, b.started].first() -> done                    heterogeneous events,
                                                       explicit first
workers.died(e: Worker).first() -> done                single-source fan-in +
                                                       combinator, already
                                                       works, pin regression
```

## Scope cuts explicit

Out of cycle-317.

- Shared `__block` state for walk-transitions.
- Deprecation of bare bracket-list arm head.
- Inline-atom-ctor case `[Worker(url: "..."), Worker(url: "...")].died`.
  Field synthesis for retention is a separate problem; without a
  holder, the ctor-ed atoms are deallocated before subscription
  dispatch. Follow-on cycle.
- `.filter` / `.map` chained before `.first()` on bracket-list.
  Payload-type uniformity across sources needs its own checker; not
  this cycle.

## Close criteria

- Parse pass lifts `[a, b].ev` at arm-head positions.
- `[a.ev, b.ev].first() -> done` and `[a, b].ev.first() -> done`
  both lower, compile, and run with correct transducer teardown.
- `bracket-list-arm.cxc` example still runs and produces `one-died\n`
  under its current bare-bracket-list form (compat path preserved).
- A second example / test covers the `.first()` explicit form.
- Full test suite green. Reflection check green.

## Related

- `hickey-cycle-315-close.md` — original shipped shape.
- `hickey-cycle-315-stream-transducers.md` — transducer infrastructure
  (`.first()`, `.take(n)`, `.filter(p)`, `.map(f)` combinator blocks).
- `hickey-cycle-316-reducible-transducer-unification.md` — the
  Reducible-Transducer unification work this cycle rhymes with.
