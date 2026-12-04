# Language tour

## Definitions

`def Name:` introduces every top-level thing. What comes out depends
on the body:

| Body shape | Kind | Example |
|---|---|---|
| `field : Type :- default` lines only | record | `def V: x : Int :- 0` |
| `case name` lines | enum (tagged variant) | `def Level: case low; case high` |
| `-> phase` + `<:` arms | atom | `def C: -> idle; idle <: tick -> idle` |
| message signatures with `:-` bodies | protocol | `def Sink: <: absorb(amount: Int)` |

Constructor parameters go on the head: `def Counter(start: Int!):`.
They act as required arguments and are also readable as fields.

## Nullability

Three surface forms. Only two are legal:

| Form | Meaning | Legal? |
|---|---|---|
| `T`  | nullable, may be `nil` | yes |
| `T!` | non-nil, the compiler enforces | yes |
| `T?` | (banned everywhere) | **no** |

Rule: reach for `T!` when the field must hold a value, and plain `T`
when `nil` is a legitimate state. Never write `T?`.

### Operators lift through nil

Primitive operators (`+`, `-`, `*`, `/`, `%`, `<`, `<=`, `>`, `>=`,
`and`, `or`, `not`) on nullable operands propagate nil. `nil + 1` is
`nil`, `nil >= 5` is `nil`, `nil and true` is `nil`. Container
accessors and `range()` behave the same way. Code that threads
nullable Int through arithmetic no longer needs an
`!` or a `?? fallback` at every operation. Materialise with `??` at
the boundary where a definite value is required (terminal output,
non-cxc interop).

Equality (`==`, `!=`) does NOT propagate, because every prelude site
that writes `||: r == nil : raise ...` depends on the comparison
reading `false` rather than `nil` when the left side is a real value.
`nil == nil` is `true`, `nil == 5` and `5 == nil` are `false`.

### `.is_nil` escape hatch

For the strict-Kleene reading of "is this nil," call `x.is_nil`. The
predicate returns `Bool!` and does not propagate; reach for it inside
a guard when a nullable value has to be classified explicitly:

```elixir
|: c.is_nil : "no cursor"
|: c.gen >= self.gens : "done"
```

Design memo: [docs/decisions/hickey-cycle-309-nil-propagation-plan.md](../decisions/hickey-cycle-309-nil-propagation-plan.md).

## Records

Plain value types. Every field binds its default inline with `:-`.

```elixir
def V:
    x : Int :- 0
    y : Int :- 0
```

Constructor: `V()` or `V(x: 3)`. Fields not passed take their
bound default. Methods can be defined on records via the same
`name(args) :- body` syntax as atom observations.

## Atoms

Live actors. Have phases, mailboxes, transitions.

```elixir
def Counter:
    n: Int
    -> init
        n => 0
    init -> idle
    idle <: increment -> idle
        n => n + 1
```

Every atom declares its initial phase with a top-level `-> phase`
line. Phases referenced inside arms (sources and targets) are
synthesized into the phase set automatically, so non-entry phases
don't need their own `-> phase` declarations unless they carry an
on-enter body. `end` is always present as the terminal sentinel and
doesn't need declaring either.

## Phases

A phase is a named state. An atom is always in exactly one of them,
and transitions move between phases as messages arrive. Common naming
(not enforced but conventional):

- `idle`: passive, waiting for messages
- `<verb>ing`: actively doing something (`deploying`, `combatting`, `drawing`)
- `alive` / `dead`: reserved for atoms that model literal entity lifecycle (units that can die). Don't use for passive/active states.

An atom can have as many phases as it needs, but a small phase count
is usually a good sign.

## Transitions

Shape: `<source_phase> <: <message>(<args>) -> <target_phase>`, then
an optional guard, then an optional `then:` body.

```elixir
running <: fire(shot: Int!) -> firing
    |: shot > 0
    rounds => rounds + 1
    |> weapon.discharge(power: shot)
```

### `<:` versus `<|`

- **`<:`**: normal transition. Runs on the atom's mailbox thread.
- **`<|`**: sync-receive. Same lowering under the single-thread substrate, with reserved semantics for the concurrent runtime.

Use `<:` by default. Reserve `<|` for deliberate sync-receive tests.

### Wildcard-source arms: `*`

An arm with `*` in source position fires in any phase whose concrete
arms miss the message. Concrete arms take precedence under first-match
dispatch. The wildcard is the floor:

```elixir
def Game:
    paused: Bool!

    -> init
        paused => false
    init -> lobby
    -> running
    -> paused_

    # Concrete, phase-specific
    lobby <: start -> running
        paused => false
    running <: tick -> running
        |: not paused
        ...

    # Wildcard — fires in any phase on kb(code). Concrete arms above
    # consume the message first; the wildcard catches everything
    # that didn't match.
    * <: kb(code: Int!) -> self
        |: code == 32
        paused => not paused
    * <: kb(code: Int!) -> self   # bare catch-all; stops the
                                   # no-arm-matched runtime abort
```

Reach for `*` arms whenever the same handler would otherwise
repeat across every phase (quit keys, help toggles, input
catch-alls). Writing N copies of the same arm with different
source phases is the signal that a `* <: ...` arm would collapse
them.

### Grouped transition arms

When several arms share a `<source> <: <msg>(args)` prefix and
differ only by guard + target, factor the prefix out:

```elixir
idle <: fire(shot: Int!):
    |: shot > 0  -> idle then: console.write("firing")
    |: shot == 0 -> idle then: console.write("dry")
    |?: -> idle then: console.write("error")
```

Every arm is `|: <guard> -> <target> [then: <body>]`. `|: else` is
the unguarded fall-through and must be the last arm. Lowers to the
same N-arm form you'd write ungrouped.

## Guards: `|:`

The pipe-colon glyph. Sits between the transition header and the
`then:` body:

```elixir
idle <: place_hero(card: Card, team: Int!) -> idle
    |: card.type == CardType.item and card.on_deploy.kind == EffectKind.attach_thorn_all
    ...
```

Multiple arms with `|:` guards on the same `phase <: msg` are legal.
cxc tries each in source order and fires the first whose guard is
true. A trailing unguarded arm is the vanilla case
(see [03-design-patterns.md](03-design-patterns.md#fall-through-arm-as-extension-point)).

A guard whose predicate evaluates to `nil` does not fire. The arm is
skipped and dispatch falls through to the next guard, same as if the
predicate had been `false`. This pairs with the operator lifting in
[Nullability](#nullability): `|: c.gen >= self.gens` where `c` is nil
reads `nil.gen → nil`, `nil >= ... → nil`, arm skipped. Reach for
`|: x.is_nil` when the branch has to fire *because* a value is nil.
Design memo: [docs/decisions/hickey-cycle-309-nil-propagation-plan.md](../decisions/hickey-cycle-309-nil-propagation-plan.md).

`|:` also serves in three other positions: as record/protocol
invariant declarations, as precondition/postcondition obligations on
record methods (both are `|:` lines, the keywords `requires` and
`ensures` were retired at v1.0), and as multi-arm dispatch.
Pattern-match guards inside a `case` dispatch retain the older
`when:` keyword.

## Staging: `=>`

Inside `then:`, `=>` declares "the value of this field in the next
state":

```elixir
n     => n + 1
total => total + 1
```

The `=>` glyph is not assignment but a staged declaration, and every
`=>` update in the body commits together at the end against the
pre-transition snapshot. This has two consequences:

- Only one `=>` per field per transition path (spec §1.11). Multiple `=>` on the same field on one path is smuggled assignment.
- The body reads pre-image values throughout, so `console.write(n.to_string())` after `n => n + 1` shows the **old** `n`.

To print the new value: `console.write((n + 1).to_string())`. To compose two updates: use
`let` or fold them into one expression.

## Observations: `:-`

Computed read-only views.

```elixir
doubled :- n * 2
```

Callers read as `c.doubled`. Observations can call other
observations, take arguments (`plus(other: Int) :- n + other`), and
dispatch container methods on List/Map/Set fields.

The glyph is **`:-`** at v1.0.

### Bare observation calls imply self

Inside an atom body, a bare call like `done(c)` resolves to
`self.done(c)` when `done` is an observation on the enclosing atom
and nothing in the local scope shadows the name:

```elixir
done(c: Cursor) :- c.gen >= gens
is_done(c: Cursor) :- done(c)        # bare — resolves to self.done(c)
```

Locals, message/observation params, and `use`-capability bindings
win over self-observations in the resolver, so shadowing a self-name
with a lambda arg produces the expected lambda-local behaviour.
Explicit `self.done(c)` remains legal and lowers identically.
Design memo: [docs/decisions/hickey-cycle-310-implicit-self-plan.md](../decisions/hickey-cycle-310-implicit-self-plan.md).

## Sends: `|>` and `:>`

- **`|>`**: sync send. Blocks until the receiver finishes the arm, and cannot loop back to the same atom on the same thread (rejected at runtime).
- **`:>`**: async send. Enqueues and returns immediately.
- **`self :> msg`**: the standard self-send. Use this for iteration and for staged multi-message flows.

### Sync send cycle check

The runtime tracks pending sync-sends per thread. A second `|>` to a target already awaiting a prior sync-send on the same thread aborts with a `cxc: \`|>\` cycle` message. Nested sync-sends on the same atom would deadlock otherwise, so the abort surfaces the bug at the actual re-entry site.

Sequential chains of sync-sends are legal. Arm A sends `|>` to atom X, X finishes, arm A resumes, arm A then sends `|>` to X again. The pending set clears between chained calls.

Self-send patterns that need to compose across arms use `self :> msg` (async). The async queue buffers the call. By the time the receiver arm fires, the current arm has returned. No sync-send is pending.

Emit (broadcast) is bare `:> msg(args)` on a body, and every
subscriber receives it. Subscribers register by writing an arm on
the source's message, as in `running <: source.tick -> running`.

### Bare `:>` self-send inference

When a bare `:> X(args)` has no explicit target, the resolver
inspects the enclosing atom. If `X` is a declared message handler on
self, the send lowers to `self :> X(args)`, the standard self-send.
If `X` is a declared stream, it stays an emit. This lets self-driven
loops drop the `self` prefix:

```elixir
counting <: tick -> counting
    |: n < limit
    n => n + 1
    :> tick                   # bare — resolves to self :> tick
```

A name that is both a message handler and a stream is a compile
error at atom-env build time. The resolver refuses to guess. Design
memo: [docs/decisions/hickey-cycle-311-send-target-inference-plan.md](../decisions/hickey-cycle-311-send-target-inference-plan.md).

## Multi-arm dispatch: `||:`

Expression-position guard chain, replaces retired `if X: Y else: Z`:

```elixir
reflect_bonus :- ||: has_thorn : 1
                  ||: card.combat.kind == .reflect : card.combat.amount
                  ||: else : 0
```

Reads top-to-bottom. The first true guard wins. `||: else : ...` is the
catch-all.

## Containers

`List of T`, `Map of (K, V)`, `Set of T`. Mutation is FP-only, and every
mutation returns a new container:

```text
cards => cards.append(card: c)         # List
scores => scores.assoc(key: "a", 3)     # Map
tags => tags.insert("hero")             # Set
```

Reads use `.at(i) ?? fallback` and `.get(key) ?? fallback` because
lookups can miss:

```elixir
top :- cards.at(0) ?? _sentinel_card
```

Iteration uses `xs.for_each(x => console.write(x.to_string()))` or the aggregate methods
(`.count`, `.filter`, `.sort_by`, etc.) because cxc has no `for x in
xs:` loop and iteration is method dispatch on the container.

### Seq of T, universal factory

`Seq of T` is a pivot container for inter-container conversion and
composable transformers. Reach for it when a pipeline threads a
value through two or three transforms before materialising:

```elixir
let distinct_evens = xs.seq()                     # List → Seq
                       .filter(x => x % 2 == 0)
                       .to_set()                  # Seq → Set
```

Methods: `.count`, `.for_each`, `.map(fn)`, `.filter(pred)`,
`.flat_map(fn)`, `.to_list()`, `.to_set()`, `.fold(init, (acc, elem)
=> new_acc)`. `Seq of Int` also carries `.sum() :- Int!`. `.seq()`
on `List of T` and `Set of T` lifts into a Seq. `.to_list()` and
`.to_set()` materialise back out. `.map` and `.flat_map` are same-
type (T → T) at v1.0, and cross-type U lands in a later cycle.

`.fold` is the general-purpose aggregator. The accumulator type `U`
is driven by `init` and is independent of the element type `T`, so
`Seq of String` can fold into an `Int` count:

```elixir
let n: Int = words.seq().fold(0, (acc, _) => acc + 1)
```

The two-param lambda shape `(acc, elem) => body` is the dispatch
gate; a one-param `.fold(init, x => body)` is rejected.

Seq element types at v1.0 cover primitives (Int, String, Bool,
Char, Float) and **POD records** (records whose fields are all
primitive numeric or Bool). `.map` / `.filter` / `.flat_map` /
`.to_list` / `.to_set` / `.fold(init, (acc, r) => ...)` all work on
`Seq of <PODRecord>`. The same eligibility gate Set carries since
cycle 297 is what Seq consults, so every `Seq of T` has a safe
`.to_set()` target. Design memo for `.fold`:
[hickey-cycle-312-seq-fold-family-plan.md](../decisions/hickey-cycle-312-seq-fold-family-plan.md).
POD-record support in Seq landed in hickey-cycle-307b.

### Transducers (rarely user-facing)

A **Transducer of T** is a reusable pipeline value. Reach for one when the same filter/map/take chain reappears across two or more sites, or when a chain needs to attach atom-wide at construction. The chain binds on the element type, no source or sink.

```elixir
# construct a transducer: leading-dot at expression start is a Transducer
let evens_squared = .filter(x => x % 2 == 0).map(x => x * x)

# apply to any Reducible
let result = xs.transduce(evens_squared).to_list()

# attach atom-wide at construction (post-v1.0 parser wire-up)
def Worker:
    mailbox: transduce(.filter(m => m.priority > 0))
    ...
```

Everything from `.filter(p).map(f).take(n)` through `.compose(other)` composes at compile time. The leading-dot form is the user-visible handle.

A user record with `.seed()` / `.step(state, x)` / `.flush(state)` structurally conforms to Transducer at v1.0; the `XfAction` prelude enum (`.keep` / `.skip` / `.done`) is the signalling channel a user transducer returns alongside each element. The compiler-driven `xs.transduce(user_xf)` reduce loop that consumes `XfAction` is post-v1.0 wire-up — at v1.0 the user drives the fold element-by-element the way `examples/user-defined-transducer.cxc` does. See [Reducibles and Transducers §3.12](../spec/spec-cxc-v1.0.md) for the full model.

Most programs never need a named transducer value. Chain methods directly on `Seq of T` or on a `List` / `Map` / `Set` field, and the compiler fuses the chain for you. Named transducers earn their place when the same chain appears twice or needs to attach at a mailbox.

## Bytes

`Bytes` is a first-class value type. A record with primitive / enum /
nested-record fields auto-synthesises `.as() -> Bytes` and
`Record.from(source: Bytes) -> DecodeOutcome<Record>`. Length is a
field, not a method:

```elixir
let b: Bytes = Vec(x: 1, y: 2).as()
let n: Int   = b.length
```

Base64 and hex are pure methods on the receiver, no capability. The
inverse lives on `String` because the invalid-input case needs to
travel on the string side:

```elixir
bytes.base64()       :- String!    # Foundation base64 encoder
bytes.to_hex()       :- String!    # lowercase, no separator
string.from_base64() :- Bytes      # nullable; invalid alphabet → nil
string.from_hex()    :- Bytes      # nullable; odd length → nil
```

String↔String composes:

```elixir
let encoded: String! = "hello".to_bytes().base64() ?? ""
let decoded: Bytes   = encoded.from_base64() ?? "".to_bytes()
console.write((decoded.to_string() ?? "").to_string())
```

## Enums

```elixir
def Direction:
    case up
    case down
```

Referenced as `Direction.up`. Enum values lower to C typedef enums,
and dispatch is via `|:` guards on `x == Direction.up` or via the
`x: <: case_name: body` pattern-match dispatch (which still uses
`when:` for guards, not `|:`).

## Capabilities and plugins

The prelude provides FileSystem, Http, Json, Subprocess, EnvVars,
EnvMut, Random, Time, Hash, Console, Args, Clock. Import via `use`:

```elixir
def main(fs: FileSystem):
    -> running
        |> fs.write_text(path: "/tmp/x", content: "hi")
```

Every fallible capability method raises a typed error (`IOError`,
`HttpError`, `ShellError`, `JsonError`, `EnvError`, `RandomError`).
Total variants (`_or`, predicates) never raise.

Catch a raise with an `or <Pattern>:` arm on the failing `let` or
sync send. Single-statement bodies go inline on the same line as
`or`. Multi-statement bodies open an indented block:

```elixir
# Inline — one stmt
let path: String! = fs.canonical(raw) or IOError(reason: let _m): raw

# Block — multiple stmts
let text: String! = fs.read_text(path)
    or IOError(reason: let m):
        log(m)
        ""
```

Both forms lower to the same `:let-with-catch` shape. Multiple `or`
arms may follow one `let`, each catching a different type.

Custom capabilities go through the plugin shape. The companion atom
that fronts the FFI is auto-synthesized from the manifest when the
plugin names it:

```elixir
def plugin MyLib:
    name    : String!       :- "mylib"
    version : SemVer!       :- SemVer(0, 1, 0)
    compat  : VersionRange! :- VersionRange(min: SemVer(1, 0, 0),
                                            max: SemVer(2, 0, 0))
    foreign "libmylib":
        symbol "do_thing" as do_thing(x: Int!) -> Int
```

`def plugin MyLib:` carries the atom name after `plugin`. Each
`symbol "c_sym" as corvid_name(params) -> ReturnType` entry promotes
to a wrapper observable on the synthesized `MyLib` atom; callers
write `mylib.do_thing(5)` with no manual `plugin.get(...)` wiring.
The C-side foreign signature derives from the cxc method types
(String!/String → CString, primitives pass through).

Plugins with callbacks, custom transitions, or non-forwarder methods
keep the long form: `def plugin:` (no atom name) + a separately
written `def MyLib: use plugin: Plugin; ...` that mixes hand-written
state with `plugin.get("sym")(args)` calls.

See [docs/spec/spec-cxc-v1.0.md](../../docs/spec/spec-cxc-v1.0.md) §1.12
"Plugins" for the full form, with §1.14 (prelude) as context.

## What cxc does not have

These are absent by design:

- **User-defined operators.** `+`, `[]`, `==` on user types are compiler-blessed only. Use named methods: `.concat(other)`, `.at(idx)`, `.equals(other)`.
- **Annotations / decorators.** No `@name(args)` grammar. Kind information is inferred from body shape, and deprecation goes in comments.
- **Shape variables / generics on user types.** Containers monomorphize at instantiation (`List of Int` and `List of String` are distinct types).
- **Async promises / futures.** Async flows through atom lifecycles: a `Clock` returns a stream whose phases signal completion (`tick`, `done`). The same shape is intended for `fs.open` and friends. `Future[T]` is not a type.
- **Global mutable state.** All mutation lives inside an atom's fields, staged through `=>`.
- **`if ... else ...` as an expression.** Use `||: guard : body` chains.
- **`for x in xs:`.** Use `xs.for_each(x => body)` or the aggregate methods.
- **Imperative container mutation.** Every mutation is FP: `.append` / `.assoc` / `.insert`. No `.add` / `.remove`.

When you're reaching for one of these, [04-common-mistakes.md](04-common-mistakes.md) probably names the shape you want instead.

For error handling idioms (no `Result[T,E]`, no `try/catch`, no `switch/case`), see [MANUAL.md — Translating from Swift / Rust / Python](../../MANUAL.md#translating-from-swift--rust--python) and the recovery table in [.claude/skills/cxc/references/authoring.md](../../.claude/skills/cxc/references/authoring.md#capabilities).
