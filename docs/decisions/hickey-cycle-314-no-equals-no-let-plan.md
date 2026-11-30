# hickey-cycle-314 — `-> init` phase, no `let`, no `=` in cxc source

**Status: RATIFIED 2026-11-30. Open design questions resolved; see §Ratified decisions. Scope expanded beyond the original plan: records, plugins, and observation bodies all adopt the new `name : Type :- value` form. Fields co-locate into `-> init`.**

## Ratified decisions (2026-11-30)

User-ratified on direct review. Supersedes the earlier "Open design questions" tentative defaults. Changes the grammar's reach beyond the original three-item plan.

### Resulting glyph system

One glyph per role, no overlap:

| Shape | Role |
|---|---|
| `name : Type` | Schema declaration, no value yet |
| `name : Type :- value` | Bound immutable value with explicit type (observation, record field, plugin field) |
| `name :- value` | Bound immutable value, type inferred |
| `name : Type => value` | Staged atom field, first appearance (inside `-> init`) |
| `name => value` | Staged atom field, subsequent update (any transition) |
| `=` | Equality in expressions ONLY |

`=` loses every binding role. `let` loses every role.

### D1. Collection literals in `=>` position gain field-type context

`field => []` and `field => [v, v, v]` both infer the element type from the declared field type. Unblocks every empty / non-empty collection default. (Resolves Phase A blockers 1 + 2.)

### D2. Non-main atoms become uniform with `def main:` via `-> init`

Constructor synthesis walks `-> init` on every atom (including main) and partitions fields: fields staged in init are not ctor args. Fields present on the atom but not staged in init become required ctor args. No `def main:` carve-out, no new glyph. (Resolves Phase A blocker 3.)

### D3. Fields co-locate into `-> init`

Fields are introduced at their first `=>` site inside `-> init`, carrying the type annotation there. Schema block above the atom body retires for atoms.

```
def Counter:
    -> init
        n : Int    => 0
        m : String => "hi"

    running <: bump:
        n => n + 1               # no re-typing on subsequent updates
```

Observations stay in the atom body outside init. Compiler two-passes: collect field types from init, then typecheck observations.

Ctor-required fields stay in the ctor signature (`def Counter(start: Int):`). Optional/nil-until-set fields stage nil explicitly (`result : Result? => nil`). Every atom reaches a fully-initialized state before any user arm runs.

### D4. Observation body uses `:-` as connector, not `=`

```
# Before
total :- Int! = self.xs.seq().fold(0, (acc, x) => acc + x)

# After
total : Int! :- self.xs.seq().fold(0, (acc, x) => acc + x)
```

Multi-line body:

```
word_for(n: Int) : String! :-
    ||: n % 3 == 0 : "Fizz" |?: ""
```

Type-inferred shortform retained: `combined :- fizz + buzz`.

### D5. Record fields adopt `:-`

Records are immutable by construction. Carve-out of `= default` retires. Uniform shape with observations and plugin fields.

```
# Before
record Point:
    x: Int = 0
    y: Int = 0

# After
record Point:
    x : Int :- 0
    y : Int :- 0
```

### D6. Plugin manifest fields adopt `:-`

Same reasoning as D5. All 48 sites migrate.

```
# After
def plugin:
    name    : String! :- "foo"
    version : SemVer! :- SemVer(0, 1, 0)
    compat  : VersionRange! :- VersionRange(SemVer(0,1,0), SemVer(1,0,0))
```

### D7. Pattern-position `let` retires

`parse.clj:555-580` has a stale design comment predating this cycle. Commit removes the constraint, migrates ~6 call sites.

```
# Before
or IOError(reason: let m):
    "<missing>"

# After
or IOError(reason: m):
    "<missing>"
```

### D8. Phase-chain sugar ships with guarded branching

Unconditional:

```
init -> running
    self :> tick
```

Guarded one-line-per-arrow:

```
init -> running |: config.ok
init -> failed  |: not config.ok
```

Multi-arm `||:` form (reuses existing dispatch glyph):

```
init:
    ||: config.ok : -> running
    |?:           : -> failed
```

All three desugar to direct phase-swap at compile time (no synthetic message on the bus, no trace noise).

### D9. Observations during `-> init` re-derive on every read

Pre-staging reads see schema defaults (nil for ref types, 0 for Int). No runtime guard; user disciplines by staging sources before reading derived values.

### D10. Q9 (`alias` in `sort_by` comparators) still unresolved

Scope pass runs separately. Blocker before Phase C hard-retires statement-position `let`.

**2026-11-30 scope probe (task #26).** Q9 covers two independent compiler gaps that both surface on the `alias key_fn :- (x) => expr` + `list.sort_by(keyfn: key_fn)` pattern cxc users would reach for when statement-`let` retires.

- **Gap A — parse: `def:` block-lambda inside a call argument.** Shape `.method(k: x => def:\n    alias d :- x * 2\n    d * d)` fails at parse with `unexpected punctuation ")"`. Root cause: the lexer's bracket-continuation (open paren) suppresses newline tokens inside the enclosing call, so the block body never sees the dedent that would close it. The lambda body grammar extends through the `)` of the enclosing call. Needs lexer-side exception or grammar-side explicit block terminator. Workaround today: hoist the lambda outside the call (hits Gap B instead), or restructure as an inline single-expression lambda with no intermediate names.

- **Gap B — lower: alias-held lambda.** Shape `alias key_fn :- (x => x * 2)\nlist.sort_by(keyfn: key_fn)` fails at lower with `NYI-001: lambda expression with 1 params — needs a consumer to invoke through`. Root cause: `lower-alias-stmt` infers the RHS type at declaration site without a consumer frame; the lambda's block signature (`int64_t (^)(id)` for sort_by's keyfn vs `void (^)(id)` for for_each etc.) is only decidable at the consumer call site. Alias binding materializes the RHS eagerly, so the consumer context never reaches the lambda node.

- **Recommended path for Phase C unblock.** Close Gap B by delaying lambda materialization: `lower-alias-stmt` for a `:lambda` RHS registers a *thunk* in ctx instead of emitting a `:var-decl`; the consumer call site re-triggers lowering with its own type frame. Gap A is independent and lower priority — `def:` block lambdas work outside call brackets; users with multi-statement lambda bodies can lift the lambda to an alias (once Gap B closes) or restructure as inline aliases + single expression.

- **Non-goal.** Do not block Phase C on Gap A. Statement-`let` retirement is viable with single-expression lambdas plus Gap B closed.



Three co-landing grammar changes that together clear the last imperative-reading glyphs out of cxc:

1. Field-default `field: T = value` retires. Fields are schema only. Initial state stages inside an explicit `-> init` on-enter transition that fires once at atom construction.
2. Statement-position `let x: T = expr` retires. Local scratch space is not a thing in a coalgebra-of-codata atom. Values live in fields, observations, or message args — no fourth home.
3. Pattern-position `let` keyword retires. `or IOError(reason: let m):` becomes `or IOError(reason: m):`. Pattern position already implies binding; the keyword is redundant.

Net: the `=` glyph and the `let` keyword disappear from cxc source entirely. Every value has one of four homes — field (staged via `=>`), observation (derived via `:-`), message arg (bound by arm header), pattern (bound by dispatch destructure).

## Why

### `=` reads imperative

Every state-touching glyph in cxc is composite and cxc-native: `<:` `:>` `|>` `:-` `=>` `||:` `|:`. The composite shape signals "this is a cxc operation, not a C operation." `=` is the odd glyph out. In field declarations and `let` bindings it looks like C assignment to a reader coming from any C-family language. The behavior is not assignment — both are immutable bindings. The glyph lies.

Field-default `=` has a second problem beyond glyph-lie: the "default" is often dead. Every atom with a `field: Int = 0` plus a `-> running: field => random.below(100)` is declaring a default value the arm immediately overwrites. The glyph pretends a static initial value exists; the behavior says "the real initial value is staged in a moment." Coalgebra-of-codata reads this cleanly: the atom's seed (constructor args) unfolds through the first transition into the first user-visible state. Making that unfolding step an explicit `-> init` phase is honest.

### `let` is scratch space, atoms have no scratch space

An atom's state model is fully declarative: fields enumerate state, observations enumerate derived views, message args carry values between arms. A statement-position `let` smuggles a fourth kind of place — a function-local temporary. That temporary is neither state (not persistent across arms) nor derivation (not re-derived) nor dataflow (not visible in the message graph). It's an escape hatch to C-style local variables inside an actor model.

Every use of statement `let` today resolves to one of four cleaner alternatives:

- Pure one-use value → inline at the use site.
- Pure multi-use value → observation on the atom.
- Impure captured result → field, staged via `=>` from the current arm; downstream arms read it.
- Branching-on-captured-value → forward to a follow-up arm via `:> arm(value)`; the next arm's arg-header binds it.

The forced migration surfaces smuggled imperative reasoning. Values that need names now have ONE of four honest homes with a visible glyph.

### Pattern-position `let` is redundant

In expression position, `x` means "look up the name `x`." In pattern position, `x` means "bind to a new name `x`." The context already settles which direction the binding goes. Every pattern language with both (Rust, Scala, Haskell, ML, OCaml) drops the `let` keyword in pattern position. cxc follows suit.

## Shape after

### Field declarations

```
# Before
def main:
    count: Int = 0
    log: AppendFile = fs.open_append("records.txt")

    -> running
        self :> tick

# After
def main:
    use fs: FileSystem
    count: Int
    log: AppendFile

    -> init
        count => 0
        log   => fs.open_append("records.txt")

    init -> running
        self :> tick
```

Phase chain sugar: `init -> running` on its own line is "transition from init to running with no message." Equivalent to `init <: _ -> running` with an auto-sent self-message. Sugar form kept for readability; desugars at parse time.

For truly-static seeds (empty list, zero), the init body is one line: `count => 0`. Small cost, universal.

Records keep `= default` for genuine data-schema defaults. Records aren't coalgebras and have no init phase. The `=` glyph survives in record definitions only.

### Statement bindings

```
# Before — pure one-use
playing <: ask -> playing
    let line:  String! = console.readln() ?? ""
    let guess: Int!    = line.to_int_or(-1)
    self :> check(guess)

# After — inlined
playing <: ask -> playing
    self :> check((console.readln() ?? "").to_int_or(-1))
```

```
# Before — branch on captured
playing <: ask -> playing
    let line: String = console.readln() ?? ""
    |: line == "quit" -> end
    |?: -> playing
        self :> check(line.to_int_or(-1))

# After — classify arm takes the value as arg
playing <: ask -> playing
    self :> classify(console.readln() ?? "")

playing <: classify(line: String!):
    |: line == "quit" -> end
    |?: -> playing
        self :> check(line.to_int_or(-1))
```

```
# Before — impure capture reused
<some phase> <: do -> next
    let s: String = fs.read_text(p) or IOError(reason: let m):
        "<missing>"
    |> log.write(s)
    |> cache.put(k, s)

# After — field, staged, downstream reads
contents: String

<some phase> <: do -> next
    contents => fs.read_text(p) or IOError(reason: m): "<missing>"

next -> done
    |> log.write(self.contents)
    |> cache.put(k, self.contents)
```

### Pattern destructuring

```
# Before
or IOError(reason: let m):
    log(m)
    "<missing>"

# After
or IOError(reason: m):
    log(m)
    "<missing>"
```

And for arm destructuring when the author wants fields at arm-header depth:

```
# Fields at arg level (unchanged)
reading <: src.failed(err: IOError) -> end
    console.write("read failed: " + err.reason)

# Destructured at arm (new form)
reading <: src.failed(IOError(reason: r, err_code: code)) -> end
    console.write("read failed: " + r + " (code " + code.to_string() + ")")
```

Both legal. Pick by downstream use: keep the record intact when forwarding, destructure when consuming fields immediately.

## Pattern grammar

Patterns are kept minimal. Rule: pattern position == bind-by-name. No as-patterns, no literal patterns, no nested wildcards, no tuple patterns.

```
Pat ::= <name>                            # bind any value to <name>
      | _                                 # ignore
      | <RecordType>(<field>: Pat, …)     # record destructure, may bind sub-patterns
      | <Enum>.<case>(<field>: Pat, …)    # variant destructure
      | <Enum>.<case>                     # variant match, no payload
```

Pattern positions:

| Site | Example |
|---|---|
| Arm header message arg | `playing <: move(Coord(x: cx, y: cy)) -> playing` |
| Guard on variant | `|: TaskKind.named(name): …` |
| Recovery destructure | `or IOError(reason: r): …` |

Deliberately omitted (hickey-hat on):

- No `match ... with` expression. Dispatch is phase arms or `||:` guard chains. No third dispatch mechanism.
- No pattern-as-expression. Patterns only open dispatch sites.
- No as-patterns (`x@Pat`). Field-by-field covers it.
- No tuple patterns. cxc has no tuples.
- No literal patterns (`|: 5: …`). Use `|: x == 5: …`.
- No Haskell-style exhaustiveness checker beyond the current arm-enumeration check.

## Landing order

### Phase A — compiler accepts new forms (old forms still work)

**Current coverage (verified 2026-11-28 by probe-scripts in `compiler/scratch/hickey-314-audit/`, corrected 2026-11-29):**

- ✅ `field: T` (bare decl, no RHS) parses and lowers for `def main:`. Fields get staged via `=>` in the on-enter body.
- ❌ Bare-decl fields in **non-`def main:`** atoms, **including no-arg atoms** like `def Counter:`, fail at construct time with `cxc-user-error: no value provided for param <name> on <Atom> constructor (no arg and no default)`. The constructor-synthesis path treats every default-less field as a required ctor arg, regardless of whether `-> init` stages the field. The 2026-11-28 audit probes under-tested this case (probes only exercised `def main:`). Blocker 3 below is the cataloged fix. Empirical refutation: migrating `docs/writing-corvid/patterns/01-single-atom.cxc`'s `def Counter:` to bare-decl + `-> init: n => 0` hit this error on `./compiler/bin/cxc compile` 2026-11-29.
- ✅ `-> init` works as a regular on-enter phase. `init` is not a reserved name; it's just a phase that convention assigns to construction staging.
- ❌ `init -> <phase>` phase-chain sugar is NOT supported. The parser treats it as an unreachable transition declaration. Explicit two-step form (`-> init: self :> start` + `init <: start -> running`) is required.
- ❌ Pattern-position `let` is REQUIRED by `parse.clj:555-580`, with an explicit design comment: "dispatch patterns require the `let` prefix so the reader sees discrimination-with-name-bind as distinct from ordinary function-call argument passing." Dropping this needs a user-level design decision that contradicts the committed rationale.
- ❌ Record-destructure in arm-header arg position — not yet probed, likely similar status.

**Blockers identified during Phase B migration (require compiler changes):**

1. **Empty collection literals in `=>` position.** `xs => []` is rejected (`empty-list-no-element-type`). Workaround `xs => self.xs.empty()` fails when `self.xs` is nil (unstaged field), because Objective-C nil-messaging returns nil through `.empty()`. Fix options: (a) field-type context propagates into `=>` RHS, (b) explicit type-named empty-literal syntax (`List of Int.empty()`), (c) fresh static-factory methods on typed containers.

2. **Non-empty collection literals in `=>` position.** `xs => [Cell(1,0), Cell(2,1)]` triggers `lowering not yet implemented: infer-type :list (non-empty)`. The field-type context isn't being propagated to the list-literal's lowering phase. Fix: extend the `:list` type-inference pass to pick up the LHS field type when lowering a staged assignment.

3. **Atom constructor auto-inclusion (scope wider than "parameterized atoms").** Every `def Atom:` other than `def main:` — explicitly parameterized (`def Foo(args):`) **and** no-arg (`def Counter:`) — folds every field-without-default into the constructor signature, raising `no value provided for param X on <Atom> constructor (no arg and no default)` at the caller site. Workaround today: keep `= default` on the field. Fix: distinguish "field is construction-time stageable in `-> init`" from "field is constructor-required," probably via a declarative glyph or by making the compiler notice that `-> init` stages the field. Empirical note: the `def main:`-only unblock means Phase B migration of authoring-guide `patterns/01-single-atom.cxc` through `patterns/06-atom-loop-counter.cxc`, every rosetta `.cxc` sample, every `compiler/examples/*.cxc` that defines a non-main atom, and every prelude capability atom is BLOCKED on this. The single highest-leverage Phase A fix.

**Phase A tasks that remain:**

4. Fix blocker (2) — non-empty collection literal `=>` lowering. Highest-value since it unblocks every field with a literal default.
5. Fix blocker (3) — parameterized-atom bare-field-decl semantics. Unblocks migration of prelude and all authoring-guide examples.
6. Fix blocker (1) — empty collection literal `=>` staging. Hardest; may need a new typed-empty-literal form in the grammar.
7. User-level design pass on `let` in pattern position before parse.clj:555-580 ships a removal.
8. Phase-chain sugar `init -> running` as a parser post-process (rewrite to `self :> _phase_hop` + `init <: _phase_hop -> running`).
9. Tests: round-trip each new form through compile + run.
10. Pre-push gate green.

### Phase B — migrate every in-tree `.cxc` file

Full list driven by Phase B audit (task #184 manifest). Files:

- `compiler/resources/prelude/**/*.cxc` — prelude, every cap file.
- `docs/writing-corvid/**/*.cxc` — authoring examples, must compile since they're included in the guide.
- `docs/rosetta/*.cxc` — rosetta samples; each has a `.wiki` mirror to update in lockstep.
- `compiler/examples/**/*.cxc` — compiler test examples.
- `compiler/self_host/**/*.cxc` (on the port branch, if present).

Each file: rewrite, compile, run its smoke test if any, commit. Pre-push gate green after every file.

### Phase C — retire old forms as parse errors

1. Parser: `field: T = expr` in atom body → parse error with message pointing at the migration pattern.
2. Parser: statement-position `let` → parse error.
3. Parser: pattern-position `let` keyword → parse error (post-migration all patterns are keyword-free).
4. Tests: every error message carries a one-line migration hint.
5. Hard retirement — no `--allow-deprecated` flag. Cycle boundary = clean break.

Record-position `= default` stays legal (records aren't coalgebras). Field-position `= default` is the specific retiree.

## Open design questions

1. **Record field defaults after this lands.** Keep `=` in record definitions only, or carry the same `-> init`-shaped semantics via a per-record constructor hook? Default decision: keep `=` in records. Records are pure data; the glyph-lie problem doesn't apply because records can't transition.

2. **`init` phase visibility in observations.** Can an observation be read during `-> init`? Probably yes — observations are pure derivations of current field state. But the field state during `-> init` is partially-constructed. An observation that reads an un-staged field reads whatever the schema declares as the undefined-pre-init value (likely nil for reference types, 0 for Int). Needs a one-line spec rule and a diagnostic for "observation read a field before its `-> init` stage."

3. **Fallback for impure operations that have no stable field home.** The console.readln + inline-pass-as-arg pattern covers 90% of current `let` uses, but a corner case: an impure operation whose result is used only once AND is too wide to inline readably. Decision: require a field. The friction of adding a field for a one-use value surfaces the question "should this really be a scratch local, or is it state?" Answer in cxc is always "state."

4. **Lowering gaps around `alias` in expression position.** The current `let` usage note in the authoring doc names "chained `alias` inside sort_by comparators" as a lowering gap. This gap needs to close before Phase C hard-retires `let`.

5. **Phase-chain sugar vs explicit transition.** `init -> running` with no message — does the message bus actually dispatch a synthetic message, or is this a direct phase swap? Default decision: direct phase swap at the compiler level, no runtime message. Keeps the init-to-first-user-phase transition from leaking into traces.

6. **Variant payload story.** Currently cxc enum cases don't carry payload data (per [[corvid-failure-and-dispatch]], enums + records-with-tag cover the variant-payload case). Pattern-position destructure on `<Enum>.<case>(…)` only matters if payload-carrying enum cases land as a separate feature. If they don't, the pattern grammar collapses to record-destructure + no-payload variant-match. Decision: ship pattern grammar assuming record-destructure only; variant-payload is a separate cycle.

7. **Plugin manifest `=` defaults.** 48 sites across the tree carry `=`-defaulted metadata fields inside `def plugin:` bodies: `name: String! = "..."`, `version: SemVer! = SemVer(0, 1, 0)`, `compat: VersionRange! = VersionRange(...)`, occasionally `runtime_shape: RuntimeShape! = ...`. Plugins are not coalgebras (no `-> phase`, no `<: msg` transitions), so the "glyph lies about mutability" rationale (§Why) does not apply. Plugins read more like records-with-dispatch-tag than like atoms. Default decision: plugin manifest fields are record-like; `=` stays legal there, same as record defaults (§5.1-1). Phase C parse-error retires `=` on atom fields only. Confirm this before Phase C lands so plugin files don't trip the new parse error. Opus 5.5 scan 2026-11-29 flagged these 48 sites as `?` pending this decision.

## Migration cost estimate

Driven by task #184 audit manifest. Expected scope (pre-audit guess):

- Prelude: ~15 files, ~30 field-default sites, ~10 statement-`let` sites.
- Writing-corvid examples: ~15 files, ~40 field-default sites, ~15 statement-`let` sites.
- Rosetta: ~8 files, ~10 field-default sites, ~5 statement-`let` sites.
- Compiler examples: unknown until audited.
- Self-host port: unknown; coordinate with port owner before touching.

Each file migration is mechanical after Phase A lands. Pattern-position `let` removal is a sed-level change. Field-default-to-init is a per-atom rewrite that touches phase structure, so needs case-by-case care.

## Related

- Zen of Corvid item 1 — "Atoms are modules" — reinforced; no local-variable escape hatch.
- Zen of Corvid item 3 — "Derive, don't cache" — reinforced; derivations are observations, not let-locals.
- [[corvid-no-annotations]] — same move's philosophical sibling: retire a superficial sugar form (`@name(args)`) because the body shape carries the signal.
- [[corvid-no-user-operators]] — same move: fewer glyphs, more named methods.
- [[corvid-pipe-colon-unification]] — same move: unify guard positions under one glyph.
- hickey-cycle-313 — `fs.open` returning atoms — this cycle inherits that cycle's init-time file-handle opening; `-> init` becomes the honest home for those.
