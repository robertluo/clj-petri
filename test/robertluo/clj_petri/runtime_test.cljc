(ns robertluo.clj-petri.runtime-test
  "The public API and its core.async driver, on both hosts."
  (:require
   [clojure.core.async :as a]
   [clojure.test :refer [deftest is #?(:cljs async)]]
   [robertluo.clj-petri :as petri]))

(defn- check
  "Takes the value of channel `ch` and calls `f` with it; on the JVM by
  blocking, in ClojureScript as an async test."
  [ch f]
  #?(:clj  (f (a/<!! ch))
     :cljs (async done (a/go (f (a/<! ch)) (done)))))

(def pipeline
  {:name   :pipeline
   :places {:a {} :b {} :c {:schema :int}}
   :transitions
   {;; an action answering a channel
    :double {:in [:a] :out :b :action (fn [{:keys [a]}] (a/go (* 2 a) {:b (* 2 a)}))}
    ;; a host promise: CompletionStage on the JVM, js/Promise in ClojureScript
    :inc    {:in [:b] :out :c
             :action (fn [{:keys [b]}]
                       #?(:clj  (java.util.concurrent.CompletableFuture/completedFuture {:c (inc b)})
                          :cljs (js/Promise.resolve {:c (inc b)})))}}})

(deftest deferred-actions-test
  (check (:result (petri/start (petri/compile-net pipeline) {:a [1 2]}))
         (fn [result]
           (is (= {:marking {:c [3 5]} :reason :quiescent :complete? true :errors []}
                  (update-in result [:marking :c] sort))))))

(def echo
  {:name   :echo
   :places {:req {:environment true} :resp {}}
   :transitions {:echo {:in [:req] :out :resp :action (fn [{:keys [req]}] {:resp [:echo req]})}}})

(deftest environment-test
  (let [execution (petri/start (petri/compile-net echo) {})]
    (petri/inject! execution :req 1)
    (petri/inject! execution :req 2)
    (petri/drain! execution)
    (check (:result execution)
           (fn [result]
             (is (= {:resp [[:echo 1] [:echo 2]]} (:marking result)))
             (is (= :quiescent (:reason result)))))))
