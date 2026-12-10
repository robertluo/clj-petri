(ns robertluo.clj-petri.event
  "libpetri `NetEvent`s as Clojure maps.

  Every event becomes a map with `:type` (the record name in kebab case, such
  as `:transition-started`) plus its fields in kebab case, with these
  translations:

   - `transitionName` -> `:transition`, the transition keyword
   - `placeName`      -> `:place`, the place keyword
   - `token`          -> `:value`, the token's value
   - `consumedTokens` -> `:consumed`, `producedTokens` -> `:produced`: values
   - `marking`        -> marking data, place keyword -> values

  Names the net does not declare stay strings. Timestamps and durations stay
  `java.time` objects."
  (:require
   [clojure.string :as str])
  (:import
   [java.lang.reflect RecordComponent]
   [java.util List Map]
   [org.libpetri.core Token]
   [org.libpetri.event EventStore NetEvent]))

(set! *warn-on-reflection* true)

(defn- kebab [^String s]
  (-> s
      (str/replace #"([a-z0-9])([A-Z])" "$1-$2")
      str/lower-case))

(def ^:private components
  "Record class -> [[field-name accessor-method]]."
  (memoize
   (fn [^Class c]
     (mapv (fn [^RecordComponent rc] [(.getName rc) (.getAccessor rc)])
           (.getRecordComponents c)))))

(def ^:private event-type
  (memoize (fn [^Class c] (keyword (kebab (.getSimpleName c))))))

(defn- token-values [tokens]
  (mapv #(.value ^Token %) tokens))

(defn ->data
  "Converts a `NetEvent` to a map. `places` and `transitions` map libpetri
  names to keywords."
  [places transitions ^NetEvent event]
  (let [c (class event)]
    (into {:type (event-type c)}
          (map (fn [[field ^java.lang.reflect.Method accessor]]
                 (let [v (.invoke accessor event (object-array 0))]
                   (case field
                     "transitionName" [:transition (get transitions v v)]
                     "placeName"      [:place (get places v v)]
                     "token"          [:value (.value ^Token v)]
                     "consumedTokens" [:consumed (token-values v)]
                     "producedTokens" [:produced (token-values v)]
                     "marking"        [:marking (into {}
                                                      (map (fn [[k tokens]]
                                                             [(get places k k) (token-values tokens)]))
                                                      ^Map v)]
                     [(keyword (kebab field)) v]))))
          (components c))))

(defn store
  "An `EventStore` for one execution, or nil when no events are wanted.

   - `collect?` keeps every event, for `events`
   - `on-event` is called with each event as data, on libpetri's orchestrator
     thread: keep it fast."
  ^EventStore [->data collect? on-event]
  (when (or collect? on-event)
    (let [kept (when collect? (EventStore/inMemory))]
      (reify EventStore
        (append [_ event]
          (when kept (.append kept event))
          (when on-event (on-event (->data event))))
        (events [_]
          (if kept (.events kept) (List/of)))))))

(defn events
  "Events kept by `store`, as data."
  [->data ^EventStore store]
  (mapv ->data (.events store)))
