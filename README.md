# clj-petri

A Clojure wrapper for [libpetri](https://github.com/debe/libpetri), a Coloured
Time Petri Net engine for Java. Describe nets as plain data, run them with
ordinary Clojure functions as transition actions, get Clojure data back, and
analyse them for liveness and safety.

## Requirements

- JDK 25 (libpetri needs it).
- Optional: [Z3](https://github.com/Z3Prover/z3) on `PATH` (or named by
  `LIBPETRI_Z3`) for SMT verification.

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
;; => {:marking   {:shipped [1] :rejected [{:id 2 :total 500}]}
;;     :reason    :quiescent
;;     :complete? true
;;     :errors    []}
```

## Net data

A net is a map of `:name`, `:places`, `:transitions` and optional
`:terminals`: places where the run stops as soon as any of them holds a
token. Analysis uses terminals as default goals and sinks. Its shape is the malli schema `robertluo.clj-petri.schema/Net`;
`compile-net` validates it and throws `ex-info` with readable `:errors`.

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
| `:in` | input arcs: `:p` (one token), `[:exactly n :p]`, `[:at-least n :p]`, `[:all :p]` |
| `:out` | output spec: `:p`, `[:and spec…]`, `[:xor spec…]`, `[:timeout ms spec]`, `[:forward :from :to]` |
| `:read`, `:inhibit`, `:reset` | vectors of places |
| `:timing` | `:immediate`, `:unconstrained`, `[:delayed ms]`, `[:deadline ms]`, `[:exact ms]`, `[:window from to]` |
| `:priority` | integer |
| `:action` | `(fn [inputs] outputs)`, or an `org.libpetri.core.TransitionAction` |
| `:doc` | description |

libpetri checks some output structures itself: `:forward` only inside a
`:timeout`, and no `:xor` inside a `:timeout`.

## Actions

An action receives a map of input place → value (a vector for `:exactly`,
`:at-least` and `:all` arcs; read arcs included) and returns a map of output
place → value, or `nil`. A plain collection is one token; use
`(petri/tokens [a b])` for several. All outputs are checked against place
schemas before any is written.

libpetri calls actions on its orchestrator thread, so slow work should return
a `CompletableFuture` of the outputs map. A transition with outputs needs an
action. A failing action loses the tokens it consumed; the failure is
reported in the result's `:errors`.

## Running

```clojure
(petri/run compiled marking)
(petri/run compiled marking {:timeout 1000 :events? true})
```

`:reason` says why the run stopped; only `:complete? true` means the marking
is final. With `:timeout`, a run still going is stopped and its partial result
returned with `:timed-out? true`.

Nets with environment places keep running until drained or closed:

```clojure
(def echo
  (petri/compile-net
   {:name        :echo
    :places      {:req {:environment true :schema :string} :resp {}}
    :transitions {:echo {:in [:req] :out :resp
                         :action (fn [{:keys [req]}] {:resp (str "hi " req)})}}}))

(def execution (petri/start echo {}))
@(petri/inject! execution :req "there")   ;; => true
(petri/snapshot execution)                ;; => {:marking {:resp ["hi there"]} :in-flight? false}
(petri/drain! execution)
@execution                                ;; => {:marking {:resp ["hi there"]} :reason :quiescent …}
```

## Observing

- `:events? true` adds every event to the result as data, such as
  `{:type :transition-started :transition :pay :consumed [...] :timestamp …}`;
  `:on-event f` receives them as they happen.
- `(petri/dot compiled)` returns Graphviz DOT source. Options: `:direction`,
  `:types?`, `:intervals?`, `:priority?`, `:clusters`.

## Analysis

```clojure
(require '[robertluo.clj-petri.analysis :as analysis])

(analysis/liveness compiled {:marking {:order 1} :goals [:shipped :rejected]})
;; => {:goal-live? true :l4-live? false :complete? true …}

(analysis/verify compiled :deadlock-free {:marking {:order 1} :sinks [:shipped :rejected]})
;; => {:verdict :proven …}
```

`liveness` explores the timed state space toward goal places (default: the
net's `:terminals`). `verify` needs Z3 and proves or refutes `:deadlock-free`,
`:terminates-at-sink`, `[:mutual-exclusion a b]`, `[:place-bound p n]`,
`[:unreachable p …]` or `[:quiescent-count [p …] min max]`; a violation comes
with a counterexample of markings and transitions. Both count tokens rather
than looking at values.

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

## Development

```sh
devenv shell              # JDK 25, Clojure, Z3
clojure -X:test           # run the tests
clojure -T:build jar      # build target/clj-petri-<version>.jar
```

`docs/plan.md` records the design decisions.

## License

MIT; see [LICENSE](LICENSE).
