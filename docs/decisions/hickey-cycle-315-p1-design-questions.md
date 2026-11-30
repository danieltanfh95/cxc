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

`atom.events_of(???)` is a method call. The argument has to be
either a phase name (`.died`, `.running`) or a message name (`fire`,
`finished`). cxc source does not have a syntactic form for
"name of a phase / message as a value".

Three candidate shapes, each with a cost.

### 1a. Leading-dot symbol literal

```
atom.events_of(.died)
atoms.events_of(.died)
```

Mirrors Swift's enum-case shorthand, and cxc already has `.name` in
enum cases (`.red`, `.green`). Parser extension required: the dot
prefix in argument position expands to a `:phase-ref` or
`:msg-ref` symbol literal that the compiler resolves against the
source atom's stream index.

Cost. Parser grammar touches a new form. Risk of collision with
dot-access on an implicit self is low since argument position isn't
an expression receiver.

### 1b. String literal

```
atom.events_of("died")
```

No grammar change. Compiler resolves the string at lower time
against the stream index. Loses compile-time refactor safety (rename
of a stream breaks the string silently).

Cost. Readability regression. Strings-as-identifiers is the
Clojure-style anti-pattern (keywords exist exactly to avoid this).

### 1c. Method reference

```
atom.events_of(atom.died)
```

The argument is the field-access shape cxc already uses for
subscription heads. The expression doesn't evaluate as a value,
it's passed as an unresolved reference. Needs a parse-time mark
that this argument is in method-reference position, not
value-expression position.

Cost. Awkward when the receiver is `atoms` (a list). Users would
write `atoms.events_of(atoms.died)`, which repeats the receiver.
Doesn't generalise to literal phase names.

### Recommendation

1a reads cleanest and matches Swift/Clojure precedent for
"symbolic value in a context". Parser cost is one grammar branch.
Move the decision to design review before implementation starts.

## Question 2 — `events_of` on `List of Atom`

Semantics for the list receiver are clear in prose. `atoms.events_of(.died)`
emits one event per atom's `.died` phase entry. The merged stream
terminates when every atom in the list has terminated.

Two implementation shapes.

### 2a. Auto-synthesize `.events_of` on every atom

During build-atom-env, add an `.events_of(name)` method entry to
every atom's method-index. Return type is `Stream of T` where T is
the phase's payload type. Lower to a one-shot subscription
registration.

For `List of Atom`, the list-container synth adds a matching
`.events_of(name)` method that fans out the subscription across
every list member and merges events.

Cost. Build-atom-env grows one synthetic method per atom. The
per-phase payload type resolution needs the stream-index available
at synthesis time, which it already is.

### 2b. Compiler-magic dispatch

`.events_of` is recognized at lower time as a special method name,
dispatched directly without going through the method-index. Lower
owns the subscription hookup.

Cost. Breaks the "all methods are first-class in the method-index"
invariant. Harder to document because `.events_of` isn't visible
in any class's surface.

### Recommendation

2a (auto-synthesis). Fits the existing method-index discipline.
`.events_of` becomes a discoverable method on every atom, visible
in the REPL doc op, and the lowering reuses existing method-call
machinery.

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

All three questions are design, not implementation blockers in
principle. Implementation can proceed once each has a decision.
Sketch recommendations above are my current read; defer to the
user before coding to grammar-level choices.

## Next clean-landable step

P2 (`-> init` elision) is independent of the questions above and
can land cleanly while the P1 shape is being decided. Proposing to
proceed with P2 ahead of P1.2 unless the user's strict 1→4 order
takes precedence.
