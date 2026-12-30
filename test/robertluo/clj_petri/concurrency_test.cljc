(ns robertluo.clj-petri.concurrency-test
  "Several firings of one transition at once. Stepping makes what is in
  flight visible as open requests."
  (:require
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [clojure.test.check :as tc]
   [clojure.test.check.generators :as gen]
   [clojure.test.check.properties :as prop]
   [robertluo.clj-petri :as petri]
   [robertluo.clj-petri.analysis :as analysis]
   [robertluo.clj-petri.compose :as compose]
   #?(:clj [clojure.core.async :as a])))

(defn- work-net [n]
  {:name        :work
   :places      {:job {} :done {}}
   :transitions {:work (cond-> {:in [:job] :out :done
                                :action (fn [{:keys [job]}]
                                          (petri/request job (fn [v] {:done [job v]})))}
                         n (assoc :concurrency n))}})

(defn- begin
  ([net marking] (begin net marking nil))
  ([net marking now]
   (petri/step (petri/initial (petri/compile-net net) marking) {} now)))

(defn- open [r] (mapv (juxt :id :request) (:requests r)))

(deftest slots-test
  (testing "one at a time by default"
    (is (= [[0 :a]] (open (begin (work-net nil) {:job [:a :b :c]})))))
  (testing "up to n at once; a finished firing makes room for the next token"
    (let [r (begin (work-net 2) {:job [:a :b :c :d]})]
      (is (= [[0 :a] [1 :b]] (open r)))
      (is (= {:job [:c :d]} (:marking r)))
      (let [r (petri/step (:state r) {1 {:value 1}})]
        (is (= [[0 :a] [2 :c]] (open r)))
        (is (= [[:b 1]] (:done (:marking r))))
        (testing "a failed firing makes room too"
          (let [r (petri/step (:state r) {0 {:error (ex-info "no" {})}})]
            (is (= [[2 :c] [3 :d]] (open r)))
            (testing "and is told from the others by its id"
              (is (= [[:work 0]] (map (juxt :transition :id) (:errors r)))))))))
    (is (= [[0 :a]] (open (begin (work-net 5) {:job [:a]})))))
  (testing "a transition without inputs stops at n"
    (let [net (update-in (work-net 3) [:transitions :work] dissoc :in)]
      (is (= 3 (count (:requests (begin net {})))))))
  (testing "the schema wants a positive integer"
    (is (thrown? #?(:clj Exception :cljs :default) (petri/compile-net (work-net 0))))))

(deftest timing-test
  (testing "one clock: delayed firings start one delay apart"
    (let [net  (assoc-in (work-net 3) [:transitions :work :timing] [:delayed 100])
          at   (fn [r now] (petri/step (:state r) {} now))
          r0   (begin net {:job [:a :b]} 0)
          r100 (at r0 100)
          r200 (at r100 200)]
      (is (= [0 1 2] (map (comp count :requests) [r0 r100 r200])))
      (is (= [100 100 nil] (map :wait-ms [r0 r100 r200])))))
  (testing "each firing has its own timeout"
    (let [net (-> (work-net 2)
                  (assoc-in [:places :late] {})
                  (assoc-in [:transitions :work :timing] [:delayed 10])
                  (assoc-in [:transitions :work :out] [:xor :done [:timeout 50 [:forward :job :late]]]))
          r   (begin net {:job [:a :b]} 0)
          r   (petri/step (:state r) {} 10)
          r   (petri/step (:state r) {} 20)]
      (is (= [[0 :a] [1 :b]] (open r)))
      (is (= 40 (:wait-ms r)))
      (let [r (petri/step (:state r) {} 60)]
        (is (= [[1 :b]] (open r)))
        (is (= {:late [:a]} (:marking r)))))))

(deftest limit-property-test
  (testing "n slots are kept full, never overfull, and every job is done once"
    (let [result
          (tc/quick-check
           60
           (prop/for-all [n     (gen/choose 1 4)
                          jobs  (gen/vector gen/small-integer 0 12)
                          picks (gen/vector gen/nat 15)]
             (loop [r (begin (work-net n) {:job jobs}) picks (cycle picks)]
               (let [waiting (count (:job (:marking r)))
                     flying  (count (:requests r))]
                 (cond
                   (not= flying (min n (+ flying waiting))) false
                   (:complete? r) (= (sort jobs) (sort (map first (:done (:marking r)))))
                   :else (let [id (:id (nth (:requests r) (mod (first picks) flying)))]
                           (recur (petri/step (:state r) {id {:value :ok}}) (rest picks))))))))]
      (is (:pass? result) (pr-str result)))))

(deftest one-is-the-default-test
  (testing "run-time behaviour with :concurrency 1 is that without it"
    (let [play (fn [n] (->> (begin (work-net n) {:job [1 2 3]})
                            (iterate (fn [r] (petri/step (:state r)
                                                         (into {} (for [{:keys [id]} (:requests r)]
                                                                    [id {:value id}])))))
                            (take 5)
                            (map #(dissoc % :state))))]
      (is (= (play nil) (play 1))))))

(deftest compose-and-dot-test
  (let [net (compose/compose {:name :host :places {:in {}}}
                             (compose/instance (work-net 2) :w {:job :in}))]
    (is (= 2 (count (:requests (begin net {:in [1 2 3]})))))
    (is (str/includes? (petri/dot (petri/compile-net net)) "max 2 at once"))))

;;; Waiting for all

(defn- fan-out [n join-waits-for]
  {:name        :fan-out
   :places      {:job {} :pending {} :done {} :finished {} :report {}}
   :transitions
   {:work  {:in [:job] :out [:and :done :finished] :concurrency n
            :action (fn [{:keys [job]}]
                      (petri/request job (fn [v] {:done v :finished job})))}
    :count {:in [:finished :pending]}
    :join  {:in [[:all :done]] :inhibit [join-waits-for] :out :report
            :action (fn [{:keys [done]}] {:report done})}}})

(deftest join-test
  (let [marking {:job [1 2 3] :pending [1 2 3]}
        finish  (fn [net]
                  (loop [r (begin net marking)]
                    (if-let [{:keys [id request]} (peek (:requests r))]
                      (recur (petri/step (:state r) {id {:value request}}))
                      r)))]
    (testing "waiting for :pending joins every result once"
      (is (= {:marking {:report [[3 2 1]]} :errors []}
             (select-keys (finish (fan-out 3 :pending)) [:marking :errors]))))
    (testing "waiting for :job does not"
      (is (< 1 (count (:report (:marking (finish (fan-out 3 :job))))))))
    (testing "and analysis tells the two apart"
      (let [opts {:marking marking}]
        (is (= :proven (:verdict (analysis/verify (petri/compile-net (fan-out 3 :pending))
                                                  [:place-bound :report 1] opts))))
        (is (= :proven (:verdict (analysis/verify (petri/compile-net (fan-out 3 :pending))
                                                  [:quiescent-count [:report] 1 1] opts))))
        (is (= :violated (:verdict (analysis/verify (petri/compile-net (fan-out 3 :job))
                                                    [:place-bound :report 1] opts))))))))

;;; Analysis

(def exclusive
  "`:work` takes `:job`s; `:peek` fires only when nothing is `:done`, and
  needs `free` jobs still waiting."
  (fn [n]
    {:name :limit
     :places {:job {} :done {} :seen {} :log {}}
     :transitions {:work {:in [:job] :out :done :concurrency n}
                   :peek {:in [:seen] :inhibit [:job :done] :out :log}}}))

(deftest analysis-limit-test
  (testing "jobs that are neither waiting nor done are in flight, at most n"
    ;; :peek sees no :job and no :done only when all 3 are in flight.
    (let [verdict (fn [n] (:verdict (analysis/verify (petri/compile-net (exclusive n)) [:unreachable :log]
                                                     {:marking {:job 3 :seen 1}})))]
      (is (= [:proven :proven :violated] (map verdict [1 2 3])))
      (is (= :violated (:verdict (analysis/verify (petri/compile-net
                                                   (update-in (exclusive 1) [:transitions :work] dissoc :concurrency))
                                                  [:unreachable :log] {:marking {:job 3 :seen 1}})))
          "without :concurrency, libpetri's unlimited overlap")))
  (testing "permits stay out of answers"
    (let [r (analysis/verify (petri/compile-net (exclusive 3)) [:unreachable :log] {:marking {:job 3 :seen 1}})]
      (is (every? (fn [m] (not-any? #(str/includes? (str %) "permit") (keys m)))
                  (:markings (:counterexample r)))))
    (let [net (petri/compile-net {:name :t :places {:a {} :end {}} :terminals [:end]
                                  :transitions {:t {:in [:a] :out :end :concurrency 2}}})]
      (is (= :proven (:verdict (analysis/verify net :deadlock-free {:marking {:a 1}}))))
      (is (= :proven (:verdict (analysis/verify net :deadlock-free {}))) "the empty marking is fine")
      (is (= {:monotone? true :complete? true :bounded? true :unbounded #{}}
             (dissoc (analysis/coverability net {:marking {:a 3}}) :nodes)))))
  (testing "a completion that times out gives its permit back"
    (let [net (petri/compile-net
               {:name :t :places {:a {} :b {} :c {} :stop {}}
                :transitions {:t {:in [:a] :out [:xor :b [:timeout 5 [:forward :a :c]]] :concurrency 1}
                              :u {:in [:stop] :inhibit [:b :c]}}})]
      (is (= :proven (:verdict (analysis/verify net [:quiescent-count [:b :c] 3 3] {:marking {:a 3}}))))
      (is (:goal-live? (analysis/liveness net {:marking {:a 3} :goals [:b :c]}))))))

;;; In real time

#?(:clj
   (deftest run-test
     (let [slow (fn [n] (petri/compile-net
                         (assoc-in (work-net n) [:transitions :work :action]
                                   (fn [{:keys [job]}] (a/go (a/<! (a/timeout 150)) {:done job})))))
           peak (fn [n]
                  (let [now (volatile! 0) most (volatile! 0)
                        r   (petri/run (slow n) {:job [1 2 3]}
                                       {:on-event (fn [{:keys [type]}]
                                                    (case type
                                                      :transition-started   (vswap! most max (vswap! now inc))
                                                      :transition-completed (vswap! now dec)
                                                      nil))})]
                    [@most (sort (:done (:marking r))) (:reason r)]))]
       (is (= [1 [1 2 3] :quiescent] (peak nil)))
       (is (= [3 [1 2 3] :quiescent] (peak 3))))))
