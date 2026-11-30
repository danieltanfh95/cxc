# Trace as runtime artifact

## Problem

cxc has grown a set of runtime tooling that looks like independent
features — REPL ops (`read`, `inspect`, `send`, `chaos`, `swap`,
`last_error`, `restart`), the trace recorder, the trace viewer, hot
reload, chaos injection. Each one has its own surface and its own
place in the emitted binary. The docs describe them as separate
capabilities. The code emits them as separate chunks.

That framing is wrong. The framing hides what the pieces actually
are: eleven different packagings of two underlying operations against
one underlying substrate. Keeping the framing wrong costs us twice:
once at the code level (features that should compose, don't), and
once at the mental model level (readers who want to add a feature
have to learn eleven things instead of two).

The symptom that surfaced this: the author wanted to add
"workspace-eval with session bindings" to the REPL. Proposing
session bindings was already a mistake — it would be a new orthogonal
state mechanism, unrelated to anything already in the system. The
right move was to notice that bindings should live on an atom,
because cxc's answer to "where state lives" is always "on an atom".
Following that thread backward exposes the whole landscape.

## Three phases, three artifacts

```
phase           action           artifact        property
─────           ──────           ────────        ────────
edit time       author           code            source
compile time    lower + emit     binary          executable
run time        execute          TRACE           history
```

The run-time artifact is trace. Not image, not logs.

### Why trace, not image

Image is the Smalltalk / Self choice. The whole program state is
a serialized mutable blob. Image-based environments are the richest
live-development systems ever built, and the choice has four costs
that make it the wrong fit for cxc.

**Trace is values, not places.** Append-only, immutable, composable.
Concat two traces, diff two traces, filter a trace. Image is a
mutable state blob: you have the current state, but no coherent
story about how you got there.

**Trace is portable.** Ship a `.trace.jsonl` in a bug report.
Replay deterministically. Diff two runs that diverged at event 7342.
An image is stuck in the VM that produced it; moving it requires a
compatible VM, and the behaviour depends on the VM version.

**Trace is bisectable.** Pre-state and post-state of every arm
transition. Image is "now". With trace you walk backward through
the derivation. With image you can't.

**Image has the Smalltalk problem.** The program IS its state.
If state goes weird — because a bug mutated an object, because a
stale method was loaded, because a reference leaked — you can't
ask "how did it get this way". There's no record. Trace keeps the
record by construction: every state change is an event, every event
is in the log.

The one thing image gives up here, and trace doesn't: persistence of
running state across process restarts. An image can be saved and
resumed. A trace can be replayed from code, which recovers the same
state but costs a replay. For the current state of cxc (compiled
native binaries deployed as apps and tools), replay-from-code is the
right tradeoff. The developer who wants "fast resume" after a code
edit uses hot-reload, not state persistence.

## Everything a tool does is a trace op

Under this framing, every runtime-facing tool is a view on trace,
parameterised by WHICH way it looks:

```
    trace recorder (emission)
         │
         ▼
      TRACE  ◄───────────────────┬── cxc trace viewer   (retrospective)
         │                        ├── cxc trace diff     (comparison)
         │                        ├── cxc trace replay   (deterministic re-run)
         └── frontier projection ─┴── cxc-repl           (interactive, live)
```

The trace has a **history** (the sequence of events up to now) and a
**frontier** (the current state of every live atom, which is the
projection of the history up to the latest event). History is
append-only; frontier is the last snapshot.

Every REPL op is one of two things:

- **`query(trace)`** — ask the trace about history or frontier
- **`append(trace, event)`** — add an event (perturbation)

Mapping every current and planned REPL op onto this:

| op              | trace relation                                 |
|-----------------|------------------------------------------------|
| `ping`          | protocol liveness, not trace                   |
| `atoms`         | query: `frontier.atoms`                         |
| `read`          | query: `frontier.atoms[id].fields.<name>`       |
| `inspect`       | query: `frontier.atoms[id]` (full)              |
| `last_error`    | query: last `f48_catch(id, ...)` in history     |
| `send`          | append: `message(id, sel)`                       |
| `send_typed`    | append: `message(id, sel, args)`                 |
| `restart`       | append: `arm_restart(id, tag)`                   |
| `restarts`      | query: shape's rrm-table × `frontier.atoms[id]`  |
| `chaos`         | append-control: set drop-rate on message events  |
| `swap`          | append: `impl_swap(cls, sel, dylib, sym)`        |
| `redef`         | compile + append: `impl_swap(...)`               |
| `reflection`    | query: compile-time shape (also edit-time)       |
| `pause`         | append-control: suspend an atom's drain          |
| `resume`        | append-control: restore an atom's drain          |
| `set_pause_on_raise` | append-control: toggle F48 pause behaviour  |

That's it. Two primitives.

## The REPL is an atom

Session state (which atom is currently bound, command history, cached
field values) has to live somewhere. The wrong place to put it is
"a session context object attached to each socket connection". That
introduces a parallel state mechanism outside cxc's atom model.

The right place: the REPL is itself an atom. Its fields ARE the
bindings. Its transitions ARE the session operations. Its queue is
the serial socket handler.

```
def Repl:
    sock_path: String!
    bound_atom: Atom?       # currently-focused atom in the session
    history: List of String

    -> listening

    listening <: probe(id: String, field: String) -> listening
        # query frontier via Trace capability
    listening <: perturb(id: String, msg: String) -> listening
        # append to trace via Trace capability
    listening <: pause_on_raise(enabled: Bool) -> listening
        # trace recording control
    listening <: pause -> paused
    paused <: resume -> listening
```

The REPL needs a **Trace capability** — a plugin — to reach into
other atoms. cxc has no public/private, so "reach into" doesn't
require visibility rules. It requires a capability handle. Non-REPL
atoms don't hold Trace. The REPL does. `--no-repl` becomes equivalent
to "no atom holds Trace", and the Trace helpers dead-strip out of
the binary.

This isn't just rephrasing. It makes several things fall out:

- Workspace bindings = fields on Repl, no new mechanism.
- Session commands = transitions on Repl, no new verb.
- Permissions = whether an atom was constructed with Trace or not.
- Hot-plug a debug atom = send Trace to it, revoke by killing it.
- Multi-tenant REPL (socket + web + notifier) = N instances of Repl,
  each bound to Trace, each handling its own queue.

The current implementation of `cxc-repl.bb` is a client that talks
to a Trace-like capability embedded in every binary via the
`repl-stub`. The stub IS the Trace cap. The ops ARE the cap's
methods. The stub being emitted once per binary, rather than once per
Repl-atom instance, is an implementation artefact of the flat emit
model. The conceptual shape is: one Trace capability, one or more
Repl atoms consuming it.

## Pause-on-raise, inside the trace model

Pause-on-raise is not a new concept. It's a **trace recording
control**. Under this framing it fits in two places: the F48 catch
site and a capability flag.

Normal path (pause-off):
```
atom A raises
  ├── F48 catches
  ├── append: f48_catch(A, e, phase)
  ├── append: transition(A, _, end)
  ├── _cxc_atom_unregister(A)
  └── @throw e      (async cxc_send_async catches at the outer frame)
```

Pause-on-raise path:
```
atom A raises
  ├── F48 catches
  ├── append: f48_catch(A, e, phase)
  ├── append: pause(A, reason=raised)
  ├── dispatch_suspend(A.own_queue)
  ├── add A to _cxc_atoms_paused
  └── early return — DON'T companion-dispatch, transitionToEnd, rethrow

Rest of the system: untouched.
  - B, C, D keep running on their own queues.
  - Async sends to A pile up on A's queue (A suspended, not dead).
  - Sync `|>` to A under single-queue mode: direct call, still runs —
    documented caveat. Future landing can grow sync-send to raise
    PausedError when target is in `_cxc_atoms_paused`.
  - main's -> end only fires when all atoms have transitioned to end.
    Paused atoms block this; developer's -> end or shutdown unblocks.

REPL sees:
  - atoms shows A with paused=1
  - last_error on A returns the held exception
  - inspect on A shows pre-raise state (state was snapshotted before
    the body that raised, so `_cxc_snap` is coherent)
  - redef can compile a fix; swap it in
  - resume(A) appends resume event, dispatch_resume(A.own_queue)
```

### Resume semantics

The raising message is **consumed**. It was dequeued and passed to
the method; the method raised; F48 caught. The dispatch block
completes (via early return from the catch). The queue moves on —
or, with pause, it suspends BEFORE the next block runs. On resume,
the NEXT enqueued message drains, not the one that raised.

Semantics: supervisor-retry (Erlang style), not implicit-retry
(Smalltalk style). The developer who wants to retry the same message
re-sends it from the REPL.

Why not implicit retry: implicit retry requires re-enqueueing the
message during F48 catch, which races with any sends that arrived
while the catch was running. The queue ordering becomes undefined.
Supervisor-retry keeps the queue ordering deterministic — the message
that raised is just one message that happened to fail; what's next
is what's next.

### Pause-on-raise is a capability flag

Toggle shape is one atomic int on the Trace cap:

```c
static _Atomic int _cxc_pause_on_raise = 0;
```

Setter is a REPL op: `set_pause_on_raise 1` / `set_pause_on_raise 0`.
Default is off, so pause-off is the status-quo behaviour.

Programs that want "pause-on-raise is forbidden" never give any atom
the Trace capability. The flag never gets flipped. The F48 path is
byte-identical to today's.

### Resume count discipline

`dispatch_suspend` / `dispatch_resume` are reference-counted. Two
suspends need two resumes or the queue stays suspended. Guard
against double-suspend by tracking membership in `_cxc_atoms_paused`
under `_cxc_atoms_lock` — only suspend when the atom was NOT
previously paused.

```c
[_cxc_atoms_lock lock];
BOOL first_pause = ![_cxc_atoms_paused containsObject:self];
if (first_pause) [_cxc_atoms_paused addObject:self];
[_cxc_atoms_lock unlock];
if (first_pause) {
    dispatch_suspend([(id<CXCAtom>)self own_queue]);
}
```

The REPL's own `pause` op has the same guard inverted (refuse if
already paused). `resume` only resumes atoms in the paused set,
removes them atomically with the dispatch_resume call.

## Separation of edit-time and runtime concerns

The shape sidecar (`<binary>.shape.json`) is an **edit-time artefact**
projected at compile time. It carries: class names, phase chains,
arm metadata, source lines. It's deterministic from the source. It's
loaded by tools that want to describe the program's shape without
running it.

The trace is a **runtime artefact**. It carries: events, state
deltas, timings. It's non-deterministic (depends on inputs, timing,
chaos). It's loaded by tools that want to describe what the program
did when it ran.

`doc` and `browse` are shape-sidecar readers. `atoms`, `read`,
`inspect`, `send`, `chaos`, `swap`, `last_error`, `pause`, `resume`
are trace ops. The REPL exposes both surfaces, and the help text
should label them as such so the reader knows which world they're in.

## Shape debugging vs data-flow debugging

This separation gives us a clean split of debugging modes:

- **Edit-time debugging**: "my program's structure is wrong". Fix
  in the editor, recompile, rerun. Tools: compiler diagnostics, `doc`,
  `browse`.
- **Compile-time debugging** (rare): "the emit pipeline is wrong".
  Tools: unit tests for the compiler, `--trace` on the compile run.
- **Runtime debugging**: "the structure is right, I need to see
  values moving". Tools: trace viewer, `cxc-repl`, `inspect`,
  `last_error`, pause-on-raise.

Live class definition (#6 in the prior REPL plan) is a shape move,
not a runtime move. It belongs in the editor + recompile path, not
in the REPL. Deferred permanently.

## What this changes about the current code

Minimal mechanical change. Big conceptual tightening.

**No**: rename server ops, break the wire protocol, restructure the
emit pipeline.

**Yes**:

1. Add a header comment in `emit.clj`'s `repl-stub` declaring the
   trace framing. Group dispatch-table entries by query / append.
2. Reorganise `cxc-repl.bb`'s help text with "trace queries",
   "trace appends", "shape (edit-time)" sections.
3. Add the `browse` op to the client — shape sidecar reader, siblings
   of `doc`.
4. Land pause-on-raise per the spec above.
5. This doc, so the framing is on record.

Not changing:
- wire protocol
- existing op semantics
- `--no-repl` behaviour
- hot-reload pipeline
- F48 non-pause path

## Phases

### Phase A — this doc

Lays the framing on record so later changes read as consequences of
a thought-through model rather than drive-by additions.

### Phase B — browse

Client-side extension on top of shape sidecar lookup. Adds a `browse`
op that prints the whole program tree. One commit. No server change.

### Phase C — label refactor

Add the header comment + group ops in emit.clj's repl-stub, reorganise
the client help text. No behaviour change; no test change.

### Phase D — pause-on-raise

Server:
- `_cxc_pause_on_raise` atomic flag initialised to 0
- `_cxc_atoms_paused` NSMutableSet guarded by `_cxc_atoms_lock`
- F48 end-catch-wrap branches: pause path (suspend + return) vs
  normal path (companion + teardown + rethrow)
- Ops: `set_pause_on_raise`, `pause`, `resume`
- `atoms` op reports `"paused": 1` for paused atoms
- Emit test: assert both branches are emitted, and pause path omits
  companion/teardown/rethrow

Client:
- Help text and ops list carry the three new commands
- Normalise `pause-on-raise` → `set_pause_on_raise`

End-to-end:
- boomer.cxc, toggle pause-on, send boom, verify paused
- inspect state — still readable
- redef with no-op body, resume, verify no further raise

### Phase E (future, not in this landing)

- Sync-send to a paused atom raises `PausedError` at the caller.
- Trace-level time travel: rewind frontier to a historical event.
- Multi-tenant Trace cap: web viewer + socket REPL on one binary.
- Image-persistence tier: serialise frontier on SIGTERM, replay
  trace to restore on next boot.
