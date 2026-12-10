# libpetri runtime semantics: an implementer's reference

Distilled from the libpetri spec (`libpetri/spec/01`–`06`, `08`, glossary, runtime-defects) so that an
independent Clojure engine can be differential-tested against libpetri. Out of scope: ν-nets and match
specs (NU-*), composition (MOD-*), export, performance, verification, debug store/protocol, the
Precompiled executor, language-specific API shapes, token types and place identity.

## Conventions

- `[ID]` is a spec requirement. Text in quotation marks is verbatim from the spec.
- **[JAVA]** marks behaviour read from `java/.../runtime/BitmapNetExecutor.java` /
  `ExecutorSupport.java` (and the core builders), not from the spec. The Java tree read here already
  contains the "fixed, unreleased" runtime-defect fixes RD-01 (timeout outcome not validated), RD-16
  (one clock reading per cycle) and RD-33 (output collector detached at completion). An older
  libpetri release may differ on those three points.
- "Must" here means the spec says *shall* / MUST for every implementation.
- The Java executor is **not re-entrant**. Rust and Python are. Match the Java behaviour: see §6.6.

## 0. Vocabulary (glossary + TIME-010/012/013, EXEC-003)

| Term | Meaning |
|---|---|
| **enabled** | Every input place holds ≥ its arc's required count, every read place is marked, no inhibitor place is marked [CORE-022]. Reset arcs play no part. |
| **armed** | "enabled and holds a clock: a stamp, the firing-clock reading taken by the enablement update that most recently newly armed it" (glossary). A transition that is not enabled is not armed. |
| **stamp** | The firing-clock reading of the enablement update that armed the transition. All transitions armed by one update share one stamp [EXEC-002]. |
| **elapsed** | Current firing-clock reading minus the stamp. Only armed transitions have one. |
| **ready** | Armed, elapsed ≥ earliest, and not expired [EXEC-002]. |
| **reapable** | Timing is `Deadline` or `Window`. `Exact` is never reapable [TIME-013]. |
| **expired** | A reapable transition that is armed with elapsed > latest + tolerance [TIME-013]. |
| **reaped** | Disarmed by the deadline step. It is still enabled but not armed, and it stays so until a firing or an injection **writes** one of its arc places [TIME-013]. |
| **writes a place** | A firing consumes from the place, deposits into it, or drains it through a reset arc. "Draining a reset place that is already empty counts as a write." An injection writes the place it lands in. Read arcs and inhibitor arcs never write (glossary). |
| **intermediate marking** of a firing `t` | The marking after `t` consumes its inputs and drains its resets, before it deposits: `M − Pre(t)` [TIME-012]. |
| **pass-visible marking** | "the marking a firing pass began with, minus the tokens earlier firings of the same pass consumed or drained; tokens a synchronous action deposited during the pass are not part of it" [EXEC-003]. |
| **in flight** | A firing is in flight from the moment its inputs are consumed until its outcome is processed [ENV-014, EXEC-040]. |

---

## 1. Structural rules checked before execution

### 1.1 When each check runs

| # | Check | Requirement | When | Message (Java, verbatim where given) |
|---|---|---|---|---|
| C1 | `Exactly(n)` needs n ≥ 1 | IO-002 AC1 | input-arc construction | `count must be >= 1, got: n` [JAVA] |
| C2 | `AtLeast(m)` needs m ≥ 1 | IO-004 AC1 | input-arc construction | `minimum must be >= 1, got: m` [JAVA] |
| C3 | `And` needs ≥ 1 child | IO-011 AC1 | output-node construction | `AND requires at least 1 child` [JAVA] |
| C4 | `Xor` needs ≥ 2 children | IO-012 AC1 | output-node construction | `XOR requires at least 2 children` [JAVA] |
| C5 | `Timeout(d, …)` needs d > 0 | IO-013 AC1 | output-node construction | `Timeout must be positive: d` [JAVA] |
| C6 | Timing bounds valid (table in §4.1) | TIME-001 | timing factory; re-checked at transition build for a timing written without the factory | the TIME-001 message table |
| T1 | Two input arcs on one place | CORE-030 | **transition build** (and again at compile, as a backstop) | `Transition '<t>' declares two input arcs on place '<p>'. Duplicate input places have no coherent consumption semantics and are rejected (CORE-030). Use a single arc with exactly(n) / atLeast(n) instead.` |
| T2 | Input arc and read arc on one place | EXEC-012 | transition build, after T1 | `Transition '<t>' declares an input arc and a read arc on place '<p>'. A read of a place the same firing consumes from has no coherent semantics and is rejected (EXEC-012). Remove the read arc: the input arc already hands the consumed tokens to the action.` It names the first read arc, in declaration order, whose place is an input place. |
| T3 | Timing invalid | TIME-001 | transition build, after T2 | factory message |
| T4 | A place named twice in one output branch | IO-011 | transition build, first output-spec check | `output spec of transition '<t>' names place '<P>' twice in one AND branch; outputs are sets (IO-015) — a weighted output is not supported, add a second place or a follow-up transition` |
| T5 | More than one `Timeout` node, nested or sibling | IO-013 | transition build | `output spec of transition '<t>' has <n> Timeout nodes; an output spec has at most one, nested or not (IO-013)` |
| T6 | An `Xor` at any depth inside the `Timeout` child | IO-013 | transition build | `output spec of transition '<t>' has a Xor node inside the child of its Timeout node; the timeout outcome deposits one fixed set of places (IO-013)` |
| T7 | `ForwardInput` outside a `Timeout` child | IO-014 | transition build | `output spec of transition '<t>' uses ForwardInput('<from>', '<to>') outside the child of a Timeout node; a forward deposits only on the timeout outcome (IO-014)`. It names the first such node in pre-order. |
| T8 | `ForwardInput.from` is not an input place | IO-014 AC3 | transition build | `Transition '<t>': ForwardInput references non-input place '<from>'` [JAVA]. Java also rejects a token-type mismatch here, which you can ignore. |
| T9 | Two distinct assignments claim the same place set | IO-012 | transition build, last check | `output spec of transition '<t>' is ambiguous: output branches <i> and <j> both claim {<places>}; no write can tell them apart (IO-012)` |
| N1 | A terminal place is an input place or a read place of a transition | EXEC-042 | **net build** | `terminal place '<p>' is an input of transition '<t>'; a terminal place must not be consumed (EXEC-042)` / `… is read by transition '<t>'; a terminal place must not be read (EXEC-042)` [JAVA] |
| K1 | A transition declares an output spec (a `Timeout`-only spec included) and carries the built-in passthrough action | CORE-043 | **compile**, i.e. executor construction, before anything else; verification fails the same way | `Transition '<t>' declares an output spec but carries passthrough(), which produces no tokens. …` [JAVA]. "names the first such transition in declaration order" |
| E1 | Restored marking together with an explicit initial marking that holds a token | CORE-073 | executor construction | Java throws `IllegalStateException` for **any** non-empty initial map, even one whose lists are all empty [JAVA]. |

The order of transition-build checks is T1 → T2 → T3 → T4…T9. The IO intro: "Building a transition
runs the build-time checks of its output spec in this order and fails with the message of the first
check that fails". EXEC-012 runs "after every input-arc check … and before the timing check
([TIME-001]) and the output-spec checks".

### 1.2 Things that are *not* errors

| Situation | Status |
|---|---|
| Dead read / inhibitor / reset arc (no producer, no consumer, not an environment place, initially empty) | "a dead arc is **never an error**" [CORE-037]. One WARN log event per dead arc is emitted at executor construction, before `ExecutionStarted`. See §9. |
| Tokens on a place the net does not declare (initial marking, injection) | Retained, inert, with one WARN per place: `unknown place '<p>': tokens are retained in the marking but inert (the net declares no arc on it)` [CORE-072 AC3/AC4]. |
| Transition without an output spec (a sink) carrying passthrough | Allowed [CORE-043 AC4]. |
| Hand-written action that produces nothing on a transition with an output spec | Builds. Fails at run time on every firing via validation [CORE-043 AC5, IO-015 AC6]. |
| Read arc and reset arc on the same place | Builds [EXEC-012 AC4]. |
| Input arc and reset arc on the same place | Builds. See §2.4. |
| Inhibitor arc and input arc on the same place | Not checked. The transition can never be enabled. [JAVA, inferred: no such check exists] |
| Transition with no input arcs | Not checked. [JAVA, inferred] It is enabled whenever its inhibitors and reads allow, and it re-arms after each firing, so a synchronous one re-fires every cycle (a livelock) unless something disables it. |
| Priority | Any integer. Default 0 [CORE-020]. "higher = fires first". No check. |
| Duplicate transition names | The spec assumes names are "pairwise distinct" ([CORE-040], [TIME-010]: "a net holding both is outside [TIME-010]–[TIME-015]"). Java does **not** reject them: it stores transitions by identity [JAVA]. Treat as undefined and keep names unique. |
| Net with no terminal places | Builds [CORE-040]. |

---

## 2. Input arcs, read, inhibitor, reset

### 2.1 Input cardinality [IO-001..IO-004, IO-007]

| Arc | requiredCount (enablement) | consumptionCount(available) | Tokens consumed |
|---|---|---|---|
| `One(p)` | 1 | 1 | the oldest token |
| `Exactly(p, n)` | n | n | the n oldest |
| `All(p)` | 1 | available | every token |
| `AtLeast(p, m)` | m | available | every token, not just m |

- AND-join: "All inputs on a transition are AND-joined" [IO-005].
- FIFO: "it *shall* consume from each of its input places … the oldest tokens the place holds, as many as
  the consumption count of the input arc" [EXEC-010]. "Tokens added in order A, B, C; One consumes A.
  Exactly(2) consumes A, B. All consumes A, B, C." (AC).
- `available` for `All` / `AtLeast` and for resets is counted on the **pass-visible** marking. "a token a
  synchronous action deposited earlier in the same pass survives its `all()`, `atLeast(n)` and reset arcs
  and does not reach its action" [EXEC-003]. Deposits sit at the tail, "so this is the prefix of length
  `available - deposited`" [EXEC-003 AC5].
- Guards are removed. Selection is purely positional [IO-006, EXEC-011].

**What the action sees** [CORE-060, EXEC-010]
- `inputs(p)` returns the consumed values "in the order the firing consumed them" (oldest first).
- `input(p)` returns the value when exactly one token was consumed. With more than one consumed, the
  result "is not specified".
- Accessing a place that is not an input place of the transition "*shall* report an error" [CORE-063].

### 2.2 Read arcs [CORE-032, CORE-033, EXEC-012, CORE-061]

- Enablement: the read place must hold ≥ 1 token.
- Effect: nothing is consumed. "its action *shall* receive, for each of its read places, the oldest
  token the place holds" [EXEC-012]. `read(p)` returns that value.
- Several transitions may read one place without conflict [CORE-033].
- A read on an input place is rejected at build time (T2).

### 2.3 Inhibitor arcs [CORE-031]

- Enablement: "*While* an inhibitor place of a transition is marked, the transition *shall not* fire."
  Any token blocks it. Nothing is consumed.
- Consumption never disables anything through an inhibitor: "Removing tokens disables a transition only
  through input arcs, read arcs, cardinality requirements and ν-join bindings, never through inhibitor
  arcs" [TIME-012].
- Inside a firing pass, the inhibitor is judged on the pass-visible marking: "a same-pass deposit into an
  inhibitor place does not block a transition later in the same pass" [EXEC-003 AC4].

### 2.4 Reset arcs [CORE-034, EXEC-013]

- Enablement: "A reset arc *shall not* affect whether its transition can fire".
- Effect: "each of its reset places *shall* lose every token it held before the firing and end the
  firing holding exactly the tokens the firing deposited there". Within a pass, the reset drains only
  the pass-visible prefix [EXEC-013, EXEC-003 AC5].
- An empty reset place: "the drain *shall* remove nothing and the firing *shall* proceed". It still
  counts as a **write**, so it re-arms a reaped transition (glossary).
- Drained tokens are not handed to the action. They do appear in `TokenRemoved` and in the
  `TransitionStarted` removed-token list (§9).

### 2.5 Order within one firing start

1. "it *shall* consume from its input places first, then peek its read places, then drain its reset
   places" [EXEC-013]. A read + reset on one place therefore reads the pre-drain head [EXEC-013 AC4].
2. Input arcs are consumed in declaration order. Reset arcs drain in declaration order. Each place
   yields oldest first [EVT-006].
3. Input arc + reset arc on the same place: the input arc takes its consumption count of oldest tokens
   (the action gets these), then the reset drains the rest. [JAVA, `fireTransition`; consistent with
   CORE-013/CORE-034]
4. All removal happens before the action is invoked. "drain each of its reset places … before its action
   starts" [EXEC-013].

---

## 3. Output specs

### 3.1 Node types

| Node | Meaning | allPlaces [IO-017] | Branch enumeration [IO-016] |
|---|---|---|---|
| `Place(p)` | leaf | {p} | one branch {p} |
| `And(c…)` (≥ 1 child) | all children | union | Cartesian product, union per combination, first child varying slowest |
| `Xor(c…)` (≥ 2 children) | exactly one child | union | concatenation of the children's branches, in order |
| `Timeout(d, child)` (d > 0) | action budget. On expiry, deposit the child. | child's | child's |
| `ForwardInput(from, to)` | only inside a Timeout child: forward the consumed `from` tokens to `to` | {to} | one branch {to} |

### 3.2 What an action must produce, and validation [IO-015, EXEC-021]

The **produced set** is the set of places that received ≥ 1 token from the action's completion. The
spec counts mid-action publications too, but Java has none.

Validation is an "exact-explanation search". An *assignment* picks one child at each `Xor` it reaches.
Claims: `Place` → {p}; `ForwardInput` → {to}; `And` → union of its children; `Xor` → the selected
child's claim; `Timeout` → its child's claim. Then:

- "*If* exactly one assignment claims a set *equal* to the produced set, *then* validation *shall*
  succeed."
- No assignment equal → fail. Two or more equal → fail (cannot happen for a spec that builds, T9).
- The comparison is restricted to "the places the output spec names". A token in an unnamed place "takes
  no part in validation". Through the context it cannot happen anyway: `output()` on an undeclared place
  throws (CORE-063). [JAVA: `declaredAndProduced`]
- It compares sets, not counts: several tokens into one claimed place conform. The executor emits a
  one-time WARN (IO-016 AC4, §9).
- A transition **without** an output spec is not validated. [JAVA: `validateOutput` returns early]

| Case | Result |
|---|---|
| `Place(P)`, wrote P | ok |
| `Place(P)`, wrote nothing | violation [IO-015 AC6] |
| `And(A,B)`, wrote only A (missing place) | violation |
| `Xor(A,B)`, wrote A and B (two branches) | violation: no assignment claims {A,B} |
| `Xor(And(A,C),B)`, wrote B and C (extra declared place) | violation [IO-015 AC9] |
| `Xor(And(A,B,C),And(A,B))`, wrote A,B,C | ok: exactly one exact claim [AC5] |
| `Xor(And(A,Xor(D,E)),A)`, wrote A | ok: selects the second branch [AC10] |
| `output()` to a place that is not an output of the transition | the call throws (CORE-063). If the action does not catch it, this is an action failure. |
| `Xor(A, Timeout(d,B))`, action completes in time writing B | ok: the claim of the Timeout branch is {B} |

**On mismatch:** "Validation failure is treated as a transition failure (error event emitted, tokens
not restored)" [IO-015]. "deposit none of them and *shall* emit a TransitionFailed event" [EXEC-021].
Java messages:
`'<t>': output does not match the declared spec - produced {<names sorted>}, which no single branch of
the spec claims exactly` and `'<t>': ambiguous output - {…} is claimed by more than one branch`.

Outputs are atomic: either every produced token of the completion is deposited, or none [EXEC-020].

### 3.3 Timeout semantics [IO-013, IO-014, EXEC-022, TIME-015]

1. **Budget start.** "Only an action that hands control back to the executor before it completes races
   its budget; an action that completes before it hands control back, a synchronous action for example,
   never times out." The budget is "host time: it elapses in real time, not on the firing clock". An
   injected clock does not virtualise it [TIME-015 "Scope limit"].
   [JAVA] The timer (`completeOnTimeout`) is armed right after `action.execute(ctx)` returns its stage
   on the orchestrator thread. The action's synchronous prefix is not counted.
2. **Race.** "Action completes first → normal output validation. Timeout fires first → the firing is
   abandoned … the timeout child output receives tokens; ActionTimedOut event emitted." At exactly the
   boundary "either side may win".
3. **Timeout outcome.** "one minted token for each `Place` node, and for each `ForwardInput(from, to)`
   every token the firing consumed from `from`, in consumption order, each keeping its value and
   `created_at`" [EXEC-022].
   - A minted token is a unit token (no value), stamped from the epoch clock [CORE-011].
   - Forward count = the consumption count of the `from` arc: 1, n, or the whole drained batch. "*shall
     not* forward only the first consumed token" [IO-014].
   - The forwarded token is "the consumed token itself", with its original timestamp.
4. **Not validated.** "the executor *shall not* validate the timeout outcome against the transition's
   output spec" [EXEC-021]. `And(A, Timeout(d,B))` therefore deposits only B on timeout (RD-01).
5. **Action output discarded.** "*When* a firing ends with the timeout outcome, it *shall not* deposit
   any output of the action". This includes writes made before expiry [IO-013 AC5].
6. **Late action result.** Ignored. "*If* a firing has already ended … the executor *shall not* change
   how it ended." Late writes go nowhere: Java detaches the context's write target on timeout. A late
   failure is also ignored. Whether the action is cancelled is "implementation-defined and MUST NOT be
   relied upon". Java never cancels it.
7. **Action's own TimeoutException** "is an ordinary action failure … not the declared timeout branch".
8. **When deposited.** Like a completion: in step 1 of the cycle that processes the queued outcome
   [EXEC-020].
9. **[JAVA]** A transition whose spec contains a `Timeout` node **never takes the synchronous inline
   path**, even if its action returned an already-completed future (`!t.hasActionTimeout() &&
   future.isDone()`). Its outcome is always admitted in step 1 of a later cycle. This changes event order
   and same-pass visibility compared with the same action without a Timeout.

---

## 4. Timing

### 4.1 Variants [TIME-001..006]

| Variant | earliest | latest | hasDeadline | Reaped? | Valid when |
|---|---|---|---|---|---|
| `Immediate` (default) | 0 | MAX | false | never | always |
| `Unconstrained` (Java only, deprecated) | 0 | MAX | false | never | identical to Immediate. Java counts it as immediate for the fast path. [JAVA] |
| `Deadline(by)` | 0 | by | true | yes | 0 < by ≤ MAX |
| `Delayed(after)` | after | MAX | false | never | 0 ≤ after ≤ MAX |
| `Window(e, l)` | e | l | true | yes | 0 ≤ e ≤ l ≤ MAX |
| `Exact(at)` | at | at | true | **never** | 0 ≤ at ≤ MAX |

MAX = 3 153 600 000 000 ms (Java: `Duration.ofDays(36500)`). Factory messages, checked in this order:
`Deadline must be positive: {by}`, `Deadline must be at most MAX_DURATION…`, `Delay must be
non-negative: …`, `Delay must be at most …`, `Earliest must be non-negative: …`, `Earliest must be at
most …`, `Latest ({l}) must be >= earliest ({e})`, `Latest must be at most …`, `Exact time must be
non-negative: …`, `Exact time must be at most …`.

### 4.2 Clock rules (numbered, normative)

1. **Two clocks** [TIME-015]: a monotonic *firing clock* for stamps, elapsed time, deadlines and wait
   intervals, and an *epoch clock* for token `created_at` and event timestamps. "Their origins are
   unrelated and MUST NOT be conflated."
2. **Arming** [TIME-010]: "*When* a transition is newly armed, the executor *shall* stamp it with the
   firing-clock reading taken by the enablement update that newly arms it". Arming happens **only** in
   the enablement update (step 3). Other steps may only remove a stamp.
3. **Initial**: "a transition of the net *shall* be armed exactly when its enablement check passes on
   the initial marking, with the firing clock's reading at that moment as its stamp" [CORE-072]. In
   practice this is the first cycle's step-3 reading. [JAVA]
4. **The stamp is not the deposit time.** "A synchronous action's deposit is first seen by the
   enablement update of the next cycle, and an asynchronous completion or an injected token by the
   enablement update of the cycle that takes it in … So the stamp is neither the reading of the cycle
   in which the arming firing started nor the moment an action completed." [TIME-010]
5. **Disable discards the clock** [TIME-011]: "*When* an armed transition stops being enabled, the
   executor *shall* discard its stamp." On re-arming it starts from 0.
6. **Persistence across other firings** [TIME-012]: when `t` fires, every other armed transition that
   is **not enabled in `t`'s intermediate marking** loses its clock, "even when `t`'s own outputs refill
   the place", and for synchronous and asynchronous actions alike. A transition enabled in both the
   intermediate marking and afterwards keeps its stamp. Surplus tokens keep the clock: "If `P` holds two
   tokens, `t` takes one and `t'` needs one, `t'` stays enabled in the intermediate marking and its
   clock continues."
   - The intermediate marking uses the **live** marking, which includes same-pass synchronous deposits
     (unlike the pass recheck). In-flight asynchronous outputs are not included.
   - Mechanism: the transition is flagged "restart pending". It "keeps its old stamp" until the next
     enablement update. That update re-stamps it if it is still enabled (event
     `TransitionClockRestarted`), or disarms it if not (a later re-arm emits `TransitionEnabled`).
     Until that update it may still start in the same pass on the old stamp.
7. **The fired transition itself** "*shall* lose its clock". It re-arms with a fresh stamp after its
   firing completes and an update finds it enabled.
8. **Dropped in a pass**: a transition the pass recheck finds not enabled "*shall* lose its clock",
   "even when a same-pass deposit keeps it enabled in the live marking" [TIME-012, EXEC-003].
9. **Earliest**: "*While* a transition is armed and its elapsed time is less than its earliest bound,
   the transition *shall not* fire." A transition that is not armed never fires.
10. **Urgency = reaping, not forced firing** [TIME-013]: "When a reapable transition is expired … the
    executor reaps it: it disarms the transition without firing it and emits a `TransitionTimedOut`
    event." Expiry is strict: elapsed > latest + tolerance. The tolerance defaults to 5 ms, is
    configurable per executor, and 0 means strict. "with tolerance `0` a reapable transition is reaped
    on the first cycle whose elapsed time is strictly greater than its latest bound" (not at equality,
    TIME-015 AC6).
11. **After a reap**: the transition keeps its tokens and stays enabled but unarmed. "only a firing or an
    injected token that writes one of its arc places *shall* end its reaped state". After such a write
    it is newly armed if enabled. An enablement update by itself leaves it reaped.
12. **Exact** "fires at the first opportunity at or after `at` … and is **never** force-disabled". It
    is ready while elapsed ≥ at.
13. **Delayed vs Immediate competition** [TIME-014]: before its earliest bound a Delayed transition is
    not ready, "so a ready Immediate transition competing for the same tokens takes them first whatever
    their priorities".
14. **Clock readings per cycle** [TIME-010, EXEC-001]: step 3 takes a reading. Step 4 judges expiry at
    that reading or a later one it takes itself. "The firing pass and the decision to wait of a cycle
    *shall* judge elapsed time at the reading of its deadline step". [JAVA] One reading `R` per cycle,
    taken just before step 3 and used by steps 3, 4 and 5 and by the wait.
15. **Restore** gives every clock a fresh start. Token `created_at` never influences timing [CORE-073].

**[JAVA] resolution.** Stamps are in `System.nanoTime` ns, but decisions use **truncated milliseconds**:
- ready ⇔ `earliest.toMillis() <= (R - stamp)/1_000_000`, using integer division
- reap ⇔ `(R - stamp)/1_000_000 > latest.toMillis() + toleranceMs`
- The wait timer runs to the nearest *earliest* or *latest* boundary (not latest + tolerance), rounded
  up to whole ms. Between latest and latest + tolerance the Java loop therefore re-cycles without
  blocking.

For tight differential tests, use an injected clock with tolerance 0 and integer-ms steps.

---

## 5. Scheduling and the cycle

### 5.1 Loop steps [EXEC-001] (and Java's exact order)

```
boot:  [dead-arc / unknown-place WARN logs were emitted at construction]
       emit ExecutionStarted
       if initial marking marks a terminal place → terminal latch            (EXEC-042 check point 1)
       mark all transitions dirty
       emit MarkingSnapshot(initial)
loop while not stopped and not terminal-latched:
  1. process completions: every queued finished action, FIFO by completion order
                                                          → break loop if a deposit marked a terminal
  2. process external events (skipped if closed): inject queued tokens FIFO, until the queue is empty
                                                          → break loop if a deposit marked a terminal
  R := firing clock
  3. enablement update at R (dirty transitions only)
  4. deadline step at R: reap expired Deadline/Window transitions
  T. termination test (§7)                                → break if it says terminate
  5. firing pass at R
  if any transition is dirty → next cycle without waiting   [JAVA]
  6. await work (§5.5)
finally: compute termination reason; refuse every queued injection (false);
         emit MarkingSnapshot(final); [WARN log only if INTERRUPTED]; emit ExecutionCompleted
```

Normative constraints (EXEC-001):
- "*When* the executor begins a cycle or enters step 1, it *shall not* deposit a publication, inject an
  external event or start a transition until it has processed every finished action queued at that
  moment".
- "it *shall not* run a deadline step until it has run an enablement update" and "*shall not* start a
  transition until it has run a deadline step".
- "*If* the deadline step of a cycle reaps a transition, *then* the executor *shall not* start that
  transition before its next enablement update."
- "*When* the executor starts a transition that has an input or reset arc, or deposits tokens … it
  *shall not* wait for work until it has run an enablement update."
- "The termination test of [EXEC-040] is made after step 4 and before step 5."
- Exceptions: "A synchronous action's completion may be admitted inside its own firing pass, after its
  start", and the wait may itself process what ends it.

### 5.2 Enablement update (step 3) [EXEC-001, TIME-010, CONC-005, EVT-004/005]

For each transition marked dirty (one of its arc places was written, or it fired), in ascending
declaration order [JAVA: bitmap order]:
- in flight (non-re-entrant executor) → skip; it stays unarmed. [JAVA]
- enabled now, not armed, not reaped → arm with stamp R; emit `TransitionEnabled`.
- not enabled now and armed → disarm. No event.
- enabled, armed, restart pending → re-stamp R; emit `TransitionClockRestarted`.
- otherwise unchanged.

Then clear all restart-pending flags. A reaped transition is never re-evaluated unless one of its arc
places was written (CONC-005). [JAVA] Reaping does not mark it dirty, so a later write to one of its
places is what re-arms it.

### 5.3 Ready order (step 5) [EXEC-002, CONC-023]

- Ready = armed ∧ not in flight ∧ elapsed(R) ≥ earliest. Nothing expired is left after step 4.
- Sort key: **priority descending, then stamp ascending (FIFO), then declaration order ascending.**
  "among equal priority, the transition armed first fires first". Equal stamps (armed by one update)
  "break by ascending declaration order".
- **All-immediate fast path:** "When every transition is `Immediate` and all priorities are equal,
  backends fire straight from the enablement bitmap in ascending declaration order and do not read the
  enablement timestamp at all". Every backend uses the same condition, and so must you: same priority
  plus all Immediate means declaration order, not stamp order. [JAVA] `Unconstrained` counts as
  Immediate for this condition.

### 5.4 Firing pass and conflict resolution [EXEC-003]

1. The pass takes ready transitions one at a time from the front of the order.
2. For each one: if it still holds a clock and is enabled **on the pass-visible marking** (input
   counts, reads and inhibitors judged there, counts minus same-pass deposits), it **starts**.
   Otherwise it is **dropped**: it "*shall* lose its clock … and the marking *shall* stay unchanged".
   Java emits no event for a drop.
3. Several transitions can start in one pass. There is no limit and no randomness.
4. Conflict: "the highest-priority ready transition fires first and consumes the tokens. Lower-priority
   transitions become disabled if their inputs are no longer satisfied." A loser whose place was refilled
   by a same-pass synchronous deposit stays dropped: "T2 remains disabled and may fire no earlier than
   the next cycle" [AC3].
5. Terminal strictness: if a synchronous deposit marks a terminal place, nothing later in the pass
   starts [EXEC-042]. [JAVA: `if (terminalReached) return;`]
6. Starting a transition (§2.5 removal order), [JAVA] `fireTransition`:
   1. remove inputs, peek reads, drain resets, emitting `TokenRemoved` per token;
   2. update presence, mark dirty every transition touching an input/reset place, flag restart-pending
      for each other armed transition not enabled on the **live** marking;
   3. emit `TransitionStarted`;
   4. invoke the action **inline on the orchestrator thread**. A throw becomes a failed future;
   5. if the spec has a `Timeout`, arm the budget timer;
   6. disarm `t`;
   7. if there is no `Timeout` and the future is already done → **synchronous path**: validate, deposit
      inline, mark `t` dirty, emit `TransitionCompleted` (or `TransitionFailed`). The deposits are
      invisible to the rest of the pass but are in the live marking. Otherwise → **in flight**: on
      completion the outcome is queued and the orchestrator is woken.

### 5.5 Waiting (step 6) [CONC-010, JAVA `awaitWork`]

- Never block while a completion or an injection (when not closed) is queued, or while something is
  ready or expired at R.
- If a firing is in flight: block until a wake-up or the next timing boundary. The timer is infinite on
  an all-immediate net.
- Else, if something is armed, or there are environment places and the executor is not draining:
  return at once if a boundary is already due; otherwise block until a wake-up or the boundary.
- Else: do not block. The next cycle's termination test ends the run.
- Wake causes: an action completing or timing out, `inject` accepted, drain/close/terminateNow, the
  timer, or (spec) a publication. "a wake-up does not depend on a poll interval."

---

## 6. Actions

1. **Signature** [CORE-050]: the action receives a context (consumed inputs, read values, output
   collector) and returns a future/promise. Outputs are what it wrote through the context or returned.
2. **Inline vs async** [CONC-002, CONC-011]: "Where the action *body* is invoked is
   implementation-defined". [JAVA] The body is always invoked inline on the orchestrator thread. A
   blocking body blocks the net. If the returned future is already complete (and there is no Timeout
   node), the outcome is admitted inside the same firing pass. Otherwise it is admitted in step 1 of a
   later cycle.
3. **Starting never deposits**: "*When* the executor starts a transition, it *shall not* deposit any
   token" [CONC-002]. The outputs arrive later, at admission.
4. **Admitted output = what the action wrote before it completed** [CONC-003, RD-33]. [JAVA] The context
   is detached at completion, so later writes are dropped.
5. **Failure** [EXEC-030, EXEC-031]: a firing fails when the action throws or returns an error, or when
   validation rejects its outcome. Then:
   - "emit a TransitionFailed event … and *shall not* change the marking: it *shall not* restore the
     tokens the firing consumed and *shall not* deposit any token its action produced". The consumed
     tokens are lost.
   - "*shall not* end the run and *shall not* change its lifecycle mode". The pass goes on with its
     remaining transitions.
   - "*shall* leave the clock of every transition as it was". [JAVA] The failed transition is marked
     dirty, so the next update re-evaluates it like any other.
   - [JAVA] An action that returns `null` instead of a stage fails with `'<t>': action returned null
     instead of a CompletionStage`. A `VirtualMachineError`/`LinkageError` ends the run (`stopped`).
6. **Re-entrancy** [CONC-002]: "Whether an executor starts a transition again while an earlier firing of
   it is in flight is not specified". **Java (and TS) are not re-entrant**: "*shall not* arm … or start
   a transition while a firing of that transition is in flight". To match Java, keep an in-flight
   transition unarmed and exclude it from enablement updates and the ready order until its outcome is
   processed.
7. **Atomic deposit** [EXEC-020, EXEC-042]: all tokens of one admitted completion (or timeout outcome)
   are appended at the tails "in the order the action produced the tokens". This is one interleaved
   list across places: [JAVA] the `ctx.output` call order. Even when one of those tokens marks a
   terminal place, the whole outcome is deposited first.
8. **Completion order**: step 1 processes queued outcomes in arrival order. The other queued outcomes
   stay "in the order they arrived" [EXEC-030]. [JAVA] That is the order in which the futures completed
   (a `ConcurrentLinkedQueue`), so it is not deterministic between concurrently completing actions.
9. **Built-ins**: `passthrough` (the default, produces nothing, singleton identity), `fork` (copies the
   single input token to every place the spec names; fails unless there is exactly one input place),
   `transform(f)`, `produce(place, v)` [CORE-051..054].

---

## 7. Termination

### 7.1 Reasons [EXEC-041]

| Reason | Reported when | Completed? |
|---|---|---|
| `quiescent` | At a termination test: nothing armed, nothing in flight, no completion/publication/external event queued, no terminal marked, **and** (no environment places, or drained, or closed). [JAVA] `quiesced = armed==0 && inFlight empty && completionQueue empty`. This is also reported after a close or terminateNow that reaches true quiescence. | yes |
| `terminal` | A terminal place holds a token: in the initial marking, or after any deposit (completion, timeout outcome, injection, synchronous output in the pass). Takes precedence over every other reason. | yes |
| `closed` | After `close()` (or an immediate termination). The run ends at the first termination test with no action in flight and no completion queued, even if transitions are still armed. | no |
| `stopped` | A run budget, another caller stop, a host fault (Java: `VirtualMachineError`/`LinkageError`), or an event-store failure that ends the run. [JAVA] `terminateNow()` reports `closed` (it sets `closed`), never `stopped`. The spec allows `closed` or `stopped` there. | no |
| `interrupted` | A cancellation the executor observes in its own wait (Java: `InterruptedException` while parked). Ambient interrupt flags present before the run, or set by an action, are **not** stop requests [EXEC-041 AC4/AC5]. | no |

"`quiescent` and `terminal` are the two **completed** reasons: the returned marking is the one the net
was designed to end in. The others are truncations." The termination cause "MUST be observable"
[EXEC-041].

### 7.2 Quiescence [EXEC-040, ENV-010]

- The test is made "there and nowhere else": after step 4, before step 5. "straight after a deposit,
  before the next enablement update, a transition the deposit enabled is not yet armed … so the three
  conditions can hold while the net still has work to do."
- "A reaped transition that is still enabled holds no clock and does not keep the executor running."
  So a net can end `quiescent` with enabled-but-reaped transitions.
- In-flight actions block quiescence: "A firing counts as in flight until its completion and its queued
  publications are processed."
- Environment places: "*While* environment places are registered, the executor is open … and no
  terminal place is marked, the executor *shall not* terminate as quiescent". At the termination test
  it goes on to the firing pass and then waits. No flag is needed: registration alone makes the run
  long-running.

### 7.3 Terminal places [EXEC-042]

1. Declared on the net (`terminal(place)`). Must not be an input or read place (N1). May be an
   environment place ("injecting into it ends the run"). May be an output, inhibitor or reset place.
2. Check points: the initial marking (before the first cycle), and "after every token it deposits".
3. "Once a deposit marks a terminal place, **no transition starts afterwards**", including later
   transitions in the same pass.
4. Hard stop: "Actions still in flight are abandoned. Their late results are discarded". Queued
   completions and external events are not admitted, and queued injects are refused (Java: future
   `false`). No diagnostic event is emitted. The tokens of abandoned firings are not restored.
5. [JAVA] Steps 1 and 2 stop processing at the outcome or event whose deposit latched; the loop breaks.
   The finally emits `MarkingSnapshot` then `ExecutionCompleted`.
6. A net whose initial marking marks a terminal place "fires nothing and ends `terminal`" (AC1). It still
   emits ExecutionStarted, MarkingSnapshot, MarkingSnapshot, ExecutionCompleted. [JAVA]

### 7.4 [JAVA] `shouldTerminate()` exactly

```
if closed:               inFlight.isEmpty() && completionQueue.isEmpty()
elif has env places:     draining && armedCount==0 && inFlight.isEmpty() && completionQueue.isEmpty()
else:                    armedCount==0 && inFlight.isEmpty() && completionQueue.isEmpty()
```

---

## 8. Environment places and lifecycle

### 8.1 Declaration [ENV-001, ENV-002]
- A marker on a regular place, registered with the executor at construction. "The set of registered
  environment places is fixed when the executor is built".
- **Output place / initial marking:** nothing in the spec forbids an environment place from also being
  an output place of a transition, holding initial tokens, or being a terminal place. CORE-037 lists
  environment places and the initial marking as independent reasons an arc is not dead. [JAVA] Neither
  builder checks either case. An environment place the net never references still receives tokens
  (unknown place, retained).

### 8.2 `inject` [ENV-003..006], Java form `inject(envPlace, value|token) → CompletableFuture<Boolean>`

| Situation | Result |
|---|---|
| Place not a registered env place | Error (Java: failed future `IllegalArgumentException: Place <p> is not registered as an environment place`), in **every** state. "*shall not* answer with a refusal". |
| Draining, closed or terminated-now | `false` immediately. Nothing is queued [ENV-006]. |
| Run already finished | `false`. [JAVA] The event is queued and then drained at once. |
| Before `run()` | Accepted and queued. Injected at the first cycle's step 2. [JAVA] |
| Open and running | Accepted: appended to the FIFO queue and the orchestrator is woken. The future completes `true` **when the token is appended to the marking** in step 2. It completes `false` if the event is discarded by close/terminateNow or is still queued when the run ends (e.g. a terminal stop). |

- A raw value is minted into a token stamped by the epoch clock. A host-built token is kept as is
  [CORE-011].
- Each accepted inject is its own event. There is no merging or replacement. Events are injected in
  acceptance order [ENV-003/004].
- Step 2 takes every queued event, including ones that arrive during the step: "the step has no limit
  on how many injections it takes" [ENV-005]. Each emits `TokenAdded` and may latch a terminal.
- An injection "writes" its place, so it re-arms reaped transitions on that place.
- An `inject` from inside the host wait must only enqueue. Never await its future on the orchestrator
  [TIME-015].

### 8.3 drain / close / terminateNow

| | `drain()` [ENV-011] | `close()` [ENV-013] | `terminateNow()` [ENV-015, "Proposed"] |
|---|---|---|---|
| New injects | rejected | rejected | rejected |
| Queued injects | **still injected** | **not** injected; futures complete `false` (at the latest when the loop ends) | discarded, `false` |
| In-flight actions | run to completion and are admitted | run to completion and are admitted (unless a terminal stops the run) | abandoned. Results are never admitted. |
| Firing pass | continues normally | "A close does not stop the firing pass" while actions are in flight: it may start more transitions | the current pass finishes. The loop stops at the start of the next cycle, or at the termination test if nothing is in flight. |
| Ends when | quiescent (reason `quiescent`) | the first termination test with nothing in flight (`closed`, or `quiescent` if truly quiescent [JAVA]) | as above (`closed` in Java) |
| No env places | no change: the run already ends at quiescence | — | — |

"Calling `close()` after `drain()` escalates from graceful to immediate shutdown." Java `close()`
sets both `draining` and `closed`. No diagnostic event is emitted for drain, close or stop [EVT-013].
Snapshot requests are rejected after drain, close or terminateNow [ENV-014].

---

## 9. Events [EVT-002..014]

### 9.1 Types and fields

Spec-mandated fields first. Fields that only Java and TypeScript carry are in *italics*. Every event
has a timestamp from the epoch clock.

| Event | Fields | Emitted exactly when |
|---|---|---|
| `ExecutionStarted` | ts, netName, *executionId* | Once per run, before the first cycle and before every other event of the run except logs. |
| `ExecutionCompleted` | ts, netName, *executionId*, *totalDuration* | Once, when the run finishes, whatever the reason. Afterwards only logs or `ActionTimedOut` (from abandoned timers) may follow. It carries **no reason**. |
| `TransitionEnabled` | ts, transitionName | At an enablement update that newly arms the transition (it was not armed before the update). |
| `TransitionClockRestarted` | ts, transitionName | At an enablement update that re-stamps a still-armed transition whose restart was pending (TIME-012). Never on first arming. |
| `TransitionStarted` | ts, transitionName, *removed tokens* (inputs in arc declaration order, then resets; oldest first) | Once per start, as "the last event of the start". Only `TokenRemoved` events may precede it within the start. |
| `TransitionCompleted` | ts, transitionName, *producedTokens*, *duration* | When an admitted completion is deposited, after its `TokenAdded` events. Optionally also for a timeout outcome. [JAVA] Java emits it for timeout outcomes too, listing the timeout tokens. The synchronous path reports duration 0. |
| `TransitionFailed` | ts, transitionName, errorMessage, *exceptionType* | Once per failed firing (throw, error, or validation rejection). No TokenAdded or TransitionCompleted for that firing. |
| `TransitionTimedOut` | ts, transitionName, *deadline* (= latest, without tolerance), *elapsed* | In the deadline step that reaps a Deadline/Window transition. Never for Exact. |
| `ActionTimedOut` | ts, transitionName, timeout duration | When a firing's `Timeout` budget runs out. At most once per firing, before the `TokenAdded` events of the timeout outcome. [JAVA] Emitted from the timer thread at expiry, so it can interleave with another step's events. |
| `TokenAdded` | ts, placeName, *token* (Rust/Python only when the store captures tokens) | Once per deposited token: completion, timeout outcome, injection, publication. **Never for initial-marking tokens.** |
| `TokenRemoved` | ts, placeName, *token* (likewise) | Once per token removed by an input arc or drained by a reset arc, and only when a transition starts. Read arcs emit nothing. |
| `LogMessage` | ts, transitionName (may be empty/absent), *logger*, level, message, *throwable* | Captured action logs, and engine diagnostics (see below). |
| `MarkingSnapshot` | ts, map placeName → tokens (FIFO) | After `ExecutionStarted` (initial marking) and just before `ExecutionCompleted` (final marking). Places in ascending code-point order, empty places omitted. |

Engine diagnostics (WARN `LogMessage`, logger `libpetri.runtime`):
- dead arc [CORE-037]: `<kind> arc of '<t>' on '<p>': no transition produces into or consumes from it
  and it starts empty; <effect>.`, emitted at executor construction, before `ExecutionStarted`;
- unknown place [CORE-072 AC4]: once per place;
- multiplicity [IO-016 AC4]: `'<t>': wrote more than one token to a place its output spec names once
  (<place>: <n>, …); branch-enumerating analyses model one token per named place, so this firing exceeds
  what they explore (IO-016)`, at most once per transition per execution;
- [JAVA] `INTERRUPTED` only: a WARN before `ExecutionCompleted`.

None is emitted on drain, close or stop, on a refused inject, or for a quiescent, terminal, closed or
stopped end [EVT-013].

### 9.2 Ordering

**Run:**
```
[LogMessage dead-arc/unknown-place …]        (construction)
ExecutionStarted
MarkingSnapshot(initial)
  … cycles …
MarkingSnapshot(final)
[LogMessage WARN interrupted]                 (Java, INTERRUPTED only)
ExecutionCompleted
```

**One cycle (Java):**
```
step 1, per queued outcome (arrival order):
    success:  TokenAdded × n (production order)  → TransitionCompleted
    timeout:  (ActionTimedOut already emitted by timer) TokenAdded × n → TransitionCompleted
    failure:  TransitionFailed
step 2, per injection (FIFO):  TokenAdded
step 3, ascending transition id:  TransitionEnabled | TransitionClockRestarted
step 4, ascending transition id:  TransitionTimedOut
step 5, per started transition (ready order):
    TokenRemoved × k (inputs in declaration order, then resets)
    TransitionStarted
    [LogMessage … captured from the action body]
    synchronous outcome, inline:  TokenAdded × n → TransitionCompleted   |   TransitionFailed
```

A synchronous firing in Java therefore reads `TokenRemoved…, TransitionStarted, TokenAdded…,
TransitionCompleted` within one pass. The next start's events follow, and the `TransitionEnabled` events
for transitions its output enabled come in the next cycle's step 3. There is no "TransitionEnabled →
TransitionStarted" pairing inside one step: a transition is always armed in a step 3 that precedes
the pass that starts it (the same cycle's or an earlier one).

**Timeout outcome:** `ActionTimedOut` precedes its `TokenAdded` events [EVT-010].

---

## 10. Snapshot and restore [CORE-073, ENV-014]

- **Form:** a map from place name to an ordered vector of tokens (the implementation's own token, value
  plus `created_at`). Emitted snapshots omit empty places and list places in ascending **code-point**
  order of the name (UTF-16 order is not code-point order). A restore accepts an omitted place or an
  empty vector identically, and must not depend on key order. No codec is imposed.
- **Restore** = the initial marking of a new executor. Each token's value and `created_at` is preserved
  exactly ("MUST NOT silently re-stamp"), and FIFO order is preserved. Names the net does not declare
  are retained.
- A restored marking plus an explicit initial marking that holds a token → rejected (E1).
- Every clock starts fresh at the resuming executor's first enablement update. Elapsed delays or
  deadlines do not carry across. `Deadline`/`Window` get a full new budget, and no `TransitionTimedOut`
  is emitted for the old one.
- **Mid-run `snapshot()`** [ENV-014]: returns an owned copy without affecting the run. It must say
  whether it is a restore point. It is not one if any action is in flight (counted from input
  consumption) or any accepted injection is still queued. Rejected after drain, close or terminateNow.
  [JAVA] It returns `SnapshotResult(marking, workInFlight)`. Called from inside an action, it returns
  `workInFlight=true` without parking.

---

## Appendix A. Differential-testing hazards (Java specifics)

1. **Fast path vs general path ordering** (§5.3): when all transitions are Immediate and share one
   priority, firing order is declaration order. Otherwise it is (priority desc, stamp asc, declaration
   asc).
2. **Millisecond truncation** of elapsed time in ready and reap decisions (§4.2).
3. **Timeout node forces the async path** even for a completed future (§3.3 item 9). This shifts
   deposits to the next cycle's step 1.
4. **`ActionTimedOut` comes from a timer thread**. Do not compare its position against
   orchestrator-step events.
5. **Async completion order** is real-time order of future completion. Make concurrent actions
   deterministic (synchronous futures, or explicit sequencing) before diffing event streams.
6. **Non-re-entrant**: an in-flight transition is neither armed nor startable.
7. **`terminateNow` → `closed`**. A close or terminateNow that reaches true quiescence → `quiescent`.
8. **Dropped transitions emit no event**. They simply lose their clock, and a later `TransitionEnabled`
   appears when they re-arm.
9. **The action body runs on the orchestrator thread**. Its synchronous prefix is outside the timeout
   budget.
