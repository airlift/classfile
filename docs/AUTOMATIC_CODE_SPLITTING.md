# Automatic Code Splitting

Automatic code splitting converts a logical `ClassModel` into a loadable
`CompiledUnit` whose methods and constant pools fit JVM limits. Authors write the
natural expression and statement structure. They do not choose chunk sizes, declare
split helpers, or name companion classes.

Splitting is part of `ClassCompiler.compileUnit(...)`:

```java
CompilationTarget target = CompilationTarget.forLookup(MethodHandles.lookup());
CompiledUnit unit = ClassCompiler.forTarget(target)
        .compileUnit(logicalClass);

DefinedUnit defined = HiddenClassDefiner.builder(MethodHandles.lookup())
        .build()
        .defineUnit(unit);
Class<?> generatedClass = defined.primaryClass();
```

The compiler may add private helper methods and synthetic companion classes. These
physical artifacts are implementation details. The logical model is not modified,
and the generated code preserves Java evaluation order, exceptions, side effects,
short-circuiting, and lexical variable values.

This document explains the physical planning performed by `compileUnit(...)`.
General class authoring and loading are covered by
[`USER_GUIDE.md`](USER_GUIDE.md).

## Why Splitting Is Automatic

Generated code often repeats a small operation hundreds or thousands of times. A
flat-hash strategy, for example, can read, write, compare, and hash every field in a
row. The natural logical method is easy to understand:

```java
Variable hash = method.body().declare("hash", constantLong(1));
for (int field = 0; field < fieldCount; field++) {
    method.body().append(hash.set(invokeStatic(
            TestAutomaticFlatHashSplitting.class,
            "combineHash",
            long.class,
            hash,
            values.getElement(field))));
}
method.body().ret(hash);
```

Without splitting, the generator author must discover JVM limits experimentally,
choose a fixed chunk size, write dispatch methods, carry local values between chunks,
and repeat the same design for every generated operation. A fixed chunk size is also
fragile: changing one field operation changes the emitted bytecode and can invalidate
the chosen boundary.

With automatic splitting, the compiler can turn the method into a physical shape
similar to:

```java
hash = hash$statements$1(values, hash);
hash = hash$statements$2(values, hash);
hash = hash$statements$3(values, hash);
return hash;
```

If generated helpers — or authored `private static` methods under constant-pool
pressure — put too much pressure on one class, movable methods are moved into
synthetic companion classes. Calls to those companions are linked with method handles
rather than symbolic generated-class references.

## Compilation Pipeline

`compileUnit(...)` performs four physical-planning steps in a fixed order:

1. Split large expressions into static helper methods.
2. Split eligible large `if/else` trees, key-range `switch` statements, and
   top-level statement sequences into helper methods (see
   [Statement Splitting](#statement-splitting) and
   [Large If/Else Trees](#large-ifelse-trees)).
3. Move eligible generated helpers — and, under constant-pool pressure, eligible
   authored `private static` methods — into companion classes when helper count or
   constant usage puts pressure on the primary class.
4. Emit every physical class, optionally re-emit a hidden-lambda owner to preserve a
   JIT boundary, and enforce the configured hard method limit.

The first two steps use conservative size estimates to choose candidates. The first
`CompiledUnit.report()` call parses any emitted classfile whose final measurement was
not already kept during compilation and records exact code, stack, local,
constant-pool, bootstrap, field, and classfile sizes.

Planning is deterministic for a logical model, compilation policy, target, and JVM
configuration. A change to any of those inputs may produce a different physical plan.

## Logical And Physical Models

The authoring API produces a logical model:

- `ClassModel` describes a class;
- `MethodDefinition.Model` describes a method;
- `CodeBlock` and structured statements describe control flow;
- `BytecodeExpression` describes values and side effects.

The compiler derives physical models containing generated helpers. It creates new
objects when rewriting a model and never writes planner state into the logical DOM.
This matters because blocks and expressions form a DAG rather than an ownership tree.
The same block can be placed multiple times, even in different methods. Each placement
is expanded and planned independently with the locals and target visibility available
at that location.

The physical result is a `CompiledUnit`. It contains:

- the logical primary type;
- one classfile artifact for each physical class;
- runtime data and generated-method links for each artifact;
- dependency-safe class definition order;
- exact measurements and warnings in a `CompilationReport`.

Use `compileUnit(...)` when automatic class sharding, physical-plan inspection, or
hidden-class definition is required. The narrower `compileClass(...)` and
`compileClassBundle(...)` entry points perform expression and statement planning but
do not produce a `CompiledUnit`, class sharding, or a compilation report.

## Compilation Policy

`CompilationPolicy` separates a JVM correctness limit from optimization targets:

```java
CompilationPolicy policy = CompilationPolicy.builder()
        .hardMethodCodeLimit(65_535)
        .targetMethodCodeLimit(7_200)
        .build();

CompiledUnit unit = ClassCompiler.forTarget(target)
        .policy(policy)
        .compileUnit(logicalClass);
```

The builder is primarily useful for tests and runtime-specific tuning. Each builder
setting can be supplied once.

### Hard Method Limit

`hardMethodCodeLimit` sets the maximum bytecode length (`code_length`) of each
emitted method. It defaults to the classfile limit of 65,535 bytes.

The JDK Class-File API enforces the 65,535-byte limit during emission. The compiler
checks a lower configured hard limit after emission. `compileClass(...)`,
`compileClassBundle(...)`, and `compileUnit(...)` each throw `CompilationLimitException`
(a subclass of `CompilationException`) if a method exceeds either limit.

At the default limit, `compileClass(...)`, `compileClassBundle(...)`, and
`compileUnit(...)` parse the emitted bytes during compilation only when hidden
lambda targets may need padding. `CompiledUnit.report()` computes and caches the
report lazily on first access, reusing any measurements already taken during
compilation.

JVM classfile-format limits detected directly or reported by the JDK Class-File API
during emission (including the 65,535-byte method code limit, constant-pool count,
UTF-8 constant length, local-variable slots, and checked counts for interfaces,
fields, methods, declared method exceptions, and authored exception handlers), as
well as compiler complexity limits such as continuation depth and structured nesting
depth, are also reported as `CompilationLimitException`.

Lower hard limits are useful in tests because they exercise splitting without
creating enormous fixtures.

### Target Method Limit

`targetMethodCodeLimit` is the desired upper bound used by the expression and
statement planners. Exceeding it is not a correctness failure.

The default policy reads HotSpot's `DontCompileHugeMethods` and `HugeMethodLimit`
options through the diagnostic MBean. When HotSpot declines to optimize huge methods,
the target is 90 percent of `HugeMethodLimit`, clamped into `[1, 65,535]`. If the option
cannot be read or parsed, the policy uses an 8,000-byte fallback and records that fact.
When huge-method compilation is enabled, the target is the JVM hard method limit.

A method that remains above the target but below the hard limit is emitted and
reported with a `HUGE_METHOD` warning. Runnable code is preferred over failing because
an optimization could not be applied safely.

### Inline Sizes

The policy also reads HotSpot's `MaxInlineSize` and `FreqInlineSize`, with defaults
of 35 and 325 bytes, clamping `FreqInlineSize` into `[1, 65,535]` and `MaxInlineSize`
into `[1, FreqInlineSize]` so valid JVM flags outside the policy's ordering or range do
not fail default policy initialization. These values are included in the effective policy
for inspection and experimentation. The statement planner uses `FreqInlineSize` as one
signal for invocation-dense scoped sequences that can exhaust HotSpot's graph and
inlining budget. It does not otherwise split methods merely to meet an inline limit;
doing so would generally increase call overhead without guaranteeing that HotSpot will
inline them.

### Hidden Lambda JIT Boundaries

Hidden-safe LambdaMetafactory linkage adds an inlineable adapter between the consumer
and a same-owner implementation method. Small implementation methods must remain
inlineable so captured lambda instances can be scalar-replaced, but allowing a larger
target to inline through the adapter can inflate the consumer's C2 graph.

The compiler therefore emits and parses the class once to measure exact implementation
method sizes. A non-constructor target in the upper half of the range between
`MaxInlineSize` and `FreqInlineSize` receives harmless load/pop padding that moves it
one or two bytes beyond `FreqInlineSize`, unless the padded method would exceed
`hardMethodCodeLimit`; the class is then emitted again, and measured when a lower hard
limit is configured or when `CompilationReport` is requested. Smaller targets and
targets already above `FreqInlineSize` are not re-emitted. This is a JIT-boundary
adjustment, not statement splitting, and the final emitted classfile is the one
recorded in `CompilationReport`.

The generated hidden type itself cannot be the functional interface returned by a
same-owner LambdaMetafactory site. Such a site is rejected during compilation; define
the functional interface nominally and use the hidden class only for its implementation.

## Expression Splitting

Expression planning considers every method body except class initializers. Each
`CoreExpression` records its estimated size and invocation count as it is built.
The planner can skip a subtree that fits the budget unless it contains a synthetic
expression to expand or a hidden-class call site to inspect. When a rewrite is
needed, the planner works from the children upward. It uses this expression budget.

```text
max(32, targetMethodCodeLimit / 2)
```

When an eligible non-void expression exceeds that estimate, the planner extracts it
to a private static synthetic method. Locals referenced by the expression become
helper parameters, in stable encounter order, and the original expression is replaced
with a helper invocation.

For this logical expression:

```java
method.body().ret(input.add(constantInt(1))
        .add(constantInt(2))
        .add(constantInt(3)));
```

an intentionally small test policy may produce a physical shape like:

```java
private static int evaluate$expression$1(int input) { ... }

return evaluate$expression$1(input) + 3;
```

The exact boundary is not a public contract.

### Eligible Expressions

The planner can extract value-producing forms including:

- arithmetic, comparison, and boolean operators;
- unary operations and casts;
- `instanceof`;
- inline conditionals;
- array length, reads, writes, and construction;
- field reads and writes;
- method, method-handle, dynamic, and linked-method invocations;
- object construction.

Constants, dynamic constants, bound constants, placeholder reads, assignments,
increments, return/throw adapters, and other void adapters are not extracted as roots.
The planner may extract eligible children of these expressions.

### Evaluation Order And Short-Circuiting

Extraction does not reassociate operators. The planner retains the original tree and
replaces one subtree with a call at the same position. Receiver and method arguments
therefore remain left-to-right.

The right side of `&&` and `||`, and the true and false values of an inline
conditional, remain inside their original conditional position. A helper invocation
for one of those children executes only when the original child would have executed.
This preserves short-circuit behavior, side effects, and exceptions.

### Constructors

Expressions in constructors can be split, including calculations performed before
the superclass constructor invocation. The generated helper is static, so it is legal
before `super(...)`.

Completed-model validation rejects expressions that capture the receiver before
`super(...)` or `this(...)`. Expressions after receiver initialization may pass `this`
to a static helper without moving the helper call across the constructor invocation.
Constructor statement sequences are not extracted by the statement planner.

### Synthetic Expressions

A `SyntheticExpression` is expanded while planning. The planner verifies that the
expanded value has the declared type and snapshots the planned expansion in the
physical model.

Synthetic expressions must be functional: repeated expansion with the same context
must describe the same setup and value. Validation, planning, diagnostics, and
emission may request an expansion more than once. Recursive synthetic expansion is
rejected.

A synthetic expression with setup statements remains constrained by those statements.
The compiler does not move non-empty setup into a value helper when doing so would
separate setup from the value it prepares.

### Expression Limits

An expression is left in place when:

- its captured locals consume more than 255 JVM parameter slots;
- it is not an eligible value-producing root;
- no child or enclosing expression provides a safe extraction boundary.

`long` and `double` captures consume two slots. The 255-slot check applies to the
physical helper descriptor and is independent of lexical local-slot reuse.

## Statement Splitting

Statement planning runs after expression splitting. It normally considers an ordinary
method when the estimated method body exceeds the statement-planning budget:

```text
max(64, targetMethodCodeLimit * 3)
```

The model estimate is intentionally conservative and normally larger than emitted
bytecode. The whole-method trigger uses three times the target; once splitting is
necessary, helper grouping uses the tighter two-times-target budget. The additional
trigger headroom avoids splitting an ordinary emitted method that is already below
the target, while the tighter grouping budget keeps generated helpers below it.
Constructors, class initializers, and generated expression helpers are skipped.

A secondary JIT-complexity trigger applies to long sequences of eligible scoped
blocks. It activates when the sequence estimate exceeds the smaller of
`targetMethodCodeLimit` and 7,200, the average block estimate exceeds
`frequentInlineSize`, and each block averages at least two method invocations. This
covers repeated field/operator regions that can exhaust C2's graph and inlining
budgets below the ordinary huge-method target without splitting similarly sized
call-free arithmetic. These regions use a tighter grouping budget:

```text
max(64, min(targetMethodCodeLimit, 7200) * 2 / 3)
```

Qualification and the tighter budget are local to the matching scoped sequence;
unrelated statements in the same method retain the ordinary planning behavior.
Zero-byte comments do not break a sequence. Compact and call-free sequences remain
unsplit, avoiding helper calls around methods C2 can already optimize as a unit. The
secondary trigger is disabled for intentionally tiny policies whose sequence budget
does not exceed twice `frequentInlineSize`. As with the other planner heuristics, the
exact physical boundary is not a public contract.

The planner scans the top-level statements in the method body, and also splits eligible
`if/else` trees inside loop bodies. At top level, it splits large
`switch` statements by key range (see
[Large Switches](#large-switches)), recognizes sequential
expression regions, ordered early-boolean-return regions, and eligible nested
`CodeBlock` regions, cuts remaining oversized top-level bodies with general
continuations, and splits eligible large `if/else` trees (see
[Large If/Else Trees](#large-ifelse-trees)). Other structured statements remain
in place, although their nested expressions may already have been split by the
expression pass.

### Sequential Expression Regions

A candidate region contains at least two consecutive expression statements. Return,
throw, declarations, labels, jumps, and structured control-flow statements terminate
the region.

All locals referenced by the region become helper parameters. A region is extracted
when it writes:

- no local variable; or
- one local variable whose final value can be returned to the caller.

For a single written local, the helper initializes a local copy from the incoming
parameter, executes the sequence, returns the final value, and the caller assigns the
result back to the original local:

```java
result = evaluate$statements$1(input, result);
```

When the region assigns the local before any other statement mentions it, the helper
declares the local itself and it is not passed in.

Heap writes and calls do not need an explicit output because their effects are already
visible to the caller.

A candidate is not extracted when its captured locals exceed 255 parameter slots. A
sequence that writes more than one distinct local is divided at the first safe
boundary when possible. A remaining non-trailing multi-output region stays in the
original method unless general continuations can move it as a segment or a tail.

The planner groups estimated regions up to:

```text
max(64, targetMethodCodeLimit * 2)
```

Expression splitting has already reduced large value trees before this grouping pass.
The estimate-to-code ratio leaves headroom for structured control flow and bound
runtime data, whose emitted instruction sequences can be larger than the logical
model suggests. The final emitted size, rather than the estimate, determines whether
the hard limit is satisfied.

### Scoped Block Regions

Consecutive top-level `CodeBlock` values may be extracted together when every block
completes normally. An eligible block may contain expressions, declarations,
comments, nested blocks, and `if/else` statements composed from the same forms.

When a method exceeds the statement-planning budget and has no method-level
labels, the planner looks for runs of at least two declaration and use pairs.
Each pair consists of an initialized local declaration followed by an expression
or `if` that consumes the local for the last time. Giving each pair its own
scope lets the emitter reuse local slots and lets the planner extract helpers
even when the generator declares all its temporaries in the method body.
A later read or write, including one in a nested block, keeps the local in its
original scope. The planner reserves one nesting level for the inferred scope
and another in case a tail or segment helper wraps the pair in a block.

Locals declared by the moved blocks remain ordinary scoped locals in the helper.
References to parameters and outer locals become helper parameters. A region may
assign several initialized outer locals when at most one incoming value is read after
the region before being overwritten. The helper returns that one live result to the
caller. Other written locals become helper-local scratch values because the caller
overwrites them before any read. Conditional writes and control transfers are treated
conservatively; a value is dead only when every path overwrites it before a read.
An outer local declared without an initializer is helper-local scratch when every block
of the region writes it before reading it and later code does not read it before writing it,
so a shared temporary such as a per-field hash value does not block extraction. A jump
out of a later loop, `switch`, or `try` counts as a read. Regions that assign any other
local declared without an initializer, or produce more than one live local,
remain in place for this pass, although a general
continuation may still move them. Mutations visible through a captured reference, such as filling an
array or invoking a mutating method, do not need a returned value and remain eligible.

This form supports generators that construct one independently scoped block per
field. Authors can retain field-local declarations and conditional setup without
manually grouping fields into helper methods. Loops, exception regions, switches,
explicit jumps, and non-local exits terminate eligibility for this pass. General
continuations can move such statements whole.

### Trailing Multi-Output Continuations

A trailing sequence of eligible scoped blocks may modify several initialized outer
locals when the sequence ends in the method's value return. The planner divides the
sequence into bounded helpers. Each helper receives the live values, updates local
copies, and returns the result of invoking the next helper. The final helper evaluates
the original return expression:

```text
method -> continuation3(hash, offset)
              -> continuation2(hash, offset)
                    -> continuation1(hash, offset)
                          -> final result
```

This carries multiple values without a tuple, array, record, or other allocation.
It preserves statement order and applies only to normally completing blocks directly
before a value return. An uninitialized outer local that every block writes before reading,
and that the return value does not read, is scratch inside each helper. A non-trailing
region, a void method, an uninitialized output that is read later,
unsupported control flow, an owner-typed hidden-class local, or a descriptor above
255 slots remains in the logical method for this pass. The general tail continuations
described below may still move such code.

The compiler limits the continuation chain to 256 helpers. If an unusually small
target would create a deeper chain, the planner combines adjacent regions while
keeping their estimated sizes below the hard method limit. If no grouping fits,
the outcome depends on the blocks in the chain. A chain containing any inferred
scope falls back to general tail planning. A chain made entirely of authored
blocks fails with `CompilationLimitException`. The bound limits compiler-added frames
but cannot guarantee safety for every caller depth or Java stack size.

### General Tail Continuations

When the other statement passes leave a method above the budget, the planner cuts
its top-level body between statements. No structured statement spans a cut. The
method keeps the first chunk and moves each later chunk into a helper in one of two
forms.

A **segment** is a plain call. A chunk qualifies when it is not the last chunk,
contains no `return`, and leaves at most one value that later statements read. The
caller assigns that value, and declares it first if the chunk declared it:

```text
evaluate: ...; total = evaluate$segment$1(values, total); total =
evaluate$segment$2(values, total); ...
```

A **tail** helper runs its chunk and then everything after it, and returns what the
rest of the method would have returned. The caller ends with `return
evaluate$tail$1(...)`,
or the call followed by `return;` for a `void` method. Tail helpers can hold early
returns and writes to any number of locals. A chunk becomes a tail helper when it
contains a `return` or leaves several values for later code. It also becomes one when
the caller has no budget left for another segment call. In that case the new helper
starts with only calls, so each nesting level holds a full budget of segment calls.
Segments and tails may both contain loops, `switch`,
`try`/`catch`/`finally`, and `throw`. A chunk that fits neither form stays inline.

A helper receives the parameters, the receiver, and the variables declared before its
chunk that it reads before writing them. A variable that the chunk writes before
reading is declared again inside the helper instead of passed. A cut is rejected when
such a read-first variable may be unassigned. The planner treats a variable as
assigned when a top-level initializer, top-level assignment, or compound statement
assigning it on every continuing path comes earlier in
the code the caller actually keeps, including the assignments from segment calls.
Cuts are also rejected when the method contains explicit labels or jumps, when a
hidden class would need an owner-typed local or return type in a helper descriptor,
or when the carried values exceed 255 slots.

This is the structured form of the "direct" split used by the
[Endive](https://github.com/bytecodealliance/endive) WebAssembly compiler (Endive is
the continuation of Chicory), extended with sequential calls to limit nesting. A
method whose chunks cannot return early usually needs at most one tail helper, the
chunk holding the final `return`, because the caller has room for the segment calls
in between. Only nested statement-planner helpers count against the shared 256-frame
generated call-depth bound per logical method (covering `$branches$`, chained branch
spines, `$tail$`, `$continuation$`, `$segment$`, `$statements$`, `$blocks$`,
`$conditions$`, and `$switch$` helpers; pre-extracted expression helpers are excluded
from this bound and can add frames beneath statement helpers). The planner first makes
the same decisions without defining helpers.
If more than 256 frames would be needed, it leaves the method as it is, subject to the
usual hard-limit check. Any number of non-nested segments may be called in sequence.
Chunks are not cut after a `return` or `throw`, and a last chunk too small to be worth
a call stays with the previous chunk.

### Repeated Early Boolean Returns

Generated equality and filter methods commonly contain a sequence such as:

```java
if (firstMismatch) {
    return false;
}
if (secondMismatch) {
    return false;
}
if (thirdMismatch) {
    return false;
}
return true;
```

Two or more consecutive top-level statements with exactly this shape can be moved to
a boolean continuation helper. The same extraction applies to the symmetric
`if (condition) return true` form, and when each top-level statement is a scoped
`CodeBlock` containing local declarations and one or more early returns of the same
boolean value. This lets a generator retain single-evaluation locals around each
comparison without authoring physical helper boundaries.

Block-local declarations remain local to the helper. Parameters and read-only outer
locals become helper parameters. A scoped early-return region is not extracted when it
writes an outer local, mixes `true` and `false` returns, contains another return value,
or contains unsupported control flow. The helper evaluates complete blocks in order,
returns the authored boolean value on the first early return, and returns the opposite
value when all checks pass. The caller retains one matching early-return test:

```java
if (!identical$conditions$1(arguments)) {
    return false;
}
```

The transformation preserves declaration scope, evaluation and exception order, and
early return behavior.

### Large Switches

A top-level `switch` over an `int` selector that is too large for one region is split
by key range. When the selector is a parameter or a local assigned by a top-level
statement before the switch, it is reused directly; otherwise it is evaluated once into
a local. The cases, which are already sorted by key, are grouped into contiguous
ranges, and each range becomes a helper holding a `switch` over only those cases. The
caller compares the key against range bounds and calls one helper:

```java
int switchKey1 = row.hash();
if (switchKey1 <= 699) {
    return evaluate$switch$1(switchKey1, arguments);
}
return evaluate$switch$2(switchKey1, arguments);
```

Ranges are sized by the estimated size of their cases, including the jump-table entry
that each case adds. When there are more ranges than fit in one region, dispatcher
helpers hold the comparisons for groups of ranges (at most 16, fewer when the calls
carry many locals). The calls nest, but only one level per group, so the depth is
logarithmic in the number of ranges and the 256-helper bound is never close.

Every range helper repeats the default block, so keys between cases behave as before.
A switch is therefore split only when its default declares no locals and its estimate
is at most a quarter of the region budget. It must also fit one of two shapes:

- every case and the default return or throw on every path, which includes a `try`,
  nested `switch`, or `if` whose arms all do;
- no case or default returns, and none writes a local declared before the switch.
  Control then continues after the switch. Locals declared inside a case are fine.

A switch is left unsplit when it has another selector type, when the method body has
a label or jump anywhere, when it mixes returning and completing cases, or when the
helpers cannot be called safely: a carried local may be unassigned, a hidden class
would need an owner-typed local or return type in a descriptor, or the carried values
exceed 255 slots. Only top-level statements of a method body are considered. Nested
switches, such as an outer switch over inner switches, are the likely next step;
today only the outer switch is split.

### Large If/Else Trees

A large `if/else` tree or flat `else-if` chain — both at top level (including through
straight-line nested `CodeBlock`s) and inside `for`, `while`, and `do`/`while` loops —
is split when the enclosing method exceeds the trigger budget and the tree exceeds the
region budget. The planner flattens
each `else-if` chain, extracts individually oversized branches first while leaving small
leaf branches inline, and then partitions any remaining oversized chain into
region-sized `$branches$` helpers chained through the trailing `else` (coarsening chunk
sizes up to the hard estimate budget when needed, within the shared 256-frame generated
statement-helper call-depth limit). When a chunk contains an unextractable arm (such as
a `try` or loop), the planner isolates any clean trailing slice after the blocker, keeps
the blocker arm inline, and continues extracting earlier chunks as prefix helpers
(boolean-guarded when any moved arm can complete normally, or `void` and run
unconditionally before the remainder when every moved arm returns or throws) or
shrinking eligible individual arms around the blocker. When the enclosing
method contains explicit labels or raw jumps, branch extraction falls back to read-only
(zero-write) extraction of eligible arms and chunks.

Each extracted branch helper handles one of three shapes:

- every path in the branch returns or throws; the call site returns the helper's result;
- the branch completes normally and modifies at most one local variable read after the
  branch; the call site assigns the helper's return value (or calls a `void` helper when
  no modified local is live afterward). Locals written before they are read inside the
  branch are redeclared inside the helper rather than passed in;
- the branch modifies multiple live locals (such as SQL `(result, wasNull)` outputs), or
  at top level mixes early returns with normal completion:
  - at top level (including through straight-line nested `CodeBlock`s), the planner
    appends the trailing suffix as an abrupt tail continuation (inlining tiny suffixes
    and direct tail calls, or sharing a single `$tail$` helper within the shared
    256-frame generated call-depth limit), carrying all outputs with zero allocations;
  - inside `for`, `while`, and `do`/`while` loops when the method has no raw jumps (so
    allocations can be hoisted outside the loop — one allocation per carrier per call),
    the planner keeps one primary live modified local as the direct return value and
    demotes additional live modified locals into typed 1-element out-array carriers
    (`boolean[1]`, `long[1]`, ..., `Object[1]` for references). Mixed early returns are
    only split via top-level tail continuations, not carriers.

Branch extraction leaves a tree or branch whole when the method reassigns `this`, when
the branch contains a loop, `switch`, `try`, explicit label, raw jump, or constructor
invocation, when a required local cannot be proven initialized before the branch, when
captured locals exceed 255 parameter slots, or when a hidden-class helper would need to
mention the hidden owner type in a descriptor.

### Structured Control Flow

The statement planner does not extract an arbitrary loop, `switch`, `try`,
catch, or `finally` region from the middle of a method, except that an eligible
top-level `switch` is split by key range and eligible `if/else` trees are split into
branch helpers as described above. An `if` may also move as part of an
eligible normally completing scoped block or an ordered scoped early-boolean-return
region. Any top-level structure may move whole into a general continuation, either
as a segment called in sequence or as a tail helper together with everything after it.
Explicit labels and jumps prevent general continuations. Expression planning can still
reduce large conditions, selectors, updates, and values nested inside any structure.

This conservative boundary avoids inventing a protocol for non-local exits or moving
code across exception handlers. A single top-level loop or `try` is never divided,
so a method dominated by one may remain above the target and produce a warning, or may
fail if it exceeds the hard limit.

## Companion Classes

Generated helpers normally remain in the primary physical class. `ClassSharder` moves
eligible methods into synthetic companion classes when either of these planning
thresholds is exceeded:

- more than 96 generated helpers in one class (moves movable generated helpers);
- more than 32,000 estimated constant-pool slots across the class, counting class-level
  field declarations alongside per-method declaration slots, per-method distinct loadable
  constants summed across methods (two slots for `long` and `double`, with `NaN` charged
  per occurrence because the JDK pool does not deduplicate it; two entries for `String`,
  `ClassDesc`, and `instanceof`/cast/reference-array/catch type operands; one for
  non-inlined `int` and `float`; and zero for inlined small constants), per-method
  distinct member references, and dynamic/bound runtime sites (moves movable generated
  helpers and eligible authored `private static` methods when sharding reduces primary
  constant-pool pressure; annotation strings and stack-map frame reference types are
  outside this estimate).

Authored `private static` methods are not counted toward the 96-helper limit and become
sharding candidates only when estimated constant-pool slots exceed the 32,000-slot
threshold, so classes without constant-pool pressure are not split because of authored
methods. When an eligible authored `private static` method moves into a companion, it is
no longer present on the primary class and cannot be looked up by name on that class (for
example, via reflection or a `MethodHandles.Lookup`).

Movable candidates are ordered topologically (callees before callers) and grouped into
companions containing at most 96 methods and at most 32,000 estimated constant-pool
slots, except a single larger method. Companion types use a readable source-derived name
such as `GeneratedStrategy$Generated1` (skipping `$Generated` names referenced by any
model in the unit, including generic signatures and `asType` handles, or occupied by
other classes in the unit), and moved methods become `public static` synthetic methods on
their companion. Preloaded classes already defined in the target loader that are not
referenced by any model in the unit are not probed during companion naming.

These thresholds are conservative planning values, not JVM limits and not public
binary compatibility promises.

### Movability

A method can move only when it is independent of caller identity and of state owned by
the logical class. The sharder pins a candidate method that:

- takes more than 254 parameter slots (calling through a linked `MethodHandle` uses one
  of the JVM's 255 argument slots);
- accesses a field owned by the logical class;
- constructs the logical class;
- uses a raw `invokeDynamic` call site or dynamic constant;
- invokes a non-candidate method owned by the logical class;
- uses `invokespecial` or a constructor invocation;
- uses a member that a companion cannot access, such as a cross-package `protected`
  member or a private member outside a `NESTMATE` nest (same-package non-private
  members, `NESTMATE` private members, and array `clone()` remain movable);
- calls a caller-sensitive operation: `StackWalker`, `MethodHandles.lookup`, or a
  `@CallerSensitive` boot/platform method.

Method-local control flow — including `try`/`catch`, labels, jumps, `break`, and
`continue` — does not pin a method. Movability is checked recursively through nested
statements and synthetic-expression expansions.

Authored `private static` candidates have three additional restrictions:

- `synchronized` methods stay on the primary class, because moving them would change
  the monitor from the primary class to the companion;
- a method targeted by a lambda or other direct method handle anywhere in the class
  stays on the primary class;
- any caller-sensitive call (`StackWalker`, `MethodHandles.lookup`, or a
  `@CallerSensitive` boot/platform method) anywhere in the class keeps all authored
  methods on the primary class.

For hidden-class compilation, a candidate is also pinned when its descriptor, local
types, expression metadata, or constant descriptors refer symbolically to the logical
hidden class. Hidden classes cannot be resolved by their authored binary name from a
separately defined companion. Methods with authored generic signatures or annotations
are conservatively pinned because those metadata structures can carry the same kind of
symbolic reference.

A method using a raw `invokeDynamic` or dynamic constant always stays on the primary
class because the JVM supplies the physical instruction owner as the bootstrap `Lookup`.
Compiler-managed `boundConstant(...)`, bound method handles, placeholders, and
generated linked-method calls do not pin their containing method: their runtime data is
attached to whichever physical class receives them. Code that wants large classes to
split should therefore prefer `boundConstant(...)`, bound method handles, and
placeholders over raw `invokeDynamic` or dynamic constants. `classData()` is currently
represented as a dynamic constant and is therefore conservatively pinned as well.

Class sharding supports partial sharding. Movable candidates are sorted callees before
callers so forward dependencies shard cleanly; self-recursive candidates remain movable
within their companion. Pinned methods, mutual-recursion cycles, and any candidates that
depend on them stay on the primary class while the remaining acyclic subset moves into
companions whenever moving relieves the exceeded threshold.

### Name-Free Linkage

A call between generated physical classes is not emitted as a symbolic classfile
reference. Instead, the caller contains a runtime binding slot for a typed
`MethodHandle`.

`CompiledUnit` records each `LinkedMethod` dependency and computes a definition order
in which dependencies precede callers. A definer then:

1. defines a dependency;
2. resolves its generated method handles;
3. places those handles in the caller's runtime data;
4. defines the caller;
5. exposes the logical primary class through `DefinedUnit`.

This works for both nominal and hidden classes. Hidden companions do not need stable,
name-resolvable identities. The same physical linkage model is used by
`StandardClassDefiner` and `HiddenClassDefiner`.

A generated linkage cycle is rejected while constructing the `CompiledUnit`.

## Helper Names And Stack Traces

Generated method names are derived from the logical method:

- `evaluate$expression$1` for an expression helper;
- `evaluate$statements$1` for a sequential statement helper;
- `identical$conditions$1` for an early-boolean-return continuation helper;
- `evaluate$continuation$1` for a trailing multi-output continuation helper;
- `evaluate$segment$1` for a general continuation segment called in sequence;
- `evaluate$tail$1` for a general or `if`-branch tail continuation helper;
- `evaluate$blocks$1` for a scoped-block helper;
- `evaluate$branches$1` for an extracted `if` branch;
- `evaluate$switch$1` for a key-range switch helper or dispatcher.

Characters that are not Java identifier parts are replaced with underscores, so a
constructor helper begins with `_init_$expression$`.

Names are deterministic and intentionally readable because generated helpers appear
in stack traces and profiles. They identify the logical source method and kind of
split. Their numeric suffixes, class placement, and exact spelling remain physical
implementation details and can change when the model, policy, runtime, or compiler
changes.

Descriptions attached to logical blocks remain useful in logical dumps. They do not
currently participate in helper naming.

## Reports And Warnings

Every `CompiledUnit` has a `CompilationReport`, computed lazily and cached on first
access (and shared with units returned by `CompiledUnit.bind(...)`):

```java
CompilationReport report = unit.report();

for (CompilationReport.ClassInfo classInfo : report.classes()) {
    System.out.printf("%s: %,d bytes, %,d constants%n",
            classInfo.type().displayName(),
            classInfo.classfileBytes(),
            classInfo.constantPoolCount());

    for (CompilationReport.MethodInfo method : classInfo.methods()) {
        System.out.printf("  %s%s: %,d code bytes%n",
                method.name(), method.type().descriptorString(), method.codeBytes());
    }
}
```

Class measurements include:

- total classfile bytes;
- constant-pool count;
- bootstrap-method count;
- field count;
- all emitted methods.

For each method, the report records the name and descriptor, exact bytecode
length (`code_length`), maximum operand-stack depth, and maximum local slots.

The compiler currently emits two warning categories:

- `JIT_THRESHOLD_FALLBACK` when HotSpot's huge-method limit is unavailable and the
  default policy uses the fallback;
- `HUGE_METHOD` when an emitted method exceeds `targetMethodCodeLimit` but remains
  within `hardMethodCodeLimit`.

Warnings do not prevent definition. Applications that require a stricter performance
policy can reject selected warnings before loading:

```java
unit.report().warnings().stream()
        .filter(warning -> warning.category() == CompilationWarning.Category.HUGE_METHOD)
        .findFirst()
        .ifPresent(warning -> {
            throw new IllegalStateException(
                    warning.location() + ": " + warning.message());
        });
```

## Failure Boundaries

Automatic splitting handles large generated Java-shaped code, but it does not make
all possible logical programs representable.

### Method Descriptor Limits

The compiler does not pack a method's declared parameters. A logical method whose
descriptor exceeds the JVM's 255-slot limit is invalid. Helper extraction is also
skipped when captured locals would create a helper descriptor above that limit.

### Non-Trailing Multiple Live Outputs

A sequential statement or non-trailing scoped-block helper carries at most one
modified local value back to its caller. A region followed by more code that reads
several of its modified locals is not moved by itself. A general tail continuation
can still move it together with everything after it, because nothing needs to come
back to the caller except the method's result. Oversized `if/else` trees with multiple
live modified locals are handled directly via tail continuations at top level or
loop-hoisted 1-element out-array carriers inside hoistable loops (see Large If/Else
Trees).

### Indivisible Control Flow

Whole loops, exception regions, and switches are extracted only into general tail
continuations, and only when they are top-level statements of the method body. Methods
with explicit labels or jumps are not cut. A single loop or exception region is never
divided, whereas an eligible top-level `switch` is split by key range (see Large
Switches) and an eligible `if/else` tree — at top level or inside loops — is split into
branch helpers (see Large If/Else Trees). Large expressions inside any structure can
still split.

### Class Sharding Constraints

A pinned candidate, a mutual-recursion cycle between candidates, and any candidate that
calls them remain on the primary class so cross-class companion links stay strictly
acyclic. All other movable candidates — including forward dependencies and
self-recursive methods — can shard into companions. If the remaining primary class still
exceeds a classfile structural limit, classfile emission fails rather than changing
visibility or inventing cyclic runtime linkage. Rewriting a direct call to a linked
companion call replaces `invokestatic` with `ldc` or `ldc_w` of the bound
`MethodHandle` plus `invokevirtual MethodHandle.invokeExact`, growing each call site by
2 or 3 bytes, and does not trigger re-planning of the caller.

### Exact Size Is Known After Emission

Candidate selection uses estimates. Exact bytecode size depends on constant-pool
layout, local indexes, branch widths, and instruction forms selected during emission.
The compiler normally plans once before measuring emitted bytecode, with one narrow
exception for hard method-code-size limits: if a method (or one of its generated
helpers) exceeds 65,535 bytes or a lower configured `hardMethodCodeLimit` and that
logical method used loop out-array carriers or leading-oversized inlining, the compiler
re-plans only that logical method with those heuristics disabled (keeping all other
methods and classes unchanged) and re-emits. Non-method-code-size limits such as
constant-pool overflow fail immediately without retrying. When a method that used those
heuristics still exceeds the limit after retrying, compilation pays up to the extra
statement-planning and emission passes for that method before reporting the initial
failure.

If a method exceeds 65,535 bytes, the JDK builder rejects it during emission.
The resulting `CompilationLimitException` carries the JDK's code-length error as its
cause. If the method fits in 65,535 bytes but exceeds a lower configured hard
limit, the compiler reports the physical class, method name, descriptor, actual
bytecode length, and configured limit.

When the JVM rejects a class during definition, the definer runs the JDK
verifier. If the verifier finds a defect in that class or a class defined with
it, the verification error includes a JDK classfile disassembly of the defective
class. Otherwise the definer propagates the JVM's error.

## Inspection And Tests

Start with the logical rendering when authoring code:

```java
System.out.println(logicalClass);
System.out.println(method.body());
System.out.println(expression);
```

Use `CompiledUnit.report()` to inspect the physical topology and exact sizes. Use
`ClassFileDiagnostics` when raw classfile verification or disassembly is needed.

The main executable splitting examples are:

- `TestCompiledUnit.testLargeExpressionIsDecomposedWithoutChangingTheLogicalModel`;
- `TestCompiledUnit.testSequentialStatementsCarryOneLiveOutput`;
- `TestCompiledUnit.testLargeBooleanExpressionPreservesShortCircuiting`;
- `TestCompiledUnit.testConstructorPreSuperCalculationUsesStaticExpressionHelpers`;
- `TestCompiledUnit.testOptimizationWarningDoesNotPreventDefinition`;
- `TestCompiledUnit.testConstantPoolPressureCreatesCompanionClasses`;
- `TestAutomaticFlatHashSplitting.testTwoThousandFieldsThroughNominalAndHiddenClasses`;
- `TestAutomaticFlatHashSplitting.testTenThousandFieldHashStress`;
- `TestAutomaticRowConstructorSplitting.testBulkyFieldsAreSplitWithoutManualHelpers`;
- `TestScopedBlockOutputSplitting.testScopedBlocksWithOneOutputSplit`;
- `TestScopedBlockOutputSplitting.testTrailingScopedBlocksWithMultipleOutputsSplit`;
- `TestScopedBlockOutputSplitting.testMultiOutputContinuationHelpersCanBeSharded`;
- `TestTailContinuationSplitting.testLoopsAndEarlyReturnsMoveIntoContinuations`;
- `TestTailContinuationSplitting.testVoidInstanceMethodWithTryCatchMovesIntoContinuations`;
- `TestSwitchRangeSplitting.testSwitchWhoseCasesReturnSplitsIntoRanges`;
- `TestNestedBranchSplitting.testLargerSearchedCaseTreeWritingLocalSplitsAndShards`;
- `TestNestedBranchSplitting.testSearchedCaseTreeWithEarlyReturnsSplits`;
- `TestNestedBranchSplitting.testFlatSearchedCaseChainsSplit`;
- `TestNestedBranchSplitting.testMultiOutputSearchedCaseTreeInlinesSmallTail`;
- `TestNestedBranchSplitting.testMultiOutputSearchedCaseInsideForLoopSplitsAndHoistsCarrier`;
- `TestScopedConditionSplitting.testScopedEarlyReturnConditionsSplit`;
- `TestHiddenClassReceiverSplitting.testScopedConditionHelperUsesHiddenReceiver`.

The FlatHash fixture builds the logical operations without manual chunks. It executes
a 2,001-field strategy through both nominal and hidden definers, stress-tests a
10,000-field hash method, and checks the physical classfiles against JVM hard limits.
A separate 25,000-distinct-string fixture exercises constant-pool-driven companion
creation.

The row-constructor fixture models independently scoped, conditionally initialized
fields without authored chunks. It verifies extraction of block-owned locals and
`if/else` code while retaining captured-reference mutations, and separately verifies
that one initialized captured outer local is returned to the caller.

## Future Considerations

The following extensions are possible if real workloads require them. They are not
part of the current splitting behavior.

### General Multiple-Output State Carriers

Multi-output `if/else` trees inside hoistable loops use 1-element typed out-array
carriers hoisted outside the enclosing loop (one allocation per carrier). For general
non-trailing statement regions outside loops, the compiler still does not synthesize
records or other state carriers because doing so could add per-call allocation, field
traffic, or scalar-replacement dependence; extending carriers beyond hoistable loops
should wait for workload evidence and explicit performance testing.

### General Control-Flow Results

General continuations already move loops, switches, exception regions, and early
returns, as segments that need no result or as tails that carry the rest of the
method. For code in the middle of
a method, a helper could return a structured result describing normal completion,
return,
break, or continue. That would permit extraction across more control-flow boundaries,
but it would make generated Java semantics and stack traces harder to understand.

### Cyclic Class Sharding

The sharder moves the acyclic movable subset of candidates in topological order, leaving
mutual-recursion cycles and their callers on the primary class. More aggressive designs
could group strongly connected components into one companion or use mutable call sites
or staged linkage for cycles. The current acyclic rule deliberately avoids that runtime
complexity.

### Iterative Exact-Size Replanning

The compiler could use an emitted classfile as feedback, adjust split boundaries, and
emit again. This would reduce estimation error and support richer replanning
diagnostics at the cost of compilation time and planner complexity.

### Inline-Oriented Planning

A broader optimization pass could use `MaxInlineSize`, call frequency, caller size,
and runtime profile feedback to preserve selected inline opportunities. The current
planner uses only a conservative `FreqInlineSize`-based signal for invocation-dense
scoped sequences because method size alone is not enough to make this reliable.

### Richer Source-Level Diagnostics

Warnings and failures could identify the precise logical placement and source-like
region that prevented a split. The current report gives exact physical sizes and
readable helper names, while hard-limit failures identify the final physical method.

### Constant And Parameter Packing

Generated holder classes could pack large internal parameter sets or move difficult
constants out of a pressured class. These are recovery techniques for pathological
shapes. They do not solve an invalid public method descriptor and are intentionally
not automatic today.
