(ns robertluo.clj-petri
  "Coloured Time Petri Nets as data, for Clojure and ClojureScript.

  A net is a map (see `robertluo.clj-petri.schema`); `compile-net` checks
  it, `start` and `run` execute it with ordinary functions as transition
  actions, and the results are data. The semantics follow libpetri's
  specification (https://github.com/debe/libpetri), which the differential
  tests hold this engine to."
  (:require
   [clojure.core.async :as a]
   [robertluo.clj-petri.async :as async]
   [robertluo.clj-petri.graphviz :as graphviz]
   [robertluo.clj-petri.engine :as engine]
   [robertluo.clj-petri.net :as net]
   [robertluo.clj-petri.runtime :as runtime]
   [robertluo.clj-petri.schema :as schema]
   [robertluo.clj-petri.stepper :as stepper]))

(defn compile-net
  "Checks net data and compiles it for `start`, `run`, `dot` and the
  analysis. Throws `ex-info` \"Invalid net data\" with `:errors` when the
  data is malformed or breaks a structural rule. See
  `robertluo.clj-petri.net/compile-net` for what it returns."
  [net-data]
  (net/compile-net net-data))

(defn tokens
  "Marks `values` as several tokens for one output place, in the map an
  action returns: `{:out (tokens [1 2 3])}`. A plain collection is a single
  token."
  [values]
  (engine/->Tokens (vec values)))

;;; Running

(defn- initial-marking [{:keys [places check!]} marking]
  (when-let [explanation (schema/explain-marking marking)]
    (throw (ex-info "Invalid marking"
                    {:errors (schema/humanize explanation) :marking marking})))
  (into {}
        (map (fn [[k values]]
               (when-not (contains? places k)
                 (throw (ex-info "Marking refers to an unknown place" {:place k})))
               (check! k values)
               [k (vec values)]))
        marking))

(defn- check-net!
  "Only a compiled net runs, and a transition with an output spec needs an
  action to produce its outputs (libpetri's CORE-043)."
  [{:keys [order transitions check!] :as net}]
  (when-not check!
    (throw (ex-info "Not a compiled net: pass the net data through compile-net first"
                    {:net (:name net)})))
  (when-let [k (first (filter #(let [t (transitions %)] (and (:out t) (not (:action t)))) order))]
    (throw (ex-info (str "Transition " k " declares outputs but has no action to produce them")
                    {:transition k}))))

#?(:clj
   (defrecord Execution [net mailbox wake control view result]
     clojure.lang.IDeref
     (deref [_] (a/<!! result))
     clojure.lang.IBlockingDeref
     (deref [_ timeout-ms timeout-val]
       (let [[v port] (a/alts!! [result (a/timeout timeout-ms)])]
         (if (= port result) v timeout-val)))))

(defn start
  "Starts a compiled net from `marking`, a map of place keyword -> token
  values. Returns an execution; its `:result` is a promise channel of the
  result map, and on the JVM it can be dereferenced, with an optional
  timeout, for the same map:

   - `:marking`   the final marking, place keyword -> token values
   - `:reason`    why the run stopped: `:quiescent`, `:terminal` or
                  `:closed`
   - `:complete?` true for `:quiescent` and `:terminal`; otherwise the
                  marking is partial
   - `:errors`    `[{:transition k :id id :error e}]` for failed firings,
                  whose consumed tokens are lost; `:id` numbers the firings
                  of the run from 0
   - `:events`    with `:events? true`, every event as data

  Options:
   - `:events?`   keep the run's events for the result
   - `:on-event`  `(fn [event])` called with each event as it happens, on
                  the driver: keep it fast
   - `:tolerance` milliseconds a `:deadline` or `:window` transition may run
                  late before it is disarmed (default 5)

  A net with environment places (`:environment true`) keeps running,
  waiting for `inject!`, until `drain!` or `close!`."
  ([net marking] (start net marking {}))
  ([net marking opts]
   (check-net! net)
   (let [execution (runtime/start net (initial-marking net marking) opts)]
     #?(:clj (map->Execution execution) :cljs execution))))

(defn inject!
  "Puts `value` into environment place `k` of a running execution. Returns a
  promise channel that delivers true once the value is in the marking, or
  false when the execution is draining, closed or finished. Throws when `k`
  is not an environment place or `value` fails the place's `:schema`."
  [{:keys [net] :as execution} k value]
  (when-not (contains? (:environment net) k)
    (throw (ex-info "Not an environment place" {:place k})))
  ((:check! net) k [value])
  (runtime/inject! execution k value))

(defn snapshot
  "Point-in-time view of a running execution:
  `{:marking {place [values]} :in-flight? bool}`. A snapshot taken while an
  action is in flight is not a safe restore point."
  [execution]
  (runtime/snapshot execution))

(defn drain!
  "Graceful shutdown: refuses new injections, takes the queued ones, and
  lets the execution finish once quiescent."
  [execution]
  (runtime/drain! execution))

(defn close!
  "Immediate shutdown: refuses new injections and drops queued ones; actions
  in flight still finish."
  [execution]
  (runtime/close! execution))

(defn run
  "Runs a compiled net from `marking` to the end. On the JVM it blocks and
  returns the result map described in `start`; in ClojureScript it returns
  a promise channel of it.

  Options: those of `start`, plus
   - `:timeout` milliseconds to wait. On expiry the run is stopped without
     waiting for actions in flight, and the partial result is returned with
     `:timed-out? true`.

  Without a timeout, a net with environment places runs until someone calls
  `drain!` or `close!` on it; use `start` for those."
  ([net marking] (run net marking {}))
  ([net marking {:keys [timeout] :as opts}]
   (let [execution (start net marking opts)
         result    (:result execution)
         finish    (fn [[v port]]
                     (if (= port result)
                       v
                       (do (runtime/terminate! execution)
                           [:timed-out])))]
     #?(:clj  (if-not timeout
                (a/<!! result)
                (let [v (finish (a/alts!! [result (a/timeout timeout)]))]
                  (if (= [:timed-out] v) (assoc (a/<!! result) :timed-out? true) v)))
        :cljs (if-not timeout
                result
                (a/go (let [v (finish (a/alts! [result (a/timeout timeout)]))]
                        (if (= [:timed-out] v) (assoc (a/<! result) :timed-out? true) v))))))))

;;; Stepping

(defn request
  "What an action returns to have its work done outside the net: `data` says
  what to do, in whatever form the one who does it understands. Only `step`
  hands requests out; under `start` and `run` the firing fails.

  `then`, `(fn [answer] outputs)`, turns the answer into the action's
  outputs; without it the answer is the outputs."
  ([data] (request data nil))
  ([data then] (async/->Request data then)))

(defn initial
  "The state of a new run of compiled net `net` from `marking`, for `step`.
  Nothing has run yet.

  Options: `:tolerance`, as in `start`."
  ([net marking] (initial net marking {}))
  ([net marking opts]
   (check-net! net)
   (stepper/initial net (initial-marking net marking) opts)))

(defn step
  "Advances a run as far as it goes without another answer. Pure as long as
  the net's actions are: nothing waits and no clock is read.

  `state` comes from `initial`, or is the `:state` of an earlier step.
  `answers` maps the ids of open requests, any of them, to `{:value answer}`
  or `{:error e}`; they are taken in id order. An id that is not open throws,
  and so does any other kind of answer. `now` is a clock reading in
  milliseconds that never goes back; a net with `:timing` or a `:timeout`
  needs it, any other ignores it.

  Returns a map:

   - `:state`     what the next `step` takes
   - `:requests`  every open request, oldest first, as
                  `{:id :transition :request}`, the last being its data.
                  Ids number every firing of the run, so those of requests
                  may have gaps
   - `:marking`   the marking, place keyword -> token values
   - `:errors`    every failed firing of the run so far, as in `start`;
                  `:id` is that of the request, if it made one
   - `:reason`    `:quiescent` or `:terminal` once the run has ended, else
                  absent. Requests still open then are dropped
   - `:complete?` has the run ended? As in `run`, failed firings do not
                  count against it: look at `:errors` too
   - `:wait-ms`   when present, step again after this many milliseconds even
                  if no answer has come

  The same net, marking, answers and clock readings give the same ids and
  equal results, but for the exceptions in `:errors`, which are made anew;
  so a run can be rebuilt by replaying its answers.

  A request still open at the end of its `:timeout` expires at the first
  step from then on that does not answer it.

  Environment places take no injections here. A net that can go on firing
  for ever without a request or a delay never returns."
  ([state] (step state {}))
  ([state answers] (step state answers nil))
  ([state answers now] (stepper/step state answers now)))

;;; Export

(defn dot
  "Graphviz DOT source for a compiled net; see `robertluo.clj-petri.graphviz/dot`
  for the options."
  ([net] (graphviz/dot net))
  ([net opts] (graphviz/dot net opts)))
