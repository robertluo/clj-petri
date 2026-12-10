(ns robertluo.clj-petri.oracle
  "libpetri as an oracle: the same net data built as a libpetri net, and
  libpetri's answers in clj-petri's terms. Only the differential tests use
  it; it needs the :oracle alias and JDK 25."
  (:require
   [clojure.string])
  (:import
   [java.time Duration]
   [java.util.concurrent CompletableFuture]
   [org.libpetri.analysis EnvironmentAnalysisMode MarkingState MarkingState$Builder
    TimePetriNetAnalyzer TimePetriNetAnalyzer$LivenessResult]
   [org.libpetri.core Arc$In Arc$Inhibitor Arc$Out Arc$Read Arc$Reset EnvironmentPlace
    PetriNet PetriNet$Builder Place Timing Token Transition Transition$Builder TransitionAction
    TransitionContext]
   [org.libpetri.event EventStore NetEvent]
   [org.libpetri.smt SmtProperty SmtVerificationResult SmtVerificationResult$Verdict$Proven
    SmtVerificationResult$Verdict$Violated SmtVerifier]
   [java.util OptionalInt]
   [org.libpetri.runtime BitmapNetExecutor Marking]))

(set! *warn-on-reflection* true)

(defn- ->name ^String [k] (subs (str k) 1))

(defn- ->duration ^Duration [d]
  (if (instance? Duration d) d (Duration/ofMillis d)))

(defn- ->timing ^Timing [spec]
  (if (keyword? spec)
    (case spec
      :immediate     (Timing/immediate)
      :unconstrained (Timing/unconstrained))
    (let [[tag a b] spec]
      (case tag
        :delayed  (Timing/delayed (->duration a))
        :deadline (Timing/deadline (->duration a))
        :exact    (Timing/exact (->duration a))
        :window   (Timing/window (->duration a) (->duration b))))))

(defn- ->in-arc ^Arc$In [places arc]
  (if (keyword? arc)
    (Arc$In/one (places arc))
    (let [[tag a b] arc]
      (case tag
        :exactly  (Arc$In/exactly (int a) (places b))
        :at-least (Arc$In/atLeast (int a) (places b))
        :all      (Arc$In/all (places a))))))

(defn- ->out-arc ^Arc$Out [places spec]
  (if (keyword? spec)
    (Arc$Out/place (places spec))
    (let [[tag & args] spec
          children #(into-array Arc$Out (map (partial ->out-arc places) %))]
      (case tag
        :and     (Arc$Out/and ^Arc$Out/1 (children args))
        :xor     (Arc$Out/xor ^Arc$Out/1 (children args))
        :timeout (let [[after child] args]
                   (Arc$Out/timeout (->duration after) (->out-arc places child)))
        :forward (let [[from to] args]
                   (Arc$Out/forwardInput (places from) (places to)))))))

(def ^:private noop
  "An action that produces nothing: analysis never runs actions."
  (reify TransitionAction
    (execute [_ _] (CompletableFuture/completedFuture nil))))

(defn- ->transition ^Transition [places k {:keys [in out read inhibit reset timing priority action]}]
  (let [add (fn [b ctor add ks] (reduce (fn [b k] (add b (ctor (places k)))) b ks))
        ^Transition$Builder b
        (cond-> (Transition/builder (->name k))
          (seq in) (.inputs ^Arc$In/1 (into-array Arc$In (map (partial ->in-arc places) in)))
          out      (.outputs (->out-arc places out))
          timing   (.timing (->timing timing))
          priority (.priority (int priority))
          true     (.action (or action noop)))]
    (-> b
        (add #(Arc$Read. %) #(.readArc ^Transition$Builder %1 %2) read)
        (add #(Arc$Inhibitor. %) #(.inhibitorArc ^Transition$Builder %1 %2) inhibit)
        (add #(Arc$Reset. %) #(.resetArc ^Transition$Builder %1 %2) reset)
        (as-> ^Transition$Builder b (.build b)))))

(defn build
  "Net data as `{:net PetriNet :places {k Place} :transitions {k Transition}}`.
  Transitions are added in name order, as clj-petri breaks ties."
  [{:keys [name places transitions terminals]}]
  (let [places (into {} (map (fn [k] [k (Place/of (->name k) Object)])) (sort-by str (keys places)))
        ts     (into {} (map (fn [k] [k (->transition places k (transitions k))]))
                     (sort-by str (keys transitions)))
        b      (reduce (fn [^PetriNet$Builder b k] (.terminal b ^Place (places k)))
                       (-> (PetriNet/builder (->name name))
                           (.places ^Place/1 (into-array Place (vals places)))
                           (.transitions ^Transition/1
                                         (into-array Transition (map ts (sort-by str (keys ts))))))
                       terminals)]
    {:net (.build ^PetriNet$Builder b) :places places :transitions ts}))

(defn- ->marking ^MarkingState [places marking]
  (let [^MarkingState$Builder b (MarkingState/builder)]
    (doseq [[k v] marking]
      (.tokens b ^Place (places k) (int (if (sequential? v) (count v) v))))
    (.build b)))

(defn- ->env-mode ^EnvironmentAnalysisMode [mode]
  (if (keyword? mode)
    (case mode
      :ignore           (EnvironmentAnalysisMode/ignore)
      :always-available (EnvironmentAnalysisMode/alwaysAvailable))
    (let [[tag a] mode]
      (case tag
        :bounded (EnvironmentAnalysisMode/bounded (int a))))))

(defn liveness
  "libpetri's liveness answer for net data, as
  `{:goal-live? :l4-live? :complete? :state-classes}`."
  [net-data {:keys [marking goals max-classes environment-mode]
             :or   {environment-mode :ignore max-classes 100000}}]
  (let [{:keys [net places]} (build net-data)
        goals (or goals (:terminals net-data))
        env   (into-array EnvironmentPlace
                          (keep (fn [[k {:keys [environment]}]]
                                  (when environment (EnvironmentPlace/of (places k))))
                                (:places net-data)))
        ^TimePetriNetAnalyzer$LivenessResult r
        (-> (TimePetriNetAnalyzer/forNet ^PetriNet net)
            (.initialMarking (->marking places marking))
            (.goalPlaces ^Place/1 (into-array Place (map places goals)))
            (.environmentPlaces ^EnvironmentPlace/1 env)
            (.environmentMode (->env-mode environment-mode))
            (.maxClasses (int max-classes))
            (.build)
            (.analyze))]
    {:goal-live?    (.isGoalLive r)
     :l4-live?      (.isL4Live r)
     :complete?     (.isComplete r)
     :state-classes (.size (.stateClassGraph r))}))

;;; Running

(defn- kebab [^String s]
  (-> s (clojure.string/replace #"([a-z0-9])([A-Z])" "$1-$2") clojure.string/lower-case))

(defn- field [^NetEvent e ^String name]
  (some (fn [^java.lang.reflect.RecordComponent rc]
          (when (= name (.getName rc)) (.invoke (.getAccessor rc) e (object-array 0))))
        (.getRecordComponents (class e))))

(defn- ->event
  "A libpetri event as `[type transition place]`, names as keywords."
  [^NetEvent e]
  (let [kw #(some-> % keyword)]
    [(keyword (kebab (.getSimpleName (class e))))
     (kw (field e "transitionName"))
     (kw (field e "placeName"))]))

(defn libpetri-action
  "A libpetri action calling `(f inputs)` with inputs as clj-petri hands
  them to an action, and writing the `[[place value] ...]` it returns."
  [places {:keys [in read]} f]
  (reify TransitionAction
    (execute [_ ctx]
      (let [^TransitionContext ctx ctx
            inputs (merge
                    (into {} (for [arc in
                                   :let [p (if (keyword? arc) arc (peek arc))
                                         vs (vec (.inputs ctx ^Place (places p)))]]
                               [p (if (keyword? arc) (first vs) vs)]))
                    (into {} (for [p read] [p (.read ctx ^Place (places p))])))]
        (doseq [[p v] (f inputs)]
          (.output ctx ^Place (places p) v))
        (CompletableFuture/completedFuture nil)))))

(defn run
  "Runs net data in libpetri from `marking` (place -> values), each
  transition's action being `(actions k)`, a function from inputs to
  `[[place value] ...]`. Returns `{:marking :reason :events}`, events as
  `[type transition place]` with log messages left out."
  [net-data marking actions]
  (let [places  (into {} (map (fn [k] [k (Place/of (->name k) Object)])) (sort-by str (keys (:places net-data))))
        data    (update net-data :transitions
                        (fn [ts] (into {} (for [[k t] ts]
                                            [k (assoc t :action (libpetri-action places t (actions k)))]))))
        {:keys [net]} (build data)
        store   (EventStore/inMemory)
        initial (into {} (for [[k vs] marking :when (seq vs)]
                           [(places k) (mapv #(Token/of %) vs)]))
        exec    (-> (BitmapNetExecutor/builder ^PetriNet net ^java.util.Map initial)
                    (.eventStore store)
                    (.build))
        ^Marking m (.run exec)
        names   (into {} (map (fn [[k ^Place p]] [(.name p) k])) places)]
    {:marking (into {} (for [[n tokens] (.snapshot m) :when (seq tokens)]
                         [(names n) (mapv #(.value ^Token %) tokens)]))
     :reason  (keyword (clojure.string/lower-case (.name (.terminationReason exec))))
     :events  (vec (remove (comp #{:log-message} first) (map ->event (.events store))))}))

;;; Verification

(defn- ->property ^SmtProperty [places property]
  (let [[tag & args] (if (keyword? property) [property] property)
        p places]
    (case tag
      :deadlock-free      (SmtProperty/deadlockFree)
      :terminates-at-sink (SmtProperty/terminatesAtSink)
      :mutual-exclusion   (let [[a b] args] (SmtProperty/mutualExclusion (p a) (p b)))
      :place-bound        (let [[a n] args] (SmtProperty/placeBound (p a) (int n)))
      :unreachable        (SmtProperty/unreachable (set (map p args)))
      :quiescent-count    (let [[ks lo hi] args]
                            (SmtProperty/quiescentCount
                             ^java.util.Collection (mapv p ks) (int lo)
                             (if hi (OptionalInt/of (int hi)) (OptionalInt/empty)))))))

(defn verify
  "libpetri's verdict on `property` for net data, as `{:verdict :route
  :transitions :markings}`; the counterexample only when violated."
  [net-data property {:keys [marking sinks]}]
  (let [{:keys [net places]} (build net-data)
        names (into {} (map (fn [[k ^Place p]] [(.name p) k])) places)
        sinks (or sinks (:terminals net-data))
        ^SmtVerifier v (cond-> (-> (SmtVerifier/forNet ^PetriNet net)
                                   (.initialMarking (->marking places marking))
                                   (.property (->property places property)))
                         (seq sinks) (.sinkPlaces ^Place/1 (into-array Place (map places sinks))))
        ^SmtVerificationResult r (.verify v)
        verdict (.verdict r)]
    (cond-> {:verdict (condp instance? verdict
                        SmtVerificationResult$Verdict$Proven   :proven
                        SmtVerificationResult$Verdict$Violated :violated
                        :unknown)
             :route   (str (.route r))}
      (instance? SmtVerificationResult$Verdict$Violated verdict)
      (assoc :transitions (mapv keyword (.counterexampleTransitions r))
             :markings (mapv (fn [^MarkingState m]
                               (into {} (for [[^Place p n] (.asMap m)] [(get names (.name p) (keyword (.name p))) n])))
                             (.counterexampleTrace r))))))
