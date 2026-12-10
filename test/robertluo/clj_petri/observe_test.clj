(ns robertluo.clj-petri.observe-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [robertluo.clj-petri :as sut]))

(def inc-net
  {:name   :inc
   :places {:a {} :b {}}
   :transitions
   {:t {:in [:a] :out :b :action (fn [{:keys [a]}] {:b (inc a)})}}})

(deftest events-test
  (let [seen   (atom [])
        result (sut/run (sut/compile-net inc-net) {:a [1]}
                        {:events? true :on-event #(swap! seen conj %)})
        events (:events result)]
    (testing "events are kept in order, as data"
      (is (= [:execution-started :marking-snapshot :transition-enabled :token-removed
              :transition-started :token-added :transition-completed :marking-snapshot
              :execution-completed]
             (map :type events))))
    (testing "names, tokens and markings are translated"
      (is (= {:transition :t :consumed [1]}
             (select-keys (first (filter #(= :transition-started (:type %)) events))
                          [:transition :consumed])))
      (is (= {:place :b :value 2}
             (select-keys (first (filter #(= :token-added (:type %)) events))
                          [:place :value])))
      (is (= {:b [2]} (:marking (last (filter #(= :marking-snapshot (:type %)) events)))))
      (is (instance? java.time.Instant (:timestamp (first events)))))
    (testing ":on-event sees the same events as they happen"
      (is (= events @seen)))))

(deftest failure-events-test
  (let [net    (assoc-in inc-net [:transitions :t :action] (fn [_] (throw (ex-info "boom" {}))))
        events (:events (sut/run (sut/compile-net net) {:a [1]} {:events? true}))]
    (is (= {:type :transition-failed :transition :t :error-message "boom"}
           (select-keys (first (filter #(= :transition-failed (:type %)) events))
                        [:type :transition :error-message])))))

(deftest no-events-by-default-test
  (is (not (contains? (sut/run (sut/compile-net inc-net) {:a [1]}) :events))))

(deftest dot-test
  (let [compiled (sut/compile-net
                  (-> inc-net
                      (assoc-in [:transitions :t :timing] [:window 0 100])
                      (assoc-in [:transitions :t :priority] 3)))]
    (testing "default export"
      (let [dot (sut/dot compiled)]
        (is (str/starts-with? dot "digraph inc {"))
        (is (str/includes? dot "rankdir=TB"))
        (is (str/includes? dot "p_a -> t_t"))
        (is (str/includes? dot "t_t -> p_b"))
        (is (str/includes? dot "[0, 100]ms"))
        (is (str/includes? dot "prio=3"))))
    (testing "options"
      (let [dot (sut/dot compiled {:direction :left-right :intervals? false :priority? false})]
        (is (str/includes? dot "rankdir=LR"))
        (is (not (str/includes? dot "[0, 100]ms")))
        (is (not (str/includes? dot "prio=3")))))))
