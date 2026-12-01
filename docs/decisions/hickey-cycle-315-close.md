# hickey-cycle-315 — close note

Cycle-315 opened with an ambitious scope around first-class streams and
lifecycle combinators. Through the design conversation the scope
collapsed onto cxc-native primitives that re-use existing machinery.
This note records what landed, what was explicitly deferred, and why.

## Landed

```
item                                   shape                                      commit
─────────────────────────────────────  ─────────────────────────────────────────  ────────
-> init elision                         empty `-> init` drops, init-transitions   868dc7e
                                        still parse cleanly
.all(p) / .any(p) on List and Seq       sugar over filter.count comparisons       36b8646
.phase() user observation on atoms      sugar over existing @property phase       f43d3a7
Bracket-list arm head                   <: [a.ev, b.ev] -> phase desugars at      97b7acb
                                        post-parse to N single-source arms
Fan-in subscriber transfer on rebuild   .append / .filter / .sort_by / .concat    4c08b28
                                        / .slice copy subscribers from old list
                                        to new list so delivery spans versions
```

Full test suite stays green. 1269 tests, 3918 assertions, 0 failures.

## Deferred

Three items were explored in design conversation and prototyped far
enough to understand scope, then parked.

### `_` as per-fire message slot

Shape. `<: source.event(_: Worker) -> phase` binds the message to `_`
instead of naming it. The payload-key name match in the subscription
validator was relaxed to accept `_` as a positional wildcard.

Blocker. ObjC selector synthesis encodes receive-side payload names
into the selector itself
(`cxc_stream_done_from_WorkerWithsender:v:`). A receive with `_`
generates a selector that doesn't match the emitter's selector. Fixing
this means keying selector synthesis on source-side canonical names
regardless of receive-side rename. That's a cross-cutting change in
the subscription glue. Not a v1.0 scope.

Deferred to a follow-on cycle that refactors selector synthesis.

### Stream combinators (`.first()`, `.filter(p)`, `.map(f)`, `.take(n)`)

Shape. Arm-head combinators chain off a stream reference in the
receive position. `source.event.first()` fires once. `.filter(p)`
gates on a predicate. `.map(f)` transforms the payload. `.take(n)`
fires at most n times.

Design settled. Parse at arm-head position only, not as general stream
values. Scope the combinator set tightly — four methods at v1.0, no
`.skip`, no `.last`, no `.debounce`. Each combinator desugars at
post-parse.

Blocker. Each combinator needs its own transformation. `.first()` and
`.take(n)` inject hidden counter fields plus guards. `.filter(p)`
inlines the predicate as a guard. `.map(f)` substitutes the payload
binding for the lambda result. All four touch the arm-body shape, and
the implementation surface is larger than fits a single-session
landing. Half-right implementations would corrupt downstream passes
that depend on arm-body invariants.

Deferred to a follow-on cycle with its own commit per combinator.

### Trace viewer rendering

Shape. The trace viewer renders bracket-list arms as a single multi-
source edge, and visualises `.phase()` reads inline. Would make the
cycle-315 surface additions legible in the viewer.

Status. Not investigated in depth this session. The underlying trace
data already carries the information — this is a frontend addition.

Deferred.

## What changed in the design direction

Three times through the session the scope was recut on a user push-back.

**Collapse 1.** Original plan opened `Stream of T` as a first-class
type with `.events_of` / `.map` / `.filter` / `.reduce` methods, plus
a `Reduced of T` envelope for streaming observations. The user
challenged this as JavaScript-flavoured rather than cxc-native. The
rework kept existing arm-head subscription as the primitive and
pruned stream-method surface entirely.

**Collapse 2.** Follow-up pulled the combinator layer back in but
scoped tightly — arm-head only, no stored stream values, four methods
cap. "The message queue is there after all" was the hinge, re-opening
combinators as surfacing existing machinery rather than inventing a
runtime.

**Collapse 3.** On the arm-body expressivity side, the user explored
a `<-` glyph that would read like signal declaration. That path landed
back on `:-` territory, and the decision was to keep `=>` as the
state-transition arrow uniformly.

## Rules ratified by this cycle

- `-> init` is elidable when its body is empty.
- Bracket-list arm head is the race shape for heterogeneous sources.
- `.phase()` is readable as `String` on every non-container atom.
- List-of-Atom fan-in survives rebuilds via explicit subscriber copy.
- `.all(p)` and `.any(p)` are the completion / existence predicates
  on List and Seq.
- Stream combinators, `_` slot, and viewer rendering are follow-on
  cycle material.

## What comes next

The shape of the follow-on cycle depends on which direction the author
pulls next.

- Correctness-forward — selector synthesis refactor unblocks `_`.
- Expression-forward — arm-head combinator desugar, starting with
  `.first()`.
- Visibility-forward — trace viewer additions.

Each is well-scoped as a standalone cycle. None blocks another.
