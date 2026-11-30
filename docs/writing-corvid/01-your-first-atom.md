# Your first atom

A counter that counts, exercising records, atoms, transitions, and
observations.

## The whole program

```elixir
def Counter:
    n: Int

    bump    :- n + 1
    doubled :- n * 2

    -> init
        n => 0
    init -> idle
    idle <: increment -> idle
        n => n + 1

def main:
    use console: Console
    -> running
        let c: Counter = Counter()
        |> c.increment()
        |> c.increment()
        |> c.increment()
        console.write(c.doubled.to_string())
```

Prints `6`.

## Records vs. atoms

`def X:` defines something. cxc infers what kind of thing
from the shape of the body:

- A body of `field : Type :- default` lines → a **record** (a plain data value).
- A body with a `-> phase` initial transition → an **atom** (a live actor with mutable state and a mailbox).
- A body of `case name` lines → an **enum** (a tagged variant).
- A body of message signatures with `:-` bodies → a **protocol** (a shape any atom can satisfy).

`Counter` above has a `<:` transition arm, so it's an atom. If you
removed the transition and left `n : Int :- 0`, it would be a record.

## Fields and defaults

Records bind defaults inline with `:-`:

```text
n : Int :- 0
```

A record field is a name, a type, and a bound value. Every record field
has a bound value, so `Pair()` with all defaults is a legal call.

Atoms declare fields as bare `name: Type` and stage initial values in
the initial-phase on-enter body, by convention named `init`:

```elixir
def Counter:
    n: Int
    -> init
        n => 0
    init -> idle
```

Staging reads as "the value of `n` in the next state." Any field a caller
should supply becomes a constructor parameter:

```elixir
def Counter(start: Int!):
    n: Int
    -> init
        n => start
    init -> idle
```

The `Int!` says non-nil. See [02-language-tour.md](02-language-tour.md#nullability) for the nullability discipline.

## Header params vs. body slots

Two slot surfaces on an atom. The distinction is a convention, not a
grammar separation.

- **Header params** (`def Atom(config: T! = default):`) are
  construction-time config. The convention is "never written with
  `=>` after construction." A reader greps `=> config` to confirm
  immutability. Defaulted header params may coexist with `use:` deps
  since cycle 260. The compiler hoists required `use:` slots
  ahead of defaulted header params to satisfy the §3.8.5 required-
  before-defaulted ordering.
- **Body slots** (`field: T` inside the body, staged in `-> init`)
  are mutable state. Transitions write them with `=>`.

An atom that accepts caller-supplied config and also uses caps:

```elixir
def Service(endpoint: String! = "https://api.example.com",
            timeout_ms: Int!   = 5000):
    use http: HttpClient
    use log:  Console

    pending: Int

    -> init
        pending => 0
    init -> idle

    idle <: request -> idle
        pending => pending + 1
```

`endpoint` and `timeout_ms` live in the header. `pending` lives in the
body and gets `=>`-staged. `http` and `log` are caps hoisted ahead
of the defaulted header params in the ctor. A caller passes
`Service(endpoint: "...", http: real_http, log: real_log)` or just
`Service(http: real_http, log: real_log)` to accept both defaults.

## Observations

```elixir
bump    :- n + 1
doubled :- n * 2
```

The `:-` glyph declares an **observation**, a computed read-only view
of the atom's state. Callers can read `c.bump` and `c.doubled` from
outside without knowing they're computed rather than stored. When `n`
changes, the observations recompute on the next read.

Observations are how you compose derived values without duplicating
state. If you find yourself storing `doubled: Int` and updating it
alongside `n`, back up.

Field names inside an observation body resolve against the atom
without a `self.` prefix: `bump :- n + 1` reads `n` as the atom's
field directly. The same implicit-self rule covers a bare call to
another observation: `doubled_plus_one :- doubled + 1` resolves
`doubled` to `self.doubled`. Explicit `self.doubled` still works and
lowers identically. See
[02-language-tour.md § Observations](02-language-tour.md#observations--)
for the resolver's full precedence.

## Transitions

```elixir
idle <: increment -> idle
    n => n + 1
```

Read left to right:

- **`idle`**: the phase this arm applies to. An atom is always in exactly one phase, and arms only fire when the atom is in the arm's source phase.
- **`<: increment`**: the message this arm accepts. Callers send `|> c.increment()` to fire it.
- **`-> idle`**: the target phase. `increment` returns the atom to `idle`.
- **`then:`**: the body. Runs after the phase transition and before the next message is dispatched.
- **`n => n + 1`**: a **staging** update. `=>` is not assignment, it declares "the value of `n` in the next state." All `=>` updates in a body commit together at the end, against the pre-transition snapshot.

The example above lets cxc infer the initial phase from context (a
single source phase named `idle` across all arms). cxc also accepts
an explicit declaration:

```elixir
def Counter:
    n: Int
    -> init
        n => 0
    init -> idle
    idle <: increment -> idle
        n => n + 1
```

Explicit initial phases become necessary when an atom has arms on
multiple source phases and inference is ambiguous, or
when the initial phase has an on-enter body beyond initial field
staging:

```elixir
def Counter:
    n: Int
    -> init
        n => 100
    init -> idle
    idle <: increment -> idle
        n => n + 1
```

`main` conventionally uses `-> running`, sometimes with a `then:`
body of one-time setup, and transitions to `-> end` when done.

## Messages: sync vs. async

Two send glyphs:

- **`|>`**: synchronous. Blocks the sender until the target atom finishes the arm.
- **`:>`**: asynchronous. Enqueues the message on the target's mailbox and returns immediately.

`main` sends three sync messages. Each `increment` finishes before
the next send, so `print` sees all three applied. `:>` would enqueue
without waiting, and the print might see any intermediate state.

Do not send `|>` to the same atom on the same thread. Use `self :> msg`
for self-messages. See [04-common-mistakes.md](04-common-mistakes.md).

## Main

```elixir
def main:
    -> running
        ...
```

`main` is an atom whose initial phase runs `then:` at program
start. When main hits a terminal phase (`end` by convention, or any
phase that self-schedules `stop`), the scheduler exits.

## Where next

Start with these [compiler/examples/](../../compiler/examples/) programs:

- [`atom-simple.cxc`](../../compiler/examples/atom-simple.cxc): records + observations.
- [`atom-methods.cxc`](../../compiler/examples/atom-methods.cxc): observations with arguments.
- [`cross-atom-send.cxc`](../../compiler/examples/cross-atom-send.cxc): one atom sending to another.
- [`stream-typed-payload.cxc`](../../compiler/examples/stream-typed-payload.cxc): the emit / subscribe pattern.

Then read [02-language-tour.md](02-language-tour.md) for the syntax
you haven't hit yet.
