(ns robertluo.clj-petri.analysis
  "Static analysis of compiled nets (see `robertluo.clj-petri/compile-net`).

   - `liveness` explores the timed state class graph: can the net always reach
     a goal place, and is every transition live?
   - `verify` proves or refutes a safety property with the Z3 SMT solver,
     which must be installed (`z3` on PATH, or `LIBPETRI_Z3` naming it); see
     `z3-available?`.

  Both work on token counts, not values: an analysis marking is place keyword
  -> count, and a vector of values counts as its length, so a marking given
  to `robertluo.clj-petri/run` works here too.

  Places marked `:environment true` are treated as environment places; how
  they behave is set by `:environment-mode`:

   - `:ignore` (default) standard semantics
   - `:always-available` the environment always provides tokens
   - `[:bounded n]` up to n tokens are available
   - `[:arrivals max]`, `[:arrivals min max]` tokens arrive over time
     (`verify` only; `liveness` rejects it)"
  (:import
   [java.time Duration]
   [java.util OptionalInt]
   [org.libpetri.analysis EnvironmentAnalysisMode MarkingState MarkingState$Builder
    TimePetriNetAnalyzer
    TimePetriNetAnalyzer$LivenessResult]
   [org.libpetri.core EnvironmentPlace Place]
   [org.libpetri.smt SmtProperty SmtVerificationResult SmtVerificationResult$Verdict$Proven
    SmtVerificationResult$Verdict$Unknown SmtVerificationResult$Verdict$Violated SmtVerifier]))

(set! *warn-on-reflection* true)

(defn z3-available?
  "True when libpetri can find a usable Z3 for `verify`."
  []
  (SmtVerifier/z3Available))

;;; Shared conversions

(defn- place [compiled k]
  (or ((:places compiled) k)
      (throw (ex-info "Unknown place" {:place k}))))

(defn- places-array ^Place/1 [compiled ks]
  (into-array Place (map (partial place compiled) ks)))

(defn- ->marking-state ^MarkingState [compiled marking]
  (let [^MarkingState$Builder b (MarkingState/builder)]
    (doseq [[k v] marking]
      (.tokens b ^Place (place compiled k) (int (if (sequential? v) (count v) v))))
    (.build b)))

(defn- marking-state->data [compiled ^MarkingState state]
  (let [names (into {} (map (fn [[k ^Place p]] [(.name p) k])) (:places compiled))]
    (into {}
          (map (fn [[^Place p n]] [(get names (.name p) (.name p)) n]))
          (.asMap state))))

(defn- ->env-mode ^EnvironmentAnalysisMode [mode]
  (if (keyword? mode)
    (case mode
      :ignore           (EnvironmentAnalysisMode/ignore)
      :always-available (EnvironmentAnalysisMode/alwaysAvailable))
    (let [[tag a b] mode]
      (case tag
        :bounded  (EnvironmentAnalysisMode/bounded (int a))
        :arrivals (if b
                    (EnvironmentAnalysisMode/arrivals (int a) (int b))
                    (EnvironmentAnalysisMode/arrivals (int a)))))))

(defn- env-places ^EnvironmentPlace/1 [compiled]
  (into-array EnvironmentPlace
              (keep (fn [[k {:keys [environment]}]]
                      (when environment (EnvironmentPlace/of (place compiled k))))
                    (get-in compiled [:data :places]))))

;;; Liveness

(def ^:private default-max-classes 100000)

(defn- run-with-stack
  "Calls `f` on a fresh platform thread with a `stack-bytes` stack and
  returns its result, rethrowing anything it throws. libpetri's SCC search
  recurses once per state class, which a default-sized stack cannot hold
  for a long chain of classes."
  [stack-bytes f]
  (let [result (promise)
        t      (Thread. nil
                        (fn []
                          (deliver result
                                   (try [:ok (f)]
                                        (catch Throwable e [:error e]))))
                        "clj-petri-liveness"
                        (long stack-bytes))]
    (.start t)
    (let [[tag v] @result]
      (if (= tag :ok) v (throw v)))))

(defn- stack-bytes
  "Stack for analysing up to `max-classes` state classes: about 80 bytes a
  class is used, so 1 KiB leaves ample headroom."
  [max-classes]
  (max (* 64 1024 1024) (* 1024 (long max-classes))))

(defn liveness
  "Analyses liveness of a compiled net from an initial marking.

  Options:
   - `:marking`          place keyword -> token count (default empty)
   - `:goals`            place keywords to reach (default the net's
                         `:terminals`; at least one is required)
   - `:max-classes`      state class budget (default 100000)
   - `:environment-mode` see the namespace doc; `[:arrivals ...]` is not
                         supported here

  The analysis runs on its own thread, with a stack sized for
  `:max-classes`.

  Returns:
   - `:goal-live?`    from every reachable state a goal can still be reached
   - `:l4-live?`      every transition can always fire again
   - `:complete?`     the whole state space was explored within budget;
                      otherwise the answers are not conclusive
   - `:state-classes`, `:sccs`, `:terminal-sccs` counts
   - `:report`        libpetri's text report
   - `:result`        the `TimePetriNetAnalyzer$LivenessResult`"
  ([compiled] (liveness compiled {}))
  ([compiled {:keys [marking goals max-classes environment-mode]
              :or   {environment-mode :ignore}}]
   (let [goals       (or goals (get-in compiled [:data :terminals]))
         max-classes (or max-classes default-max-classes)
         _           (when (empty? goals)
                       (throw (ex-info "liveness needs :goals, or :terminals in the net" {})))
         _           (when (and (vector? environment-mode)
                                (= :arrivals (first environment-mode)))
                       (throw (ex-info "liveness does not support :arrivals environment mode; use verify, or :bounded"
                                       {:environment-mode environment-mode})))
         analyzer    (-> (TimePetriNetAnalyzer/forNet (:net compiled))
                         (.initialMarking (->marking-state compiled marking))
                         (.goalPlaces (places-array compiled goals))
                         (.environmentPlaces (env-places compiled))
                         (.environmentMode (->env-mode environment-mode))
                         (.maxClasses (int max-classes))
                         (.build))
         ^TimePetriNetAnalyzer$LivenessResult r
         (try
           (run-with-stack (stack-bytes max-classes) #(.analyze analyzer))
           (catch StackOverflowError e
             (throw (ex-info "liveness ran out of stack; lower :max-classes"
                             {:max-classes max-classes} e))))]
     {:goal-live?    (.isGoalLive r)
      :l4-live?      (.isL4Live r)
      :complete?     (.isComplete r)
      :state-classes (.size (.stateClassGraph r))
      :sccs          (count (.allSCCs r))
      :terminal-sccs (count (.terminalSCCs r))
      :report        (.report r)
      :result        r})))

;;; SMT verification

(defn- ->property ^SmtProperty [compiled property]
  (if (instance? SmtProperty property)
    property
    (let [[tag & args] (if (keyword? property) [property] property)
          p            (partial place compiled)]
      (case tag
        :deadlock-free      (SmtProperty/deadlockFree)
        :terminates-at-sink (SmtProperty/terminatesAtSink)
        :mutual-exclusion   (let [[a b] args] (SmtProperty/mutualExclusion (p a) (p b)))
        :place-bound        (let [[a n] args] (SmtProperty/placeBound (p a) (int n)))
        :unreachable        (SmtProperty/unreachable (set (map p args)))
        :quiescent-count    (let [[ks lo hi] args]
                              (SmtProperty/quiescentCount
                               ^java.util.Collection (mapv p ks)
                               (int lo)
                               (if hi (OptionalInt/of (int hi)) (OptionalInt/empty))))))))

(defn- ->verdict [compiled ^SmtVerificationResult r]
  (let [v (.verdict r)]
    (condp instance? v
      SmtVerificationResult$Verdict$Proven
      {:verdict :proven
       :method  (.method ^SmtVerificationResult$Verdict$Proven v)}

      SmtVerificationResult$Verdict$Violated
      (let [tnames (into {} (map (fn [k] [(subs (str k) 1) k])) (keys (:transitions compiled)))]
        {:verdict        :violated
         :counterexample {:markings    (mapv (partial marking-state->data compiled)
                                             (.counterexampleTrace r))
                          :transitions (mapv #(get tnames % %) (.counterexampleTransitions r))
                          :confirmed?  (.counterexampleConfirmed r)}})

      SmtVerificationResult$Verdict$Unknown
      {:verdict :unknown
       :reason  (.reason ^SmtVerificationResult$Verdict$Unknown v)})))

(defn verify
  "Proves or refutes a safety property with Z3. Needs Z3; see
  `z3-available?`.

  `property` is one of:
   - `:deadlock-free`       no reachable dead marking strands a token outside
                            the sinks
   - `:terminates-at-sink`  every dead marking has a sink marked
   - `[:mutual-exclusion a b]` places a and b are never marked together
   - `[:place-bound p n]`   place p never holds more than n tokens
   - `[:unreachable p ...]` the places are never all marked together
   - `[:quiescent-count [p ...] min max?]` at quiescence the places hold
                            between min and max tokens (max optional)
   - any `org.libpetri.smt.SmtProperty`

  Options:
   - `:marking`          place keyword -> token count (default empty)
   - `:sinks`            places where tokens may rest (default the net's
                         `:terminals`)
   - `:timeout`          milliseconds for the solver
   - `:environment-mode` see the namespace doc

  Returns `:verdict` (`:proven`, `:violated` or `:unknown`) with `:method`
  when proven, `:counterexample` `{:markings :transitions :confirmed?}` when
  violated, or `:reason` when unknown; plus `:report`, `:elapsed` and
  `:result`, the `SmtVerificationResult`."
  ([compiled property] (verify compiled property {}))
  ([compiled property {:keys [marking sinks timeout environment-mode]
                       :or   {environment-mode :ignore}}]
   (let [sinks (or sinks (get-in compiled [:data :terminals]))
         ^SmtVerifier v
         (cond-> (SmtVerifier/forNet (:net compiled))
           true         (.initialMarking (->marking-state compiled marking))
           true         (.property (->property compiled property))
           true         (.environmentPlaces (env-places compiled))
           true         (.environmentMode (->env-mode environment-mode))
           (seq sinks)  (.sinkPlaces (places-array compiled sinks))
           timeout      (.timeout (Duration/ofMillis timeout)))
         r (.verify v)]
     (assoc (->verdict compiled r)
            :report  (.report r)
            :elapsed (.elapsed r)
            :result  r))))
