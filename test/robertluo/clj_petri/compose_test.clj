(ns robertluo.clj-petri.compose-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [robertluo.clj-petri :as petri]
   [robertluo.clj-petri.compose :as sut]
   [robertluo.clj-petri.schema :as schema]))

(def doubler
  "A subnet: takes a number from :in, puts its double in :out."
  {:name   :doubler
   :places {:in {} :mid {} :out {}}
   :transitions
   {:double {:in [:in] :out :mid :action (fn [{:keys [in]}] {:mid (* 2 in)})}
    :emit   {:in [:mid] :out :out :action (fn [{:keys [mid]}] {:out mid})}}
   :terminals [:out]})

(deftest instance-test
  (testing "unbound places and all transitions are prefixed; arcs follow"
    (let [{:keys [places transitions]} (sut/instance doubler :d1 {:in :source})]
      (is (= #{:d1/mid :d1/out} (set (keys places))))
      (is (= #{:d1/double :d1/emit} (set (keys transitions))))
      (is (= [:source] (get-in transitions [:d1/double :in])))
      (is (= :d1/mid (get-in transitions [:d1/double :out])))))
  (testing "nested prefixes"
    (is (= :outer.d1/mid
           (-> (sut/instance doubler :d1) (assoc :name :x) (sut/instance :outer)
               :places keys set :outer.d1/mid))))
  (testing "nested arcs keep their structure"
    (let [net {:name   :n
               :places {:a {} :b {} :c {} :late {}}
               :transitions
               {:t {:in      [[:exactly 2 :a] [:all :b]]
                    :out     [:xor :c [:timeout 10 [:forward :a :late]]]
                    :read    [:c] :inhibit [:late] :reset [:b]}}}
          t   (get-in (sut/instance net :i {:c :host-c}) [:transitions :i/t])]
      (is (= {:in      [[:exactly 2 :i/a] [:all :i/b]]
              :out     [:xor :host-c [:timeout 10 [:forward :i/a :i/late]]]
              :read    [:host-c] :inhibit [:i/late] :reset [:i/b]}
             t))))
  (testing "invalid prefixes and bindings"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"must not contain /"
          (sut/instance doubler "a/b")))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"does not have"
          (sut/instance doubler :d1 {:nope :x})))))

(def pipeline
  "Two doublers in a row, sharing :middle."
  (sut/compose {:name :pipeline :places {:source {} :middle {} :sink {}} :terminals [:sink]}
               (sut/instance doubler :d1 {:in :source :out :middle})
               (sut/instance doubler :d2 {:in :middle :out :sink})))

(deftest compose-test
  (testing "the result is valid net data"
    (is (nil? (schema/explain pipeline))))
  (testing "it runs"
    (is (= {:sink [12]}
           (:marking (petri/run (petri/compile-net pipeline) {:source [3]})))))
  (testing "DOT draws one cluster per instance"
    (let [dot (petri/dot (petri/compile-net pipeline))]
      (is (str/includes? dot "cluster_d1"))
      (is (str/includes? dot "cluster_d2"))))
  (testing "a missing host place is reported by the schema"
    (is (= ["undeclared places: [:source]"]
           (schema/humanize
            (schema/explain (sut/compose {:name :h :places {:middle {}}}
                                         (sut/instance doubler :d1 {:in :source :out :middle})))))))
  (testing "clashing names"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"clash"
          (sut/compose pipeline (sut/instance doubler :d1 {:in :source :out :sink}))))))

(deftest fuse-test
  (let [shared (-> {:name :shared :places {:jobs {}}}
                   (sut/compose (sut/instance doubler :d1 {:in :jobs})
                                (sut/instance doubler :d2 {:in :jobs}))
                   (sut/fuse {:results [:d1/out :d2/out]}))]
    (testing "members are replaced by the fused place"
      (is (= #{:jobs :d1/mid :d2/mid :results} (set (keys (:places shared)))))
      (is (= :results (get-in shared [:transitions :d1/emit :out])))
      (is (= :results (get-in shared [:transitions :d2/emit :out])))
      (is (nil? (schema/explain shared))))
    (testing "both instances feed the fused place"
      (is (= [2 4 6]
             (sort (get-in (petri/run (petri/compile-net shared) {:jobs [1 2 3]})
                           [:marking :results]))))))
  (testing "the fused place keeps an existing spec, else the first member's"
    (let [net {:name :f :places {:a {:doc "a"} :b {:doc "b"} :c {:doc "c"}}}]
      (is (= {:doc "a"} (get-in (sut/fuse net {:ab [:a :b]}) [:places :ab])))
      (is (= {:doc "c"} (get-in (sut/fuse net {:c [:a :c]}) [:places :c]))))))

(deftest renamed-actions-test
  (testing "actions see their own place names, also when async and nested"
    (let [async-doubler (assoc-in doubler [:transitions :double :action]
                                  (fn [{:keys [in]}]
                                    (java.util.concurrent.CompletableFuture/completedFuture
                                     {:mid (petri/tokens [(* 2 in)])})))
          inner         (sut/compose {:name :inner :places {:a {} :b {}}}
                                     (sut/instance async-doubler :d {:in :a :out :b}))
          outer         (sut/compose {:name :outer :places {:x {} :y {}}}
                                     (sut/instance inner :i {:a :x :b :y}))]
      (is (contains? (:transitions outer) :i.d/double))
      (is (= {:y [10]} (:marking (petri/run (petri/compile-net outer) {:x [5]})))))))
