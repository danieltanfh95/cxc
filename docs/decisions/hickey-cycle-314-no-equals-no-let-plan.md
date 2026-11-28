# hickey-cycle-314 — `-> init` phase, no `let`, no `=` in cxc source

**Status: PLAN (2026-11-28). Phase A not yet landed.**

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

1. Parser: field-decl with no RHS accepted. `field: T` legal.
2. Parser: `-> init` recognized as the (only) special on-enter-at-construction phase. `init` cannot be a user-authored phase name elsewhere. Phase-chain sugar `init -> <phase>` parsed.
3. Lower: `-> init` body runs once at atom construction, before any messages dispatch. `=>` stages inside init commit before the first user-visible phase enters.
4. Parser: statement-position `let` kept parsing, no new form needed.
5. Parser: pattern-position `let` keyword made optional. `or IOError(reason: m):` accepted alongside `or IOError(reason: let m):`.
6. Parser: record-destructure in arm-header arg position accepted.
7. Tests: round-trip each new form through compile + run.
8. Pre-push gate green.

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
