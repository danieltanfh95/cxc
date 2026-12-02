# cxc pattern examples

Each `NN-<name>.cxc` compiles and runs standalone. `./verify.sh` recompiles every example and diffs against the `.expected` capture. Pick the ones that cover the patterns the target task uses.

| # | pattern | file | what it teaches |
|---|---|---|---|
| 01 | single atom | [01-single-atom.cxc](01-single-atom.cxc) | atom, `=>` staging, snapshot-transaction (print new value = `n+1` not `n`), named-message dispatch |
| 02 | cross-atom send | [02-cross-atom.cxc](02-cross-atom.cxc) | atom-holds-atom via ctor param `def Doubler(target: Sink!)`, `|>` cross-atom sync send |
| 03 | multi-arm expression | [03-multi-arm-expr.cxc](03-multi-arm-expr.cxc) | `let x = ` \| : guard : body \| : else : fallback for guarded value expressions, div-by-zero avoidance |
| 04 | enum + record + guard dispatch | [04-enum-record-dispatch.cxc](04-enum-record-dispatch.cxc) | `def Kind: case a case b`, record with typed fields, one `<:` arm per case, wildcard arm at end, `.for_each` lambda |
| 05 | container methods | [05-container-list.cxc](05-container-list.cxc) | `List of T` functional methods `.append`, `.filter`, `.count`, `.for_each`. No imperative mutation |
| 06 | atom-loop counter | [06-atom-loop-counter.cxc](06-atom-loop-counter.cxc) | iteration via phase transition + `self :> tick` retry + guarded exit arm, no `while` loop. Sub-atom emits `:> finished`, parent waits on it |
| 07 | stream combinators | [07-stream-combinators.cxc](07-stream-combinators.cxc) | `.map` / `.filter` / `.take` / `.first` at arm-head on a single-atom stream source. Payload typed `(v: Int!)`. Chain reads value → map → filter → take → arm. Payload constraint: one non-sender arg, non-null scalar at v1.0. |

## When to include which

**Every bundle: at least 01.** Every cxc program needs the single-atom shape.

**Multi-atom task: include 02.** Any task with more than one class of state.

**Task that computes a value that could be undefined (division, lookup, else): include 03.** Prevents Python-shape `if/else` sprawl inside transitions.

**Task with enum-tagged data: include 04.** Otherwise the model will reach for string-tag dispatch, which is Python-shape.

**Task that maintains a list of values: include 05.** Otherwise the model will reach for imperative `.add()` / `.remove()` calls that cxc does not have.

**Task that iterates with per-step effects or state transitions: include 06.** Otherwise the model will reach for `while` to drive atom-level loops. `while` is bootstrap-only for pure computation. Atom-level iteration is phase transitions plus `self :> retry`.

**Task that subscribes to a stream and wants only the first match / first N / filtered / mapped: include 07.** Otherwise the model will write a counter field + guard in the arm body to reproduce `.take(n)` / `.first()`, or an inline `|:` in the body to reproduce `.filter(p)`. Arm-head combinators retire the subscription at the source once the terminating combinator fires.

## Verification

```bash
cd docs/writing-corvid/patterns
bash verify.sh
```

Recompiles every `.cxc`, runs it, and diffs against the `.expected` capture. Non-zero exit indicates a regression, either in the example or in the compiler.

## Consumers

- Build a targeted authoring bundle by concatenating a subset of
  these examples with a short rule cheat sheet. Pattern 01 covers
  single-atom shape, 02 covers cross-atom, 03 multi-arm expressions,
  04 enum-record dispatch, 05 container iteration. Pick the two or
  three that match the task shape.
