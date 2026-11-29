# REPL — live introspection and perturbation

Every cxc binary opens an in-process REPL socket at startup by default. The socket serves a line-based protocol for atom introspection (`:atoms`, `:read`), message injection (`:send`), runtime perturbation (`:chaos`), and hot-reload swap (`:swap`, `:swap_batch`). The intended use is interactive authoring, live debugging, and residuality probing. Traces are the post-hoc record, the REPL is the live perturbation hand.

## Starting the REPL

Default-on since S0 (2026-11-28). The listener spawns at `main()` entry unless `CXC_REPL=0` is set explicitly. The stub is emitted into every binary.

```bash
./my-binary &
# → stderr: cxc-repl: listening on $XDG_RUNTIME_DIR/cxc-repl-<pid>.sock
#          cxc-repl: ready on $XDG_RUNTIME_DIR/cxc-repl-<pid>.sock
#   (falls back to ~/.cache/cxc/cxc-repl-<pid>.sock when XDG_RUNTIME_DIR is unset)
```

The socket file is `chmod 0600` after bind. Combined with a user-local base directory, the attack surface is same-uid only.

Three environment gates:

- `CXC_REPL=0` — opt out of the default-on REPL entirely. Listener does not start.
- `CXC_REPL_CHAOS=1` — enable the `chaos` op. Default-off so fault injection stays out of non-opt-in builds. Without this, `chaos` returns `error:chaos-disabled`.
- `CXC_REPL_HOLD=1` — when the program would otherwise exit on `main` return (no `dispatch_main`, no `main_runloop`, no `uikit`), fall into `dispatch_main()` instead so the main queue keeps draining and `:send` ops land. Default-off so default-on REPL does not change program lifetime.

Pre-S0 binaries used opt-in `CXC_REPL=1`, the `/tmp/cxc-repl-<pid>.sock` path, and bundled the dispatch_main hold with `CXC_REPL`. The three gates are now separate so each can be set on its own.

## Client

A babashka client ships at `compiler/tools/cxc-repl.bb`:

```bash
# One-shot op by explicit PID
cxc-repl 48219 ping
cxc-repl 48219 atoms

# Auto-resolve the newest cxc-repl socket under /tmp
cxc-repl auto atoms

# Interactive session — reads stdin lines, pipes op → response
cxc-repl auto
cxc> atoms
cxc> read 0x104936060 n
cxc> send 0x104936060 bump
cxc> chaos 0.1
```

Any client that speaks `AF_UNIX` + line framing works. The protocol is deliberately dumb: write one line, read one line, close.

## Ops

| Op | Args | Returns |
|---|---|---|
| `ping` | — | `pong` |
| `atoms` | — | JSON array of `{id, class, phase}` for every live atom |
| `read` | `<atom-id> <field-or-obs>` | stringified value |
| `send` | `<atom-id> <selector>` | `ok` after enqueue (zero-arg only in this slice) |
| `chaos` | `<rate>` (0.0 – 1.0) | `chaos:drop_rate=<rate>`, gated on `CXC_REPL_CHAOS=1` |
| `swap` | `<class> <selector> <dylib> <symbol>` | `ok` or `error:swap:rc=<n>` |
| `swap_batch` | `<class> <dylib> <sel1> <sym1> <sel2> <sym2> ...` | `ok:<N>` or `error:swap_batch:rc=<n>:idx=<i>` |
| `inspect` | `<atom-id>` | JSON object `{ivar-name: stringified-value}` for every direct ivar |
| `restarts` | `<atom-id>` | JSON array of `{selector, has_guard, wildcard}` for arms open at the atom's current phase |

`<atom-id>` is the hex pointer string returned by `:atoms` (e.g. `0x104936060`). Selectors are the C-level ObjC selector names, which for a cxc arm `running <: bump -> running` are just `bump`. Multi-arg messages encode their selector as `nameWitharg1:arg2:` under the cxc emission convention; those aren't callable from the REPL in the current slice (:send accepts zero-arg only).

`:read` uses KVC (`valueForKey:`). This covers:

- Plain ivar reads (`n`, `name`, `label`).
- Zero-arg observations (`doubled`, `label`, `count_in_grid`).
- Any ObjC property with a getter that takes no args.

KVC returns an `id`; the REPL surfaces `NSString` → raw string, `NSNumber` → decimal, anything else → `description`. A missing key returns a structured `error:read-failed:<name>:<reason>` instead of crashing.

`:send` resolves the selector via `NSSelectorFromString`, checks `respondsToSelector:`, and dispatches on `dispatch_get_main_queue()`. A bad selector returns `error:no-such-selector:<sel>`. Exceptions from the invoked method are logged to stderr.

`:chaos` sets an `_Atomic(double)` that `cxc_send_async` consults on each enqueue. Below the threshold, the send is silently dropped and logged in the trace as `chaos_drop`. Zero cost when the rate is 0 (atomic_load + double compare + untaken branch on the hot path).

## Residuality workflow

Chaos + trace pairs for residuality analysis:

```bash
# Baseline trace
./my-binary > /tmp/baseline.jsonl

# Chaotic trace — 10% async-send drop rate
rm -f /tmp/cxc-repl-*.sock
CXC_REPL=1 CXC_TRACE_PATH=/tmp/chaos.jsonl ./my-binary &
cxc-repl auto chaos 0.1
# … let it run …
pkill -f my-binary

# Diff which atoms stop producing observations
cxc trace diff /tmp/baseline.jsonl /tmp/chaos.jsonl
```

The atoms that keep producing observations across baseline and chaos are the residues — structurally robust to partial async-send loss. Atoms that go quiet under chaos are the ones that rest on send-reliability assumptions.

## Live authoring loop

```bash
# Terminal A — long-running binary with REPL
CXC_REPL=1 ./app &

# Terminal B — probe state during authoring
cxc-repl auto
cxc> atoms
cxc> read 0x104936060 current_phase
cxc> send 0x104936060 advance
cxc> read 0x104936060 current_phase
```

## Deferred ops

- `:send` with typed args — needs a JSON → ObjC encoder keyed on selector-type-signature reflection. Roadmap S3 in `docs/design/condition-system-roadmap.md`.
- `:restarts <atom>` with guard-eval — current S1c returns `has_guard` as authoring intent, not live guard state. Live guard evaluation lands with S4 suspending-fault-phase work.
- `:faults` / `:resume` — suspending fault phase hooks. Roadmap S4.
- `:branch <viewer-counterfactual>` — timeline branching. Lives in the trace viewer, not the runtime.

The IPC substrate doesn't change for any of these. Each is a new case in `_cxc_repl_handle` plus whichever emission/runtime pieces back it. Hot-reload swap (`:swap`, `:swap_batch`) is shipped as of S0; the daemon-side delta compile pipeline that produces loadable dylibs is the next increment (roadmap S2, `docs/design/hot-reload.md`).

## Wiring into replsh

The bb client works as a replsh `exec`-mode session. One-shot:

```bash
# Launch a bash session that pipes each eval through cxc-repl
replsh launch bash --name cxc \
  --cmd "python3 {bridge} --port {port} --backend bash"

# Then every eval runs through cxc-repl auto:
replsh eval --name cxc 'cxc-repl auto atoms'
replsh eval --name cxc 'cxc-repl auto read 0x104936060 n'
replsh eval --name cxc 'cxc-repl auto send 0x104936060 bump'
```

For a dedicated cxc session that stays bound to one PID, write a
wrapper script `cxc-repl-<pid>` that hardcodes the socket and pass
that as the backend. The dumb protocol means any shell wrapper
works — nothing cxc-specific lives in the client beyond the socket
path resolution.

## When to reach for this

- You just authored a new atom and want to confirm its observations compose correctly without writing a test fixture first.
- A trace shows an atom going quiet mid-session and you want to probe its state after the fact (binary still running).
- You're hunting a dispatch-ordering bug and want to see which atoms are in which phase at a given moment.
- You need to answer "does this atom survive if peer X stops responding" — chaos it.
- You're writing the first draft of a game loop and want to poke atoms from a shell without re-launching.
