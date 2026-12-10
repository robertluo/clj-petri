(ns robertluo.clj-petri.net-test
  (:require
   [clojure.test :refer [deftest is testing]]
   [robertluo.clj-petri.net :as net]
   [robertluo.clj-petri.schema :as schema]))

(def order-flow
  {:name   :order-flow
   :places {:order     {:schema [:map [:id :uuid]] :doc "Incoming order"}
            :paid      {}
            :shipped   {}
            :cancelled {}
            :late      {}}
   :transitions
   {:pay  {:in       [:order]
           :out      [:xor :paid :cancelled]
           :timing   [:window 0 5000]
           :priority 2}
    :ship {:in      [[:exactly 2 :paid]]
           :out     [:and :shipped :late]
           :read    [:order]
           :inhibit [:cancelled]
           :reset   [:late]}}
   :terminals [:shipped :cancelled]})

(defn- errors [data]
  (some-> (schema/explain data) schema/humanize))

(defn- structural [data]
  (mapv :error (net/structural-errors data)))

(deftest schema-test
  (testing "valid net data"
    (is (nil? (schema/explain order-flow)))
    (is (nil? (schema/explain {:name "minimal" :places {}}))))
  (testing "places used but not declared"
    (is (= ["undeclared places: [:nope :zz]"]
           (errors (assoc-in order-flow [:transitions :ship :out] [:and :nope [:xor :zz]]))))
    (is (= ["undeclared places: [:gone]"]
           (errors (assoc order-flow :terminals [:gone])))))
  (testing "misspelt keys are rejected"
    (is (= {:transitions {:ship {:ouput ["disallowed key"]}}}
           (errors (assoc-in order-flow [:transitions :ship :ouput] :shipped)))))
  (testing "malformed arcs and timing"
    (is (some? (errors (assoc-in order-flow [:transitions :ship :out] [:or :paid]))))
    (is (some? (errors (assoc-in order-flow [:transitions :ship :in] [[:exactly 0 :paid]]))))
    (is (some? (errors (assoc-in order-flow [:transitions :ship :timing] [:window 1])))))
  (testing "an action is a function"
    (is (= {:transitions {:ship {:action ["should be a function"]}}}
           (errors (assoc-in order-flow [:transitions :ship :action] :not-a-fn)))))
  (testing "a place :schema must itself be a malli schema"
    (is (= {:places {:paid {:schema ["should be a valid malli schema"]}}}
           (errors (assoc-in order-flow [:places :paid :schema] [:not-a-schema]))))))

(deftest structural-rules-test
  (let [net {:name   :rules
             :places {:a {} :b {} :c {} :d {}}
             :transitions {}}
        with (fn [t & {:as more}] (merge (assoc-in net [:transitions :t] t) more))]
    (is (= [] (structural order-flow)))
    (is (= ["two input arcs on :a: use one arc with :exactly or :at-least"]
           (structural (with {:in [:a [:exactly 2 :a]]}))))
    (is (= ["reads :a, which it consumes: the input arc already gives the action its tokens"]
           (structural (with {:in [:a] :read [:a]}))))
    (is (= ["a :deadline must be positive"] (structural (with {:timing [:deadline 0]}))))
    (is (= ["a :window must not end before it starts"] (structural (with {:timing [:window 5 1]}))))
    (is (= ["an :xor needs at least two children"] (structural (with {:out [:xor :a]}))))
    (is (= ["a :timeout must be positive"] (structural (with {:in [:a] :out [:timeout 0 :b]}))))
    (is (= ["an output spec has at most one :timeout, this one has 2"]
           (structural (with {:out [:and [:timeout 5 :a] [:timeout 6 :b]]}))))
    (is (= ["an :xor may not appear inside a :timeout: the timeout outcome is one fixed set of places"]
           (structural (with {:out [:timeout 5 [:xor :a :b]]}))))
    (is (= [":forward may only appear inside a :timeout"]
           (structural (with {:in [:a] :out [:xor :b [:forward :a :c]]}))))
    (is (= [":forward must forward an input place, not :d"]
           (structural (with {:in [:a] :out [:timeout 5 [:forward :d :c]]}))))
    (is (= ["an output branch names :a twice"] (structural (with {:out [:and :a :a]}))))
    (is (= ["two output branches both claim [:a :b]: no write can tell them apart"]
           (structural (with {:out [:xor [:and :a :b] [:and :b :a]]}))))
    (is (= [{:place :a :error "terminal place :a is consumed by :t: a terminal place must be neither"}]
           (net/structural-errors (with {:in [:a]} :terminals [:a]))))))

(deftest compile-net-test
  (let [{:keys [transitions terminals order data]} (net/compile-net order-flow)
        {:keys [pay ship]} transitions]
    (is (= order-flow data))
    (is (= #{:shipped :cancelled} terminals))
    (is (= [:pay :ship] order))
    (testing "arcs are normalised"
      (is (= [{:place :order :kind :one :n 1}] (:in pay)))
      (is (= [{:place :paid :kind :exactly :n 2}] (:in ship)))
      (is (= [[:order] [:cancelled] [:late]] ((juxt :read :inhibit :reset) ship))))
    (testing "timing becomes an interval, and priority defaults to 0"
      (is (= [0 5000] (:interval pay)))
      (is (true? (:reapable? pay)))
      (is (= [0 net/inf] (:interval ship)))
      (is (false? (:reapable? ship)))
      (is (= [2 0] (map :priority [pay ship]))))
    (testing "output branches"
      (is (= [#{:paid} #{:cancelled}] (:branches pay)))
      (is (= [#{:shipped :late}] (:branches ship))))))

(deftest branches-test
  (is (= [[:a :c] [:a :d] [:b :c] [:b :d]] (net/branches [:and [:xor :a :b] [:xor :c :d]])))
  (is (= [[:a] [:b :c]] (net/branches [:xor :a [:and :b :c]])))
  (is (= [[:a] [:b]] (net/branches [:xor :a [:timeout 5 [:forward :x :b]]]))))

(deftest timing-test
  (is (= {:immediate [0 net/inf] :delayed [5 net/inf] :deadline [0 5] :exact [5 5] :window [1 5]}
         {:immediate (net/interval :immediate)
          :delayed   (net/interval [:delayed 5])
          :deadline  (net/interval [:deadline 5])
          :exact     (net/interval [:exact 5])
          :window    (net/interval [:window 1 5])}))
  #?(:clj (is (= [10 net/inf] (net/interval [:delayed (java.time.Duration/ofMillis 10)])))))

(deftest compile-net-errors-test
  (let [e (try (net/compile-net (assoc order-flow :terminals [:gone]))
               (catch #?(:clj Exception :cljs :default) e e))]
    (is (= "Invalid net data" (ex-message e)))
    (is (= ["undeclared places: [:gone]"] (:errors (ex-data e)))))
  (let [e (try (net/compile-net (assoc-in order-flow [:transitions :pay :out]
                                          [:timeout 5000 [:xor :paid :cancelled]]))
               (catch #?(:clj Exception :cljs :default) e e))]
    (is (= [{:transition :pay
             :error "an :xor may not appear inside a :timeout: the timeout outcome is one fixed set of places"}]
           (:errors (ex-data e))))))
