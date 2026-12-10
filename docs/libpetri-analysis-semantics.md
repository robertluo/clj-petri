# libpetri analysis and verification semantics: a reference for differential testing

This file describes what libpetri's analysis and verification code computes, so that an
independent implementation can produce the same answers. It covers the state class graph, the
liveness analyzer and the SMT property predicates. It is not a design for clj-petri.

Sources:
- `spec/07-verification.md`: VER-001 to VER-025, read on 2026-12-10.
- `spec/03-timing.md`: TIME-001.
- `spec/glossary.md`.
- The Java implementation in `java/src/main/java/org/libpetri/{analysis,smt,core}`.

`spec/06-environment-places.md` has nothing on `EnvironmentAnalysisMode`. Everything about the
analysis modes is in VER-006 and VER-010 AC4.

Markers:
- **[spec]**: a quote from, or a direct paraphrase of, the requirement named.
- **[code]**: read from the Java code and not stated in the spec. Treat these as the reference
  behaviour, but they are not normative.
- **[inferred]**: my own deduction from the code. I could not run it, because the classes in
  `target/` are Java 25 bytecode and only JDK 23 is installed here.

The liveness analyzer (`TimePetriNetAnalyzer`: goal-live and L4) has **no requirement ID**.
Nothing in `spec/` mentions goal liveness or L4, so section 4 rests entirely on the code.

---

## 0. Pipeline position: rewrites applied before any analysis

| Rewrite | `TimePetriNetAnalyzer` | `StateClassGraph.build` called directly | `SmtVerifier` |
|---|---|---|---|
| Inert undeclared places (VER-001) | not needed: `MarkingState` simply carries them [code] | same | yes |
| `Arrivals` closure (VER-006) | no: it is refused if environment places are given (§2) | refused | yes, before every route |
| In-flight split (VER-004) | **yes**: `InFlight.split(net, {}, {})` [code] | **no**: the caller must call it (VER-010 AC5) | yes, unless `assumeAtomicFiring` |
| Terminal rewrite (EXEC-042) | **yes**: `TerminalEncoding.inhibited` [code] | no | yes |

**In-flight split (VER-004).** Let `t` be a transition that has an output place, in any branch
including the `Timeout` branch, which is "tested non-monotonically". A place is tested
non-monotonically when it is a terminal place, or when some transition has an inhibitor arc, a
reset arc, or an `all` or `atLeast` input on it. Such a `t` becomes two transitions:
- `t`, with all of its input, read, inhibitor and reset arcs and its timing, whose only output is
  the new place `inflight:<t>`;
- `complete:<t>`, which is `immediate()`, has the single input `one(inflight:<t>)`, and has `t`'s
  output spec with each `forwardInput(from,to)` replaced by the place `to`.

[spec VER-004]: *"The verifier shall replace each split transition `t`, at its position in the
transition order, by `t` … whose only output is the place `inflight:<t>`, directly followed by
`complete:<t>`, `immediate()` …"*

If you do not implement the split, restrict differential tests to nets where it is a no-op: no
inhibitor, reset, `all` or `atLeast` arc on any place that some transition outputs to, and no
terminal places.

**Terminal rewrite (EXEC-042, VER-014).** Each terminal place `P` becomes an inhibitor arc on
every transition. For the SMT properties, `P` is also added to the sinks, and
`sinkPlacesWhen(P, all places)` is added. [spec VER-014]: *"Every route verifies the net with `P`
inhibiting each transition, `P` added to the sinks, and `sinkPlacesWhen(P, all places)` added to
the conditional declarations."*

The analyzer applies only the inhibitor half of this rewrite. Goal places are not changed [code].

---

## 1. The marking abstraction (counts only)

A marking is a map from place to a natural number. `MarkingState` stores only the places with a
count above zero, so two markings are equal exactly when their non-zero counts are equal [code].

Places are identified by name. [spec VER-001]: *"Verification identifies a place by its name, in
every implementation."* Java's `Place.equals` also compares the token type.

### 1.1 Enablement (the same on every route; env relaxations are in §2)

| Arc | Enabled iff | Source |
|---|---|---|
| `one(p)` | `M(p) ≥ 1` | [code] `StateClassGraph.isEnabled`; [code] `SmtEncoder.firingConditions` |
| `exactly(n,p)` | `M(p) ≥ n` | same |
| `atLeast(n,p)` | `M(p) ≥ n` | same |
| `all(p)` | `M(p) ≥ 1` | same; the comment reads "Need at least 1 token" |
| `read(p)` | `M(p) ≥ 1`, checked separately from any input arc on the same place | same |
| `inhibitor(p)` | `M(p) = 0` | same |
| `reset(p)` | places no condition on enablement | same |

A transition with no input or read arc is always enabled.

The SCG does no ν-name test. The match test belongs to Route B (VER-012) and is out of scope
here.

### 1.2 Firing: consume, then reset, then produce

[spec VER-010]: *"…each input place less the `consumptionCount(available)` of [IO-007], so an
`All` or `AtLeast` input empties its place, each reset place emptied, and the outcome's tokens
added."*

| Arc | Tokens removed |
|---|---|
| `one` | 1 |
| `exactly(n)` | n |
| `atLeast(n)` | **all of them** (`available`) |
| `all` | **all of them** |
| `read` | 0 |
| `inhibitor` | 0 |
| `reset(p)` | after the inputs are consumed, `p` is set to 0 [code] |

The order is: consume the inputs, then zero the reset places (giving the *intermediate marking*),
then add the outputs. A place that is both reset and an output ends with exactly the output
count. The flat SMT encoding agrees: for a reset or consume-all place it emits `m'_p = post[p]`,
otherwise `m'_p = m_p − pre[p] + post[p]` [code].

### 1.3 Outputs become outcomes (virtual transitions)

`BranchOutcomes.outcomes(t)` and `Arc.Out.enumerateBranches()` [code; spec VER-001]:

1. **Branches.** `enumerateBranches()` computes the branch list recursively:
   - `Place p` gives `[{p}]`.
   - `ForwardInput(from,to)` gives `[{to}]`, **one token**, when it appears in a normal branch.
   - `And(c1..cn)` gives the cross product of the children's branch lists, each branch being the
     union of one branch from each child, in declaration order.
   - `Xor(c1..cn)` gives the concatenation of the children's branch lists.
   - `Timeout(d, child)` gives the child's branches. The timeout child is enumerated as ordinary
     branches too.

   Each branch is one outcome that deposits **exactly one token per place in it**. [spec VER-001]:
   *"…each output branch the action may write ([IO-016], one token per place), in enumeration
   order."*
2. **No output spec.** The transition has one outcome, which deposits nothing.
3. **Timeout outcome.** If the spec contains a `Timeout`, the first one found by a depth-first
   search through `And`/`Xor` is used. A timeout outcome is added **after** the branches only if
   it differs from every branch. It deposits 1 token in each `Place` of the timeout child. For
   each `ForwardInput(from,to)` of the child it deposits into `to`:
   - for a `one` or `exactly(n)` input on `from`: the required count (1 or n);
   - for an `all` or `atLeast` input: the drained count (the "drained forward");
   - if `from` is not an input of the transition: 0, and the deposit is omitted.

   [spec VER-001]: *"The virtual transition of the timeout outcome shall deposit one token in each
   place the `Timeout` child names through `Place` and, for each `ForwardInput(from, to)` of the
   child, as many tokens in `to` as the required count of the input on `from`."*
4. **Naming.**
   - Flat (SMT) names are `t` when there is one outcome, otherwise `t_b<i>` with `i` counting
     from 0.
   - SCG edges are labelled `(transition, branchIndex)` [spec VER-001, VER-010 AC3].
   - Inside `StateClassGraph.VirtualTransition` the name is `t_branch<i>` [code]. This name is
     internal only.

   Worked example (VER-001 AC4): `exactly(2,a) → xor(c, timeout(50, forwardInput(a,b)))` gives
   `t_b0` (post `c`), `t_b1` (post `b`) and `t_b2` (post `2·b`).
5. **Drained forward** (a timeout forwarding an `all` or `atLeast` input). The graph routes (SCG,
   enumeration, Route B) count the drained batch exactly. The linear routes (structural check,
   P-invariants, linear bound, state equation, fixpoint query) refuse with `Unknown`, because
   *"No post vector holds it"* [spec VER-001 AC5].

**Choosing an outcome is pure nondeterminism.** Every outcome is a separate successor: every XOR
branch, and the timeout outcome when it is distinct. Value-dependent choices are
over-approximated. [spec VER-004]: *"Every value-dependent choice — which XOR branch an action
writes to … — is therefore over-approximated as freely available."*

**Actions are ignored**, with one exception [code; spec VER-010]: `initialStateClass` throws
`IllegalStateException` when a transition has an output spec but carries a `passthrough()`
action (`OutputActionCheck`, CORE-043). Tokens are always taken from the `Arc.Out` spec and never
from the action. An action that writes several tokens to one place is still modelled as one
token (see the Javadoc of `Arc.Out`).

---

## 2. Environment analysis modes

[spec VER-006]: *"The default mode of the SMT verifier is `AlwaysAvailable` … The state-class
graph API takes `AlwaysAvailable`, `Bounded(k)` and `Ignore`, defaults to `Ignore`, and refuses
`Arrivals`, which only the SMT verifier applies, as a net rewrite."*

The defaults are therefore:
- `TimePetriNetAnalyzer`: `ignore()` [code].
- `SmtVerifier`: `alwaysAvailable()` [code].

### 2.1 State class graph (also used by the liveness analyzer) [code: `StateClassGraph.checkPlaceEnabled`, `consumeFromPlace`, `produce`]

| Mode | Input or read arc on an env place is satisfied iff | Env tokens consumed? | Tokens injected? | Env place count in a class |
|---|---|---|---|---|
| `ignore` | `M(p) ≥ required`, as for an ordinary place | yes | no | ordinary |
| `alwaysAvailable` | always | **no** | no | frozen at its initial value plus any deposits; it never goes down, except through a reset arc |
| `bounded(k)` | `required ≤ k`, **whatever `M(p)` is** (a read arc requires 1; `all` requires 1) | **no** | no | same as `alwaysAvailable` |
| `arrivals(..)` | `IllegalArgumentException` when env places are given. With no env places the mode is silently a no-op [code] | n/a | n/a | n/a |

Further details:
- `required` is `requiredCount`: 1 for `one`, n for `exactly(n)`, 1 for `all`, n for
  `atLeast(n)`.
- An **inhibitor** on an env place reads the actual (frozen) count in every mode.
- A **reset** on an env place zeroes it in every mode [code].
- A timeout `forwardInput(from=envPlace, to)` under `alwaysAvailable` or `bounded` deposits
  `requiredCount` [code].

[spec VER-010 AC4]: *"Under `alwaysAvailable` an environment input never disables a transition,
and under `bounded(k)` only one that demands more than `k` tokens does, permanently."*

[spec VER-006 AC8], describing Route B with the same model: an env place is *"an inexhaustible
(k-capped) input: never consumed, never injected into … Its count in a state class is therefore
not the environment's."*

**Consequence [inferred].** Under `alwaysAvailable`, a transition whose inputs all come from env
places is enabled in every class. Take `env IN → T → OUT`: `OUT` grows without bound, the graph
never closes, and so liveness is never proven (§4.4).

### 2.2 SMT flat encoding [code: `NetFlattener`, `SmtEncoder`; spec VER-006]

Here env places are **real counters**. Transitions consume from them normally. Injection is a
separate rule:

| Mode | Injection rule (one rule per env place, not a transition) | Extra constraint on every transition step | Quiescence clause |
|---|---|---|---|
| `ignore` | none; the place is ordinary and stays at its initial count unless a transition deposits into it | none | ordinary disabling reasons |
| `alwaysAvailable` | `m'_p = m_p + 1`, all other places unchanged | none | an input or read arc on an env place is **not** a disabling reason |
| `bounded(k)` | guard `m_p < k`, then `m'_p = m_p + 1` | post-cap `m'_p ≤ k` | not a reason, unless the demand is `> k`, which counts as permanently disabled |
| `arrivals(min,max)` | none: the net is first **rewritten** (below) and then has no env places | — | ordinary |

Rules for the modes that model injection:
1. **The `ignore` mode never returns `Proven`** when env places are registered. Every route
   returns `Unknown` instead. [spec VER-006]: *"If environment places are registered and the mode
   is `Ignore`, then the verifier shall not return `Proven`, on any route."* `Violated` still
   stands.
2. **`bounded(k)` has premises.** The initial marking must hold at most `k` on each env place, and
   no transition may deposit into one. If either fails, the result is `Unknown`, naming the
   place, and no route runs [spec VER-006 AC3].
3. **Vacuity.** Suppose some transition that is not reapable is neither permanently disabled nor
   has any disabling reason left; for example an env-only transition under `alwaysAvailable`.
   Then no marking is quiescent, so every quiescence property holds trivially. The encoder emits
   `false` as `Bad`, and the report carries a vacuity note (`SmtEncoder.encodeQuiescent` returns
   `null`) [spec VER-006 AC6].
4. **P-invariants** get one injector column `e_p` per injected env place. This forces weight 0 on
   that place for any law [spec VER-005, VER-006].
5. **Counterexample traces** contain `inject(P)` steps [code `AbstractReplayer`, `BoundedRun`].

**The `Arrivals(min,max)` rewrite** [spec VER-006]. For the `i`-th env place `P` in registration
order:
- a mandatory source `env:arrivals[i]` holding `min` tokens, with
  `env:arrive[i]:P : env:arrivals[i] → P`;
- an optional source `env:optional[i]` holding `max−min` tokens, with
  `env:arrive?[i]:P : env:optional[i] → P` and `env:decline[i] : env:optional[i] → ∅`.

A source with count 0 is omitted together with its transitions. `arrivals(k)` means `(0,k)`.
After the rewrite the net is closed: there are no env places, and every route (enumeration,
P-invariants, quiescence) treats it as an ordinary net.

**Why the SCG rejects `arrivals`.** The SCG models the environment only by relaxing enablement
(§2.1). It has no counter of total arrivals. `arrivals` bounds the *total* injected over a run,
which only a net rewrite can express. That rewrite lives in `SmtVerifier`, so
`StateClassGraph.build` throws `Arrivals.notModelled`: *"…is a net rewrite applied by SmtVerifier
(VER-006); close the net first and analyse it without environment places"* [code].

**For differential testing:** the SCG and SMT environment models are different
over-approximations, so compare each route only with its own counterpart. Under the SCG the env
count is frozen. Under SMT it is a counter that gets injections.

---

## 3. The state class graph (Berthomieu–Diaz) [spec VER-010, VER-011; code `StateClassGraph`, `DBM`, `StateClass`]

### 3.1 Timing to static interval [spec TIME-001; code `Timing.earliest/latest`]

| Timing | `[α, β]` |
|---|---|
| `immediate()` | `[0, MAX]` |
| `delayed(d)` | `[d, MAX]` |
| `deadline(d)` | `[0, d]` |
| `window(e,l)` | `[e, l]` |
| `exact(a)` | `[a, a]` |
| `Unconstrained` (deprecated, Java only) | `[0, MAX]` |

`MAX` is `MAX_DURATION`, 36 500 days = 3 153 600 000 s. The spec calls it *"the finite stand-in
for 'no constraint'"* and states that immediate and delayed have the interval `[earliest, ∞)`.

**[code] The DBM really uses `MAX` as a finite upper bound**, not ∞. The TypeScript
implementation does the same (`latest(...)/1000`).

**Consequence [inferred, not run].** A persistent immediate clock's upper bound shrinks by `d`
each time a `delayed(d)` transition fires before it (`MAX−5`, `MAX−10`, …). So a class can repeat
with a different domain. Example net: `d: p→p` at `delayed(5)` beside an unfired `imm: q→r`.
Java will generate new classes until the budget and report the graph incomplete, where an ∞-based
implementation closes. To agree with Java, use `MAX` and not ∞.

Bounds are stored as `double` **seconds**, computed as `ms/1000.0`, with `EPSILON = 1e-9` [code].

**Untimed option.** `Options.UNTIMED` gives every clock `[0, MAX]`. The enumeration route
(VER-017) runs only on all-immediate nets, so its graph is the plain reachability graph.

### 3.2 DBM

The matrix has dimension `(n+1)×(n+1)`. Index 0 is the reference clock (θ₀ = 0).
`b[i][j]` is an upper bound on `θ_i − θ_j`. θ_i is the time from entering the class until
transition `i` fires [spec VER-011].

- `create(α, β)`: `b[0][i] = −α_i`, `b[i][0] = β_i`, every other entry ∞, the diagonal 0. Then
  canonicalise.
- **Canonicalise** with Floyd–Warshall over all `k, i, j` (∞ absorbs). The zone is empty iff some
  `b[i][i] < −1e-9` [code].
- **`letTimePass`** sets every `b[0][i] := 0` (lower bounds become 0) and re-canonicalises
  [code]. Every stored class domain is in this form. [spec VER-010]: *"…the closure of a matrix
  with a finite reference bound in which every clock's lower bound is zero."*

  After the closure, lower bounds implied by difference constraints come back. For example,
  `window(3,5)` beside `delayed(10)` gives θ_delayed ≥ 5 after the closure.

### 3.3 Initial class [code `initialStateClass`]

1. Let `E₀` be the transitions enabled in `M₀` (§1.1 and §2.1), sorted into **canonical order**:
   ascending transition name by Unicode code point, ties kept in net order [spec VER-010].
2. `D₀ = letTimePass(create(α, β))` over `E₀`.
3. The class is `(M₀, D₀, E₀)`.

### 3.4 Expansion and firability [code `build`, `computeSuccessor`; spec VER-010, VER-011]

The build is a BFS with a FIFO worklist. For each dequeued class `C = (M, D, E)`, for each
`t ∈ E` in canonical order, and for each outcome `o` of `t` in outcome order:

1. `M_int` = `M` with the inputs of `t` consumed and the resets of `t` zeroed (§1.2).
   `M' = M_int + deposits(o)`.
2. **Firability.** Copy `D` and add `θ_t − θ_i ≤ 0` for every other clock `i`, meaning `t` fires
   first. Canonicalise. **If the result is empty, `t` is not firable from `C`** and gets no edge
   (for any outcome). This is the only firability test. There is no separate "lower bound ≤ 0"
   check.
3. **Persistent clocks.** `t' ≠ t`, `t' ∈ E`, `t'` enabled in `M_int`, and `t'` enabled in `M'`.
   **Newly enabled** are all other transitions enabled in `M'`, including `t` itself if it is
   enabled again. [spec VER-010]: *"…keep the clock of a transition `t'` enabled in `M` exactly
   when `t'` is not `t` and is enabled both in `M'` and in the intermediate marking `M - Pre(t)`…"*
4. **New domain.** Order the clocks persistent first (in their old order), then newly enabled.
   - Persistent `i`: upper bound `b'[i][0] = b_c[i][t]`; lower bound `max(0, −b_c[t][i])`.
     Differences between persistent clocks are copied: `b'[i][j] = b_c[i][j]`.
     (`b_c` is the constrained, canonical matrix from step 2.)
   - Newly enabled `k`: `[α_k, β_k]`, with no difference constraints (∞).
   - Canonicalise.
5. Permute to canonical name order, then apply `letTimePass`. The successor is `(M', D', E')`.
6. **Dedup.** Look the successor up in a `LinkedHashMap<StateClass, Node>`. If it is new, append
   it to the worklist. Record an edge `(t, branchIndex) → target`. Several outcomes reaching the
   same target give several edges but one entry in the successor set [code].

**Class equality** [code `StateClass.equals`]: the markings are equal **and** the DBMs are equal,
meaning the same clock-name list and every entry within `1e-9`, including the difference
entries. [spec VER-010 AC1]: *"…key on the complete difference-bound matrix …, not on the
per-clock projections alone."* `readyEarliest` (used by NU-052) is **not** part of equality.

**[inferred risk]** `hashCode` uses the exact `Arrays.deepHashCode` of the doubles while `equals`
uses an epsilon. Two float-different but epsilon-equal DBMs therefore may not merge. Use exact
integer milliseconds in your implementation. Class counts can still differ from Java's in rare
cases with non-integral sums.

### 3.5 Priority, urgency and other parameters

- **Priority is not used.** No priority field is read in `StateClassGraph` [code].
  [spec VER-023]: *"The graph is **priority-blind**: like every state-class graph of [VER-010],
  it expands each enabled transition whatever its priority."*
- **Urgency** (strong semantics) comes only from the upper bounds (β) through the "fires first"
  constraint in step 2. A transition cannot fire if some enabled clock must fire strictly before
  its earliest time. [spec VER-010]: *"time may pass only as far as no enabled transition goes
  past its latest firing time, a transition fires no earlier than its earliest firing time."*
- **Reaping and late firing** are not modelled; the graph fires everything on time. Reaping
  matters only for quiescence in §5.
- **Action duration** is zero: firings are atomic.

### 3.6 Budget and completeness [code `build`; spec VER-017]

At the top of each loop iteration, **before** the next class is dequeued:
`if (nodes.size() >= maxClasses) { complete = false; break; }`.

- `isComplete()` is true iff the worklist emptied first, which means exactly when the total class
  count is `< maxClasses`. [spec VER-017]: *"…closed exactly when it has fewer classes than the
  class budget."* A graph with exactly `maxClasses` classes is **incomplete**.
- `expandedCount()` is the number of classes dequeued. Because the worklist is FIFO, these are the
  first `expandedCount` classes in discovery order. Later classes are frontier classes with no
  recorded successors.
- Defaults [code]: `TimePetriNetAnalyzer.maxClasses = 100_000`; `SmtVerifier.enumerationMaxClasses
  = 50_000`; `nuMaxClasses = 100_000`.

### 3.7 Terminal places

`StateClassGraph.build` knows nothing about terminals. The analyzer and the verifier first
rewrite each terminal into an inhibitor on every transition (§0). Once a terminal place is marked,
nothing is enabled and the class has no successors.

---

## 4. `TimePetriNetAnalyzer` liveness [code only, no spec ID]

The input is a net, an initial marking (default empty), at least one goal place (enforced by
`build()`), `maxClasses` (default 100 000), the env places and the env mode (default `ignore`).
The analyzer:
1. applies the in-flight split, then the terminal rewrite (§0);
2. builds the **timed** SCG (`Options.TIMED`).

### 4.1 Definitions

- **Goal class**: `marking.hasTokensInAny(goalPlaces)`, meaning *any* goal place holds ≥ 1 token.
- **SCCs** are computed with Tarjan over `successors(sc)`, which are the distinct targets ignoring
  labels. A **terminal SCC** is an SCC with no edge leaving it. A class with no successors forms
  its own terminal SCC. This applies to frontier classes of a truncated graph too.
- **canReachGoal**: backward BFS from the goal classes over `predecessors`. It includes the goal
  classes themselves.

### 4.2 `isGoalLive`

```
isGoalLive = (no terminal SCC lacks a goal class) && (canReachGoal.size == graph.size)
```

The second conjunct implies the first. **`isGoalLive` does NOT check `isComplete`** [code]. Only
the report text changes: "GOAL LIVENESS VERIFIED" when complete, "GOAL LIVENESS LIKELY
(incomplete proof)" when not. On a truncated graph, a frontier class that is not a goal class has
no successors and cannot reach a goal, so `isGoalLive` is usually false there [inferred].

### 4.3 `isL4Live`

```
for each terminal SCC S:
   fired(S) = { sourceTransition(t.name) | class c ∈ S, edge c --t--> c' with c' ∈ S }
   missing(S) = callerNet.transitions − fired(S)   (compared by name)
isL4Live = (every terminal SCC has empty missing) && isComplete
```

- `sourceTransition` maps `complete:<t>` to `t` [code `InFlight.sourceTransition`]. The start half
  is named `t` already. So firing either half counts as firing `t`.
- The transitions checked are those of the **caller's** net, before the split. Terminal rewriting
  does not change names.
- The code looks only at the first branch edge per transition (the deprecated
  `outgoingTransitions`). In a terminal SCC every edge stays inside the SCC, so this gives the same
  answer as checking all edges.
- A dead class (no successors) is a terminal SCC with an empty fired set. **Any reachable dead
  class therefore makes L4 false** whenever the net has at least one transition. A net with zero
  transitions and a complete graph is vacuously L4-live [inferred].
- The analyzer's docstring calls this *"Theorem 2: N is live ⟺ every terminal SCC … contains all
  transitions"*. For the timed graph, a transition counts as fired in an SCC if some **edge
  inside** the SCC carries it.

### 4.4 `LivenessResult` fields

| Field | Meaning |
|---|---|
| `stateClassGraph` | the graph that was built, on the split and terminal-rewritten net |
| `allSCCs` | all SCCs, in Tarjan output order |
| `terminalSCCs` | the SCCs with no outgoing edge |
| `goalClasses` | the classes that mark any goal place |
| `canReachGoal` | the classes with a path to a goal class, the goal classes included |
| `isGoalLive` | §4.2; completeness is **not** included |
| `isL4Live` | §4.3; `isComplete` **is** included |
| `isComplete` | `scg.isComplete()` |
| `report` | text; also lists the missing transitions per terminal SCC, in net order |

When the graph is incomplete, `isL4Live` is always false and `isGoalLive` is computed on the
prefix (§4.2).

---

## 5. SMT properties [spec VER-002, VER-003, VER-004, VER-014; code `SmtProperty`, `GraphDecision`, `SmtEncoder`]

### 5.1 Quiescence (the "dead marking")

A transition is **reapable** iff its timing is `Deadline` or `Window` [spec glossary, TIME-013].
`Exact`, `Immediate` and `Delayed` are not reapable.

[spec VER-002]: *"The verifier shall read a marking as quiescent exactly when every transition
whose enablement check ([NU-020]) passes on it is reapable, and, under `assumeNoReaping`, exactly
when no transition's enablement check passes on it."*

- **Enablement here is untimed**: it depends on the marking only (§1.1), with the env relaxation
  of §2.2 in SMT. On a net with no `deadline` or `window` transition, quiescent means *no
  transition is enabled*.
- In SMT, `Bad` contains: for every transition that is not reapable, a disjunction of its
  disabling reasons:
  - `m_p < pre_p` for each input;
  - `m_p > 0` for each inhibitor;
  - `m_p < 1` for each read;
  - env inputs and reads skipped (§2.2).

  A transition that is permanently disabled contributes `true` [code `encodeQuiescent`].
- In the graph routes, a class is quiescent iff it was **expanded** and either has no successors
  or every transition it enables is reapable [code `ScgVerifier.isQuiescent`]. A frontier class
  never counts.

### 5.2 Property predicates (the violation of each, `Bad(M)`)

The sinks of `DeadlockFree` and `TerminatesAtSink` are a verifier option (`sinkPlaces`). They are
not part of the property.

| Property | Violated at `M` iff | Notes |
|---|---|---|
| `deadlockFree()` | `quiescent(M)` ∧ some marked place is **stranded** | `p` is stranded iff `p` is not a sink, `p` is not a marker, and every conditional declaration naming `p` has its marker unmarked [spec VER-014]. The empty marking is **never** a violation [spec VER-002 AC4]. **A quiescent marking whose tokens are all in sinks is not a deadlock.** A sink marked alongside a stranded token **is** a violation [spec VER-002 AC3]. With no sinks: any quiescent marking that holds a token. If every place is a sink, `Bad = false`. |
| `terminatesAtSink()` | `quiescent(M)` ∧ **no** sink is marked | Ignores conditional sinks. With no sinks declared, **every** quiescent marking violates, including `{}`. It inverts with `deadlockFree` on `{}` [spec VER-002]. |
| `mutualExclusion(a,b)` | `M(a) ≥ 1 ∧ M(b) ≥ 1` | Java takes exactly 2 places. Lists in other languages are pairwise. `(p,p)` is violated by any token in `p` [spec VER-002]. |
| `placeBound(p,k)` | `M(p) > k` | |
| `unreachable(S)` | **every** `p ∈ S` has `M(p) ≥ 1` | All marked **together**. Empty `S` is unspecified (see open question 1). |
| `quiescentCount(P, min, max?, waivedBy)` | `quiescent(M)` ∧ ( Σ_{p∈set(P)} M(p) > max  ∨  (Σ < min ∧ every `waivedBy` place is empty) ) | A place listed twice counts once. `max` absent means no upper clause. `min=0` with no `max` is never violated. Java rejects `min<0` or `max<min` at construction. The upper bound is checked first [code `countViolation`]. |
| `joinedOrDeadLettered(p)` (ν) | `quiescent(M)` ∧ `M(p) ≥ 1` | There is no sink clause. |
| `branchPlaceBound(p,k)` (ν) | `M(p) > k` | Same as `placeBound`. |
| `nameAligned` / `quiescentNameAligned` | Route B only | Every other route returns `Unknown`. |

The marking properties (`placeBound`, `unreachable`, `mutualExclusion`) do not read quiescence.

A property that names a place the net does not declare, and that the initial marking does not
mark, gets `Unknown` **before any route runs** [spec VER-003].

### 5.3 What is verified: untimed or timed

[spec VER-004]: *"SMT verification operates on untimed Petri net semantics (marking projection,
integer token counts)."* [spec VER-003]: *"The verifier shall return `Proven` only when no marking
reachable from the initial marking in the untimed abstraction of the verified net ([VER-004])
violates the property."*

- The flat routes read only reapability from the timing [spec VER-004 AC1].
- The enumeration route runs only on all-immediate nets, with no env places and no ν-joins
  [spec VER-017].
- Route B (ν-nets) keeps the earliest bounds and drops the latest bounds by default [spec VER-002].
- The opt-in timed check (VER-023) never changes the verdict. It only sets
  `counterexampleTiming` (`UNTIMED_NET`, `UNTIMED_ABSTRACTION`, `TIMED_EXACT`, `TIMED_CONFIRMED`,
  `SPURIOUS_UNDER_TIMING`, `TIMED_UNDECIDED`) and may replace the trace.

### 5.4 Verdict, trace and `confirmed`

- **Verdict**: `Proven(method, invariant?)`, `Violated`, or `Unknown(reason)`. A **route** is
  reported too [spec VER-003].
- **Counterexample**: `counterexampleTrace`, the list of markings starting at `M₀`, and
  `counterexampleTransitions`, the list of names. Names differ by route [code]:
  - flat SMT and witness phases: flat names (`t`, `t_b<i>`), plus `inject(P)` steps;
  - enumeration (VER-017): the **plain transition name**, without a branch index;
  - after the split: names such as `complete:t`.
- **Graph-route witness**: the first violating class in BFS discovery order (`firstWhere`), and a
  shortest path to it, found by BFS over edges in the class's edge order [code `ScgVerifier`,
  spec VER-017].
- **Initial violation**: the empty firing sequence, a trace containing only `M₀`, with
  `confirmed = true` [spec VER-003 AC8].
- **`counterexampleConfirmed`**: *"whether the trace replays in the untimed abstraction
  ([VER-004]) as an ordered firing sequence from the initial marking to a violating marking … Absent
  where no replay applies."* [spec VER-003]. Graph routes report it as `true` by construction
  [spec VER-017 AC2]. It says nothing about timing.

### 5.5 Route order (for the record) [spec VER-001 implementation notes, VER-015, VER-017]

1. Pre-route refusals and rewrites:
   - unknown place;
   - `bounded` premises;
   - the in-flight split;
   - the `arrivals` closure;
   - the terminal rewrite.
2. Route B (ν-nets).
3. The linear bound (VER-015), for safety properties, when the enumeration applies.
4. **Enumeration** (VER-017):
   - untimed, no env, no ν, budget > 0;
   - a closed graph decides the property;
   - on a truncated graph, only a `Violated` from the prefix counts;
   - quiescence properties may use a stubborn-set reduction (VER-024).
5. The drained-forward refusal.
6. The siphon/trap structural check.
7. P-invariants.
8. The linear bound, state equation, firing bound and bounded witness (VER-015/018/019/025).
9. The IC3/Spacer CHC query.
10. Decoding and replay.

---

## 6. Structural pre-checks used as proofs

| Check | Can prove | Conditions | Source |
|---|---|---|---|
| **P-invariant** `y` with `y·C = 0` | `y·M = y·M₀` for every reachable `M`. Used to strengthen the CHC encoding and in bound reasoning. Not a verdict on its own. | `C[p][t] = post − pre`, with `pre` = `requiredCount` (consume-all counts its minimum). Reads and inhibitors contribute 0. There is one column per **flat** transition (per outcome) plus one injector column `e_p` per injected env place. To be sound, `y` must put **weight 0 on every place with an `all` or `atLeast` input or a reset arc** (H1); otherwise the law is dropped. | [spec VER-005, VER-007]; [code `IncidenceMatrix`, `PInvariantComputer.nonlinearPlaces`] |
| P-invariant computation | — | Java computes a signed, GCD-normalised integer null-space basis of `Cᵀ` by Gaussian elimination. Rows that overflow `int` are dropped. Semi-positive P-semiflows (Farkas) are computed only if the option is on, or `auto` and a basis row was dropped. A net with no reset, `all` or `atLeast` must yield a basis spanning every 0/1 invariant [spec VER-005]. | [code], [spec VER-005, VER-007] |
| **Linear state-equation bound** | `Proven` (method `structural`) for `placeBound`, `unreachable` and `mutualExclusion`, when some `y ≥ 0` has `y·C ≤ 0` on every transition and `y·d > y·M₀` for the violation demand `d`. Never `Violated`. | `y = 0` on consume-all, reset and injected env places. | [spec VER-015] |
| **Siphon/trap (Commoner)** | `Proven` for **`deadlockFree` only** when every minimal siphon contains a trap that is marked in `M₀`. | Ordinary nets only: weight-1 inputs, no read, inhibitor or reset arc, no `all`/`atLeast`, no sinks or conditional sinks, no env places, no match transitions, no reapable transition (unless `assumeNoReaping`), and at least one transition. More than 50 places, or a 10 000-node search budget exceeded, gives an inconclusive result. | [spec VER-020]: *"The verifier shall convert a no-potential-deadlock answer into a `Proven` only when it decides `DeadlockFree` on a net with no match transition …"* |

---

## Open questions

1. **`unreachable(∅)`.** The spec says *"The set is assumed non-empty: the property is not
   specified over an empty one."* Java does not reject it. `GraphDecision` treats an empty
   all-marked check as true, so every class violates (`Violated` at `M₀`). `SmtEncoder` emits
   `false`, which proves it. Which one should a differential test expect? Probably neither: avoid
   the empty set.
2. **Finite `MAX` upper bound.** Does the SCG really diverge on `delayed` loops beside persistent
   `immediate` clocks (§3.1)? I deduced this from the code and could not run it (no JDK 25 here).
   If it does, Java's class counts and `isComplete` differ from an ∞-based Berthomieu–Diaz
   implementation.
3. **Float keys.** `StateClass.hashCode` uses exact doubles while `equals` uses an epsilon (§3.4).
   I did not check whether this ever splits classes in practice.
4. **Liveness has no spec.** Goal-live and L4 exist only in the code. Is `isGoalLive` deliberately
   independent of `isComplete` while `isL4Live` is not, or is that an oversight?
5. **SCG `alwaysAvailable` and `bounded` freeze the env count.** Is that intended to be the
   liveness reference? It differs from the SMT counter-plus-injection model, and an env-fed
   producer makes the graph infinite.
6. **The analyzer's in-flight split warning.** When the split is refused (for example a timeout
   forwarding an `exactly(n)` input), the analyzer only prints a warning and analyses the atomic
   net. `SmtVerifier` returns `Unknown` in that case. Which behaviour should a clone mirror?
7. **Reset arcs on env places** under `alwaysAvailable` or `bounded` zero the frozen count in the
   SCG [code]. This is unspecified. It probably does not matter, since only inhibitors read that
   count.
