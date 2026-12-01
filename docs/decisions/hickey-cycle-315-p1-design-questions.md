# cycle-315 Phase 1 — design questions surfaced during implementation

Addendum to [hickey-cycle-315-stream-reduce-and-combinators-plan.md](hickey-cycle-315-stream-reduce-and-combinators-plan.md).

Exploration during P1.2 landed three open questions that need a
decision before clean lowering can land. Documenting them here so
they're on the surface and not buried in commit messages.

## What cxc already has

Not P1 blockers, but important framing.

- `<: source.event -> phase` as a receive-glyph arm subscribes to a
  source atom's named stream today. lower.clj lines 9048-9067 handle
  this, selector is `cxc_receive_<stream>:`, payload comes from
  `:stream-payload-index` on the source class.
- `<: field.method(args) -> phase` as a method-stream subscription
  (lower.clj 9068-...): method must return `Stream of T`, payload
  type comes from the method's `:return-type-node`'s `:inner`. Used
  today by FFI-returned streams (`Clock.every`).
- Stream-emit sites (`:>`) synthesize a `cxc_emit_<stream>` method
  that owns fan-out across subscribers via a per-stream
  NSHashTable.

So cycle-315 P1 is extending the existing stream machinery to
expose streams as observation-layer values, not inventing a new
runtime primitive.

## Question 1 — the argument form of `.events_of`

RESOLVED 2026-12-01 to the lambda form. The convention cxc already
uses for per-element method calls (`xs.map(x => x * 2)`,
`xs.filter(x => x > 0)`, `xs.for_each(e => console.write(e))`)
extends to stream fan-in without any new grammar.

```
atoms.events_of(a => a.died)
workers.events_of(w => w.finished)
```

The lambda body is a stream-returning expression. `a.died` is
already a stream reference today, the `<: source.died` receive head
reads the same `.died` stream. The lambda carries that reference
per element.

### Why the other candidates were rejected

Leading-dot symbol `atoms.events_of(.died)` reads cleanest but
needs a new argument-position grammar branch. Not worth the parser
cost when the lambda form works.

String literal `atoms.events_of("died")` loses refactor safety
(rename of a stream breaks the string silently) and reads as the
Clojure-style anti-pattern (keywords exist exactly to avoid
strings-as-identifiers).

Method reference `atoms.events_of(atoms.died)` repeats the
receiver and doesn't generalise cleanly to per-element transform.

### Side benefit the lambda form unlocks

The lambda body is any stream-returning expression, not just a
named stream reference. So filter, map, and compose land inside
the lambda for free.

```
# Transform at the per-element layer
workers.events_of(w => w.events.filter(e => e.ok))

# Different streams per worker shape
workers.events_of(w => w.primary_stream)
```

Strictly more expressive than the symbol-literal options.

## Question 2 — placement of `.events_of`

RESOLVED 2026-12-01, collapsed by the Question 1 resolution.

The lambda form means the single-atom case doesn't need
`.events_of` at all. `atom.died` is already the stream reference.
`atom.events_of(_ => _.died)` would wrap one atom in a trivial
lambda for no gain.

`.events_of` lives only on `List of Atom`, in the list-container
synth. Its role is merging the per-element streams returned by
the lambda. No auto-synthesis on every atom. One method on one
receiver type.

Semantics stay unambiguous. `atoms.events_of(a => a.died)` emits
one event per atom's `.died` phase entry, merged in timestamp
order (see Open Issue on event ordering below). The merged stream
terminates when every element's stream terminates.

## Question 3 — `.reduce` on `Stream of T` placement

The design doc writes `:-` observations that terminate reduces.

```
results :- atoms.events_of(.died).reduce([], append)
```

This is problematic in the current observation semantics. Observations
are LAZY. They compute on read. A stream-reducing observation can't
be lazy because the reduction must consume events as they arrive.

Three resolution shapes.

### 3a. Eager observations for stream-reducing

The compiler detects a stream-reducing observation and marks it as
eager. Subscription hooks up at atom construction. The accumulator
field is private. The observable reads the accumulator.

Cost. Breaks observation uniformity. Readers who see `:-` have to
check whether it's lazy or eager.

### 3b. Reduce-terminated streams produce a `Reduced of T` wrapper

```
results :- atoms.events_of(.died).reduce([], append)
```

Here `results : Reduced of List of Event` carries a value plus a
`.ready` flag. Reads of `results` while not ready return the current
accumulator snapshot plus `ready: false`. Reads after termination
return the final value plus `ready: true`.

Cost. Introduces a new type. Users have to unwrap via `.value` or
`.ready` checks.

### 3c. Explicit `accumulated` keyword

```
accumulated results :- atoms.events_of(.died).reduce([], append)
```

Variant of 3a with explicit marking. The `accumulated` keyword tells
the reader this observation is eager.

Cost. New keyword. Grows the glyph vocabulary we were trying to
avoid.

### Recommendation

3b (Reduced of T). Keeps `:-` uniform. The `.ready` flag is
honest about the asynchronous nature of the reduce. Pattern-matching
or `|: results.ready` reads cleanly.

```
def Batch(inputs: List of Input):
    results :- inputs.map(x => Worker(x))
                     .events_of(.died)
                     .reduce([], (acc, e) => acc.append(e.output))
    -> done
        |: results.ready
```

Reading `results.value` in the `done` phase returns the final list.

## Status

All design questions resolved 2026-12-01.

Q1 and Q2 — lambda form `atoms.events_of(a => a.died)`. One method
on `List of Atom`. The single-atom case uses `atom.died` directly
and needs no new method.

Q3 — Pure sugar over the existing hand-rolled accumulator pattern.
The method chain `.filter().map().reduce()` fuses at lowering into
one per-event arm walking the stream once. The surface exposes
`results.value` and `results.ready` on the reducing observation.
The compiler emits hidden `_results_accum`, `_results_pending`,
`_results_ready` fields on the enclosing atom and maintains them
through the per-event arm. No new type, no new runtime primitive,
no first-class transducer value. Pipeline reuse via ordinary
method factoring on the reducer / predicate / mapper functions.

Q4 — Dissolved. `.first()` replaces `.race()` with FRP semantics.
Losers keep running to natural completion, their events are
discarded by the first-coordinator atom. No `Cancellable` protocol,
no `cancel_phase:` declaration. Cancellation is a later orthogonal
combinator (`.first_cancel` + `Cancellable`) if ever needed.

Q5 — Timestamp order in merged streams, deterministic trace replay.

Q6 — `.take_until` unsubscribes at the boundary and logs the cutoff
in the trace as an event. Source atom keeps running.

Q7 — Compile error when the `.events_of` lambda returns a
non-stream expression.

Noted but out of scope. Message queue, output streams, and trace
are three surfaces on conceptually one atom-wide event stream.
Current runtime keeps the three-mechanism split for perf. Cycle-315
surface aligns with the unified view so a later runtime move stays
additive. Full unification is Phase 5 research tier.

Implementation (P1.2 — P1.5) unblocked. P2 landed 2026-12-01 as
commit 868dc7e.
