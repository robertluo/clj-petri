# clj-petri

Coloured Time Petri Nets for Clojure and ClojureScript. Describe nets as
plain data, run them with ordinary functions as transition actions, get data
back, and analyse them for liveness and safety.

The semantics are those of [libpetri](https://github.com/debe/libpetri)'s
specification: arcs, timing, scheduling, events and analysis. clj-petri is
its own engine, not a wrapper, and libpetri serves only as the oracle of
differential tests: thousands of random nets are run and analysed by both,
and must agree.

## Requirements

- Clojure 1.12 on any recent JDK (tested on 21 and 25), or ClojureScript.
- Nothing native: verification needs no SMT solver.

## Install

Not on Clojars yet; use a git dependency:

```clojure
io.github.robertluo/clj-petri {:git/sha "…"}
```

## Quick start

```clojure
(require '[robertluo.clj-petri :as petri])

(def order-flow
  {:name   :order-flow
   :places {:order    {:schema [:map [:id :int] [:total :int]]}
            :paid     {}
            :rejected {}
            :shipped  {}}
   :transitions
   {:pay  {:in     [:order]
           :out    [:xor :paid :rejected]
           :action (fn [{:keys [order]}]
                     (if (< (:total order) 100) {:paid order} {:rejected order}))}
    :ship {:in     [:paid]
           :out    :shipped
           :action (fn [{:keys [paid]}] {:shipped (:id paid)})}}})

(def compiled (petri/compile-net order-flow))

(petri/run compiled {:order [{:id 1 :total 10} {:id 2 :total 500}]})
;; => {:marking   {:rejected [{:id 2 :total 500}] :shipped [1]}
;;     :reason    :quiescent
;;     :complete? true
;;     :errors    []}
```

In ClojureScript `run` returns a core.async promise channel of the same map.

## Net data

A net is a map of `:name`, `:places`, `:transitions` and optional
`:terminals`: places where the run stops as soon as any of them holds a
token. Analysis uses terminals as default goals and sinks. Its shape is the
malli schema `robertluo.clj-petri.schema/Net`; `compile-net` validates it,
checks the structural rules below, and throws `ex-info` with readable
`:errors`.

**Places** map a keyword to a spec. Every place a transition uses must be
declared.

| Key | Meaning |
|---|---|
| `:schema` | malli schema for token values, checked where values enter the net |
| `:environment` | `true` if values are injected from outside while the net runs |
| `:doc` | description |

**Transitions** map a keyword to:

| Key | Meaning |
|---|---|
| `:in` | input arcs: `:p` (one token), `[:exactly n :p]`, `[:at-least n :p]` (takes them all), `[:all :p]` |
| `:out` | output spec: `:p`, `[:and spec…]`, `[:xor spec…]`, `[:timeout ms spec]`, `[:forward :from :to]` |
| `:read`, `:inhibit`, `:reset` | vectors of places |
| `:timing` | `:immediate` (default), `[:delayed ms]`, `[:deadline ms]`, `[:exact ms]`, `[:window from to]` |
| `:priority` | integer, higher first (default 0) |
| `:concurrency` | how many firings may be under way at once (default 1), see [Working in parallel](#working-in-parallel) |
| `:action` | `(fn [inputs] outputs)` |
| `:doc` | description |

Structural rules: one input arc per place, no read of a place the transition
consumes, at most one `:timeout`, positive and holding no `:xor`, `:forward`
only inside a `:timeout` and from an input place, no place twice in one
output branch, no two branches claiming the same places, and no terminal
place consumed or read.

Timing: a transition is armed when it becomes enabled and may fire once its
earliest time has passed. A `:deadline` or `:window` transition still not
fired after its latest time is disarmed (reaped), not forced; `:exact` never
is. Ties go to higher priority, then the transition enabled longest, then
by name.

## Actions

An action receives a map of input place → value (a vector for `:exactly`,
`:at-least` and `:all` arcs; read arcs included, with the oldest value) and
returns a map of output place → value, or `nil`. A plain collection is one
token; use `(petri/tokens [a b])` for several. The places written must be
exactly one branch of the output spec, and every value must fit its place's
schema, or nothing is written.

An action may answer later: with a core.async channel, a `CompletionStage`
on the JVM, or a `js/Promise`; or it may leave the work to the caller, see
[Stepping from outside](#stepping-from-outside). Actions run on the executor's own loop, so
slow work should answer later rather than block. A transition with outputs
needs an action. A failing action loses the tokens it consumed; the failure
is reported in the result's `:errors`, as `{:transition :id :error}`.

With `[:xor :done [:timeout 500 [:forward :job :retry]]]`, an action still
running after 500 ms is abandoned, and the job it consumed is forwarded to
`:retry`.

## Working in parallel

A transition works on one firing at a time: while an action that answers
later is under way, the next token waits. With `:concurrency n` up to `n`
firings are under way at once, each with its own `:timeout`. Their results
land in the order they finish; sort them where the order matters. A
transition does not tell its tokens apart: if two jobs must not overlap, such
as two for the same worker, put them in one token.

The transition still starts one firing at a time, and its clock starts afresh
after each: with `[:delayed 100]`, three tokens start 100 ms apart.

To wait for all of them, give each job a `:pending` token that goes away only
once its result is there. Waiting for `:job` to be empty is not enough, since
the last jobs are still under way then.

```clojure
(require '[clojure.core.async :as a])

(def fan-out
  (petri/compile-net
   {:name        :fan-out
    :places      {:batch {} :job {} :pending {} :done {} :finished {} :report {}}
    :transitions
    {:split {:in [:batch] :out [:and :job :pending]
             :action (fn [{:keys [batch]}]
                       {:job (petri/tokens batch) :pending (petri/tokens batch)})}
     :work  {:in [:job] :out [:and :done :finished] :concurrency 3
             :action (fn [{:keys [job]}]
                       (a/go (a/<! (a/timeout 100)) {:done (* job job) :finished job}))}
     :count {:in [:finished :pending]}
     :join  {:in [[:all :done]] :inhibit [:pending] :out :report
             :action (fn [{:keys [done]}] {:report (reduce + done)})}}}))

(:marking (petri/run fan-out {:batch [[1 2 3]]}))   ;; => {:report [14]}, after about 100 ms
```

A join that comes too early still ends the run, so check that it comes once.
Analysis counts one token per output, so start from a marking that already
holds the jobs:

```clojure
(require '[robertluo.clj-petri.analysis :as analysis])

(analysis/verify fan-out [:place-bound :report 1] {:marking {:job 3 :pending 3}})
;; => {:verdict :proven …}; :violated if :join waits for :job instead of :pending
```

`:pending` tokens only count: the one that goes away need not be that of the
job that finished. A failed firing leaves one behind, and the join never
comes: have the action return a failure as a result instead. An empty batch
has nothing to join, and needs a path of its own. Two batches at once would
be joined together.

## Running

```clojure
(petri/run compiled marking)
(petri/run compiled marking {:timeout 1000 :events? true})
```

`:reason` says why the run stopped (`:quiescent`, `:terminal` or
`:closed`); only `:complete? true` means the marking is final. With
`:timeout`, a run still going is stopped and its partial result returned with
`:timed-out? true`.

Nets with environment places keep running until drained or closed:

```clojure
(require '[clojure.core.async :as a])

(def echo
  (petri/compile-net
   {:name        :echo
    :places      {:req {:environment true :schema :string} :resp {}}
    :transitions {:echo {:in [:req] :out :resp
                         :action (fn [{:keys [req]}] {:resp (str "hi " req)})}}}))

(def execution (petri/start echo {}))
(a/<!! (petri/inject! execution :req "there"))   ;; => true
(petri/snapshot execution)                       ;; => {:marking {:resp ["hi there"]} :in-flight? false}
(petri/drain! execution)
@execution                                       ;; => {:marking {:resp ["hi there"]} :reason :quiescent …}
```

`inject!` answers a promise channel: true once the value is in the marking,
false if the execution no longer takes injections. An execution's `:result`
is a promise channel of the result; on the JVM the execution can also be
dereferenced.

## Stepping from outside

`start` and `run` perform the actions themselves, in real time. With `step`
the net only says what to do: an action returns a request, whoever calls
`step` gets it done, and brings the answer in a later call.

```clojure
(def ask
  (petri/compile-net
   {:name        :ask
    :places      {:question {} :answer {} :unclear {}}
    :transitions {:ask {:in     [:question]
                        :out    [:xor :answer :unclear]
                        :action (fn [{:keys [question]}]
                                  (petri/request
                                   {:do :ask :text question}
                                   (fn [text]
                                     (if-let [n (parse-long text)]
                                       {:answer n}
                                       {:unclear text}))))}}}))

(def asked (petri/step (petri/initial ask {:question ["2+2?"]})))
(:requests asked)
;; => [{:id 0 :transition :ask :request {:do :ask :text "2+2?"}}]

(dissoc (petri/step (:state asked) {0 {:value "4"}}) :state)
;; => {:requests [] :marking {:answer [4]} :errors [] :complete? true :reason :quiescent}
```

`(petri/request data then)` calls `then` with the answer to get the outputs;
without `then` the answer is the outputs. An answer is `{:value v}` or
`{:error e}`. Answer any of the open requests, in any order; an id that is
not open, or no longer, throws. As with `run`, a failed firing does not keep
the run from completing: look at `:errors` before trusting `:complete?`.

`step` is pure if the actions are, so a run can be rebuilt from its initial
marking and its recorded answers: the same answers give the same ids. A net
with `:timing` or a `:timeout` also takes a clock reading,
`(petri/step state answers now)`, and says in `:wait-ms` when to step again
even without an answer.

Requests are for `step` only, and actions that answer later with a channel or
a promise are for `start` and `run` only; mixing them fails the firing.

## Observing

- `:events? true` adds every event to the result as data, such as
  `{:type :transition-started :transition :pay :consumed [...] :timestamp …}`;
  `:on-event f` receives them as they happen. The events and their order are
  libpetri's.
- `(petri/dot compiled)` returns Graphviz DOT source. Options: `:direction`,
  `:intervals?`, `:priority?`, `:clusters?`.

## Analysis

```clojure
(require '[robertluo.clj-petri.analysis :as analysis])

(analysis/liveness compiled {:marking {:order 1} :goals [:shipped :rejected]})
;; => {:goal-live? true :l4-live? false :complete? true :state-classes 4 …}

(analysis/verify compiled :deadlock-free {:marking {:order 1} :sinks [:shipped :rejected]})
;; => {:verdict :proven :method :state-space :states 4}
```

Analysis counts tokens rather than looking at values, and lets an action
write any branch of its output spec. It assumes that actions succeed: a
failed firing loses its tokens, so `:proven` holds for runs without errors.

- `liveness` asks whether a goal place (default: the net's `:terminals`)
  stays reachable from every reachable state, and whether every transition
  can always fire again. On a net with timing it builds the state class
  graph, in which a transition fires only if it can fire before every other
  one's deadline.
- `verify` proves or refutes `:deadlock-free`, `:terminates-at-sink`,
  `[:mutual-exclusion a b]`, `[:place-bound p n]`, `[:unreachable p …]` or
  `[:quiescent-count [p …] min max]`. It checks every reachable marking; a
  violation comes with a shortest counterexample of markings and
  transitions. On a net too large to enumerate, the last three of those
  properties are decided by coverability where the net allows it.
- `coverability` tells which places can grow without bound.

Environment places are analysed with `:environment-mode` `:ignore`,
`:always-available` or `[:bounded n]`.

## Composition

Subnets are net data too. `instance` copies one under a prefix, binding its
port places to the host's; `compose` merges instances into a host; `fuse`
merges places.

```clojure
(require '[robertluo.clj-petri.compose :as compose])

(def doubler
  {:name        :doubler
   :places      {:in {} :out {}}
   :transitions {:double {:in [:in] :out :out
                          :action (fn [{:keys [in]}] {:out (* 2 in)})}}})

(def pipeline
  (compose/compose {:name :pipeline :places {:source {} :middle {} :sink {}}}
                   (compose/instance doubler :d1 {:in :source :out :middle})
                   (compose/instance doubler :d2 {:in :middle :out :sink})))

(:marking (petri/run (petri/compile-net pipeline) {:source [3]}))
;; => {:sink [12]}
```

Instance places and transitions are namespaced (`:d1/double`), which DOT
draws as one cluster per instance. Actions keep using their own place names.

## Where it differs from libpetri

- A transition with no deadline has a truly infinite latest time. libpetri
  stands in 100 years, which drifts down each time another transition fires
  first, so some finite state class graphs never close there.
- `:concurrency` lets firings of one transition overlap. libpetri's executor
  never does. Its analysis puts no limit on them, and nor does this one
  unless the transition has a `:concurrency`, which may be 1.
- Transitions are ordered by name where libpetri uses declaration order: a
  map keeps none.

## Development

```sh
devenv shell                  # JDK 25, Clojure, node
clojure -X:test               # JVM tests
clojure -X:test:oracle        # plus the differential tests against libpetri (JDK 25)
clojure -M:cljs-test          # the .cljc tests on ClojureScript, under node
clojure -T:build jar          # build target/clj-petri-<version>.jar
```

The graph algorithms come from
[robertluo/digraph](https://github.com/robertluo/digraph). `docs/plan.md`
records the design decisions;
`docs/libpetri-runtime-semantics.md` and `docs/libpetri-analysis-semantics.md`
the semantics followed.

## License

MIT; see [LICENSE](LICENSE).
