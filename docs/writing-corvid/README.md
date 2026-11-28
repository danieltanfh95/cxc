# Writing cxc

cxc is a small language. Atoms, phases, messages,
records, observations. Once the vocabulary lands, the whole thing fits
in your head. What takes longer is the taste of knowing which shape a
piece of behaviour wants, and which shapes to reach for last.

## Read in this order

1. [01-your-first-atom.md](01-your-first-atom.md): a counter atom, end to end.
2. [02-language-tour.md](02-language-tour.md): syntax quick-reference. Skim, don't memorize.
3. [03-design-patterns.md](03-design-patterns.md): architectural patterns worth reaching for.
4. [04-common-mistakes.md](04-common-mistakes.md): the shapes that fight the compiler and the substrate.
5. [05-worked-example.md](05-worked-example.md): a small program end to end, annotated.

## Companion docs

- [docs/spec/spec-cxc-v1.0.md](../../docs/spec/spec-cxc-v1.0.md): the normative language spec.
- [docs/PATTERNS.md](../../docs/PATTERNS.md): "coming from Swift/Rust/Python, how do I write X here?" A translation guide, complementary to this one.
- [compiler/examples/](../../compiler/examples/): every `.cxc` file there compiles and runs under the test suite. Working code cxc currently accepts.
- [docs/examples/](../../docs/examples/): aspirational programs that depend on unlanded shapes (plugins, L7 bundles). See each example's `README.md` for the blocking landing.

## In-flight direction (hickey-cycle-314)

Two retirements are in-plan but not yet fully landed. Code below still uses the current shapes — once parser blockers lift, the guide examples will migrate in one wave.

- **Field-default `field: T = value` retiring in favour of `-> init` phase staging.** Atoms are coalgebra of codata; construction is an explicit first unfolding step, not a static default. See [docs/decisions/hickey-cycle-314-no-equals-no-let-plan.md](../decisions/hickey-cycle-314-no-equals-no-let-plan.md).
- **Statement-position `let x: T = expr` retiring.** Atoms have no scratch space — values live in fields, observations, message args, or (for recovery) pattern destructures. The authoring skill at `.claude/skills/cxc/references/authoring.md` carries the migration recipes.

For new code outside this guide, prefer the new shapes where the compiler supports them (`def main:` bodies work today; parameterized atoms and collection-literal staging still need parser work).

## The one thing to internalise first

**Data before code.** cxc's grammar is small enough that a design
without a data shape has nowhere to hide. Before you write a
transition, name the record. Before you write a guard, name the
field. A wrong shape shows up as wrong-looking code every time, and
a right shape makes the code obvious.
