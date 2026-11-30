# Condition system roadmap

Live-editing, condition-system-style fault handling, and
LLM-as-oracle integration for cxc. Extends the already-landed
hot-reload substrate (`docs/design/hot-reload.md`), the
Trace-capability framing (`docs/design/trace-as-runtime-artifact.md`),
and the REPL reference (`.claude/skills/cxc/references/repl.md`)
toward Common Lisp feature parity on the parts cxc has not yet
shipped.

## Starting point

Already emitted into every cxc binary:

- Atom registry (`_cxc_atoms_live`, lock, weak-key map) in
  `compiler/src/cxc/emit.clj` around the `repl-stub` block.
- REPL socket listener at
  `$XDG_RUNTIME_DIR/cxc-repl-<pid>.sock` (falls back to
  `~/.cache/cxc` then `/tmp`). Default-on since S0, opt out with
  `CXC_REPL=0`, elide entirely with `cxc compile --no-repl`. The
  full op catalogue (`query(trace-frontier)`, `append(trace, event)`,
  trace-recording control, shape sidecar readers) lives in
  `.claude/skills/cxc/references/repl.md`.
- `cxc_hot_reload_swap` C hook. Validates class and direct-method
  ownership, dlopens the delta dylib, resolves the symbol, swaps
  the IMP via `method_setImplementation`.
- `cxc_atom_send` zero-arg ABI and the `_cxc_atom_send_block`
  variants that marshal through `NSInvocation`.
- Dispatch is per-call `methodForSelector:`, no cached IMPs
  across sends, so IMP swap takes effect on the next message.

What is not yet emitted, by increment.

## Sprint ladder

Seven increments. S0 unblocks S1-S3. S4 depends on S3. S5 depends
on S4. S6 is independent of S4-S5 and can land in parallel. S7
and S8 come last.

Each increment has a single success criterion. Nothing is scoped
by calendar.

### S0 — Default-on REPL, safety guards, swap_batch — SHIPPED (Nov 2026)

**Changes.**

- Flip the `CXC_REPL` gate from opt-in to opt-out.  Default behavior:
  REPL listener spawns at `main()` entry. Opt out with `CXC_REPL=0`.
- Socket path moves from `/tmp/cxc-repl-<pid>.sock` to
  `$XDG_RUNTIME_DIR/cxc-repl-<pid>.sock`, falling back to
  `~/.cache/cxc/repl-<pid>.sock`. The socket file is `chmod 0600`
  after bind.
- `_cxc_repl_op_chaos` early-returns `error:chaos-disabled` unless
  `CXC_REPL_CHAOS=1` is set.
- The `dispatch_main` fallback that keeps the binary alive past
  `main()` return splits out of `CXC_REPL` into its own gate
  `CXC_REPL_HOLD=1`. Default-on REPL does not change program
  lifetime.
- New op `swap_batch <class> <dylib> <sel1>:<sym1> [<sel2>:<sym2> ...]`.
  One `dlopen`, N `method_setImplementation` calls under one
  `dispatch_sync` to main. Rejects inherited methods per the
  existing `cxc_find_direct_method` rule.

**Success criterion.** A cxc binary built from main comes up with
the REPL socket open at boot, no env var required. `chaos` is
rejected without `CXC_REPL_CHAOS=1`. `swap_batch` lands four
method replacements on a test class atomically.

### S1 — Restart menu introspection — SHIPPED (Nov 2026)

Emit per-class metadata that enumerates the transition arms
reachable from each phase. A static C array, keyed by class name,
listing `(phase, selector, arm-tag, arg-type-sig, guard-id)`.

Two new REPL ops:

- `restarts <atom>` returns a JSON array of arms whose `|:` guards
  currently evaluate true at the atom's current phase. Pure
  introspection, no state change.
- `inspect <atom>` dumps every field via `class_copyIvarList` +
  KVC. One round-trip replaces an N-call `read` loop.

Extend `compiler/tools/cxc-repl.bb` to render `restarts` output
as a numbered menu.

**Success criterion.** On a test atom with three arms out of its
current phase, `restarts` returns exactly those three with guard
state. `inspect` round-trips every ivar.

### S2 — Daemon-side delta compile and hot-reload UX

Binary side is already shipped. This increment adds the daemon
pipeline specified in `docs/design/hot-reload.md` §Pipeline sketch.

**S2a, shipped.** `compiler/src/cxc/delta_emit.clj` with
`delta-module-raw [cls-name sel-name c-body]` that assembles a
delta `.m` exporting `cxc_hotreload_<cls>_<sel>` from a caller-
provided C body. Clang-shared build to `delta-<hash>.dylib` via
`clang -dynamiclib -undefined dynamic_lookup`. Swap pipeline proven
end-to-end: baseline bump increments `n`, swap lands, post-swap
bumps fire the delta IMP (NSLog + stderr marker) and leave `n`
unchanged.

**S2a-v2, shipped.** Public `cxc hot-reload <source.cxc> <class>
<selector> [<out-dir>] [--body-file <body.c>]` CLI
(`compiler/src/cxc/hot_reload.clj`). Lowers the source to AST,
finds the class, writes a delta `.m` to the out-dir, clang-builds a
`.dylib`, prints the dylib path. `--body-file` overrides the
auto-extracted body with caller-written C — used today because
auto-extraction (next bullet) is not yet complete. Phase constants
emit with external linkage (`NSString * const k…` dropped `static`)
so a future delta's `extern` decls resolve to the host's pinned
pointers at dlopen. `emit/emit-interface`, `emit/emit-method-body`,
`emit/emit-phase-constants-extern` exposed as public helpers.

**S2a-v3, partially shipped.** `delta-module` lifts the host
method body out of the lowered IR and emits a free-function entry
point with the body inlined, plus `extern` phase-constant decls
and `@class` forwards for peer atoms. Zero-ivar bodies compile and
dlopen clean. `cxc.hot-reload-test` covers the shape.

**Known gap.** Clang compiles the host's `OBJC_IVAR_$_<Cls>._<field>`
symbols with hidden visibility. No linker flag reliably promotes
these to the dynamic symbol table (`-Wl,-export_dynamic` and
`-fvisibility=default` both leave them hidden). A delta body that
touches `self->_field` emits an undefined ivar symbol at link, and
dlopen fails flat-namespace lookup at load time. Bodies that read
or write ivars still need `--body-file` with hand-written
`object_getIvar` / KVC. The `--body-file` escape hatch stays live.

**S2a-v4, open.** Resolve the ivar visibility blocker.

Field investigation 2026-11-30 confirmed (a) works for ivar
access: declare `Ivar` handles in the delta, resolve them at
delta load via `__attribute__((constructor))` +
`class_getInstanceVariable`, then shadow bare `_field`
identifiers with lvalue macros of the shape
`(*(T *)((char *)(__bridge void *)self + ivar_getOffset(h)))`.
Macros are lvalue-compatible so `_n = x`, `&_n`, `sizeof(_n)`,
and `_n.field` all expand correctly.  ARC drift is acceptable
for hot-reload.

**But the ivar shim is not enough.** The method body also
references synthesized types the delta TU doesn't declare:

- `<Atom>_State` — per-atom state struct from `emit-state-struct`
- `_Cxc_Optional_T` — Optional wrapper for every T in the program
- `_Cxc_DecodeOutcome_T`, `_Cxc_R_T` — reason-box and decode wrappers
- Phase constant pointers (already handled via `extern` decls)

Each of these is synthesized by the host emitter per the lowered
program.  Without them, clang in the delta TU errors with
`use of undeclared identifier '<Type>'` on both the arm-body
locals (`Counter_State __cxc_snap`) and the Optional literals
(`(_Cxc_Optional_Int64){.present = 1, ...}`).

**S2a-v4 therefore needs a sidecar ABI header.** Options:

(a1) **Sidecar header + ivar shim.** Host emit writes a
     `<binary>.cxc-abi.h` alongside the .m containing every synth
     typedef plus runtime-helper extern decls.  Delta `#include`s
     the sidecar then composes the ivar shim.  Clean separation;
     host builds get one extra output.
(b) **`#include host.m` with mode flag.** Host emit guards every
    `@implementation` and top-level definition behind
    `#ifndef CXC_DELTA_MODE`.  Delta `#include`s the full host .m
    with `-DCXC_DELTA_MODE=1` + its own free-function body.
    Simpler macro surgery, more coupling.
(c) **Class-rename clone with ivar layout matching.**  Delta
    declares a separate `Counter_Delta` class with identical ivar
    layout; the free function casts `self` to `Counter_Delta *`
    and accesses ivars directly.  Fragile — any host ivar
    reorder silently miscompiles the delta.

(a1) is the preferred path.  Work breakdown:

1. Add `cxc.emit/emit-cxc-abi-header` that returns the synth
   typedef + extern section as a standalone .h string.
2. Thread it through `compile-source-to-file` so a successful
   compile writes `<out-dir>/<name>.cxc-abi.h`.
3. Extend `cxc.delta-emit/delta-module` to `#include` the sidecar
   (resolved via the host's build dir) and emit the ivar shim.
4. Pass `-DCXC_SINGLE_MAIN_QUEUE=1` in the delta build (currently
   missing — exposes the dead-code branch in method bodies).
5. Smoke-test auto-extraction end-to-end on Counter.

Deferred until the sidecar-header refactor lands.

**S2b, shipped.** `compiler/src/cxc/daemon.clj` carries
`cmd: watch-start {dir}`, `cmd: watch-events {id}`, `cmd:
watch-stop {id}` over NDJSON on the daemon socket. One-level
`java.nio.file.WatchService`, no recursive walk. Unit-tested in
`cxc.daemon-test`.

**S2c, shipped.** `compiler/src/cxc/hot_reload_watch.clj` with
`cxc hot-reload-watch <source.cxc> <class> <selector> <pid>
--body-file <body.c>`. Watches the body file, rebuilds the delta
dylib on change, resolves the REPL socket under
`$XDG_RUNTIME_DIR` / `~/.cache/cxc` / `/tmp`, sends `swap` on each
hit. Auto-extraction from source awaits S2a-v4.

**S2d, shipped.** `compiler/tools/cxc-hotreload-smoke.sh` drives
the end-to-end pipeline against a live Counter atom. Covers the
`--body-file` arm body swap plus three dlerror arms:
rc=-1 (bogus dylib), rc=-2 (missing symbol), rc=-3 (unknown
class). Observation body and invariant body coverage lifts out
when S2a-v4 unblocks auto-extraction.

**Success criterion.** Edit a body in a `.cxc` file, save, next
observation read from the running binary returns the new value.
Existing atom state preserved. Currently met through `--body-file`
on arm bodies; observation and invariant bodies compile the same
way at the lowering level but need S2a-v4 before the no-body-file
flow covers them.

### S3 — Typed send and typed restart — SHIPPED (Nov 2026)

Selector-type-signature reflection table emitted per class as a
static C array keyed on class name.

JSON-to-ObjC argument encoder. Primitives (`int`, `double`,
`bool`, `NSString`). Records serialize to a nested JSON object
matching the record's field names. The encoder walks the record's
ivar list and sets each via KVC.

Two new REPL ops:

- `send_typed <atom> <sel> <args-json>`. Replaces `send` for
  non-trivial dispatch. `send` zero-arg stays for compatibility.
- `restart <atom> <arm-tag> <args-json>`. Resolves `arm-tag` to a
  selector via the S1 metadata and dispatches through
  `send_typed`.

**Success criterion.** Round-trip a message with three args (int,
string, record) into an atom and observe the correct state
transition. `restart` invokes a specific arm-tag with typed args
and the atom lands on the expected phase.

### S4 — Suspending fault phase

Nov 2026 landed the thinner trace-recording-control sibling of
this story as `set_pause_on_raise` / `pause` / `resume` on the
Trace capability (commit `5e92c59`). The F48 end-catch wrapper
calls `_cxc_atom_pause_from_catch`, which stashes the pre-raise
snapshot and `dispatch_suspend`s the atom's own_queue when the
flag is on. The REPL can then inspect, redef, resume. See
`docs/design/trace-as-runtime-artifact.md` §Pause-on-raise for
the capability framing. The fuller S4 design stays open: the
Trace-cap variant has no grammar sugar, no timeout fallback, no
per-atom side buffer, no distinct `_cxc_suspended` flag, and no
dedicated `fault_entered` / `fault_resumed` trace events.

Grammar and runtime addition that turns a `faulted` phase into a
condition-system restart point. Dispatch for that atom pauses.
Other atoms keep running. The atom's state stays intact. The
restart menu from S1 drives resumption through the typed restart
path from S3.

**Design decisions fixed before coding.** Captured in
`docs/design/suspending-fault-phase.md`. Working defaults:

1. Only the suspended atom's own dispatch queue pauses. Other
   atoms keep running.
2. Incoming messages to a suspended atom queue in a side buffer.
   A synchronous caller that wants to block instead must opt in.
3. Timeout fallback fires a pre-declared arm. Author specifies
   the arm and the timeout. Default is 30 seconds plus a `halt`
   terminal if no arm is declared.

Grammar sketch, pending parse.clj landing:

```
faulted(err: ErrorRec) suspend fallback: <arm-tag> timeout: 30s
```

Runtime pieces:

- Per-atom `_cxc_suspended` flag plus a side-buffer dispatch
  queue.
- Dispatch recognizes the flag, routes incoming messages to the
  buffer, sets a timer with the fallback arm.
- New REPL ops `faults` (list suspended atoms with err payload
  and arm menu) and `resume <atom> <arm> <args>` (routes through
  S3 typed restart).
- Trace integration: `fault_entered` and `fault_resumed` events
  with payload and chosen arm.

**Success criterion.** An atom entering a suspending fault phase
stops processing messages. Incoming messages buffer. `faults`
lists the atom. `resume` transitions it and drains the buffer.
Timeout fallback fires correctly. Trace records the suspend
window.

### S5 — LLM as condition-handler client

One external tool, no new binary-side primitives.

`compiler/tools/cxc-repl-llm.py`. Watches a socket for suspended
atoms via `faults` polling. On a suspend, reads the fault record,
`inspect`, and `restarts`. Calls a provider-agnostic LLM with a
structured prompt that lists the arm menu and asks for
`{arm, args}`. Validates against the arm's type signature.
Sends `resume`. Logs the decision to a sibling trace file for
audit.

**Success criterion.** cxc binary enters a suspending fault, LLM
client picks an arm, binary resumes with the chosen arm's effect.
Reproducible from a shell.

### S6 — Time travel, chaos-as-spec, divergence diff

Builds on existing trace infrastructure (`trace_server.clj`,
`trace_diff.clj`, `trace_io.clj`). Independent of S4-S5.

- Replay API over REPL: `rewind <atom> <tick>`,
  `inject_at <tick> <atom> <sel> <args>`, `fork_trace <tick>`.
- Grammar extension for chaos handlers:
  `on chaos_drop <sel> -> <arm>`. Lowered into the existing
  chaos path.
- Replay-divergence diff over `trace_diff.clj`. Given two traces
  that share a prefix, show the first divergence point, which
  atom, which observation differed.

**Success criterion.** Rewind an atom to tick T, inject a
different message, replay diverges from the original trace at the
expected point. Chaos-handler arms fire correctly on chaos drops.
`cxc trace diff` reports divergence location in one call.

### S7 — Image persistence

Stable encoding of atom state plus in-flight message queue
serialization. Reuses `trace_schema.cljc` where it can.

- `save <path>` REPL op walks `_cxc_atoms_live`, writes each
  atom's class, phase, field values, pending queue. Structured
  error returns on failure.
- `restore <path>` on a fresh process reconstructs atoms in place,
  replays in-flight queue, resumes.
- Class-version hash check at restore. Incompatible loads refuse.

**Success criterion.** Run a cxc binary with multiple atoms, save,
kill, restart, restore, verify every atom came back with its
state and that in-flight messages drain correctly.

### S8 — Multi-process atom supervision

The REPL socket protocol is already the supervision protocol.
This increment is composition, not new primitives.

- Orchestrator atom pattern: a parent cxc process holds
  `ChildWorker` atoms, each wrapping a container-run plus the
  child's REPL socket.
- `ChildWorker` phases:
  `pending → running → faulted → diagnosed → repaired → running`
  or `→ abandoned`.
- Container driver as a cxc plugin: shells to Apple's `container`
  CLI on macOS, docker on older systems.
- Reference application: three containerized workers recovering
  from induced crashes under LLM supervision.

**Success criterion.** Three-worker demo runs. Kill a worker,
orchestrator enters faulted, LLM picks `restart_with_env`, worker
comes back. Trace viewer shows the full supervisor cycle.

## Non-goals

Carried from the hot-reload design doc, extended for this
roadmap.

- Runtime creation of new classes with novel field layouts.
  §4.18.3 compile-time-fixed layout invariant stays.
- Runtime creation of method implementations from source strings.
  Eval-any-form via compile-to-dylib stays out of scope until the
  rest of the roadmap lands.
- Linux parity. The dispatch substrate is Apple's ObjC runtime.
  Non-Apple targets need a separate design cycle.
- Record redefinition. Value types without handle indirection do
  not fit the swap model.

## Common Lisp parity table

Axes where this roadmap closes the gap, and where cxc goes past.

| Axis | SBCL | cxc after roadmap |
|---|---|---|
| Live inspection | describe, inspect, slot-value | atoms + inspect + read + restarts |
| Live perturbation | eval any form in any package | send_typed + restart |
| Hot reload | defun / defmethod redefine | swap, swap_batch, delta compile |
| Fault handling | condition / handler-case / restart-case / invoke-restart / compute-restarts | typed error records + suspending fault phase + arm menu + resume |
| Debugger | drops in on unhandled condition, restart menu | fault phase + faults + resume + inspect |
| Image persistence | save-lisp-and-die | save + restore + class-version check |
| Residuality / chaos | not built-in | chaos + chaos-as-spec handlers |
| Time travel | not built-in | rewind + inject_at + fork_trace |
| Divergence analysis | not built-in | trace diff with divergence location |
| LLM integration | predates LLMs | cxc-repl-llm as a shipped client |

## Operational notes

- Compiler edits under `compiler/src/` require killing the daemon
  (`pkill -f cxc.daemon` or `CXC_NO_DAEMON=1`). See the
  stale-daemon memory entry.
- All new REPL ops must land with coverage under the existing
  compiler test suite plus a smoke test that spawns a binary and
  exercises the socket.
- Pre-push hook runs kondo, tests, reflection check. Do not skip.
