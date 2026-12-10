(ns robertluo.clj-petri.action
  "Turns Clojure functions into libpetri `TransitionAction`s.

  An action function takes a map of inputs and returns a map of outputs:

   - inputs: place keyword -> value. A one-token input arc gives the token's
     value; `:exactly`, `:at-least` and `:all` arcs give a vector of values.
     Read arcs are included the same way, with the first token's value.
   - outputs: place keyword -> value, one token each. Use `tokens` to put
     several tokens in one place. `nil` means no outputs.

  The function may instead return a `CompletionStage` of the outputs map.
  libpetri calls actions on its orchestrator thread, so anything slow should
  return a `CompletableFuture` rather than block."
  (:require
   [robertluo.clj-petri.schema :as schema])
  (:import
   [java.util.concurrent CompletableFuture CompletionStage]
   [java.util.function Consumer]
   [org.libpetri.core Place TransitionAction TransitionContext]))

(set! *warn-on-reflection* true)

(defrecord Tokens [values])

(defn tokens
  "Marks `values` as several tokens for one output place."
  [values]
  (->Tokens (vec values)))

(defn- input-readers
  "[place-keyword read-fn] pairs that pull a transition's inputs from its context."
  [places {:keys [in read]}]
  (concat
   (for [arc in
         :let [k (schema/in-arc-place arc)
               ^Place p (places k)]]
     [k (if (keyword? arc)
          (fn [^TransitionContext ctx] (.input ctx p))
          (fn [^TransitionContext ctx] (vec (.inputs ctx p))))])
   (for [k read
         :let [^Place p (places k)]]
     [k (fn [^TransitionContext ctx] (.read ctx p))])))

(defn- write-outputs!
  [transition-key places check! ^TransitionContext ctx outputs]
  (when-not (or (nil? outputs) (map? outputs))
    (throw (ex-info "Action must return a map of place -> value, or nil"
                    {:transition transition-key :returned outputs})))
  ;; Check every output before writing any, so a bad value writes nothing.
  (let [writes (for [[k v] outputs
                     :let [^Place p (or (places k)
                                        (throw (ex-info "Action wrote to an unknown place"
                                                        {:transition transition-key :place k})))
                           values (if (instance? Tokens v) (:values v) [v])]]
                 (do (check! k values) [p values]))]
    (doseq [[^Place p values] (doall writes)
            ^Object value values]
      (.output ctx p value))))

(defn ->action
  "Wraps action function `f` of transition `transition-key` (with transition
  data `t`) as a `TransitionAction`. `places` maps place keywords to libpetri
  places; `check!` validates a value for a place and throws when it is invalid."
  ^TransitionAction [transition-key t places check! f]
  (let [readers (input-readers places t)
        write!  (partial write-outputs! transition-key places check!)]
    (reify TransitionAction
      (execute [_ ctx]
        (try
          (let [inputs (into {} (map (fn [[k read]] [k (read ctx)])) readers)
                result (f inputs)]
            (if (instance? CompletionStage result)
              (.thenAccept ^CompletionStage result
                           (reify Consumer (accept [_ outputs] (write! ctx outputs))))
              (do (write! ctx result)
                  (CompletableFuture/completedFuture nil))))
          (catch Exception e
            (CompletableFuture/failedFuture e)))))))
