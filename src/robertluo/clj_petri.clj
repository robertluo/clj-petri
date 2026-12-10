(ns robertluo.clj-petri
  "Clojure wrapper for libpetri (https://github.com/debe/libpetri),
  a Coloured Time Petri Net engine for Java.

  Nets are plain data; see `robertluo.clj-petri.schema` for their shape and
  `compile-net` to turn them into libpetri objects."
  (:require
   [clojure.string :as str]
   [robertluo.clj-petri.action :as action]
   [robertluo.clj-petri.event :as event]
   [robertluo.clj-petri.schema :as schema])
  (:import
   [java.time Duration]
   [java.util Map]
   [java.util.concurrent CompletableFuture]
   [org.libpetri.core Arc$In Arc$Inhibitor Arc$Out Arc$Read Arc$Reset
    EnvironmentPlace PetriNet PetriNet$Builder Place Timing Token Transition
    Transition$Builder TransitionAction]
   [org.libpetri.event EventStore]
   [org.libpetri.export DotExporter ExportConfig ExportConfig$ClusterSource]
   [org.libpetri.export.graph RankDir]
   [org.libpetri.runtime ActionFailureHandler BitmapNetExecutor Marking
    SnapshotResult TerminationReason]))

(set! *warn-on-reflection* true)

(defn- ->name
  "libpetri name for a keyword: `:order` -> \"order\", `:a/b` -> \"a/b\"."
  ^String [k]
  (if (keyword? k) (subs (str k) 1) (str k)))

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
          children   #(into-array Arc$Out (map (partial ->out-arc places) %))]
      (case tag
        :and     (Arc$Out/and ^Arc$Out/1 (children args))
        :xor     (Arc$Out/xor ^Arc$Out/1 (children args))
        :timeout (let [[after child] args]
                   (Arc$Out/timeout (->duration after) (->out-arc places child)))
        :forward (let [[from to] args]
                   (Arc$Out/forwardInput (places from) (places to)))))))

(defn- ->transition
  ^Transition [places check! k {:keys [in out read inhibit reset timing priority action] :as t}]
  (let [action   (if (fn? action) (action/->action k t places check! action) action)
        add-arcs (fn [b ctor add ks]
                   (reduce (fn [b k] (add b (ctor (places k)))) b ks))
        ^Transition$Builder b
        (cond-> (Transition/builder (->name k))
          (seq in) (.inputs ^Arc$In/1 (into-array Arc$In (map (partial ->in-arc places) in)))
          out      (.outputs (->out-arc places out))
          timing   (.timing (->timing timing))
          priority (.priority (int priority))
          action   (.action ^TransitionAction action))]
    (-> b
        (add-arcs #(Arc$Read. %) #(.readArc ^Transition$Builder %1 %2) read)
        (add-arcs #(Arc$Inhibitor. %) #(.inhibitorArc ^Transition$Builder %1 %2) inhibit)
        (add-arcs #(Arc$Reset. %) #(.resetArc ^Transition$Builder %1 %2) reset)
        (as-> ^Transition$Builder b (.build b)))))

(defn compile-net
  "Compiles net data (see `robertluo.clj-petri.schema/Net`) into libpetri
  objects. Returns a map of:

   - `:net`         the `org.libpetri.core.PetriNet`
   - `:places`      place keyword -> `org.libpetri.core.Place`
   - `:transitions` transition keyword -> `org.libpetri.core.Transition`
   - `:data`        the net data it was compiled from
   - `:check!`      `(fn [place-key values])`, throws when values fail the
                    place's `:schema`

  Function actions are wrapped as described in `robertluo.clj-petri.action`.

  Throws `ex-info` with `:errors` (humanized) and `:explain` when the data is
  invalid."
  [net-data]
  (when-let [explanation (schema/explain net-data)]
    (throw (ex-info "Invalid net data"
                    {:errors  (schema/humanize explanation)
                     :explain explanation})))
  (let [{:keys [name places transitions terminals]} net-data
        places      (into {} (map (fn [k] [k (Place/of (->name k) Object)]))
                          (keys places))
        check!      (schema/value-checker (:places net-data))
        transitions (into {} (map (fn [[k t]] [k (->transition places check! k t)]))
                          transitions)
        builder     (reduce (fn [^PetriNet$Builder b k] (.terminal b ^Place (places k)))
                            (-> (PetriNet/builder (->name name))
                                (.places ^Place/1 (into-array Place (vals places)))
                                (.transitions ^Transition/1 (into-array Transition (vals transitions))))
                            terminals)]
    {:net         (.build ^PetriNet$Builder builder)
     :places      places
     :transitions transitions
     :data        net-data
     :check!      check!}))

;;; Running

(defn tokens
  "Marks `values` as several tokens for one output place, for use in the map
  an action returns: `{:out (tokens [1 2 3])}`. A plain collection is a single
  token."
  [values]
  (action/tokens values))

(defn- ->reason [^TerminationReason reason]
  (keyword (str/lower-case (.name reason))))

(defn- by-name
  "libpetri name -> keyword, for a map of keyword -> place or transition."
  [m]
  (into {} (map (fn [k] [(->name k) k])) (keys m)))

(defn- marking->data
  "Marking data from libpetri's name-keyed snapshot form. Names the net does
  not declare stay strings."
  [names ^Map snapshot]
  (into {}
        (map (fn [[name tokens]]
               [(get names name name) (mapv #(.value ^Token %) tokens)]))
        snapshot))

(defn- initial-tokens
  ^Map [{:keys [places check!]} marking]
  (when-let [explanation (schema/explain-marking marking)]
    (throw (ex-info "Invalid marking"
                    {:errors (schema/humanize explanation) :marking marking})))
  (into {}
        (map (fn [[k values]]
               (let [p (or (places k)
                           (throw (ex-info "Marking refers to an unknown place"
                                           {:place k})))]
                 (check! k values)
                 [p (mapv #(Token/of %) values)])))
        marking))

(defrecord Execution [compiled ^BitmapNetExecutor executor env-places errors
                      events ^CompletableFuture result]
  clojure.lang.IDeref
  (deref [_] (deref result))
  clojure.lang.IBlockingDeref
  (deref [_ timeout-ms timeout-val] (deref result timeout-ms timeout-val)))

(defn- result-map [{:keys [compiled ^BitmapNetExecutor executor errors events]} ^Marking marking]
  (let [reason (.terminationReason executor)]
    (cond-> {:marking   (marking->data (by-name (:places compiled)) (.snapshot marking))
             :reason    (->reason reason)
             :complete? (.isComplete reason)
             :errors    @errors}
      events (assoc :events (events)))))

(defn- event-converter [compiled]
  (partial event/->data (by-name (:places compiled)) (by-name (:transitions compiled))))

(defn start
  "Starts running a compiled net (see `compile-net`) from `marking`, a map of
  place keyword -> token values, on a new virtual thread.

  Returns an execution. Deref it, with an optional timeout, for the result:

   - `:marking`   the final marking, place keyword -> token values
   - `:reason`    why the run stopped: `:quiescent`, `:terminal`, `:closed`,
                  `:interrupted` or `:stopped`
   - `:complete?` true only for `:quiescent` and `:terminal`; otherwise the
                  marking is partial
   - `:errors`    `[{:transition k :error throwable}]` for failed actions,
                  whose consumed tokens are lost
   - `:events`    with `:events? true`, every event as data (see
                  `robertluo.clj-petri.event`)

  Options:
   - `:events?`  keep the run's events for the result
   - `:on-event` `(fn [event])` called with each event as it happens, on
                 libpetri's orchestrator thread: keep it fast

  A net with environment places (`:environment true`) keeps running, waiting
  for `inject!`, until `drain!` or `close!`."
  ([compiled marking] (start compiled marking {}))
  ([compiled marking {:keys [events? on-event]}]
  (let [errors     (atom [])
        ->event    (event-converter compiled)
        store      (event/store ->event events? on-event)
        tnames     (by-name (:transitions compiled))
        env-places (into {}
                         (keep (fn [[k {:keys [environment]}]]
                                 (when environment
                                   [k (EnvironmentPlace/of ((:places compiled) k))])))
                         (get-in compiled [:data :places]))
        executor   (-> (BitmapNetExecutor/builder (:net compiled) (initial-tokens compiled marking))
                       (.environmentPlaces ^java.util.Set (set (vals env-places)))
                       (.uncaughtActionHandler
                        (reify ActionFailureHandler
                          (onActionFailed [_ t cause]
                            (swap! errors conj {:transition (tnames (.name t))
                                                :error      cause}))))
                       (cond-> store (.eventStore store))
                       (.build))
        result     (CompletableFuture.)
        execution  (->Execution compiled executor env-places errors
                                (when events? #(event/events ->event store))
                                result)]
    (Thread/startVirtualThread
     (fn []
       (try (.complete result (result-map execution (.run executor)))
            (catch Throwable e (.completeExceptionally result e)))))
    execution)))

(defn inject!
  "Puts `value` into environment place `k` of a running `execution`. Returns a
  `CompletableFuture` of true once the net has taken it, or false when the
  execution is draining or closed. Throws when `k` is not an environment place
  or `value` fails the place's `:schema`."
  [{:keys [compiled env-places ^BitmapNetExecutor executor]} k value]
  (let [^EnvironmentPlace place (or (env-places k)
                                    (throw (ex-info "Not an environment place" {:place k})))]
    ((:check! compiled) k [value])
    (.inject executor place ^Object value)))

(defn snapshot
  "Point-in-time view of a running `execution`:
  `{:marking {place [values]} :in-flight? bool}`. A snapshot taken while an
  action is in flight is not a safe restore point."
  [{:keys [compiled ^BitmapNetExecutor executor]}]
  (let [^SnapshotResult r (.snapshot executor)]
    {:marking    (marking->data (by-name (:places compiled)) (.marking r))
     :in-flight? (.actionInFlight r)}))

(defn drain!
  "Graceful shutdown: rejects new injections, processes queued ones, and lets
  the execution finish once quiescent."
  [{:keys [^BitmapNetExecutor executor]}]
  (.drain executor))

(defn close!
  "Immediate shutdown: rejects new injections and discards queued ones;
  in-flight actions complete."
  [{:keys [^BitmapNetExecutor executor]}]
  (.close executor))

(defn run
  "Runs a compiled net from `marking` and blocks for the result map described
  in `start`.

  Options: those of `start`, plus
   - `:timeout` milliseconds to wait. On expiry the execution is stopped
     without waiting for in-flight actions, and the partial result is returned
     with `:timed-out? true`.

  Without a timeout, a net with environment places blocks until another
  thread calls `drain!` or `close!`; use `start` for those."
  ([compiled marking] (run compiled marking {}))
  ([compiled marking {:keys [timeout] :as opts}]
   (let [execution (start compiled marking opts)]
     (if-not timeout
       @execution
       (let [result (deref execution timeout ::timeout)]
         (if (not= ::timeout result)
           result
           (do (.terminateNow ^BitmapNetExecutor (:executor execution))
               (assoc @execution :timed-out? true))))))))

;;; Export

(defn dot
  "Graphviz DOT source for a compiled net.

  Options:
   - `:direction`  `:top-bottom` (default), `:bottom-top`, `:left-right` or
                   `:right-left`
   - `:types?`     show place token types (default false: they are all Object)
   - `:intervals?` show timing intervals (default true)
   - `:priority?`  show priorities (default true)
   - `:clusters`   group subnet members: `:auto` (default), `:metadata`,
                   `:prefix` or `:none`

  Environment places (`:environment true`) are drawn as such."
  ([compiled] (dot compiled {}))
  ([compiled {:keys [direction types? intervals? priority? clusters]
              :or   {direction :top-bottom intervals? true priority? true clusters :auto}}]
   (let [env (into #{}
                   (keep (fn [[k {:keys [environment]}]] (when environment (->name k))))
                   (get-in compiled [:data :places]))]
     (DotExporter/export
      ^PetriNet (:net compiled)
      (ExportConfig. ({:top-bottom RankDir/TB :bottom-top RankDir/BT
                       :left-right RankDir/LR :right-left RankDir/RL} direction)
                     (boolean types?)
                     (boolean intervals?)
                     (boolean priority?)
                     env
                     (ExportConfig$ClusterSource/valueOf (str/upper-case (name clusters))))))))
