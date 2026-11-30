# hickey-cycle-315 — stream-reduce and lifecycle combinators

Scope memo. Surfaces the existing internal stream machinery (`:>` emit,
`<: other.event` subscribe, `collect-stream-shapes`) as first-class
`Stream of T` values. Composition verbs (`.map` / `.filter` /
`.take_until` / `.reduce`) apply to those streams. Lifecycle
combinators (`.seq()`, `.par()`, `.race()`, `.fanout(f)`) land as
`List of Atom` methods that lower to coordination atoms. Trace viewer
renders the composition as visual structure.

## Context

The composition cost today is manual wiring. Fan-in, pipelines,
races, retries are each built out of self-sends, phase arms, and
subscription. Three failure modes have accumulated:

1. **Bug class.** `List of Atom` + `.died` fan-in weakens across
   `append` rebuilds (memory: `corvid-list-fanin-weakref-drift`).
   Each coordination atom reinvents subscription-lifetime management.
2. **Readability.** A pipeline is 30 lines of coordination atom with
   counter fields and guard arms.
3. **No equational reasoning.** `(A ; B) ; C` associativity is
   reproven per app.

cxc already models streams internally. Classes emit named streams
via `:>`. Subscribers write `<: source.event -> phase`. The compiler
tracks `:stream-index`, `:stream-order`, `:stream-payload-index`,
`:stream-subscriptions` tuples. Nothing here is new runtime
semantics. The gap is surfacing those streams as values that users
can compose.

## The move

`:-` reduces over any reducible, including event streams. One
observation form, one composition algebra, one lowering target.
No new glyphs.

```
concept           existing form                     role
───────────       ──────────────────────────        ────────────────────
Event             phase transition or message       atomic unit
Stream of T       trace projection (existing)       reducer source
Reducer           (acc, event) -> acc               step function
Transducer        reducer -> reducer                composition
```

The observation glyph `:-` is already a reducer declaration, applied
synchronously to field values. One glyph covers more ground once the
domain extends to event streams. The same glyph carries derivation,
fan-in, pipeline, race, retry.

## Primitive set

### Add

- `Stream of T` as a parametric type. `T` is the stream payload type
  (the message signature of the emitting event).
- `.events_of(phase_or_message)` on atom and on `List of Atom`,
  returning `Stream of T` where `T` is the payload.
- `.reduce(init, step)` on `Stream of T`, returning the accumulated
  value when the stream terminates.
- `.map(f)` / `.filter(p)` / `.take_while(p)` / `.take_until(p)` on
  `Stream of T` as transducers.
- Combinator methods on `List of Atom`: `.seq()`, `.par()`, `.race()`,
  `.fanout(f)`, each returning an atom whose lifecycle is the
  composition.

### Elide

- `-> init` when its body is empty. The first phase named in any
  chain becomes the entry.

### Do not add

- No new glyphs. Composition stays at the method-call layer.
- No `collect` as a separate verb. It is one specific reduce.
- No `Future` / `Promise` / `Signal` / `Channel` types. Atoms stay
  the only async primitive.
- No user-defined operators and no infix for `.seq` / `.par` /
  `.race`.

## Surface deltas

Fan-out with collect, today:

```
def Batch(inputs: List of Input):
    workers : List of Worker
    pending : Int
    results : List of Result
    -> init
        workers => inputs.map(x => Worker(x))
        pending => workers.count
        results => []
    init -> running
    self <: workers.died(w: Worker) -> running
        results => results.append(w.output)
        pending => pending - 1
    * -> done
        |: pending == 0
```

After cycle 315:

```
def Batch(inputs: List of Input):
    results :- inputs.map(x => Worker(x))
                     .events_of(.died)
                     .map(e => e.output)
                     .reduce([], append)
    -> done
        |: results.ready
```

Sequential pipeline:

```
pipeline :- [stage_one(), stage_two(), stage_three()].seq()
```

Race with timeout:

```
result :- [fetch(), timer(seconds: 5)].race()
```

Nested composition:

```
result :- [primary(), [secondary(), tertiary()].race()].seq()
```

## Phases

### Phase 1 — Stream of T + reduce

Compiler-level work. Surfaces the existing stream machinery as a
value type.

- `type_kw.clj`. Add `Stream of T` to the parametric type vocabulary.
  Lowers to an ObjC class wrapping a payload queue and a
  completion flag. Reuses the subscription machinery that
  `<: source.event` already emits.
- `parse.clj`. Recognise `.events_of(phase_name)` and
  `.events_of(message_name)` as method-call forms on atom or
  `List of Atom` receivers. Payload type inference from
  `:stream-payload-index`.
- `lower.clj`. `.events_of(e)` lowers to a subscription registration
  plus a stream handle field on the containing atom. `.reduce` on
  a stream lowers to a per-event arm that applies the step function
  to the accumulator. `.map` / `.filter` / `.take_until` lower to
  transducer composition.
- `emit.clj`. Emit the ObjC class for the stream wrapper. Emit the
  subscription hookup for `.events_of`. Emit the per-event arm for
  `.reduce`.
- Tests. Build-test one example per primitive. Scenario-test the
  reduce-over-died fan-in case against the existing
  List-of-Atom-plus-died pattern.
- Documentation. One PATTERNS entry showing the new form against
  the before shape.

### Phase 2 — `-> init` elision

Parser rule. When `-> init` has no body and no field initialisers,
the keyword `init` is elidable. The first named phase in any
transition chain becomes the entry.

- `parse.clj`. Accept implicit init when the first phase is
  declared without a preceding `-> init` line.
- Migration pass on `docs/rosetta/`, `compiler/examples/`, and
  `docs/writing-corvid/` samples to drop bare `-> init`.
- `docs/spec/spec-cxc-v1.0.md`. Update §4.10 with the elision rule.
- Tests. One fixture pair (with and without the keyword) per
  shape (record, parameterised atom, non-parameterised atom).

### Phase 3 — Combinator library on List of Atom

Pure library layer on top of Phase 1. No compiler change.

- `compiler/resources/prelude/`. Add `.seq()`, `.par()`, `.race()`,
  `.fanout(f)` as `List of Atom` methods, each returning a
  coordination atom.
- Each method's body is a call sequence against the Phase 1
  primitives (`.events_of(.died)`, `.reduce`, etc.).
- Tests. One build-test per combinator, one scenario comparing
  the combinator form against the hand-rolled coordination atom.

### Phase 4 — Trace viewer labelling

Viewer-only work. Reads combinator metadata from the emitted
coordination atoms and renders composition as visual structure.

- `compiler/tools/viewer-cljs/`. Add combinator-aware rendering.
- A `.seq()` atom renders as a ribbon connecting its children.
- A `.par()` atom renders as a split-join over its children.
- A `.race()` atom renders as a split with cancel markings on
  losing branches.
- A `.fanout(f)` atom renders as a fan-out followed by fan-in
  ribbon.
- Source carries no change. The viewer reads `:combinator-kind`
  from shape sidecars emitted during Phase 3.

### Phase 5 (deferred, research tier)

CSP-style refinement checking on event streams. Separate
workstream. Not in cycle 315.

## Lowering strategy

Each combinator lowers to the coordination atom shape cxc emits
today. The compiler owns subscription lifetime, cancel paths, and
counters.

```
combinator      lowers to
────────────    ────────────────────────────────────────────────
.seq()          coordination atom; .died phase arms chain each
                child's end to the next child's start
.par()          coordination atom; .died fan-in with a count field,
                transitions to done when count reaches child count
.race()         coordination atom; .died fan-in; first winner
                triggers cancel sends to the other children
.fanout(f)      map f over the input list into a workers field,
                pair with .events_of(.died).reduce(...) observation
.events_of(p)   subscription registration against the source atom
                for phase or message p; emits one event per entry
```

## Non-goals

- Backward compat break. Existing fan-in and pipeline atoms stay
  legal. The new form is additive.
- Channels as first-class values. Atoms remain the sole async
  primitive.
- Macro-style compilation. All lowering is direct.
- Async IO primitives outside the atom model.

## Open questions

- Cancellation semantics for `.race()`. First to reach `end` wins,
  losers get a `.cancel` message. Open whether every atom can be
  cancelled cleanly, or whether some lifecycles require an explicit
  `cancel_phase` declaration on atoms that want this. Default
  landing proposal is a `Cancellable` protocol that opts an atom
  into receiving `.cancel`, with no-op semantics for atoms that
  did not opt in.
- Event ordering in `Stream of Event` for `.par()` over
  concurrently-running atoms. Timestamp wins for deterministic
  trace replay. Source order wins for readable composition
  semantics. Default landing proposal is timestamp, with a trace
  replay flag to reorder by source index for debugging.
- Laziness of stream observations. Current scalar observations are
  lazy, computed on read. Streams complicate this when the
  reducer subscribes to atoms. Default landing proposal is lazy at
  declaration time, eager once first read, with subscription
  established at that transition.
- `.take_until` on infinite streams needs a clean trace-replay
  story for events discarded after the cutoff. Default landing
  proposal: discarded events are logged in the trace as `cut-off`
  events, so replay sees the boundary explicitly.

## Success criteria

- `corvid-list-fanin-weakref-drift` memory entry retires. The fan-in
  bug class closes structurally because `.reduce` owns the
  subscription lifetime.
- `docs/rosetta/game-of-life.cxc` and any coordination atoms in
  other rosetta samples shorten by replacing hand-rolled
  coordination with combinator calls.
- `docs/PATTERNS.md` gains one entry per combinator with the
  before-and-after shape.
- Trace viewer renders composition as visual structure, not only
  message flow.

## Relation to the v1.0 stabilisation stance

Pre-v1.0 memory (`corvid-pre-v1-stabilization`) says fix spec drift
before features. Cycle 315 is additive feature work. Phase 2
(`-> init` elision) is stabilisation, it removes a redundant
surface, and it fits pre-v1.0. Phase 1 is additive but can be
spec'd for v1.0 if landed cleanly. Phase 3 is a library catalog
that grows over time. Phase 4 is viewer work on its own cadence.
Phase 5 is post-v1.0.

Minimum v1.0 inclusion is Phase 2. Moderate is Phase 1 + Phase 2
with `Stream of T` in the spec. Everything beyond is deferable
without breaking v1.0.

## Scope sketch

```
phase    items                               compiler surface
─────    ─────────────────────────────       ──────────────────
P1       1 type, 4 stream methods,           parse + lower + emit
         .events_of on atom + list
P2       1 parser rule, 1 migration pass     parse only
P3       4 methods on List of Atom           prelude (cxc source)
P4       4 visual renderings                 viewer-cljs only
P5       refinement checker                  separate module
```

The whole plan reduces to one sentence of intent. `:-` reduces over
any reducible, including event streams, and compositions are
methods on `List of Atom`. Everything else is implementation
detail of that sentence.
