(ns robertluo.clj-petri.runtime-differential-test
  "clj-petri's executor against libpetri's, on random untimed nets with
  synchronous actions: the same final marking, the same reason, and the same
  events in the same order."
  (:require
   [clojure.test.check.clojure-test :refer [defspec]]
   [clojure.test.check.generators :as gen]
   [clojure.test.check.properties :as prop]
   [robertluo.clj-petri :as petri]
   [robertluo.clj-petri.net :as net]
   [robertluo.clj-petri.oracle :as oracle])
  (:import
   [java.util Random]))

(def places (mapv #(keyword (str "p" %)) (range 6)))

(defn- pick [^Random r xs] (nth xs (.nextInt r (count xs))))

(defn- random-out
  "An output spec over `targets`, distinct places."
  [^Random r targets]
  (let [[a b c] (shuffle targets)]
    (case (if c (.nextInt r 4) (if b (.nextInt r 3) 0))
      0 a
      1 [:and a b]
      2 [:xor a b]
      3 [:xor a [:and b c]])))

(defn- random-transition
  "Inputs from places before index 4, outputs only to later places, so
  every run ends."
  [^Random r]
  (let [n-in    (inc (.nextInt r 2))
        ins     (take n-in (shuffle (range 4)))
        targets (map places (range (inc (apply max ins)) (count places)))
        arc     (fn [i] (let [p (places i)]
                          (case (.nextInt r 5)
                            (0 1) p
                            2 [:exactly 2 p]
                            3 [:all p]
                            4 [:at-least 2 p])))
        others  (remove (set (map places ins)) places)]
    (cond-> {:in (mapv arc ins) :out (random-out r targets)}
      (zero? (.nextInt r 3)) (assoc :read [(pick r others)])
      (zero? (.nextInt r 4)) (assoc :inhibit [(pick r places)])
      (zero? (.nextInt r 5)) (assoc :reset [(pick r places)])
      (zero? (.nextInt r 2)) (assoc :priority (.nextInt r 3)))))

(defn- random-net [seed]
  (let [r  (Random. seed)
        ts (into {} (for [i (range (inc (.nextInt r 4)))]
                      [(keyword (str "t" i)) (random-transition r)]))]
    (cond-> {:name :random :places (zipmap places (repeat {})) :transitions ts}
      (zero? (.nextInt r 3)) (assoc :terminals [:p5]))))

(defn- random-marking [seed]
  (let [r (Random. (inc seed))]
    (into {} (for [p places] [p (vec (repeatedly (.nextInt r 4) #(.nextInt r 10)))]))))

(def gen-case
  (gen/such-that
   (fn [[net-data]] (and (empty? (net/structural-errors net-data))
                         (not-any? (fn [t] (some #{:p5} (:read t))) (vals (:transitions net-data)))))
   (gen/fmap (fn [seed] [(random-net seed) (random-marking seed)]) gen/large-integer)
   100))

(defn- action
  "The same deterministic action for both engines: sums every value it is
  given, picks a branch by the sum, and writes sum+1 to each of its places."
  [{:keys [out]}]
  (let [branches (net/branches out)]
    (fn [inputs]
      (let [sum (reduce + (mapcat #(if (sequential? %) % [%]) (vals inputs)))
            branch (nth branches (mod sum (count branches)))]
        (for [p (distinct branch)] [p (inc sum)])))))

(defn- ours [net-data marking]
  (let [data (update net-data :transitions update-vals
                     (fn [t] (let [f (action t)] (assoc t :action #(into {} (f %))))))
        {:keys [marking reason events]} (petri/run (petri/compile-net data) marking {:events? true})]
    {:marking marking
     :reason  reason
     :events  (mapv (juxt :type :transition :place) events)}))

(defspec runs-agree-with-libpetri 300
  (prop/for-all [[net-data marking] gen-case]
                (let [actions (update-vals (:transitions net-data) action)]
                  (= (oracle/run net-data marking actions)
                     (ours net-data marking)))))
