(ns robertluo.clj-petri.run-test
  (:require
   [clojure.core.async :as a]
   [clojure.test :refer [deftest is testing]]
   [robertluo.clj-petri :as sut])
  (:import
   [java.util.concurrent CompletableFuture]
   [java.util.function Supplier]))

(defn- async [f]
  (CompletableFuture/supplyAsync (reify Supplier (get [_] (f)))))

(def order-flow
  {:name   :order-flow
   :places {:order    {:schema [:map [:id :int] [:total :int]]}
            :paid     {}
            :rejected {}
            :items    {}
            :shipped  {:schema [:vector :int]}}
   :transitions
   {:pay   {:in     [:order]
            :out    [:xor :paid :rejected]
            :action (fn [{:keys [order]}]
                      (if (< (:total order) 100) {:paid order} {:rejected order}))}
    :split {:in     [:paid]
            :out    :items
            :action (fn [{:keys [paid]}] {:items (sut/tokens [(:id paid) (:id paid)])})}
    :ship  {:in     [[:exactly 2 :items]]
            :out    :shipped
            :action (fn [{:keys [items]}]
                      (async (fn [] (Thread/sleep 20) {:shipped items})))}}})

(defn- error-summary [result]
  (mapv (juxt :transition (comp ex-message :error)) (:errors result)))

(deftest run-test
  (let [compiled (sut/compile-net order-flow)]
    (testing "xor branching, several tokens, :exactly arcs and async actions"
      (is (= {:marking   {:rejected [{:id 2 :total 500}]
                          :shipped  [[1 1]]}
              :reason    :quiescent
              :complete? true
              :errors    []}
             (sut/run compiled {:order [{:id 1 :total 10} {:id 2 :total 500}]}))))
    (testing "an empty marking runs to quiescence at once"
      (is (= {:marking {} :reason :quiescent :complete? true :errors []}
             (sut/run compiled {}))))))

(deftest read-arcs-test
  (let [net {:name   :reads
             :places {:config {} :in {} :out {}}
             :transitions
             {:t {:in     [:in]
                  :read   [:config]
                  :out    :out
                  :action (fn [{:keys [in config]}] {:out (* in config)})}}}]
    (is (= {:config [10] :out [30]}
           (:marking (sut/run (sut/compile-net net) {:config [10] :in [3]}))))))

(deftest token-schema-test
  (let [compiled (sut/compile-net order-flow)]
    (testing "initial marking is checked against place schemas"
      (let [e (try (sut/run compiled {:order [{:id 1 :total "x"}]})
                   (catch clojure.lang.ExceptionInfo e e))]
        (is (= {:place :order :value {:id 1 :total "x"} :errors {:total ["should be an integer"]}}
               (ex-data e)))))
    (testing "marking shape and places are checked"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Invalid marking"
            (sut/run compiled {:order {:id 1 :total 1}})))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"unknown place"
            (sut/run compiled {:nowhere [1]}))))
    (testing "action outputs are checked; the failure is reported, not thrown"
      (let [bad    (assoc-in order-flow [:transitions :ship :action]
                             (fn [_] {:shipped ["not-an-int"]}))
            result (sut/run (sut/compile-net bad) {:order [{:id 1 :total 10}]})]
        (is (= [[:ship "Invalid token value for place :shipped"]] (error-summary result)))
        (is (= {} (:marking result)))))))

(defn- split-errors
  "Runs order-flow with `f` as the :split action; returns its error summary."
  [f]
  (-> (sut/compile-net (assoc-in order-flow [:transitions :split :action] f))
      (sut/run {:order [{:id 1 :total 10}]})
      error-summary))

(deftest action-errors-test
  (testing "exceptions are collected per transition"
    (is (= [[:split "Divide by zero"]]
           (split-errors (fn [_] (/ 1 0))))))
  (testing "failed async actions too"
    (is (= [:split]
           (map first (split-errors (fn [_] (async (fn [] (throw (ex-info "boom" {})))))))))))
  (testing "returning something other than a map"
    (is (= [[:split "Action must return a map of place -> value, or nil"]]
           (split-errors (fn [_] [:items 1])))))
  (testing "writing to an undeclared place"
    (is (= [[:split "Action wrote to an unknown place"]]
           (split-errors (fn [_] {:elsewhere 1})))))

(deftest output-transition-needs-action-test
  (testing "a transition with outputs needs an action to produce them"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Transition :pay declares outputs but has no action"
          (sut/start (sut/compile-net (update-in order-flow [:transitions :pay] dissoc :action))
                     {})))))

(deftest action-timeout-test
  (let [net (fn [action]
              {:name   :timeouts
               :places {:in {} :ok {} :late {} :flag {}}
               :transitions
               {:t {:in     [[:exactly 2 :in]]
                    :out    [:xor :ok [:timeout 50 [:and :flag [:forward :in :late]]]]
                    :action action}}})
        slow (fn [_] (async (fn [] (Thread/sleep 300) {:ok :done})))]
    (testing "an action that finishes in time deposits its outputs"
      (is (= {:ok [:done]}
             (:marking (sut/run (sut/compile-net (net (fn [_] (async (fn [] {:ok :done})))))
                                {:in [1 2]})))))
    (testing "a late action is abandoned: the timeout branch gets a token and the forwarded inputs"
      (let [{:keys [marking events]} (sut/run (sut/compile-net (net slow)) {:in [1 2]} {:events? true})]
        (is (= {:flag [nil] :late [1 2]} marking))
        (is (some #(= :action-timed-out (:type %)) events))))))

(def echo
  {:name   :echo
   :places {:req {:environment true :schema :string} :resp {}}
   :transitions
   {:echo {:in [:req] :out :resp :action (fn [{:keys [req]}] {:resp (str "hi " req)})}}})

(deftest environment-test
  (let [compiled  (sut/compile-net echo)
        execution (sut/start compiled {})]
    (testing "injecting into environment places"
      (is (true? (a/<!! (sut/inject! execution :req "a"))))
      (is (true? (a/<!! (sut/inject! execution :req "b")))))
    (testing "injections are checked"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Not an environment place"
            (sut/inject! execution :resp "x")))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Invalid token value"
            (sut/inject! execution :req 42))))
    (testing "drain finishes the run"
      (sut/drain! execution)
      (is (= {:marking {:resp ["hi a" "hi b"]} :reason :quiescent :complete? true :errors []}
             (deref execution 2000 ::timeout))))
    (testing "a drained execution refuses injections"
      (is (false? (a/<!! (sut/inject! execution :req "c")))))))

(deftest snapshot-test
  (let [execution (sut/start (sut/compile-net echo) {})]
    (a/<!! (sut/inject! execution :req "a"))
    (is (= {:resp ["hi a"]}
           (loop [n 0]
             (let [{:keys [marking]} (sut/snapshot execution)]
               (if (or (seq marking) (= n 50)) marking (do (Thread/sleep 10) (recur (inc n))))))))
    ;; Closing an idle net truncates nothing, so the run is quiescent
    ;; rather than closed, as in libpetri (EXEC-041).
    (sut/close! execution)
    (is (= {:marking {:resp ["hi a"]} :reason :quiescent :complete? true :errors []}
           (deref execution 2000 ::timeout)))))

(deftest timeout-test
  (testing "a run that would wait forever returns a partial result"
    (is (= {:marking {} :reason :closed :complete? false :errors [] :timed-out? true}
           (sut/run (sut/compile-net echo) {} {:timeout 50})))))
