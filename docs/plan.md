# clj-petri plan

## Purpose

Let Clojure and ClojureScript users describe Coloured Time Petri Nets as
plain data, run them with ordinary functions as transition actions, get data
back, and analyse them. M1-M5 built this as a wrapper over
[libpetri](https://github.com/debe/libpetri); from M6 on clj-petri is its own
engine, following libpetri's specification and tested against libpetri
itself. See *Pure Clojure engine* below; where the sections in between still
describe the wrapper, that section wins.

## Design principles

1. **Data first.** A net is a map; places and transitions are keywords.
   Compiling it checks it and normalises it into data.
2. **Functions as actions.** An action is `(fn [inputs] outputs)`: `inputs`
   maps input place → value (a vector when the arc takes several tokens),
   `outputs` maps output place → value or values. Answering a channel, a
   `CompletionStage` or a `js/Promise` makes the action async.
3. **Data out.** Markings come back as `{place [values…]}`, events and
   analysis results as maps.
4. **libpetri's semantics, our own engine.** The behaviour is libpetri's
   specification; the code is not a port. Differential tests hold the two
   to the same answers, and where libpetri is wrong we say so and differ.
5. **Both hosts.** Everything but JVM-only tests is `.cljc`.

## Net data

```clojure
{:name :order-flow
 :places {:order     {:schema [:map [:id :uuid] [:total pos-int?]]
                      :doc "Incoming order"}
          :paid      {:schema [:map [:id :uuid]]}
          :shipped   {}
          :cancelled {}}
 :transitions
 {:pay  {:in     [:order]
         :out    [:xor :paid :cancelled]
         :timing [:window 0 5000]
         :action (fn [{:keys [order]}] {:paid order})}
  :ship {:in      [:paid]
         :out     :shipped
         :inhibit [:cancelled]}}
 :terminals [:shipped :cancelled]}
```

### Terminals

`:terminals` are places where the run stops as soon as any of them holds a
token (libpetri EXEC-042), not just goals. Analysis uses them as default goal
and sink places.

### Places

- Declared as a map: place keyword → place spec. An empty spec means all
  defaults.
- Every place a transition refers to must be declared; the net schema reports
  undeclared references.
- `:environment true` makes a place accept values injected from outside
  while the net runs.
- The Java `Place` is always typed `Object`. Token values may be any Clojure
  value. An optional malli `:schema` is checked where values enter the net:
  the initial marking, environment injection and action outputs.

### Transitions

| Key | Meaning | libpetri |
|---|---|---|
| `:in` | Vector of input arcs: `:p` (one token), `[:exactly n :p]`, `[:at-least n :p]`, `[:all :p]` | `Arc$In$*` |
| `:out` | One output spec: `:p`, `[:and spec…]`, `[:xor spec…]`, `[:timeout ms spec]`, `[:forward :from :to]` | `Arc$Out$*` |
| `:read` / `:inhibit` / `:reset` | Read, inhibitor and reset arcs | `Arc$Read/Inhibitor/Reset` |
| `:timing` | `:immediate`, `[:delayed ms]`, `[:deadline ms]`, `[:window a b]`, `[:exact ms]`, `:unconstrained` | `Timing` |
| `:priority` | Integer | `Transition$Builder.priority` |
| `:action` | `(fn [inputs] outputs)`, or an `org.libpetri.core.TransitionAction` | `TransitionAction` |

libpetri also checks output specs when it builds a transition: for example,
`:forward` is only allowed inside a `:timeout`, and a `:timeout` cannot contain
an `:xor`. Those errors come straight from libpetri (codes like `IO-013`); the
malli schema only checks shape and place references.

### Actions

- `inputs` maps place → value for one-token arcs, place → vector of values for
  `:exactly`, `:at-least` and `:all` arcs; read arcs are included with their
  first value.
- `outputs` maps place → value, one token each; `(tokens [a b])` puts several
  tokens in one place, and `nil` means no outputs. All outputs are checked
  before any is written.
- An action may return a `CompletionStage` of `outputs`. libpetri calls
  actions on its orchestrator thread, so slow work must be async.
- A transition with outputs must have an action (libpetri CORE-043).
- A failing action loses the tokens it consumed; the failure is reported in
  the run result's `:errors`, not thrown.

## Running

- `(run compiled marking opts)` blocks and returns
  `{:marking :reason :complete? :errors}`; `:timeout` returns a partial
  result with `:timed-out? true`. Only `:complete? true` means the marking is
  final.
- `(start compiled marking)` returns a derefable execution for nets with
  environment places, used with `inject!`, `snapshot`, `drain!` and `close!`.
- Closing an idle net reports `:quiescent`, not `:closed`: nothing was cut
  short (libpetri EXEC-041).

## Observing

- `:events? true` adds `:events` to the run result; `:on-event f` streams
  them as they happen, on the orchestrator thread. Each event is a map with a
  kebab-case `:type` and fields, with place and transition names as keywords
  and tokens as values.
- `(dot compiled opts)` returns Graphviz DOT source; rendering is left to the
  caller.

## Analysis

`robertluo.clj-petri.analysis`, a separate namespace:

- `(liveness compiled opts)`: timed state-class liveness toward goal places
  (default: the net's terminals).
- `(verify compiled property opts)`: Z3-backed safety proofs with
  counterexamples in net terms. Z3 is an external binary: the dev shell
  provides it, library users install it themselves.
- Both take token counts; a run-style marking of value vectors counts too.

## Composition

`robertluo.clj-petri.compose` composes nets as data rather than wrapping
libpetri's `SubnetDef`/`Instance`/`FusionSet` objects, so composed nets stay
inspectable and validate like any other:

- `instance` namespaces a subnet's places and transitions under a prefix
  (`:in` -> `:w1/in`, nested `:outer.w1/in`) and binds port places to host
  places. The libpetri name `"w1/in"` follows libpetri's own instance naming,
  so DOT clusters instances.
- `compose` merges instances into a host; `fuse` merges places.
- Function actions are wrapped so they keep seeing their original place
  keywords.
- Not covered: libpetri's synchronous channels (transition merging) and
  per-subnet verification.

## Milestones

| # | Scope | libpetri APIs |
|---|---|---|
| **M1 Model** | Net data → `PetriNet`; all arc kinds, timing, priority; malli schema for net data | `core.*`, `Timing` |
| **M2 Run** | Run with an initial marking, function actions, environment injection, sync and async runs, marking as data | `BitmapNetExecutor`, `TransitionAction`, `EnvironmentPlace`, `Marking` |
| **M3 Observe** | Events as data; DOT export | `event.*`, `DotExporter` |
| **M4 Analyse** | Timed liveness analysis; SMT verification (optional, needs native Z3) | `TimePetriNetAnalyzer`, `SmtVerifier` |
| **M5 Compose & ship** | Composition as data, fusion, README, build/deploy tasks | (data level) |

Status: M1-M5 done; MIT licensed. Clojars release not yet published.

Out of scope for now: libpetri's debug protocol and session archives, the
doclet, ClojureScript.

## Decisions

| Topic | Decision |
|---|---|
| Net authoring | Data maps, with small helper functions that build data |
| Places | Declared as maps; Java type `Object`; optional malli `:schema` |
| Action signature | `(fn [inputs] outputs)` |
| First release | M1 + M2 |
| Validation | malli |
| Composition | Data transformations, not libpetri's subnet objects |

## Pure Clojure engine (branch `pure-clojure`)

clj-petri stops wrapping libpetri and becomes its own engine, written in
`.cljc` for Clojure and ClojureScript. libpetri's specification stays the
reference for the semantics, distilled in
[libpetri-runtime-semantics.md](libpetri-runtime-semantics.md) and
[libpetri-analysis-semantics.md](libpetri-analysis-semantics.md), and
libpetri itself becomes a test-only oracle (the `:oracle` alias, JDK 25):
differential tests run the same nets through both and compare.

Graph algorithms come from `io.github.robertluo/digraph`, shared with
`robertluo/state-graph`.

| # | Scope | Status |
|---|---|---|
| **M6 Runtime** | Net compilation with libpetri's structural rules; a pure executor (`engine`) driven on core.async (`runtime`); actions answering values, channels, `CompletionStage` or `js/Promise`; events as data; own DOT export; compose as `.cljc` | done |
| **M7 Untimed analysis** | Reachability graph, liveness and property verification on token counts; environment modes; coverability for unbounded nets | done |
| **M8 Timed analysis** | State class graph (DBM firing domains) for timed liveness | done |

Differences from the libpetri wrapper:

- Actions are Clojure functions only; `org.libpetri.core.TransitionAction`
  objects are gone.
- `inject!` returns a core.async promise channel of true/false instead of a
  `CompletableFuture`.
- Action outputs must match one branch of the output spec, and may only
  name output places, as libpetri validates them (IO-015).
- `compile-net` reports structural errors as data (`[{:transition
  :error}]`), not libpetri exceptions.
- Transitions are ordered by name for tie-breaks, since a map keeps no
  declaration order.
- `dot` options: `:direction`, `:intervals?`, `:priority?`, `:clusters?`.
- `verify` needs no Z3: it enumerates reachable markings (`:method
  :state-space`), and for `:mutual-exclusion`, `:place-bound` and
  `:unreachable` on monotone nets too large to enumerate it falls back to
  Karp-Miller coverability (`:method :coverability`). Results are data
  (`:verdict`, `:method`, `:counterexample`, `:reason`, `:states`), with no
  libpetri report or result object.
- `liveness` returns the same keys minus `:report` and `:result`, plus
  `:unbounded` (places that grow without bound, when the graph is
  incomplete and the net monotone) and `:note`.
- New: `:concurrency n` on a transition, for several firings in flight at
  once (k-server semantics for the action, still one clock per transition
  for `:timing`). Analysis models it with a permit place. Nets that use it
  are left out of the differential tests, as libpetri has no counterpart.
- New: `coverability`, and `split-in-flight` / `analysis-net`, the net as
  analysis sees it.
