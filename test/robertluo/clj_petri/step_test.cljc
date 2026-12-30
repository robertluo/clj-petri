(ns robertluo.clj-petri.step-test
  "Stepping a net from outside, on both hosts."
  (:require
   [clojure.core.async :as a]
   [clojure.test :refer [deftest is testing]]
   [clojure.test.check :as tc]
   [clojure.test.check.generators :as gen]
   [clojure.test.check.properties :as prop]
   [robertluo.clj-petri :as petri]
   [robertluo.clj-petri.compose :as compose]))

(defn- begin
  ([net marking] (begin net marking nil))
  ([net marking now]
   (petri/step (petri/initial (petri/compile-net net) marking) {} now)))

(defn- thrown [f]
  (try (f) nil (catch #?(:clj Exception :cljs :default) e (ex-message e))))

(defn- messages [result]
  (mapv (juxt :transition (comp ex-message :error)) (:errors result)))

(def ask
  {:name        :ask
   :places      {:q {} :a {:schema :int} :unclear {}}
   :transitions {:ask {:in [:q] :out [:xor :a :unclear]
                       :action (fn [{:keys [q]}]
                                 (petri/request {:text q}
                                                (fn [answer]
                                                  (case answer
                                                    "4"   {:a 4}
                                                    "bad" {:a "not an int"}
                                                    "die" (throw (ex-info "then died" {}))
                                                    {:unclear answer}))))}}})

(deftest request-test
  (let [asked (begin ask {:q ["2+2?"]})]
    (testing "a request is handed out, and the run is not over"
      (is (= {:requests  [{:id 0 :transition :ask :request {:text "2+2?"}}]
              :marking   {} :errors [] :complete? false}
             (dissoc asked :state))))
    (testing "stepping without an answer still shows it"
      (is (= (:requests asked) (:requests (petri/step (:state asked) {})))))
    (testing "`then` turns the answer into outputs, and picks the branch"
      (is (= {:requests [] :marking {:a [4]} :errors [] :complete? true :reason :quiescent}
             (dissoc (petri/step (:state asked) {0 {:value "4"}}) :state)))
      (is (= {:unclear ["hm"]} (:marking (petri/step (:state asked) {0 {:value "hm"}})))))
    (testing "failures: an error for an answer, a throwing `then`, outputs breaking a schema"
      (is (= [[:ask "no"]]
             (messages (petri/step (:state asked) {0 {:error (ex-info "no" {})}}))))
      (is (= [[:ask "then died"]] (messages (petri/step (:state asked) {0 {:value "die"}}))))
      (let [r (petri/step (:state asked) {0 {:value "bad"}})]
        (is (= [:ask] (map :transition (:errors r))))
        (is (= {} (:marking r)))))
    (testing "a state is a value: the same one can be stepped again"
      (is (= {:a [4]} (:marking (petri/step (:state asked) {0 {:value "4"}})))))))

(deftest without-then-test
  (let [net (assoc-in ask [:transitions :ask :action] (fn [_] (petri/request :go)))]
    (is (= {:a [1 2]}
           (:marking (petri/step (:state (begin net {:q [0]}))
                                 {0 {:value {:a (petri/tokens [1 2])}}}))))))

(deftest bad-answers-test
  (let [{:keys [state]} (begin ask {:q ["x"]})
        done            (petri/step state {0 {:value "4"}})]
    (is (= "Answers to requests that are not open" (thrown #(petri/step state {7 {:value 1}}))))
    (testing "an answer is taken once"
      (is (= "Answers to requests that are not open"
             (thrown #(petri/step (:state done) {0 {:value "4"}})))))
    (testing "a finished run stays as it is"
      (is (= (dissoc done :state) (dissoc (petri/step (:state done) {}) :state))))
    (doseq [answer [4 nil {} {:error nil} {:timeout true} {:value 1 :error 2}]]
      (is (= "An answer must be {:value answer} or {:error e}"
             (thrown #(petri/step state {0 answer})))))))

(deftest wrong-argument-test
  (testing "a step's whole result where its :state belongs"
    (let [r (begin ask {:q ["x"]})]
      (doseq [answers [{} {0 {:value "4"}}]]
        (is (re-find #"^Not a state" (thrown #(petri/step r answers)))))
      (is (re-find #"^Not a state" (thrown #(petri/step nil))))
      (is (= (:requests r) (:requests (petri/step (:state r)))))))
  (testing "net data that is not compiled"
    (is (re-find #"^Not a compiled net" (thrown #(petri/initial ask {:q ["x"]}))))
    (is (re-find #"^Not a compiled net" (thrown #(petri/start ask {:q ["x"]}))))))

;;; Several open requests

(def workers
  "Three independent requests, all depositing in :out."
  {:name        :workers
   :places      {:a {} :b {} :c {} :out {}}
   :transitions (into {}
                      (for [k [:a :b :c]]
                        [k {:in [k] :out :out
                            :action (fn [_] (petri/request k (fn [v] {:out [k v]})))}]))})

(deftest several-requests-test
  (let [{:keys [state requests]} (begin workers {:a [1] :b [1] :c [1]})]
    (is (= [[0 :a] [1 :b] [2 :c]] (map (juxt :id :request) requests)))
    (testing "answers of one step are taken in id order"
      (is (= {:out [[:a :x] [:b :y] [:c :z]]}
             (:marking (petri/step state (array-map 2 {:value :z} 0 {:value :x} 1 {:value :y}))))))
    (testing "answers may come in part; the others stay open"
      (let [r (petri/step state {1 {:value :y}})]
        (is (= [0 2] (map :id (:requests r))))
        (is (= {:out [[:b :y]]} (:marking r)))
        (is (not (contains? r :reason)))))))

(deftest terminal-test
  (testing "a terminal place ends the run and drops the open requests"
    (let [{:keys [state]} (begin (assoc workers :terminals [:out]) {:a [1] :b [1]})
          r               (petri/step state {1 {:value :y}})]
      (is (= [:terminal []] ((juxt :reason :requests) r)))
      (is (= "Answers to requests that are not open"
             (thrown #(petri/step (:state r) {0 {:value :x}})))))))

(deftest environment-test
  (testing "nothing can be injected, so environment places do not keep the run open"
    (is (= :quiescent (:reason (begin (assoc-in ask [:places :q :environment] true) {}))))))

;;; Mixing the modes

(deftest mixed-modes-test
  (testing "a channel under step"
    (let [net (assoc-in ask [:transitions :ask :action] (fn [_] (a/promise-chan)))
          r   (begin net {:q [1]})]
      (is (= [[:ask "Transition :ask answers later, which `step` cannot wait for: return a request instead"]]
             (messages r)))
      (is (:complete? r))))
  (testing "a request that leads to another request"
    (let [net (assoc-in ask [:transitions :ask :action]
                        (fn [_] (petri/request 1 (fn [_] (petri/request 2)))))
          r   (petri/step (:state (begin net {:q [1]})) {0 {:value 1}})]
      (is (re-find #"made a request where none can be answered" (second (first (messages r))))))))

#?(:clj
   (deftest request-under-run-test
     (doseq [out [[:xor :a :unclear] [:timeout 1000 :a]]]
       (let [r (petri/run (petri/compile-net (assoc-in ask [:transitions :ask :out] out)) {:q [1]})]
         (is (re-find #"made a request where none can be answered" (second (first (messages r)))))))))

;;; Time

(def timed
  {:name        :timed
   :places      {:job {} :done {} :retry {}}
   :transitions {:work {:in [:job] :timing [:delayed 10]
                        :out [:xor :done [:timeout 500 [:forward :job :retry]]]
                        :action (fn [{:keys [job]}] (petri/request job (fn [v] {:done v})))}}})

(deftest timed-test
  (is (re-find #"needs a clock reading" (thrown #(begin timed {:job [:j]}))))
  (let [armed (begin timed {:job [:j]} 1000)
        asked (petri/step (:state armed) {} 1010)]
    (is (= [10 []] ((juxt :wait-ms :requests) armed)))
    (is (= [500 [0]] ((juxt :wait-ms #(map :id (:requests %))) asked)))
    (testing "an early step changes nothing but the wait"
      (is (= [100 [0]] ((juxt :wait-ms #(map :id (:requests %)))
                        (petri/step (:state asked) {} 1410)))))
    (testing "an overdue request expires, and can no longer be answered"
      (let [r (petri/step (:state asked) {} 1510)]
        (is (= [{:retry [:j]} [] :quiescent] ((juxt :marking :requests :reason) r)))
        (is (= "Answers to requests that are not open"
               (thrown #(petri/step (:state r) {0 {:value 1}} 1511))))))
    (testing "an answer brought to the step that would have expired it still counts"
      (is (= {:done [1]} (:marking (petri/step (:state asked) {0 {:value 1}} 2000))))))
  (testing "an action that answers at once under a :timeout"
    (let [net (assoc-in timed [:transitions :work :action] (fn [_] {:done :now}))]
      (is (= {:done [:now]} (:marking (petri/step (:state (begin net {:job [1]} 0)) {} 10)))))))

(deftest clock-ignored-test
  (testing "without timing the clock changes nothing"
    (let [net (assoc-in workers [:transitions :c :priority] 3)
          run (fn [t1 t2]
                (let [r (petri/step (petri/initial (petri/compile-net net) {:a [1 2] :b [1] :c [1]}) {} t1)]
                  (dissoc (petri/step (:state r) {0 {:value 1}} t2) :state)))]
      (is (= (run nil nil) (run 5 99999))))))

;;; Composition

(deftest compose-test
  (testing "an instance's requests write the places its host bound"
    (let [net (compose/compose {:name :host :places {:in {} :out {}}}
                               (compose/instance ask :one {:q :in :a :out}))
          r   (begin net {:in ["2+2?"]})]
      (is (= [{:id 0 :transition :one/ask :request {:text "2+2?"}}] (:requests r)))
      (is (= {:out [4]} (:marking (petri/step (:state r) {0 {:value "4"}}))))
      (is (= {:one/unclear ["?"]} (:marking (petri/step (:state r) {0 {:value "?"}})))))))

;;; Replay

(def loop-net
  "Two askers feeding each other, so ids depend on the order of answers."
  {:name        :loop
   :places      {:l {} :r {} :log {}}
   :transitions {:left  {:in [:l] :out [:and :r :log]
                         :action (fn [{:keys [l]}] (petri/request [:l l] (fn [v] {:r v :log [:l v]})))}
                 :right {:in [:r] :out [:and :l :log]
                         :action (fn [{:keys [r]}] (petri/request [:r r] (fn [v] {:l v :log [:r v]})))}}})

(defn- play
  "Steps `loop-net` once per choice, answering the open requests the choice
  picks. Returns the batches of answers and every result."
  [net choices]
  (reduce (fn [{:keys [batches results]} [pick v]]
            (let [{:keys [state requests]} (peek results)
                  batch (into {} (for [{:keys [id]} requests :when (bit-test pick (mod id 2))]
                                   [id {:value (+ v id)}]))]
              {:batches (conj batches batch)
               :results (conj results (petri/step state batch))}))
          {:batches [] :results [(petri/step (petri/initial net {:l [1 2] :r [3]}) {})]}
          choices))

(deftest replay-test
  (let [net    (petri/compile-net loop-net)
        result (tc/quick-check
                50
                (prop/for-all [choices (gen/vector (gen/tuple (gen/choose 0 3) gen/small-integer) 0 30)]
                  (let [{:keys [batches results]} (play net choices)]
                    (= (map #(dissoc % :state) results)
                       (map #(dissoc % :state)
                            (reductions (fn [r batch] (petri/step (:state r) batch))
                                        (petri/step (petri/initial net {:l [1 2] :r [3]}) {})
                                        batches))))))]
    (is (:pass? result) (pr-str result))))

;;; Agreement with `run`

#?(:clj
   (deftest agrees-with-run-test
     (testing "requests answered at once end where `run` does with the same functions"
       (let [net (fn [act]
                   (petri/compile-net
                    {:name        :agree
                     :places      {:n {} :odd {} :even {} :pair {}}
                     :transitions
                     {:sort {:in [:n] :out [:xor :odd :even]
                             :action (act (fn [{:keys [n]}] (if (odd? n) {:odd n} {:even n})))}
                      :pair {:in [:odd [:exactly 2 :even]] :out :pair
                             :action (act (fn [{:keys [odd even]}] {:pair [odd even]}))}}}))
             direct  (net identity)
             stepped (net (fn [f] (fn [in] (petri/request in f))))
             finish  (fn [marking]
                       (loop [r (petri/step (petri/initial stepped marking) {})]
                         (if (:complete? r)
                           (dissoc r :state :requests)
                           (recur (petri/step (:state r)
                                              (into {} (map (juxt :id #(hash-map :value (:request %))))
                                                    (:requests r)))))))
             result  (tc/quick-check
                      50
                      (prop/for-all [ns (gen/vector gen/small-integer 0 12)]
                        (= (petri/run direct {:n ns}) (finish {:n ns}))))]
         (is (:pass? result) (pr-str result))))))
