# hickey-cycle-315 — stream combinators via transducers

Follow-on from the cycle-315 close note. Direction locked on
2026-12-01 — arm-head stream combinators (`.first()`, `.take(n)`,
`.filter(p)`, `.map(f)`) land as a Seq+transducer unification rather
than as four hand-rolled per-combinator desugars.

## Why not hand-rolled sugar

A per-combinator desugar is surface-correct but commits the compiler
to the wrong abstraction. Each combinator becomes a special case,
composition is a sequence of rewrites rather than a value, and there's
no path to adding new combinators without new desugars. Hickey's point
on transducers is composition as the primitive, not iteration as the
primitive. If cxc internalises that, stream combinators generalise.

## The model

A transducer wraps a dispatch function. For stream dispatch, the
dispatch function is "invoke the arm body for this event". A
transducer intercepts: it can call the dispatch function (maybe with
a transformed event), skip the call, signal end-of-subscription, or
all three per event.

```
transducer signature       BOOL (^)(id event, void (^dispatch)(id))

semantics                  returns YES to keep subscription alive,
                           NO to remove it from the source's hashtable
```

Each combinator at compile time becomes a block that closes over its
state (counter for `take`, flag for `first`, lambda body for
`filter`/`map`). Composition is a block that chains two transducers:

```
compose(outer, inner)      ^BOOL(id e, void (^k)(id)) {
                             __block BOOL innerAlive = YES;
                             BOOL outerAlive = outer(e, ^(id e2) {
                               innerAlive = inner(e2, k);
                             });
                             return outerAlive && innerAlive;
                           }
```

The arm-head chain `source.event.filter(p).first()` lowers to a
composed transducer attached to the subscription. Dispatch runs each
event through it before invoking the arm body.

## Surface

```
single combinator            running <: source.event.first() -> phase
                                 body

chain                        running <: source.event.filter(p).first() -> phase
                                 body

payload bound after map      running <: source.event(x: Int).map(x => x * 2) -> phase
                                 body uses x                       # x is now the mapped value

combined with bracket-list   REJECTED at v1.0. Bracket-list expands
                             to N arms; combinators on the merged
                             stream need shared state across arms,
                             which is outside the single-arm model.
                             Separate cycle.
```

## Runtime pieces

```
piece                           where lands                 size
──────────────────────────────  ──────────────────────────  ──────
_CxcSubscription ObjC class     cxc/emit.clj preamble       small
   .subscriber (weak)
   .transducer (copy, nullable)

Hashtable storage change        selectors.clj               small
Subscription records replace    stream-subscribers-prop +
bare `id`                       every subscribe path

Dispatch loop rewrite           emit.clj :stream-fanout     medium
Run each event through the
subscription's transducer

Combinator block generation     new lower.clj path          medium
.first  → __block BOOL + guard
.take   → __block int64_t + guard
.filter → predicate block call
.map    → payload rewrite

Compose helper                  C preamble                  small
_cxc_xf_compose(outer, inner)

Subscription-site lowering      new lower.clj path          medium
Detect combinator chain, emit
per-combinator blocks, compose,
pass to subscribe call

Weak-ref lifecycle on           _CxcSubscription class      small
subscription records
```

## Scope cut

v1.0 ships two combinators via the transducer abstraction:

```
.first()      arity 1    stop after first event
.take(n)      arity n    stop after n events
```

`.filter(p)` and `.map(f)` parse-accept but lower rejects with a
pointer to this doc. Reason: both need the transducer to inspect or
rewrite the payload, which requires a typed-payload transducer. The
current `_CxcXf` is a gate (`BOOL (^)(id event, void (^k)(id))`)
with `event` passed as `self` for first/take. Filter needs the real
payload bound to an `id`, map needs a mutable override of the
dispatch args. Both shapes land in the follow-on cycle alongside
scalar-payload boxing.

Deferred at v1.0 (parse-accept + lower-reject, or straight parse-reject):

```
.filter(p)   .map(f)
.skip(n)     .last         .take_until(sig)
.debounce(ms) .throttle(ms) .buffer(n)
.distinct    .flat_map     .scan(seed, f)
```

The two at v1.0 land the transducer abstraction. The deferred set
each gets its own combinator-block generator in its own cycle.

## Interaction with other cycle-315 moves

- `.phase()` is orthogonal, no change.
- Bracket-list arm head: rejected in combination with combinators at
  v1.0. Error at parse.
- Fan-in subscriber transfer: the subscriber transfer at `.append`
  now carries subscription records including their transducers,
  which is already handled by `addObject:` semantics on the hashtable.

## Implementation order

```
step                                        prereq
─────────────────────────────────────────   ──────────
1  _CxcSubscription class in C preamble     none
2  Hashtable records replace bare `id`      1
3  Dispatch loop runs through transducer    1, 2
4  Compose helper in C preamble             1
5  Subscribe-call accepts nullable xf arg   2
6  Combinator-block generators              1
7  Arm-head chain detection in parse        6
8  Subscribe-site emission uses xf chain    6, 7
9  Test coverage per combinator             8
10 Bracket-list + combinator rejection      7
```

Steps 1-5 are infrastructure; steps 6-10 ship surface. Infrastructure
must land before surface — if infrastructure leaks into other code
paths, surface tests surface those regressions.

## What this is NOT

Not stored stream values. A stream in cycle-315 is still only legal
at arm-head position. Users can't write `alias my_stream :- source.ev`.
That's its own cycle because it opens channel semantics, lifetime,
resource cleanup.

Not user-defined transducers. The four combinators are
compiler-blessed. Writing a new transducer requires a compiler
change. User-defined transducers would need a `Transducer of T →ₓ U`
type and an `apply` method, which is future work.
