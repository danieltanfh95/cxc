# hickey-cycle-313 — `fs.open` returning ReadFile / WriteFile atoms

**Status: Phase 1 + Phase 2 LANDED (2026-11-28).**

Phase 1 (2026-11-27): `ReadFile` + `WriteFile` + four factory methods in the prelude. Rosetta `file-io.cxc` sample compiles and runs on the new shape.

Phase 2 (2026-11-28):
- `AppendFile` atom + `fs.open_append(path)` factory — real incremental streaming via a libc fd-handle table. Each `write(data)` chunk fwrites directly; no in-atom buffer. See BOARD-40.
- `ReadBytesFile` atom + `fs.open_read_bytes(path)` factory — unblocked by a compiler-level fix. The data-field property-attrs classifier at `compiler/src/cxc/lower.clj:10516` had no branch for generic ObjC-pointer fields (Bytes, List/Map/Set of T), routing them to `(readonly, assign)` → `__unsafe_unretained` ivar under ARC → dangling pointer on `mutableCopy`-returning sources. Added `is-objc-ptr?` branch matching `#"^(NS|UI|CA|CF|CG|CxcStream)\w*\s*\*+$"` → `strong`. See BOARD-39.
- errno plumbing. `_Thread_local int64_t cxc_fs_last_err` + `cxc_set_fs_err`/`cxc_get_fs_err` in runtime helpers; five fs shims populate on failure; new `native_fs_last_error` reader; prelude IOError raises pass `err_code: native_fs_last_error()`. Code domain is mixed on purpose (Foundation shims → NSError.code, libc shims → POSIX errno). See BOARD-38.

Still open: real incremental streaming for `open_read` (today buffers full read via `stringWithContentsOfFile:`; chunk-fanout wants the stream-subscription substrate); atomic-write variant of `open_write` (today buffers in-atom + flushes atomically on close, which is correct but not memory-efficient for large writes — a temp-file-rename-on-close pattern would stream while preserving atomicity); BOARD-36 sub-atom scheduling quirk (unrelated to fs); removal of deprecated blocking methods (next cycle after grace period).

See the abstraction note below the main design for why the single-`File` shape was split into two atoms during implementation.

---

Scope memo. Replaces the blocking `fs.read_text` / `fs.write_text` surface with an async File atom whose phases signal I/O progress. Brings file I/O in line with the substrate's "async via lifecycles, not futures" rule (memory `corvid-async-via-lifecycles`, spec §1.11).

## Context

Current FileSystem surface at `compiler/resources/prelude/target/shared/fs.cxc` is fully synchronous:

```
read_text(path)      :- String!  # blocks, loads whole file
read_lines(path)     :- String!  # blocks, loads then splits
read_bytes(path)     :- Bytes
write_text(path, c)  :- Int      # blocks, returns byte count
write_bytes(path, b) :- Int
append_text(path, c) :- Int
exists / is_dir / is_file         :- Bool!
mkdirs / remove / copy / rename / size / tmp_path / list_dir
```

Every fallible method raises `IOError`. Callers recover via `or IOError(reason: let m): fallback`.

Problems with the current shape:

1. **Blocks the atom's arm.** An atom's transition body can't be interrupted. Reading a large file freezes every handler on that atom until the read completes. The substrate otherwise never blocks arms — this is the only exception.
2. **No streaming.** Must load the full file as a String before the caller sees any bytes. 1 GB file = 1 GB allocation.
3. **Error channel is special-case syntax.** `or IOError(...)` is unique to cap methods that raise. Every other error propagation in the substrate is a message (e.g. `atom.failed(err)` broadcasts). Two ways to handle failure, split by call shape.
4. **Return ceremony.** `write_text` returns `Int` (bytes written). Callers bind `let _n: Int = fs.write_text(...)` purely to attach `or IOError`. Statement-position `or` doesn't parse, so the binding is forced.

## Proposed additions

### FileSystem surface

```
open_read(path: String!)  :- File   # streaming read, emits chunks
open_write(path: String!) :- File   # streaming write, accepts writes
slurp(path: String!)      :- File   # convenience: buffer, emit once
spit(path: String!, content: String!) :- File   # convenience: write-and-close

# Unchanged (pure probes stay synchronous):
exists / is_dir / is_file / size / list_dir / tmp_path

# Still synchronous (effectful but fast, idempotent):
mkdirs / remove / copy / rename
```

Rationale for keeping the second group synchronous: pure probes are value-returning and `IOError` is catchable at the call site without substrate cost. The async shift only earns its complexity for streaming data paths.

### File atom

```
def File:
    path:          String!
    bytes_read:    Int = 0   # observation on read side
    bytes_written: Int = 0   # observation on write side

    -> opening                 # initial, driven by fs.open_* internally
    opening  <: ok  -> opened
    opening  <: err(e: IOError) -> end
        :> failed(err: e)

    opened   <: read_all -> reading
        self :> pump
    opened   <: write(data: Bytes!) -> opened
        # buffered write, emits progress internally
        bytes_written => self.bytes_written + data.length()
    opened   <: close -> closing
        self :> flush

    reading  <: pump -> reading
        # emit :> chunk(data: Bytes!) for each buffer
        # when EOF, :> read_done [content: String!] and -> closing
    reading  <: err(e: IOError) -> end
        :> failed(err: e)

    closing  <: flush -> end
        :> closed
    closing  <: err(e: IOError) -> end
        :> failed(err: e)
```

Internal state machine uses standard `self :> ...` self-sends. No new syntax (no `~>` auto-transitions).

Broadcasts:

- `:> opened` — once, when the fd is ready.
- `:> chunk(data: Bytes!)` — streaming read path, per buffer.
- `:> read_done(content: String!)` — slurp path only, one-shot with buffered content.
- `:> closed` — fd released cleanly.
- `:> failed(err: IOError)` — terminal error, replaces the `or IOError` raise.

The `failed` broadcast IS the error channel. Callers subscribe via `* <: f.failed(err: IOError)` — same shape as any other atom message. The special-case `or TypedError` recovery form stays available for the synchronous probes but no longer applies to the streaming surface.

### Rosetta `file-io.cxc` reimagined

Streaming copy, canonical form:

```
def main:
    use fs: FileSystem
    use console: Console
    src: File = fs.open_read("input.txt")
    dst: File = fs.open_write("output.txt")

    -> piping

    piping <: src.chunk(data: Bytes!) -> piping
        dst :> write(data)

    piping <: src.read_done -> finishing
        dst :> close

    finishing <: dst.closed -> end
        console.write("copied " + dst.bytes_written.to_string() + " bytes")

    * <: src.failed(err: IOError) -> end
        console.write("read failed: " + err.reason)
    * <: dst.failed(err: IOError) -> end
        console.write("write failed: " + err.reason)
```

Slurp + spit convenience shape:

```
def main:
    use fs: FileSystem
    use console: Console
    src: File = fs.slurp("input.txt")

    -> reading
    reading <: src.read_done(content: String!) -> writing
        dst: File = fs.spit("output.txt", content)

    writing <: dst.closed -> end
        console.write("copied " + content.length().to_string() + " chars")

    * <: src.failed(err: IOError) -> end
        console.write("read failed: " + err.reason)
    * <: dst.failed(err: IOError) -> end
        console.write("write failed: " + err.reason)
```

## Why these over alternatives

**`open_read` / `open_write` over `open(path, mode:)`.** A single `open` with a mode param requires the mode to be pattern-matched inside File's own transitions, or the File atom becomes two-headed (handlers that only apply in read-mode, others only in write-mode). Splitting the entry point keeps the File atom's state machine coherent and the cap surface self-documenting.

**`chunk(data)` as broadcast, not atom message.** Chunks are producer-driven — the reader doesn't ask for them. Modelling as broadcast matches the semantics: File fires `chunk` when bytes are available, subscribers consume. A request/response pattern (`read_next` → `chunk`) adds round-trips without buying anything.

**`failed` as broadcast, not `or` raise.** The streaming surface can fail mid-stream, long after the open call returned. A raise at open time can't express that. A broadcast can fire at any phase. Consistency win: every failure in the substrate is now a message.

**Keep `slurp` and `spit` as convenience.** The buffered one-shot form is the common 80% case. Making callers wire `open_read + read_all + buffer + close` for small files is cosmetic purity. Two convenience methods, with the canonical streaming form available when needed.

## What this doesn't change

- Synchronous probes (`exists`, `size`, `is_dir`, etc.) stay synchronous. Pure value returns, no substrate cost to catch.
- `mkdirs` / `remove` / `copy` / `rename` stay synchronous. These are fast, effectful, and callers typically don't need streaming.
- `IOError` record stays as-is. Just travels through broadcasts instead of raises.
- Existing `read_text` / `write_text` / `read_lines` / `read_bytes` stay for one cycle as `DEPRECATED` and are removed the cycle after. Avoids a cliff for consumers.

## Migration

The cycle lands in three steps:

1. **Add `File` atom + `open_read` / `open_write` / `slurp` / `spit` to prelude.** Native backing via GCD read/write-in-background against existing `native_fs_*` primitives; initial impl can buffer the whole read and emit as a single `chunk` + `read_done` (incremental streaming is a follow-up).
2. **Update `docs/rosetta/file-io.cxc` to the new form.** Removes the `let _n: Int =` ceremony.
3. **Deprecate the old blocking methods.** Callers get a one-cycle grace period, then they're removed.

Known consumers to migrate: `ars/cxc/main.cxc` (uses `fs.read_text` in `Cli.config_load`), any Rosetta samples (just `file-io.cxc` today).

## Follow-up (not in this cycle)

- **Incremental streaming native layer.** Step 1 above emits chunks after full buffering. Real streaming via `NSInputStream` / `dispatch_io` is the follow-up cycle. The cxc surface doesn't change; only the native backing.
- **HTTP cap gets the same shape.** `http.request` already planned to return an atom per memory `corvid-async-via-lifecycles`. Replaces the one landed blocking form once File lands.
- **Statement-position `or TypedError` recovery.** Still absent at parser level; adds ambiguity (where does the recovery body end?) with little payoff once File takes over the streaming surface. Punt indefinitely.

## Abstraction note — single File vs split (2026-11-27)

The original design here specified a single `def File(path, mode, ...)` atom. Implementation surfaced the cost: `File` carried two unrelated state machines in one body (read-side `opening → finishing_read`, write-side `opening → opened → finishing_write`), split by an `is_read` field in every entry arm. That is the "two-headed atom" shape the design memo called out and rejected for the cap-level entry points — but the same two-headedness ends up inside the single atom type.

Split into `ReadFile(path: String!)` and `WriteFile(path: String!, preload: String! = "")`:

- **ReadFile** — three phases (`opening`, `finishing`, `end`). One-shot slurp. Broadcasts `read_done(content)` + `closed(bytes)` or `failed(err)`.
- **WriteFile** — four phases (`opening`, `opened`, `finishing`, `end`). Accepts `write(data)` messages while `opened`, flushes to native on `close`. Broadcasts `closed(bytes)` or `failed(err)`. `preload` constructor arg powers `spit`'s one-shot convenience.

Each atom's state machine fits in <20 lines. No mode dispatch, no cross-mode field pollution (`content_read` doesn't live in a write-only atom, `buffer` doesn't live in a read-only atom), each error path is co-located with the phase that can produce it.

Cap surface still presents one conceptual seam: `open_read` and `open_write` are symmetric entry points. The user writes `src: ReadFile = fs.open_read(...)` and `dst: WriteFile = fs.open_write(...)`. Rosetta sample reads naturally.

What this does NOT abstract:

- Common "failure-vs-success terminal arm" shape repeats across every async prelude atom (`finishing <: finish: |: <bad> -> end :> failed(...)  |?: -> end :> <good>`). Could be sugar at the language level; punted to a later Hickey cycle.
- Shared "resource lifecycle" supertype across ReadFile / WriteFile / future HttpRequest / future Subprocess. cxc has no inheritance/mixins by design; each atom repeats the shape. Pattern-level consistency, not code reuse.

## Tracking

BOARD-37. See this file for the plan, BOARD for progress notes.
