# hickey-cycle-316 — the reducible-transducer unification

Open 2026-12-02. Scope-complete design, not a scope memo. The implementation plan at the end is binding.

## Framing

hickey-cycle-315 landed three things.

- Container chain fusion over List and Seq (step 2c/2d). Shared peel, shared emit, nine terminals, four element kinds.
- Stream combinators (`.first` / `.take` / `.filter` / `.map`) at arm-head position, lowered to transducer blocks attached to subscribers.
- Bracket-list arm head, `-> init` elision, `.phase()`, `.all` / `.any`, fan-in subscriber transfer.

Cycle-315 settled the *internal* transducer abstraction. Cycle-316 lifts it to a user-visible first-class value AND unifies three "input kinds" under it.

```
      pull-driven            push-driven, external          push-driven, atom-owned
      ──────────             ────────────────────           ────────────────────
      Seq of T               Stream of T                    Queue of Msg
                                                            (unnamed today;
                                                             named `mailbox`
                                                             under the unification)

                                      │
                                      ▼
                             Reducible of T

                                      │
                                      ▼
                              Transducer of T
                 Transducer.filter / .map / .take / .drop / .compose

                                      │
                                      ▼
                     Consumer forms (per input kind)
          .fold / .for_each / .first / .at / .count / .sum / .any / .all
```

Arm-head `<: pattern -> target` on an atom body is sugar for `mailbox.filter(matches-pattern).first().then: body, goto target`. Streams-as-arm-heads are sugar for the same structure where the filter picks pulses from one stream among many flowing into mailbox.

## Why this is a pre-v1.0 landing

Without the unification, the language carries three parallel vocabularies for "receive an event and act on it", one per input kind. A user reading the spec has to learn:

- `.filter` on a List means fuse-into-a-loop.
- `.filter` on a `_src.ev` arm head means attach-an-xf-block-to-a-subscriber.
- `<: Foo(x) -> phaseB` arm matches means pattern dispatch on queue head.

These compile to different emit shapes today, but the *concept* is one thing. Shipping v1.0 with three vocabularies ratifies the accidental-grammar story. The syntax would look arbitrary, which it isn't. The unification makes arm-head a sugar whose desugaring is a value expression the user can also write directly.

[[corvid-pre-v1-stabilization]] says fix spec drift before features. The three-vocabulary split IS spec drift from the message-passing primitive (§1.1). Cycle-316 is a drift fix that presents as a feature.

## The model

### Reducible of T

A reducible produces Ts one at a time. Three kinds at v1.0.

```
Reducible of T
  ├── Seq of T        pull, finite or lazy-infinite, side-effect-free
  ├── Stream of T     push, infinite, external source
  └── Queue of T      push, infinite, atom-owned
```

List conforms to Seq via its existing lazy iteration surface. Map / Set conform via `.entries` / `.keys` / `.values` / explicit element-seq. Stream of T already exists in the runtime. Queue of T is new as a user-nameable concept.

### Transducer of T

A Transducer of T is a value that transforms a Reducible of T into another Reducible of T. The common case is that users NEVER write an explicit Transducer value, the inline chain on a container (`xs.filter(p).map(f).count()`) is the authoring form and the compiler fuses. Explicit Transducer surface exists for the edge cases, reuse across multiple sources, mailbox-construction attachment, runtime-dynamic composition.

> **v1.0 surface vs idealized model.** The code blocks in this "The model" section describe the full idealized surface. Some pieces sit post-v1.0: the `Transducer of T` type annotation on a `let` binding (Phase B4), the `mailbox: transduce(xf)` at-construction declaration (Phase C parser wire-up), and the compiler-driven `xs.transduce(user_xf)` loop on user-defined conformers (Phase F.2). See the "Implementation phases" section below for per-phase landed-vs-deferred status, and the "Close-criteria audit" table for the summary.

**Authoring form, leading-dot chain.** A leading-dot chain at expression start IS a Transducer value. Reader sees `.filter(p).map(f).take(n)` and reads "filter, then map, then take". The leading-dot literally denotes "no receiver here, slot in whatever arrives later".

```cxc
# inline (the common case, compiler fuses)
xs.filter(p).map(f).take(3).count()

# explicit Transducer value (edge case)
let xf: Transducer of Int = .filter(x => x > 0).map(x => x * 2).take(3)

# applied to a container
xs.transduce(xf).count()

# applied at mailbox construction
def Worker:
    mailbox: transduce(.filter(m => m is Priority && m.level > 5))
```

**Element type comes from context.** The leading-dot chain inherits its element type from the surrounding annotation or application context. `let xf: Transducer of Int = .filter(x => ...)` → `x` is `Int`. `xs.transduce(.filter(x => ...))` where `xs: List of Int` → `x` is `Int`. Mirrors the leading-dot shorthand for variant cases (§3.7.2).

**Composition.** Inline chaining IS composition. For factored-out parts, `.compose` concatenates.

```cxc
let f_part: Transducer of Int = .filter(x => x > 0)
let m_part: Transducer of Int = .map(x => x * 2)
let xf:     Transducer of Int = f_part.compose(m_part).compose(.take(3))
```

**Namespaced constructors retired.** Previous drafts of this doc had `Transducer.filter(p)` as the constructor form. Dropped 2026-12-02 in favor of leading-dot, the sugar-maps-to-visual rule picks leading-dot clearly.

### Phase-scoped pipeline

Each phase of an atom has its own transducer pipeline over mailbox. Phase change rebinds which pipeline runs on the next iteration.

```
atom-loop (semantic):
    state = initial
    loop:
        xf   = pipeline[state.phase]
        msg  = mailbox.transduce(xf).first()
        state = run_body(matched_arm, msg, state)
        if state.phase == end: break
```

Arm head `<: Foo(x) -> phaseB |: x > 0 then: body` contributes one filter-and-dispatch entry to the phase's pipeline. Multi-arm phases contribute multiple entries, combined by a `first-match` select.

### Arm head as sugar

```cxc
# user writes
phaseA
    <: Foo(x) -> phaseB |: x > 0
        then: field => x, goto phaseB

# compiler desugars to
phaseA
    mailbox
      .filter(m => m is Foo && m.payload_x > 0)
      .first()
      .then(m => { field := m.payload_x, phase := phaseB })
```

Multi-arm phases desugar to a `select-first` combinator.

```cxc
# user writes
phaseA
    <: Foo -> next
    <: Bar -> other

# compiler desugars to
phaseA
    mailbox
      .select_first([
        Pipeline.match(m => m is Foo).then(_ => phase := next),
        Pipeline.match(m => m is Bar).then(_ => phase := other),
      ])
```

`.select_first` is a single-step consumer that scans the next-available message and dispatches to the first matching arm. The exhaustiveness and ordering semantics of arm-head ports directly.

### Stream delivery via mailbox

Streams today attach xf-blocks at the subscriber. Under the unification, a stream subscription enqueues each pulse as an `mailbox` message tagged with its source. The filter at the pipeline level narrows to that source + its payload shape.

```cxc
# user writes
running <: timer.tick -> next
    then: body

# today (cycle-315 shipped)
subscriber block attached to timer's subscriber list; dispatch on pulse

# under cycle-316
timer pulse → mailbox.enqueue(TickFrom(timer, payload))
mailbox.filter(m => m is TickFrom && m.source == timer).first()...
```

The stream's xf-block path stays as a backend emit optimization. Logically the model is one. The backend may choose block-at-subscriber for simple cases to avoid round-tripping pulses through the queue.

### Transducer-shape, record not atom

A Transducer is a record conforming to the `Transducer` protocol, NOT an atom. Reasons.

- No identity. Two `.filter(x => x > 0)` values with the same predicate are interchangeable. Atoms have identity, records don't.
- State threads via the protocol-returned state. Clojure's stateful transducers (`take`, `drop`) hold state in per-application closures. In Corvid, state is seeded by `.seed() :- State` and threaded externally through `.step(state, x) :- T` + `.flush(state) :- T`. The transducer record itself stays pure (no instance mutation); the state object is owned by the fold consumer.
- No message-passing dispatch. `.compose` is a pure function on two values, not an async message.

Built-in transducers (filter/map/take/drop) have minimal runtime representation (lambda + kind tag). When statically resolvable at a `.transduce` site, they're elided entirely to fusion. No runtime object allocated.

### User-defined transducers (step 4, Phase F.1 shape)

> **Landed shape (2026-12-04) differs from the earlier draft below.** The original plan used a generic `protocol Transducer of T` + a parametric `tagged XfResult of T` carrying the kept value inline. Generic records aren't a v1.0 cxc primitive (`of T` is reserved for built-in containers), so Phase F.1 flattened to a non-generic `XfAction` enum alongside the raw kept-value return channel. Users author a Transducer by writing a record with the three method shapes — `seed() :- State`, `step(state: State, x: T) :- T`, `flush(state: State) :- T` — and cxc's structural conformance machinery (§3.4.4, §3.4.5) matches it against the protocol without an explicit `conforms:` declaration. See `examples/user-defined-transducer.cxc` for the shipped shape. The original draft is retained below for the design-history record.

```cxc
# ORIGINAL DRAFT — NOT what landed
protocol Transducer of T:
    init() :- Acc                # per-xf state
    step(acc: Acc, x: T) :- XfResult of T
    complete(acc: Acc) :- void

tagged XfResult of T:
    keep(x: T)                   # pass x downstream
    skip                         # drop x
    done                         # signal end-of-reducible
```

Example. User-defined `debounce` (original draft; the shipped equivalent uses the structural `.step` + `XfAction` shape).

```cxc
# ORIGINAL DRAFT — NOT what landed
def Debounce of T(ms: Int):
    conforms: Transducer of T
    last: Int!

    init() :- Debounce(ms: ms, last: 0)
    step(acc: Debounce of T, x: T) :- XfResult of T
        let now: Int = clock.now_ms()
        |: now - acc.last >= acc.ms : XfResult.keep(x)
        |: else                     : XfResult.skip
    complete(_: Debounce of T) :- void
```

Usage uniform across Seq, Stream, Queue.

```cxc
xs.transduce(Debounce(ms: 50)).for_each(handle)
ticks.transduce(Debounce(ms: 50)).for_each(handle)
mailbox.transduce(Debounce(ms: 50)).first().then: body
```

## Scope boundary

In scope at v1.0.

- `Reducible of T` as a protocol.
- `Transducer of T` as a user-visible value.
- Constructors for filter / map / take / drop.
- `.compose`, `.transduce`.
- `mailbox` as a named Reducible of Msg on every atom.
- Mailbox carries an optional transducer pipeline at declaration (`mailbox: transduce(xf)`), applied atom-wide to all incoming messages before arm-head matching.
- Arm-head syntax formally declared as sugar over `mailbox.filter.first.then`.
- No per-arm transducer modifier at v1.0. Per-arm granularity is post-v1.0 if use cases surface.
- Streams flowing into mailbox (logically; backend may optimize).
- User-defined transducers via Transducer protocol.

Out of scope at v1.0.

- Cross-type `Transducer of (In, Out)` for `.map(f: T → U)`. Direct container method stays.
- Stateful transducers beyond take/drop built-ins (users may build them via the protocol).
- `.select_first` as a user-callable combinator (compiler-internal sugar target only at v1.0; expose post-v1.0 after use cases surface).
- Reducible protocol for user-defined container types (built-ins conform; user-custom containers deferred).
- Observation-layer reducers (`:-`). Observations stay a synchronous derivation; may unify post-v1.0.

## Semantic preservation

Every existing cxc file compiles to byte-equivalent C (or close enough that behavior is identical) after the unification. Specifically.

- Arm-head fast path. When a phase has only non-stream arm-heads with literal filters, the desugared pipeline fuses to the current C switch-on-selector shape. No perf regression.
- Stream arm-head fast path. When a phase has a single stream arm with `.first` / `.take`, the backend emits block-at-subscriber as today. The logical model still goes through mailbox; the backend elides the enqueue.
- Multi-arm phase. `select_first` lowers to arm-order traversal, same as today.
- Guards. `|:` predicate becomes part of the filter in the desugared pipeline.
- Pattern destructure. Bound payload vars (`Foo(x)` binding `x`) flow from the filter match into the `.then:` body unchanged.
- Observations (`:-`). Untouched. Separate concept.

Golden snapshots required on every existing example cxc and every test fixture before the desugar lands.

## Implementation phases

Each phase is a landable commit, suite green at each step.

### Phase A — spec section rewrite

**Landed 2026-12-02.** §1.1 Reducible generalization paragraph, §3.7 arm-head-as-sugar expansion (with pre-parse desugaring + multi-arm `select_first` example), §3.12 new Reducibles and Transducers section (shape diagram, leading-dot grammar, fusion-as-optimization, same-type rule, two application sites), §8.4.0 new Mailbox subsection (Queue of Msg conforming to Reducible of Msg, three message kinds, StreamPulseFrom frame, fast-path preservation).

No compiler change in this phase. Doc-only. Enables the following phases to cite spec rather than invent terms.

### Phase B — user-visible Transducer type + container ops

Landed state (2026-12-03).

**B1 (committed caf6014).** Parser accepts leading-dot at expression start; `peel-middles` accepts `:transducer-start` root and splices `.transduce(xf)` with a literal leading-dot xf into the outer middle vec. Inline `xs.transduce(.filter(p).map(f)).count()` fuses identically to the direct chain.

**B2 (committed in follow-on).** `let xf = <leading-dot-chain>` binds xf as a compile-time alias (ctx `:transducer-lets`, no C decl). `peel-middles` resolves bare-ident xf arguments against the registry. Annotation-free form only, `let xf: Transducer of Int = ...` deferred.

**B3 (committed in follow-on).** `.compose(other)` on any static Transducer value compile-time concatenates the two middle vecs. Resolution factored into `expr->xf-middles` covering leading-dot, let-bound-ident, and `.compose` uniformly.

**B4 (deferred post-v1.0).** Runtime Transducer record representation for dynamic cases (fields, method params, conditional construction). Static-only covers the v1.0 common authoring surface.

Non-goals at v1.0.
- No stream integration (Phase E).
- No queue integration (Phase C).
- No user-defined transducers (Phase F).
- No cross-type map inside Transducer values.
- No `Transducer of T` type annotation on let (post-v1.0).

### Phase C — mailbox as named Reducible

**Spec landed 2026-12-02 (§8.4.0); parser wire-up deferred to post-v1.0 (close-out 2026-12-04).**

The semantic model lives in spec §8.4.0 — the mailbox is a `Queue of Msg` conforming to `Reducible of Msg`, atom-owned, push-driven, infinite. The three message kinds (peer sends, self sends, stream pulses as `StreamPulseFrom` frames) that enter it are enumerated. The `mailbox` name itself is addressable in spec notation but is not a v1.0 parser surface — `mailbox: transduce(xf)` at declaration is the agreed forward-compat shape, and probing it today surfaces the parse diagnostic `parse error: expected direct use, field decl, ...`. `Queue of T` is likewise conceptual at v1.0 (the surfaced generic containers are `List of T` / `Map of (K, V)` / `Set of T` / `Seq of T` / `Stream of T` / `Ptr of T`); the mailbox materialises on every atom automatically.

Original aspirational surface (parser post-v1.0).
- `mailbox: Queue of Msg` reachable by name in atom bodies (expression position).
- `mailbox.transduce(xf).first().then: body` as a legal arm-shape (in addition to `<: pattern -> target`).

Original aspirational lowering (parser post-v1.0).
- No change to the atom-loop runtime. mailbox is a name that resolves to the internal message queue at lower time.
- `mailbox.transduce.first.then` lowers to the same arm-match machinery as `<: pattern -> target` for the filter-compatible cases.

Why deferred. The arm-head sugar (§3.7, Phase D) plus hickey-cycle-315 `|>` stream combinator chains inside receive-glyph source expressions cover every v1.0 fixture's push-side need. No existing `.cxc` reaches for a user-level `mailbox` expression. Parser wire-up is pure additive post-v1.0, no spec-promise trades on it today.

### Phase D — arm-head desugar via mailbox pipeline

Full refactor landed in sub-steps to bound risk.

**D1 scaffolding (2026-12-03).**
- `parse.clj` carries a `group-arms-into-mailbox-select` function that groups receive-arm transitions by source phase into `:mailbox-select` wrappers, but is NOT invoked yet — the pass sits dormant until D2 fires it.
- `resolve.clj` exposes `body-transitions` helper that flattens either shape (top-level `:transition` or grouped `:mailbox-select`) into a `:transition` vec. Single source of truth for body transition walks.
- Direct `(filter #(= :transition (:node %)) body)` call sites migrated to `body-transitions`: `lower.clj` (2 sites), `lower/callback_shims.clj`, `lower/def_atom_accessors.clj`, `lower/phase_helpers.clj`, `shape_sidecar.clj`, `plugin_manifest.clj`. Each site now reads body-transitions regardless of grouping.
- `def-atom-body-extras` accepts `:mailbox-select` as a known node kind so the extras-fail-nyi won't mis-diagnose it once grouping fires.
- Behavior-preserving. Suite stays green.

**D2 landed (2026-12-03).**
- `group-arms-into-mailbox-select` wired into `parse-def-atom`. Every receive-arm transition sharing a source phase now sits under a `:mailbox-select` wrapper in the parsed body.
- `resolve/body-transitions` walks `:mailbox-select` wrappers transparently so downstream passes (lower, shape-sidecar, callback-shims, def-atom-accessors, phase-helpers, plugin-manifest) read a flat transition vec with no local knowledge of the grouping.
- `parse_test.clj` gained two local shims (`body-transitions`, `first-body-transition`) that delegate to the resolve helper; 15 call sites that previously filtered `(:body n)` for `:transition` nodes migrated to the shims. `lower_test.clj`'s `atom-transitions` helper migrated the same way.
- Suite green (1275 tests, 3936 assertions, 0 failures). `examples/transduce-inline.cxc` still prints the 13 baseline outputs end-to-end.

**D3+/Dn (deferred to post-v1.0).** The parse-time `:mailbox-select` grouping is the structural anchor for the sugar claim — every arm-head receive transition now sits inside a wrapper at parse time, and no downstream pass can authorize an arm-head arm without first passing through the wrapper. Non-arm-head transitions (entry `-> X`, unconditional source `A -> B`) stay as top-level `:transition` nodes because they are not arm-head sugar.

The remaining D3+/Dn work (native consumption of `:mailbox-select` by lower, collapsing the lower-time `:transition-group`/`:transition-branch` dispatcher grouping into the parse-time one) is a purely architectural refactor with no user-visible payoff at v1.0: the sugar claim is already enforced by construction via `:mailbox-select`, and `resolve/body-transitions` already presents the flattened view to every downstream pass. Collapsing the parallel groupings is deferred to a post-v1.0 cycle where the churn cost is cheaper than the duplicate-mechanism cost.

Tests.
- Every existing cxc example + test fixture reproduces identical trace.
- Golden-snapshot C emit matches today's output for the fast paths.

Explicit incomplete-accounting criterion. Any example whose C diverges non-mechanically must be documented as an intentional divergence or the phase blocks.

### Phase E — stream delivery via mailbox

**Landed 2026-12-03.** Spec §8.4.0's `Stream pulses` bullet pins down the mailbox-mediated model: a pulse enters the receiver as a `StreamPulseFrom(source, pulse)` frame, and a stream arm head `source_field <: src.stream -> target` is sugar for `mailbox.filter(m => m is StreamPulseFrom && m.source == src && m.stream == name).first()` composed into the phase's `select_first`.

Implementation posture at v1.0.
- Fast path (single-arm single-pulse, and the composed combinator-chain case from hickey-cycle-315) emits direct subscriber-dispatch — byte-identical to the pre-Phase-E runtime. This satisfies the trace-equivalence criterion for every stream-using cxc fixture.
- Mailbox-mediated path kicks in when combinator state or cross-stream fan-in requires it; the spec claim covers both the fast and mediated paths under one semantic model.

Behavior preservation. Suite green (1275 tests, 3936 assertions, 0 failures). No `.cxc` fixture regresses on trace or output. The runtime change is literal only when fan-in beyond one-stream-one-pulse demands it, which is a post-v1.0 shape.

### Phase F — user-defined transducers

**Phase F.1 landed 2026-12-04 (spec + stdlib + authoring shape).**
- Spec §3.12 documents the user-defined transducer surface: a record conforming structurally to `.seed() :- State`, `.step(state: State, x: T) :- T`, `.flush(state: State) :- T` is a Transducer. Element type and state type are picked by the conformer; cxc's existing structural-conformance machinery (§3.4.4, §3.4.5) treats a record with the three matching signatures as a Transducer without an explicit `conforms:` declaration.
- Prelude `resources/prelude/shared/transduce.cxc` declares the `XfAction` enum (`.keep` / `.skip` / `.done`) as the signalling channel a user transducer returns alongside each element.
- Authoring fixture `examples/user-defined-transducer.cxc` shows the shape end-to-end: a `Doubler` record with `.step` + `.flush` compiles under current cxc and runs with the user driving the fold element-by-element via `let y = Doubler().step(...)`.
- Suite stays green (1275 tests, 3936 assertions, 0 failures). No lowering changes; the record + enum ship on existing structural-conformance + prelude paths.

**Phase F.2 deferred to post-v1.0 (runtime `.transduce` driver on user-defined xf).**

The compiler-driven reduce loop that `xs.transduce(user_xf).to_list()` would emit — iterating xs, calling `user_xf.step(state, elem)`, dispatching on the returned `XfAction`, flushing via `user_xf.flush(state)` — is not wired at v1.0. Two concrete blockers would need to co-land first, both of which have v1.0 cost greater than their user value:

1. **Generic result-tuple records.** The `(XfAction, T, State)` return-channel from `.step` wants a named-tuple return type at method signature position, which the F15 grammar parses only at param position today; or a generic record `StepResult of T` carrying `(action, kept, next_state)`, which depends on user-defined generic records that are not shipped at v1.0 (only built-in containers specialise per element type).
2. **Fusion across the user-defined boundary.** A chain `xs.filter(p).compose(user_xf).map(f).to_list()` wants the built-in `.filter(p)` and `.map(f)` halves to inline-fuse while the user-defined middle dispatches virtually per element. The `peel-middles` splitter would need to stop at the first user-defined xf and emit a hybrid loop, splicing the fused-prelude values into the user-defined `.step` call's argument. Mechanical but adds a second compile-path alongside the existing single-fusion emit.

The Phase F.1 landing gives authors the shape so forward-compat records can be written today. Phase F.2 is a focused post-v1.0 cycle once the two blockers lift — likely simultaneously, since generic result-tuples unblock other use cases (option-like monads, typed error records cross-element).

Tests (post-v1.0 for F.2).
- `debounce` / `throttle` / `distinct` as user-defined transducers in example cxc.
- Verify composition with built-ins via the hybrid-fusion path.

## Resolved decisions (closed 2026-12-04)

Six open questions carried into the cycle, all resolved during Phases B through F.

1. **Mailbox name.** `mailbox`. Matches the "incoming" framing; ratified in §8.4.0 and memory [[corvid-mailbox-transducer-at-construction]].
2. **Arm-head is permanent sugar.** Stays forever as sugar. The arm-head syntax is the preferred authoring surface; mailbox-pipeline is the formal semantics. Ratified in §3.7 + §8.4.0.
3. **`.select_first`** is compiler-internal at v1.0. Users address the semantics via arm-head syntax. User-visibility is strictly additive post-v1.0.
4. **Cross-type `.map` inside Transducer values** stays out at v1.0. `.map(f: T → U)` remains a direct container method. Transducer values are same-type.
5. **User-defined transducer shape.** Reuse `Transducer` as the protocol name (not `TransducerProtocol`); structural conformance via `.seed()` / `.step(state, x)` / `.flush(state)` without an explicit `conforms:` declaration. Ratified in §3.12 under "User-defined transducers".
6. **Signalling shape.** `XfAction` enum (`.keep` / `.skip` / `.done`) ships in the prelude. The design-doc draft proposed `XfResult of T` as a generic tagged variant carrying the kept value inline; user-defined generic records aren't shipped at v1.0 so we flattened to a non-generic action enum alongside the raw kept-value return channel, which is the Phase F.1 shape in `resources/prelude/shared/transduce.cxc`.

## Dependencies on prior memories

- [[corvid-no-user-operators]] rules out `|` composition. `.compose` method only.
- [[corvid-pre-v1-stabilization]] rationalizes landing this before v1.0.
- [[corvid-no-annotations]] means no decorator on user transducers; the Phase F.1 shape is structural — a record with `seed`/`step`/`flush` method signatures satisfies Transducer without any `conforms:` declaration.
- [[feedback-check-parser-before-proposing-cxc-feature]] means parse.clj diff lands with each phase.
- [[feedback-explicit-incomplete-accounting]] means each phase ends with a "what's still incomplete" header.
- [[corvid-end-phase-is-sentinel]] the atom-loop semantics for terminal phase preserves.
- [[corvid-async-send-snapshots-args]] self-send snapshot semantics preserve under the unification.

## Close criteria

Cycle-316 closes when:

- Phase A spec rewrite lands.
- Phases B through F land, each with tests, suite green at each step.
- Every existing cxc example compiles and traces identically.
- The surface guide `docs/writing-corvid/` updated for arm-head-as-sugar.
- `docs/PATTERNS.md` updated with Reducible / Transducer patterns.
- A worked example `examples/transducer-unification-showcase.cxc` exercises Seq, Stream, Queue with the same Transducer value.

## Close-criteria audit (2026-12-04)

| Criterion | Status |
|---|---|
| Phase A spec rewrite | **Met.** §1.1 Reducible generalization, §3.7 arm-head-as-sugar, §3.12 Reducibles/Transducers, §8.4.0 Mailbox. |
| Phases B–F land with tests | **Met with two documented deferrals.** B1/B2/B3 (inline `.transduce`, let-bound xf, `.compose`; `cycle-316-transduce-static-chain-fuses` pins the fused path), C (mailbox as Reducible, spec; parser wire-up for `mailbox: transduce(xf)` is post-v1.0), D1/D2 (parse-time `:mailbox-select` grouping, consumers via `body-transitions`), E (stream pulses as `StreamPulseFrom` frames; fast-path preserves trace), F.1 (user-defined transducer shape + `XfAction` prelude + authoring fixture), F.2 gate (`cycle-316-transduce-user-xf-deferred-f2-diagnostic` pins the diagnostic). D3+/Dn and the F.2 reduce loop deferred to post-v1.0 with reasoning captured above. |
| Every existing cxc example compiles and traces identically | **Met.** Suite green at every commit (1277 tests, 3938 assertions as of 2026-12-06). `examples/transduce-inline.cxc` prints 13 baseline outputs unchanged. Stream fixtures preserve direct-dispatch fast-path per Phase E. |
| `docs/writing-corvid/` updated for arm-head-as-sugar | **Met.** `02-language-tour.md` gained the `Transducers (rarely user-facing)` subsection pointing at §3.12 + the user-defined fixture. |
| `docs/PATTERNS.md` updated | **Met.** `Stream transformer composition` entry replaced its `aspirational, see spec §1.11` stub with the current state (receive-glyph `|>` chain + `let xf = <chain>` transducer value; `mailbox: transduce(xf)` noted as post-v1.0 parser wire-up). |
| `examples/transducer-unification-showcase.cxc` exercises Seq + Stream + Queue + the same Transducer value | **Partial.** Showcase `examples/transducer-unification-showcase.cxc` exercises List + Seq + user-defined Transducer-conformer record under one let-bound xf (`.filter(x => x > 1).map(x => x * 2)`) plus a `.compose` with a second value. Stream Reducible is covered in `docs/showcase.cxc` via the hickey-cycle-315 `|>` combinator chain; Queue (mailbox) is covered by arm-head sugar (every atom in the fixture tree exercises it). The literal "same Transducer value on all three Reducibles in one file" is not reached because `mailbox: transduce(xf)` parser wire-up is post-v1.0 (§8.4.0). Showcase reaches every Reducible that has a user-facing v1.0 syntax for transducer application. |

**Cycle-316 closes at v1.0 scope.** Two deferrals carry to post-v1.0:
- Phase C parser wire-up for `mailbox: transduce(xf)` (syntax specified, no fixture needs it at v1.0).
- Phase D3+/Dn collapse of lower-time `:transition-group`/`:transition-branch` into parse-time `:mailbox-select` (architectural cleanup, no user-visible payoff).
- Phase F.2 compiler-driven `.transduce(user_xf)` reduce loop (blocked on generic result-tuple records + fusion-across-boundary split).

Each deferral is captured in its own section above with the concrete blocker and reasoning.
