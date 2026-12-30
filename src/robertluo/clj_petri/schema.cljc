(ns robertluo.clj-petri.schema
  "Malli schema for net data: the plain-map description of a Petri net that
  `robertluo.clj-petri/compile-net` checks and compiles."
  (:require
   [malli.core :as m]
   [malli.error :as me]))

;;; Place references inside arcs

(defn in-arc-place
  "The place keyword an input arc refers to."
  [arc]
  (if (keyword? arc) arc (peek arc)))

(defn out-places
  "All place keywords an output spec refers to."
  [spec]
  (if (keyword? spec)
    [spec]
    (let [[tag & args] spec]
      (case tag
        (:and :xor) (mapcat out-places args)
        :timeout    (out-places (second args))
        :forward    args))))

(defn- transition-places [{:keys [in out read inhibit reset]}]
  (concat (map in-arc-place in)
          (when out (out-places out))
          read inhibit reset))

(defn undeclared-places
  "Place keywords used by transitions or terminals but missing from `:places`,
  in first-use order."
  [{:keys [places transitions terminals]}]
  (->> (concat (mapcat transition-places (vals transitions)) terminals)
       (remove #(contains? places %))
       distinct
       vec))

(defn- refs-declared? [net]
  ;; Runs alongside the shape check; malformed data is reported by that check.
  (try (empty? (undeclared-places net))
       (catch #?(:clj Exception :cljs :default) _ true)))

;;; Schema

(defn- malli-schema? [x]
  (try (m/schema x) true
       (catch #?(:clj Exception :cljs :default) _ false)))

(def ^:private tag-dispatch
  (fn [x] (cond (keyword? x) x
                (vector? x)  (first x))))

(def registry
  {::place-ref :keyword

   ::duration
   #?(:clj  [:or {:description "milliseconds or a java.time.Duration"}
             nat-int?
             [:fn {:error/message "should be milliseconds or a java.time.Duration"}
              #(instance? java.time.Duration %)]]
      :cljs [:and {:description "milliseconds"} nat-int?])

   ::place
   [:map {:closed true}
    [:schema {:optional true}
     [:fn {:error/message "should be a valid malli schema"} malli-schema?]]
    [:environment {:optional true} :boolean]
    [:doc {:optional true} :string]]

   ::in-arc
   [:or
    ::place-ref
    [:tuple [:= :exactly] pos-int? ::place-ref]
    [:tuple [:= :at-least] pos-int? ::place-ref]
    [:tuple [:= :all] ::place-ref]]

   ::out
   [:multi {:dispatch #(if (keyword? %) ::place (first %))}
    [::place ::place-ref]
    [:and [:cat [:= :and] [:+ [:schema [:ref ::out]]]]]
    [:xor [:cat [:= :xor] [:+ [:schema [:ref ::out]]]]]
    [:timeout [:tuple [:= :timeout] ::duration [:ref ::out]]]
    [:forward [:tuple [:= :forward] ::place-ref ::place-ref]]]

   ::timing
   [:multi {:dispatch tag-dispatch}
    [:immediate [:= :immediate]]
    [:unconstrained [:= :unconstrained]]
    [:delayed [:tuple [:= :delayed] ::duration]]
    [:deadline [:tuple [:= :deadline] ::duration]]
    [:exact [:tuple [:= :exact] ::duration]]
    [:window [:tuple [:= :window] ::duration ::duration]]]

   ::transition
   [:map {:closed true}
    [:in {:optional true} [:vector ::in-arc]]
    [:out {:optional true} ::out]
    [:read {:optional true} [:vector ::place-ref]]
    [:inhibit {:optional true} [:vector ::place-ref]]
    [:reset {:optional true} [:vector ::place-ref]]
    [:timing {:optional true} ::timing]
    [:priority {:optional true} :int]
    [:concurrency {:optional true} pos-int?]
    [:action {:optional true}
     [:fn {:error/message "should be a function"} fn?]]
    [:doc {:optional true} :string]]

   ::net
   [:and
    [:map {:closed true}
     [:name [:or :keyword :string]]
     [:places [:map-of ::place-ref ::place]]
     [:transitions {:optional true} [:map-of :keyword ::transition]]
     [:terminals {:optional true} [:vector ::place-ref]]]
    [:fn {:error/fn (fn [{:keys [value]} _]
                      (str "undeclared places: " (undeclared-places value)))}
     refs-declared?]]})

(def Net
  "Schema of net data."
  (m/schema [:schema {:registry registry} ::net]))

(def Marking
  "Schema of marking data: place keyword -> token values."
  (m/schema [:map-of :keyword [:sequential any?]]))

(def ^:private explainer (m/explainer Net))
(def ^:private marking-explainer (m/explainer Marking))

(defn explain-marking
  "Returns nil when `marking` is valid marking data, otherwise a malli
  explanation."
  [marking]
  (marking-explainer marking))

(defn explain
  "Returns nil when `net` is valid net data, otherwise a malli explanation."
  [net]
  (explainer net))

(defn humanize
  "Human-readable form of an explanation returned by `explain`."
  [explanation]
  (me/humanize explanation))

(defn value-checker
  "Returns `(fn [place-key values])` that throws `ex-info` when any of
  `values` fails the malli `:schema` of that place in `places` (the net
  data's `:places`). Places without a schema accept anything."
  [places]
  (let [explainers (into {}
                         (keep (fn [[k {:keys [schema]}]]
                                 (when schema [k (m/explainer schema)])))
                         places)]
    (fn [k values]
      (when-let [explain (explainers k)]
        (doseq [v values]
          (when-let [explanation (explain v)]
            (throw (ex-info (str "Invalid token value for place " k)
                            {:place  k
                             :value  v
                             :errors (me/humanize explanation)}))))))))
