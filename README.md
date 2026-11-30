<h1 align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/branding/mark-white.svg">
    <img src="docs/branding/mark-ink.svg" alt="cxc" height="120">
  </picture>
</h1>

cxc is a programming language for the Apple ecosystem that targets the libobjc runtime shared with Objective-C and Swift, so programs interoperate directly with Foundation, AppKit, and UIKit without a bridge layer.

cxc is object-oriented and functional with no imperative control, which means no assignments, no loops, no breaks, no continues. Logic lives in pure functions, and state transitions and iteration both happen through message passing.

![cxc trace viewer, drilling shape → Player → Hand lifecycle and back on a cards game trace, 3359 events across 8 atoms](docs/screenshots/viewer-shape-player-lifecycle.gif)

Every program is a graph of atoms, each owning state and running a lifecycle state machine. I built cxc so running programs stay inspectable through more than one surface. The trace viewer renders each run as a zoomable graph. Hot-reload swaps methods on live programs without restart, and a REPL socket delivers messages and fault-injection into running programs.

Example:

```elixir
def PlayableUnit(card: Card!, owner_seat: Int!):
    total_attack :- card.attack + atk_bonus
    reflect_bonus :- ||: card.combat_effect.kind == EffectKind.reflect_bonus : card.combat_effect.amount
                     ||: thorn_attached : 1
                     ||: else : 0
    effective_damage(amount: Int!) :- ||: card.combat_effect.kind == EffectKind.damage_cap
                                        : amount.min(card.combat_effect.amount)
                                      ||: else : amount

    -> init
        current_hp     : Int!  => card.hp
        silenced       : Bool! => false
        thorn_attached : Bool! => false
        atk_bonus      : Int!  => 0
    init -> alive

    alive <: take_damage(amount: Int!) -> alive
        |: self.effective_damage(amount) < current_hp
        current_hp => current_hp - self.effective_damage(amount)

    alive <: take_damage(amount: Int!) -> dead
        |: self.effective_damage(amount) >= current_hp
        current_hp => 0

    alive <: heal(amount: Int!) -> alive
        current_hp => (current_hp + amount).min(card.hp)

    alive <: silence -> alive
        silenced => true

    dead <: * -> dead

    -> end
```

[MIT](LICENSE) licensed.

## Try it

cxc needs macOS, `clang` from Xcode command-line tools, and a Clojure CLI.

```bash
brew install clojure/tools/clojure
```

```bash
git clone https://github.com/danieltanfh95/cxc
cd cxc/compiler
clojure -M:test
```

```bash
./bin/cxc compile examples/hello.cxc /tmp/cxc-hello
/tmp/cxc-hello/hello
```

The test suite compiles and runs every example under [compiler/examples/](compiler/examples/).

## Writing cxc

- [Your first atom](docs/writing-corvid/01-your-first-atom.md) - a counter, end to end.
- [Language tour](docs/writing-corvid/02-language-tour.md) - syntax quick-reference.
- [Design patterns](docs/writing-corvid/03-design-patterns.md) - shapes worth reaching for.
- [Common mistakes](docs/writing-corvid/04-common-mistakes.md) - what to avoid.
- [Worked example](docs/writing-corvid/05-worked-example.md) - a task queue, annotated.

Skills for both humans and agents:

- [cxc-authoring](.claude/skills/cxc-authoring/SKILL.md) - rules and patterns for writing new `.cxc` code.
- [cxc-cleanup-audit](.claude/skills/cxc-cleanup-audit/SKILL.md) - audit an existing `.cxc` file against the 25 anti-patterns from the guide.

## Devtooling across edit, compile, run

A cxc program passes through three phases. Each phase produces one artefact of interest.

```
                     edit-time          │  compile-time       │  run-time
                     ─────────          │  ────────────       │  ────────
 you write       ──► .cxc           ──► │  .m + binary    ──► │  live process
 derived             writing-corvid     │  .shape.json        │  trace.jsonl
                     spec, PATTERNS     │  .cxc-caps          │  REPL socket

 own artefact        .cxc source        │  binary + sidecar   │  trace
 maturity            thin               │  solid              │  rich
```

Edit-time looks weak on its own. cxc ships no LSP, no completion plugin, and no jump-to-def. cxc carries three text references instead: writing-corvid for shape conventions, PATTERNS.md for translations from other languages, and docs/spec as the normative behind both. You write in a plain text editor.

Compile-time is steady. `cxc compile` runs lex → parse → resolve → lower → emit, hands over to clang, and drops a `.shape.json` sidecar next to the binary. Invariants carried at this layer include F48 end-catch-wrap, F49 pre-store invariants, F39 nullability, and F56 C-id mangling. The pre-push hook runs the full test suite, two clj-kondo surfaces, and a reflection check across every cxc namespace. The `--no-repl` flag elides the run-time inspection surface for lean-binary builds.

Run-time is the richest leg. Every binary opens a Unix socket at `$XDG_RUNTIME_DIR/cxc-repl-<pid>.sock` by default, carrying a **Trace capability**. The op surface decomposes into four slices:

```
  REPL op surface
  ───────────────
  query(trace-frontier)    atoms  read  inspect  restarts  last_error
  append(trace, event)     send  send-typed  restart  chaos
                           swap  swap_batch  redef
  trace-recording ctrl     set_pause_on_raise  pause  resume
  shape (edit-time,        doc  browse  reflection  eval
   client-side from              (client reads .shape.json, no binary call)
   sidecar)
```

Pause-on-raise closes the last big gap. A raise used to be terminal. The atom died and took its state with it. The `set_pause_on_raise 1` toggle changes that. The F48 catch now stashes the pre-raise snapshot, suspends the atom's own_queue, and hands the REPL a coherent state to inspect, redef, and resume.

The payoff is in the crossovers:

```
        source             binary           live process
          │                  │                  │
          ▼                  ▼                  ▼
    ┌─────────┐        ┌──────────┐        ┌─────────┐
    │  edit   │───────►│ compile  │───────►│   run   │
    └─────────┘        └──────────┘        └─────────┘
         ▲                  │                   │
         │                  │                   │
         │   shape sidecar  │                   │
         │ ◄────────────────┘                   │
         │   (REPL doc / browse / reflection    │
         │    / eval read sidecar, not binary)  │
         │                                      │
         │           trace.jsonl                │
         │ ◄────────────────────────────────────┤
         │   (cxc view, cxc coverage,           │
         │    cxc trace-index)                  │
         │                                      │
         │           REPL socket                │
         │ ◄────────────────────────────────────┘
             (atoms, read, inspect, eval,
              last_error, pause-on-raise, redef)
```

Each phase produces one artefact. The sidecar and the trace both feed back into edit-time inquiry. The shape sidecar crosses compile → edit. The trace crosses run → edit through `cxc view` and through the REPL `read` / `inspect` / `eval` / `last_error` ops.

An LSP would land as another consumer of both artefacts. Shape powers the usual LSP surface (jump-to-def, completion, hover-for-type). Trace adds a second surface not covered by the usual LSP: hover-for-recent-values on a field, which-arms-fired-last-run on a transition, untested-paths overlays from `cxc coverage`. This is why edit-time looks thin today but stays manageable in practice. The authoring loop runs source → compile → run → probe → source. The probe step does the work normally done up front by an LSP, against real state rather than static guesses.

## Where things live

**Language**
- [MANUAL.md](MANUAL.md) - one-page user manual.
- [docs/writing-corvid/](docs/writing-corvid/) - authoring guide (your first atom, language tour, design patterns, common mistakes, worked example).
- [docs/spec/spec-cxc-v1.0.md](docs/spec/spec-cxc-v1.0.md) - the language spec (normative).
- [docs/PATTERNS.md](docs/PATTERNS.md) - onboarding by translation from other languages.

**Compiler and stdlib**
- [compiler/](compiler/) - the bootstrap compiler in Clojure. Reads `.cxc`, emits `.m`, drives clang.
- [compiler/resources/prelude/](compiler/resources/prelude/) - stdlib capabilities (Console, Env, Clock, Random, Fs, Http, Subprocess, Json, Hash, WallTime, Reflection).
- [compiler/BOARD.md](compiler/BOARD.md) - landed-and-open items per cycle.

**Tooling**
- `cxc compile <src.cxc> <out-dir>` runs parse, lower, emit, clang.
- `cxc view [<trace.jsonl>]` opens the browser trace viewer.
- `cxc coverage <binary> <trace.jsonl>...` prints the static-vs-fired arm diff.
- `cxc test <fixture.edn>...` runs the EDN scenario harness (`:arms_contain`, `:arms_absent`, `:arm_count`, `:ordered_after`, `:chaos`).
- `cxc trace-index <trace.jsonl> <op>` runs scan queries (`atom-of`, `arms-of`, `between`, `count-by-kind`, `tally-arms`).
- REPL as a Trace capability: every binary opens an `AF_UNIX` socket at `$XDG_RUNTIME_DIR/cxc-repl-<pid>.sock` (fallback `~/.cache/cxc`, then `/tmp`) by default; opt out with `CXC_REPL=0`, elide the whole surface at compile time with `--no-repl`. Ops decompose into `query(trace-frontier)` (`atoms`, `read`, `inspect`, `restarts`, `last_error`), `append(trace, event)` (`send`, `send-typed`, `restart`, `chaos`, `swap`, `swap_batch`, `redef`), trace-recording control (`set_pause_on_raise`, `pause`, `resume` — F48 catch suspends the atom's own_queue so inspection sees the pre-raise snapshot), and client-side shape-sidecar readers (`doc`, `browse`, `reflection`, `eval`). Framing in [docs/design/trace-as-runtime-artifact.md](docs/design/trace-as-runtime-artifact.md).
- Hot-reload via `cxc_hot_reload_swap(cls, sel, dylib, sym)` plus REPL `swap`.
- Reflection via `class_names`, `phase_names_of`, `method_names_of`.
- References at [cli-reference.md](.claude/skills/cxc/references/cli-reference.md), [repl.md](.claude/skills/cxc/references/repl.md), [trace-review.md](.claude/skills/cxc/references/trace-review.md).

**Design docs**
- [docs/design/hot-reload.md](docs/design/hot-reload.md), [docs/design/trace-store.md](docs/design/trace-store.md), [docs/design/trace-annotation.md](docs/design/trace-annotation.md), [docs/design/runtime-shape.md](docs/design/runtime-shape.md), [docs/design/trace-as-runtime-artifact.md](docs/design/trace-as-runtime-artifact.md).

**Examples**
- [docs/examples/](docs/examples/) - programs that exercise live shapes.
