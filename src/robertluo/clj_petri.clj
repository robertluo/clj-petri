(ns robertluo.clj-petri
  "Clojure wrapper for libpetri (https://github.com/debe/libpetri),
  a Coloured Time Petri Net engine for Java.

  Nets are plain data; see `robertluo.clj-petri.schema` for their shape and
  `compile-net` to turn them into libpetri objects."
  (:require
   [robertluo.clj-petri.schema :as schema])
  (:import
   [java.time Duration]
   [org.libpetri.core Arc$In Arc$Inhibitor Arc$Out Arc$Read Arc$Reset
    PetriNet PetriNet$Builder Place Timing Transition Transition$Builder
    TransitionAction]))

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
  ^Transition [places k {:keys [in out read inhibit reset timing priority action]}]
  (let [add-arcs (fn [b ctor add ks]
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
        transitions (into {} (map (fn [[k t]] [k (->transition places k t)]))
                          transitions)
        builder     (reduce (fn [^PetriNet$Builder b k] (.terminal b ^Place (places k)))
                            (-> (PetriNet/builder (->name name))
                                (.places ^Place/1 (into-array Place (vals places)))
                                (.transitions ^Transition/1 (into-array Transition (vals transitions))))
                            terminals)]
    {:net         (.build ^PetriNet$Builder builder)
     :places      places
     :transitions transitions
     :data        net-data}))
