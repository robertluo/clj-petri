(ns robertluo.clj-petri.analysis-test
  (:require
   [clojure.test :refer [deftest is testing]]
   [robertluo.clj-petri :as petri]
   [robertluo.clj-petri.analysis :as sut]))

(def ^:private noop (fn [_] {}))

(def mutex
  (petri/compile-net
   {:name   :mutex
    :places {:idle1 {} :idle2 {} :cs1 {} :cs2 {} :lock {}}
    :transitions
    {:enter1 {:in [:idle1 :lock] :out :cs1 :action noop}
     :exit1  {:in [:cs1] :out [:and :idle1 :lock] :action noop}
     :enter2 {:in [:idle2 :lock] :out :cs2 :action noop}
     :exit2  {:in [:cs2] :out [:and :idle2 :lock] :action noop}}}))

(def one-lock {:idle1 1 :idle2 1 :lock 1})

(def dead-end
  (petri/compile-net
   {:name      :dead-end
    :places    {:a {} :b {} :c {} :dead {}}
    :transitions
    {:t1 {:in [:a] :out [:xor :b :dead] :action noop}
     :t2 {:in [:b] :out :c :action noop}}
    :terminals [:c]}))

(deftest liveness-test
  (testing "a cyclic mutex is live"
    (is (= {:goal-live? true :l4-live? true :complete? true
            :state-classes 3 :sccs 1 :terminal-sccs 1}
           (dissoc (sut/liveness mutex {:marking one-lock :goals [:cs1]}) :report :result))))
  (testing "goals default to the net's terminals; value vectors count as tokens"
    (let [r (sut/liveness dead-end {:marking {:a [:token]}})]
      (is (false? (:goal-live? r)))
      (is (true? (:complete? r)))
      (is (string? (:report r)))))
  (testing "goals are required"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"needs :goals"
          (sut/liveness mutex {:marking one-lock}))))
  (testing "unknown places are rejected"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Unknown place"
          (sut/liveness mutex {:marking {:nope 1} :goals [:cs1]})))))

(defmacro ^:private with-z3 [& body]
  `(if (sut/z3-available?)
     (do ~@body)
     (println "SKIP: z3 not available;" (str *ns*))))

;; Issue #1: an environment place feeding a transition alone makes an
;; unbounded chain of state classes, deeper than a default thread stack.
(def env-fed
  (petri/compile-net
   {:name        :ask
    :terminals   [:done]
    :places      {:answer {:environment true} :done {}}
    :transitions {:take {:in [:answer] :out :done :action noop}}}))

(deftest liveness-environment-test
  (testing "an unbounded environment-fed chain returns inconclusive at the default budget"
    (doseq [mode [:always-available [:bounded 1]]]
      (is (= {:goal-live? false :complete? false :state-classes 100000}
             (select-keys (sut/liveness env-fed {:environment-mode mode})
                          [:goal-live? :complete? :state-classes]))
          (str mode))))
  (testing ":arrivals is rejected with a clear error"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"does not support :arrivals"
                          (sut/liveness env-fed {:environment-mode [:arrivals 2]})))))

(deftest verify-test
  (with-z3
    (testing "proven"
      (is (= :proven (:verdict (sut/verify mutex [:mutual-exclusion :cs1 :cs2] {:marking one-lock}))))
      (is (= :proven (:verdict (sut/verify mutex [:place-bound :lock 1] {:marking one-lock}))))
      (is (= :proven (:verdict (sut/verify mutex [:unreachable :cs1 :cs2] {:marking one-lock})))))
    (testing "violated, with a counterexample in net terms"
      (let [r (sut/verify mutex [:mutual-exclusion :cs1 :cs2] {:marking (assoc one-lock :lock 2)})]
        (is (= :violated (:verdict r)))
        (is (= #{:enter1 :enter2} (set (get-in r [:counterexample :transitions]))))
        (is (= {:cs1 1 :cs2 1} (last (get-in r [:counterexample :markings]))))
        (is (true? (get-in r [:counterexample :confirmed?])))))
    (testing "sinks default to the net's terminals"
      (let [r (sut/verify dead-end :deadlock-free {:marking {:a 1}})]
        (is (= :violated (:verdict r)))
        (is (= {:dead 1} (last (get-in r [:counterexample :markings])))))
      (is (= :proven (:verdict (sut/verify dead-end :deadlock-free
                                           {:marking {:a 1} :sinks [:c :dead]})))))
    (testing "quiescent count"
      (is (= :proven (:verdict (sut/verify dead-end [:quiescent-count [:c :dead] 1 1]
                                           {:marking {:a 1}})))))))
