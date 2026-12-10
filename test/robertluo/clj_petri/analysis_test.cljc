(ns robertluo.clj-petri.analysis-test
  (:require
   [clojure.test :refer [deftest is testing]]
   [robertluo.clj-petri.analysis :as sut]
   [robertluo.clj-petri.net :as net]))

(def mutex
  (net/compile-net
   {:name   :mutex
    :places {:idle1 {} :idle2 {} :cs1 {} :cs2 {} :lock {}}
    :transitions
    {:enter1 {:in [:idle1 :lock] :out :cs1}
     :exit1  {:in [:cs1] :out [:and :idle1 :lock]}
     :enter2 {:in [:idle2 :lock] :out :cs2}
     :exit2  {:in [:cs2] :out [:and :idle2 :lock]}}}))

(def one-lock {:idle1 1 :idle2 1 :lock 1})

(def dead-end
  (net/compile-net
   {:name        :dead-end
    :places      {:a {} :b {} :c {} :dead {}}
    :transitions {:t1 {:in [:a] :out [:xor :b :dead]}
                  :t2 {:in [:b] :out :c}}
    :terminals   [:c]}))

(deftest liveness-test
  (testing "a cyclic mutex is live"
    (is (= {:goal-live? true :l4-live? true :complete? true
            :state-classes 3 :sccs 1 :terminal-sccs 1}
           (sut/liveness mutex {:marking one-lock :goals [:cs1]}))))
  (testing "goals default to the net's terminals; value vectors count as tokens"
    (let [r (sut/liveness dead-end {:marking {:a [:token]}})]
      (is (false? (:goal-live? r)))
      (is (true? (:complete? r)))))
  (testing "goals are required"
    (is (thrown-with-msg? #?(:clj clojure.lang.ExceptionInfo :cljs ExceptionInfo) #"needs :goals"
          (sut/liveness mutex {:marking one-lock}))))
  (testing "unknown places are rejected"
    (is (thrown-with-msg? #?(:clj clojure.lang.ExceptionInfo :cljs ExceptionInfo) #"Unknown place"
          (sut/liveness mutex {:marking {:nope 1} :goals [:cs1]})))))

;; Issue #1: an environment place feeding a transition alone makes an
;; unbounded chain of markings.
(def env-fed
  (net/compile-net
   {:name        :ask
    :terminals   [:done]
    :places      {:answer {:environment true} :done {}}
    :transitions {:take {:in [:answer] :out :done}}}))

(deftest liveness-environment-test
  ;; :done is terminal, so :take fires in two steps; it is its firings in
  ;; flight that pile up while the environment keeps supplying :answer.
  (testing "an unbounded environment-fed chain is inconclusive at the default budget, and says why"
    (doseq [mode [:always-available [:bounded 1]]]
      (is (= {:goal-live? false :complete? false :state-classes 100000 :unbounded #{:inflight:take}}
             (select-keys (sut/liveness env-fed {:environment-mode mode})
                          [:goal-live? :complete? :state-classes :unbounded]))
          (str mode))))
  (testing ":arrivals is rejected with a clear error"
    (is (thrown-with-msg? #?(:clj clojure.lang.ExceptionInfo :cljs ExceptionInfo) #"does not support :arrivals"
          (sut/liveness env-fed {:environment-mode [:arrivals 2]})))))

(deftest in-flight-split-test
  (testing "a transition depositing into an inhibitor place fires in two steps"
    (let [[data] (sut/split-in-flight {:name :s
                                       :places {:a {} :b {}}
                                       :transitions {:t {:in [:a] :out :b}
                                                     :u {:in [:a] :inhibit [:b] :out :b}}})]
      (is (= {:t           {:in [:a] :out :inflight:t}
              :complete:t  {:in [:inflight:t] :out :b}
              :u           {:in [:a] :inhibit [:b] :out :inflight:u}
              :complete:u  {:in [:inflight:u] :out :b}}
             (:transitions data)))))
  (testing "a timeout forwarding more than one token is not split"
    (let [[data note] (sut/split-in-flight {:name :s
                                            :places {:a {} :b {} :late {}}
                                            :transitions {:t {:in [[:exactly 2 :a]]
                                                              :out [:xor :b [:timeout 5 [:forward :a :late]]]}
                                                          :u {:in [:b] :reset [:late]}}})]
      (is (= :late (get-in data [:transitions :t :out 2 2 2])))
      (is (= "not split: :t's timeout forwards more than one token" note)))))

(deftest verify-test
  (testing "proven"
    (is (= {:verdict :proven :method :state-space :states 3}
           (sut/verify mutex [:mutual-exclusion :cs1 :cs2] {:marking one-lock})))
    (is (= :proven (:verdict (sut/verify mutex [:place-bound :lock 1] {:marking one-lock}))))
    (is (= :proven (:verdict (sut/verify mutex [:unreachable :cs1 :cs2] {:marking one-lock})))))
  (testing "violated, with a shortest counterexample"
    (let [r (sut/verify mutex [:mutual-exclusion :cs1 :cs2] {:marking (assoc one-lock :lock 2)})]
      (is (= :violated (:verdict r)))
      (is (= [:enter1 :enter2] (get-in r [:counterexample :transitions])))
      (is (= {:cs1 1 :cs2 1} (last (get-in r [:counterexample :markings]))))
      (is (true? (get-in r [:counterexample :confirmed?])))))
  (testing "sinks default to the net's terminals"
    (let [r (sut/verify dead-end :deadlock-free {:marking {:a 1}})]
      (is (= :violated (:verdict r)))
      (is (= {:dead 1} (last (get-in r [:counterexample :markings])))))
    (is (= :proven (:verdict (sut/verify dead-end :deadlock-free {:marking {:a 1} :sinks [:c :dead]})))))
  (testing "quiescent count"
    (is (= :proven (:verdict (sut/verify dead-end [:quiescent-count [:c :dead] 1 1] {:marking {:a 1}}))))
    (is (= :violated (:verdict (sut/verify dead-end [:quiescent-count [:c] 1 1] {:marking {:a 1}})))))
  (testing "an empty marking is never a deadlock, but terminates-at-sink wants a sink"
    (is (= :proven (:verdict (sut/verify dead-end :deadlock-free))))
    (is (= :violated (:verdict (sut/verify dead-end :terminates-at-sink)))))
  (testing "a property naming an undeclared place is unknown"
    (is (= :unknown (:verdict (sut/verify mutex [:place-bound :nope 1]))))))

(def producer
  "An unbounded producer: :gen refills itself and adds to :out."
  (net/compile-net
   {:name        :producer
    :places      {:gen {} :out {} :never {}}
    :transitions {:make {:in [:gen] :out [:and :gen :out]}}}))

(deftest unbounded-test
  (testing "coverability finds the unbounded place"
    (is (= {:monotone? true :complete? true :bounded? false :unbounded #{:out} :nodes 2}
           (sut/coverability producer {:marking {:gen 1}}))))
  (testing "a bounded net"
    (is (= true (:bounded? (sut/coverability mutex {:marking one-lock})))))
  (testing "an inhibitor makes coverability unsound"
    (is (= {:monotone? false}
           (sut/coverability (net/compile-net {:name :i :places {:a {} :b {}}
                                               :transitions {:t {:in [:a] :inhibit [:b] :out :a}}})))))
  (testing "verify falls back to coverability when the state space is too large"
    (is (= {:verdict :proven :method :coverability}
           (select-keys (sut/verify producer [:place-bound :never 0] {:marking {:gen 1} :max-states 50})
                        [:verdict :method])))
    (let [r (sut/verify producer [:unreachable :never] {:marking {:gen 1} :max-states 50})]
      (is (= :proven (:verdict r))))
    (let [r (sut/verify producer [:place-bound :out 100] {:marking {:gen 1} :max-states 50})]
      (is (= :violated (:verdict r)))
      (is (= :coverability (:method r)))
      (is (false? (get-in r [:counterexample :confirmed?])))))
  (testing "quiescence on an unbounded net is unknown"
    (is (= :unknown (:verdict (sut/verify producer :deadlock-free {:marking {:gen 1} :max-states 50}))))))

(deftest verify-environment-test
  (let [echo (net/compile-net {:name :echo
                               :places {:req {:environment true} :resp {}}
                               :transitions {:t {:in [:req] :out :resp}}})]
    (testing "under :ignore a net with environment places is never proven"
      (is (= :unknown (:verdict (sut/verify echo [:place-bound :resp 0])))))
    (testing "the environment counter can always add a token: resp is unbounded"
      (is (= :violated (:verdict (sut/verify echo [:place-bound :resp 3]
                                             {:environment-mode :always-available :max-states 1000})))))
    (testing "bounded: injection stops at n"
      (let [sink (net/compile-net {:name :sink
                                   :places {:req {:environment true}}
                                   :transitions {:t {:in [:req]}}})]
        (is (= {:verdict :proven :method :state-space :states 3}
               (sut/verify sink [:place-bound :req 2] {:environment-mode [:bounded 2]})))
        (is (= :violated (:verdict (sut/verify sink [:place-bound :req 1] {:environment-mode [:bounded 2]}))))))))

(deftest timed-liveness-test
  (testing "a transition that must wait longer than its rival's deadline never fires"
    (let [race (net/compile-net
                {:name :race
                 :places {:p {} :fast {} :slow {}}
                 :transitions {:fast {:in [:p] :out :fast :timing [:window 0 5]}
                               :slow {:in [:p] :out :slow :timing [:window 10 20]}}})]
      (is (false? (:goal-live? (sut/liveness race {:marking {:p 1} :goals [:slow]}))))
      (is (true? (:goal-live? (sut/liveness race {:marking {:p 1} :goals [:fast]}))))))
  (testing "a clock with no deadline does not drift: the graph closes"
    ;; libpetri stands in 100 years for no deadline; :imm's bound shrinks by
    ;; 5ms each time :d fires first, and its graph never closes.
    (let [drift (net/compile-net
                 {:name :drift
                  :places {:p {} :q {} :r {}}
                  :transitions {:d   {:in [:p] :out :p :timing [:delayed 5]}
                                :imm {:in [:q] :out :r}}})]
      (is (= {:goal-live? true :l4-live? false :complete? true :state-classes 2 :sccs 2 :terminal-sccs 1}
             (sut/liveness drift {:marking {:p 1 :q 1} :goals [:r]})))))
  (testing "an exact transition and a deadline cycle"
    (let [cyc (net/compile-net
               {:name :cyc
                :places {:a {} :b {}}
                :transitions {:t {:in [:a] :out :b :timing [:window 1 3]}
                              :u {:in [:b] :out :a :timing [:exact 2]}
                              :v {:in [:a] :out :a :timing [:deadline 4]}}})]
      (is (= {:goal-live? true :l4-live? true :complete? true :state-classes 2 :sccs 1 :terminal-sccs 1}
             (sut/liveness cyc {:marking {:a 1} :goals [:b]}))))))
