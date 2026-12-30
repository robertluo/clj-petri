(ns robertluo.clj-petri.engine-test
  "The executor's semantics on a fake clock: synchronous actions, and time
  that jumps to each timing boundary."
  (:require
   [clojure.test :refer [deftest is testing]]
   [robertluo.clj-petri.engine :as engine]
   [robertluo.clj-petri.net :as net]))

(defn- fx [events clock]
  {:emit    #(swap! events conj (assoc % :at @clock))
   :instant (constantly nil)
   :defer   (fn [_ _] (throw (ex-info "only synchronous actions here" {})))})

(defn- step-until-done
  "Runs cycles from `state` until the run ends, jumping the clock to each
  timing boundary while nothing else is left to do."
  [state fx clock]
  (loop [state state n 0]
    (let [state (engine/cycle state fx @clock)]
      (cond
        (:reason state)       state
        (< 10000 n)           (throw (ex-info "run does not end" {:state state}))
        (engine/idle? state)  (if-let [b (engine/next-boundary state @clock)]
                                (do (swap! clock + (max 1 b)) (recur state (inc n)))
                                (throw (ex-info "stuck with nothing to wait for" {})))
        :else                 (recur state (inc n))))))

(defn run-sync
  "Runs net data from `marking` on a fake clock. Returns the final state
  plus `:events`, each with `:at`, the clock reading it happened at."
  ([net-data marking] (run-sync net-data marking {}))
  ([net-data marking {:keys [tolerance] :or {tolerance 0}}]
   (let [events (atom [])
         clock  (atom 0)
         state  (step-until-done (engine/initial-state (net/compile-net net-data) marking
                                                       {:tolerance tolerance})
                                 (fx events clock) clock)]
     (assoc state :events @events :marking (engine/marking-snapshot state)))))

(defn- started
  "`[[transition clock] ...]` of every start, in order."
  [{:keys [events]}]
  (for [{:keys [type transition at]} events :when (= :transition-started type)]
    [transition at]))

(defn- passing [k] (fn [inputs] {k (val (first inputs))}))

;;; Arcs

(deftest consumption-test
  (testing "inputs are taken oldest first; :all and :at-least take every token"
    (let [seen (atom nil)
          net  {:name :consume
                :places {:one {} :two {} :all {} :many {} :conf {} :out {}}
                :transitions
                {:t {:in   [:one [:exactly 2 :two] [:all :all] [:at-least 2 :many]]
                     :read [:conf]
                     :out  :out
                     :action (fn [inputs] (reset! seen inputs) {:out :done})}}}
          {:keys [marking]} (run-sync net {:one [1 2] :two [:a :b :c] :all [:x :y]
                                           :many [7 8 9] :conf [:c1 :c2]})]
      (is (= {:one 1 :two [:a :b] :all [:x :y] :many [7 8 9] :conf :c1} @seen))
      (is (= {:one [2] :two [:c] :conf [:c1 :c2] :out [:done]} marking))))
  (testing "a reset arc drains its place, then the firing's deposits land there"
    (let [net {:name :reset
               :places {:in {} :junk {}}
               :transitions {:t {:in [:in] :reset [:junk] :out :junk :action (passing :junk)}}}]
      (is (= {:junk [:fresh]} (:marking (run-sync net {:in [:fresh] :junk [1 2 3]}))))))
  (testing "an inhibitor place blocks its transition while marked"
    (let [net {:name :inhibit
               :places {:in {} :stop {} :out {}}
               :transitions {:t {:in [:in] :inhibit [:stop] :out :out :action (passing :out)}}}]
      (is (= {:in [1] :stop [:x]} (:marking (run-sync net {:in [1] :stop [:x]}))))
      (is (= {:out [1]} (:marking (run-sync net {:in [1]})))))))

;;; Scheduling

(deftest priority-test
  (let [net {:name :prio
             :places {:p {} :hi {} :lo {}}
             :transitions {:hi {:in [:p] :out :hi :priority 5 :action (passing :hi)}
                           :lo {:in [:p] :out :lo :priority 1 :action (passing :lo)}}}]
    (is (= {:hi [1]} (:marking (run-sync net {:p [1]}))))
    (testing "equal priorities on an all-immediate net go by name"
      (is (= {:hi [1]} (:marking (run-sync (assoc-in net [:transitions :lo :priority] 5) {:p [1]})))))))

(deftest delayed-and-immediate-test
  (testing "a ready immediate transition beats a delayed one whatever their priorities"
    (let [net {:name :race
               :places {:p {} :fast {} :slow {}}
               :transitions {:fast {:in [:p] :out :fast :action (passing :fast)}
                             :slow {:in [:p] :out :slow :priority 9 :timing [:delayed 10]
                                    :action (passing :slow)}}}]
      (is (= {:fast [1]} (:marking (run-sync net {:p [1]}))))))
  (testing "a delayed transition fires once its delay has passed"
    (let [net {:name :delay
               :places {:p {} :q {}}
               :transitions {:t {:in [:p] :out :q :timing [:delayed 10] :action (passing :q)}}}]
      (is (= [[:t 10]] (started (run-sync net {:p [1]})))))))

(deftest clock-restart-test
  (testing "a firing that empties a place restarts the clocks it disabled, even when it refills the place"
    (let [net {:name :restart
               :places {:p {} :q {} :r {}}
               :transitions {:a {:in [:p :q] :out :p :timing [:delayed 5] :action (passing :p)}
                             :b {:in [:p] :out :r :timing [:delayed 10] :action (passing :r)}}}
          run (run-sync net {:p [1] :q [2]})]
      (is (= [[:a 5] [:b 15]] (started run)))
      (is (some #(= [:transition-clock-restarted :b 5] ((juxt :type :transition :at) %))
                (:events run)))))
  (testing "surplus tokens keep the clock running"
    (let [net {:name :surplus
               :places {:p {} :q {} :r {} :s {}}
               :transitions {:a {:in [:p :q] :out :s :timing [:delayed 5] :action (passing :s)}
                             :b {:in [:p] :out :r :timing [:delayed 10] :action (passing :r)}}}]
      (is (= [[:a 5] [:b 10]] (started (run-sync net {:p [1 2] :q [3]})))))))

(deftest deadline-test
  (let [net  {:name :late
              :places {:p {} :q {}}
              :transitions {:t {:in [:p] :out :q :timing [:window 50 60] :action (passing :q)}}}
        net  (net/compile-net net)
        evts (atom [])
        fx   {:emit #(swap! evts conj %) :instant (constantly nil) :defer (fn [_ _])}]
    (testing "a window transition is reaped, not fired, once it is too late"
      (let [state (engine/cycle (engine/initial-state net {:p [1]} {:tolerance 5}) fx 0)
            state (engine/cycle state fx 66)]
        (is (= [:transition-enabled :transition-timed-out] (map :type @evts)))
        (is (= {:p [1]} (engine/marking-snapshot state)))
        (testing "a reaped transition holds no clock, so the run is quiescent"
          (is (= :quiescent (:reason (engine/cycle state fx 70)))))))
    (testing "within the tolerance it still fires"
      (reset! evts [])
      (let [state (engine/cycle (engine/initial-state net {:p [1]} {:tolerance 5}) fx 0)
            state (engine/cycle state fx 64)]
        (is (= {:q [1]} (engine/marking-snapshot state)))))))

(deftest same-pass-deposits-test
  (testing "a token deposited in a pass is not seen by transitions later in the same pass"
    (let [net {:name :pass
               :places {:p {} :q {} :out {}}
               :transitions {:a {:in [:p :q] :out :p :priority 2 :action (fn [{:keys [q]}] {:p q})}
                             :b {:in [:p] :out :out :priority 1 :action (passing :out)}}}
          run (run-sync net {:p [1] :q [2]})]
      (is (= {:out [2]} (:marking run)))
      (is (= [:a :b] (map first (started run))))
      (is (= [:transition-enabled :transition-enabled
              :token-removed :token-removed :transition-started :token-added :transition-completed
              :transition-enabled
              :token-removed :transition-started :token-added :transition-completed]
             (map :type (:events run)))))))

(deftest no-action-test
  (testing "a transition without outputs needs no action: it only consumes"
    (let [run (run-sync {:name :drop :places {:p {}} :transitions {:t {:in [:p]}}} {:p [1 2]})]
      (is (= {} (engine/marking-snapshot run)))
      (is (= [] (:errors run)))
      (is (= [:t :t] (map first (started run)))))))

;;; Ending

(deftest terminal-test
  (let [net {:name :terminal
             :places {:p {} :done {} :more {}}
             :transitions {:finish {:in [:p] :out :done :priority 2 :action (passing :done)}
                           :other  {:in [:p] :out :more :priority 1 :action (passing :more)}}
             :terminals [:done]}]
    (testing "a deposit into a terminal place ends the run at once"
      (let [run (run-sync net {:p [1 2]})]
        (is (= :terminal (:reason run)))
        (is (= {:done [1] :p [2]} (engine/marking-snapshot run)))))
    (testing "a terminal place marked from the start fires nothing"
      (let [run (run-sync net {:p [1] :done [0]})]
        (is (= :terminal (:reason run)))
        (is (empty? (started run)))))))

(deftest failure-test
  (let [net {:name :fail
             :places {:p {} :a {} :b {}}
             :transitions {:boom {:in [:p] :out :a :action (fn [_] (throw (ex-info "boom" {})))}
                           :both {:in [:a] :out [:xor :a :b] :action (fn [_] {:a 1 :b 2})}}}]
    (testing "a failed action loses its tokens; the run goes on"
      (let [run (run-sync net {:p [1]})]
        (is (= :quiescent (:reason run)))
        (is (= {} (engine/marking-snapshot run)))
        (is (= [[:boom "boom"]] (map (juxt :transition (comp ex-message :error)) (:errors run))))))
    (testing "outputs that match no single branch fail the firing"
      (let [run (run-sync net {:a [0]})]
        (is (= [[:both "Output of :both does not match its spec: it wrote [:a :b], which no single branch claims"]]
               (map (juxt :transition (comp ex-message :error)) (:errors run))))
        (is (= {} (engine/marking-snapshot run)))))))
