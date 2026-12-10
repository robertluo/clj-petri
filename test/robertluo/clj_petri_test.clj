(ns robertluo.clj-petri-test
  (:require
   [clojure.test :refer [deftest is testing]]
   [robertluo.clj-petri :as sut]
   [robertluo.clj-petri.schema :as schema])
  (:import
   [java.time Duration]
   [org.libpetri.core Arc$In$All Arc$In$AtLeast Arc$In$Exactly Arc$In$One
    Arc$Out$And Arc$Out$ForwardInput Arc$Out$Place Arc$Out$Timeout Arc$Out$Xor
    TransitionAction]))

(def order-flow
  {:name   :order-flow
   :places {:order     {:schema [:map [:id :uuid]] :doc "Incoming order"}
            :paid      {}
            :shipped   {}
            :cancelled {}
            :late      {}}
   :transitions
   {:pay  {:in       [:order]
           :out      [:xor :paid :cancelled [:timeout 5000 :late]]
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

(defn- place-names [places]
  (set (map #(.name %) places)))

(deftest schema-test
  (testing "valid net data"
    (is (nil? (schema/explain order-flow)))
    (is (nil? (schema/explain {:name "minimal" :places {}}))))
  (testing "places used but not declared"
    (is (= ["undeclared places: [:nope :zz]"]
           (errors (assoc-in order-flow [:transitions :ship :out]
                             [:and :nope [:xor :zz]]))))
    (is (= ["undeclared places: [:gone]"]
           (errors (assoc order-flow :terminals [:gone])))))
  (testing "misspelt keys are rejected"
    (is (= {:transitions {:ship {:ouput ["disallowed key"]}}}
           (errors (assoc-in order-flow [:transitions :ship :ouput] :shipped)))))
  (testing "malformed arcs and timing"
    (is (some? (errors (assoc-in order-flow [:transitions :ship :out] [:or :paid]))))
    (is (some? (errors (assoc-in order-flow [:transitions :ship :in] [[:exactly 0 :paid]]))))
    (is (some? (errors (assoc-in order-flow [:transitions :ship :timing] [:window 1])))))
  (testing "a place :schema must itself be a malli schema"
    (is (= {:places {:paid {:schema ["should be a valid malli schema"]}}}
           (errors (assoc-in order-flow [:places :paid :schema] [:not-a-schema]))))))

(deftest compile-net-test
  (let [{:keys [net places transitions data]} (sut/compile-net order-flow)
        {:keys [pay ship]} transitions]
    (testing "net, places and terminals"
      (is (= "order-flow" (.name net)))
      (is (= #{"order" "paid" "shipped" "cancelled" "late"} (place-names (.places net))))
      (is (= #{"shipped" "cancelled"} (place-names (.terminals net))))
      (is (= "order" (.name (:order places))))
      (is (= Object (.tokenType (:order places))))
      (is (= order-flow data)))
    (testing "input arcs"
      (is (instance? Arc$In$One (first (.inputSpecs pay))))
      (let [arc (first (.inputSpecs ship))]
        (is (instance? Arc$In$Exactly arc))
        (is (= 2 (.count ^Arc$In$Exactly arc)))))
    (testing "output specs nest"
      (let [xor ^Arc$Out$Xor (.outputSpec pay)
            [paid _ timeout] (.children xor)]
        (is (instance? Arc$Out$Xor xor))
        (is (instance? Arc$Out$Place paid))
        (is (instance? Arc$Out$Timeout timeout))
        (is (= (Duration/ofSeconds 5) (.after ^Arc$Out$Timeout timeout))))
      (is (instance? Arc$Out$And (.outputSpec ship))))
    (testing "read, inhibitor and reset arcs"
      (is (= #{"order"} (place-names (map #(.place %) (.reads ship)))))
      (is (= #{"cancelled"} (place-names (map #(.place %) (.inhibitors ship)))))
      (is (= #{"late"} (place-names (map #(.place %) (.resets ship))))))
    (testing "timing and priority"
      (is (= Duration/ZERO (.earliest (.timing pay))))
      (is (= (Duration/ofSeconds 5) (.latest (.timing pay))))
      (is (= 2 (.priority pay))))))

(deftest arc-variants-test
  (let [net {:name   :variants
             :places {:a {} :b {} :c {} :d {}}
             :transitions
             {:t1 {:in [[:at-least 2 :a] [:all :b]] :out [:timeout 100 [:forward :a :c]]}
              :t2 {:in [:c] :out :d :timing [:delayed (Duration/ofMillis 10)]}
              :t3 {:in [:d] :out :a :timing :immediate
                   :action (TransitionAction/passthrough)}}}
        {:keys [t1 t2 t3]} (:transitions (sut/compile-net net))
        [at-least all]     (.inputSpecs t1)]
    (is (instance? Arc$In$AtLeast at-least))
    (is (= 2 (.minimum ^Arc$In$AtLeast at-least)))
    (is (instance? Arc$In$All all))
    (is (instance? Arc$Out$ForwardInput (.child ^Arc$Out$Timeout (.outputSpec t1))))
    (is (= (Duration/ofMillis 10) (.earliest (.timing t2))))
    (is (TransitionAction/isPassthrough (.action t3)))))

(deftest compile-net-errors-test
  (testing "invalid data throws with humanized errors"
    (let [e (try (sut/compile-net (assoc order-flow :terminals [:gone]))
                 (catch clojure.lang.ExceptionInfo e e))]
      (is (= "Invalid net data" (ex-message e)))
      (is (= ["undeclared places: [:gone]"] (:errors (ex-data e))))))
  (testing "libpetri's own structural checks still apply"
    (is (thrown-with-msg? IllegalArgumentException #"IO-013"
          (sut/compile-net
           (assoc-in order-flow [:transitions :pay :out]
                     [:timeout 5000 [:xor :paid :cancelled]]))))))
