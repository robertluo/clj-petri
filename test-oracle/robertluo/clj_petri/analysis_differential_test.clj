(ns robertluo.clj-petri.analysis-differential-test
  "clj-petri's analysis against libpetri's, on random immediate nets, where
  libpetri's timed state class graph is the graph of reachable markings."
  (:require
   [clojure.test.check.clojure-test :refer [defspec]]
   [clojure.test.check.generators :as gen]
   [clojure.test.check.properties :as prop]
   [robertluo.clj-petri.analysis :as analysis]
   [robertluo.clj-petri.net :as net]
   [robertluo.clj-petri.oracle :as oracle])
  (:import
   [java.util Random]))

(def places (mapv #(keyword (str "p" %)) (range 5)))

(defn- pick [^Random r xs] (nth xs (.nextInt r (count xs))))

(defn- random-out [^Random r ins]
  (let [[a b c] (shuffle places)
        one-in  (first (filter keyword? ins))]
    (case (.nextInt r 7)
      (0 1) a
      2 [:and a b]
      3 [:xor a b]
      4 [:xor a [:and b c]]
      5 [:xor a [:timeout 5 b]]
      6 (if one-in [:xor a [:timeout 5 [:and b [:forward one-in c]]]] a))))

(defn- random-transition [^Random r]
  (let [ins    (vec (for [p (take (inc (.nextInt r 2)) (shuffle places))]
                      (case (.nextInt r 6)
                        (0 1 2) p
                        3 [:exactly 2 p]
                        4 [:all p]
                        5 [:at-least 2 p])))
        input? (set (map #(if (keyword? %) % (peek %)) ins))]
    (cond-> {:in ins}
      (pos? (.nextInt r 4))   (assoc :out (random-out r ins))
      (zero? (.nextInt r 4))  (assoc :read [(pick r (vec (remove input? places)))])
      (zero? (.nextInt r 5))  (assoc :inhibit [(pick r places)])
      (zero? (.nextInt r 6))  (assoc :reset [(pick r places)]))))

(defn- random-case [seed]
  (let [r     (Random. seed)
        ts    (into {} (for [i (range (inc (.nextInt r 4)))]
                         [(keyword (str "t" i)) (random-transition r)]))
        env   (when (zero? (.nextInt r 3)) (pick r places))
        data  (cond-> {:name :random :places (zipmap places (repeat {})) :transitions ts}
                env                    (assoc-in [:places env] {:environment true})
                (zero? (.nextInt r 3)) (assoc :terminals [(pick r places)]))]
    {:data    data
     :marking (into {} (for [p places :let [n (.nextInt r 3)] :when (pos? n)] [p n]))
     :opts    {:goals            [(pick r places)]
               :max-classes      (pick r [50 300 2000])
               :environment-mode (pick r [:ignore :always-available [:bounded 1] [:bounded 2]])}}))

(def gen-case
  (gen/such-that (fn [{:keys [data]}] (empty? (net/structural-errors data)))
                 (gen/fmap random-case gen/large-integer)
                 100))

(defn- ours [{:keys [data marking opts]}]
  (select-keys (analysis/liveness (net/compile-net data) (assoc opts :marking marking))
               [:goal-live? :l4-live? :complete? :state-classes]))

(defn- theirs [{:keys [data marking opts]}]
  (oracle/liveness data (assoc opts :marking marking)))

(defspec liveness-agrees-with-libpetri 300
  (prop/for-all [c gen-case]
                (= (theirs c) (ours c))))

;;; verify, against libpetri's enumeration route

(defn- random-property [^Random r]
  (let [[a b c] (shuffle places)]
    (case (.nextInt r 6)
      0 :deadlock-free
      1 :terminates-at-sink
      2 [:mutual-exclusion a b]
      3 [:place-bound a (.nextInt r 3)]
      4 [:unreachable a b]
      5 [:quiescent-count [a c] (.nextInt r 2) (when (zero? (.nextInt r 2)) (+ 1 (.nextInt r 2)))])))

(def gen-verify-case
  (gen/fmap (fn [[c seed]]
              (let [r (Random. seed)]
                (-> c
                    (update :data (fn [d] (update d :places update-vals (constantly {}))))
                    (assoc :property (random-property r)
                           :sinks (when (zero? (.nextInt r 2)) [(pick r places)])))))
            (gen/tuple gen-case gen/large-integer)))

(defn- quiescence? [property]
  (contains? #{:deadlock-free :terminates-at-sink :quiescent-count}
             (if (keyword? property) property (first property))))

(defn- verdicts
  "Both verdicts, or nil when libpetri did not decide by enumeration. For a
  quiescence property only the verdict: libpetri explores a stubborn-set
  reduction there (VER-024), so its counterexample may take another path."
  [{:keys [data marking property sinks] :as c}]
  (let [theirs (oracle/verify data property {:marking marking :sinks sinks})]
    (when (= "ENUMERATION" (:route theirs))
      (cond->> [(dissoc theirs :route)
       (let [r (analysis/verify (net/compile-net data) property
                                {:marking marking :sinks sinks :max-states 50000})]
         (cond-> {:verdict (:verdict r)}
           (= :violated (:verdict r))
           (assoc :transitions (get-in r [:counterexample :transitions])
                  :markings (get-in r [:counterexample :markings]))))]
        (quiescence? property) (mapv #(select-keys % [:verdict]))))))

(defspec verify-agrees-with-libpetri 300
  (prop/for-all [c gen-verify-case]
                (let [[theirs ours] (verdicts c)]
                  (= theirs ours))))

;;; Timed liveness, against libpetri's state class graph

(defn- random-timing [^Random r finite-only?]
  (let [a (.nextInt r 4) b (+ a (.nextInt r 4))]
    (case (.nextInt r (if finite-only? 3 5))
      0 [:deadline (inc b)]
      1 [:window a b]
      2 [:exact a]
      3 [:delayed a]
      4 :immediate)))

(defn- timed-case
  "A random case with timing on every transition. `finite-only?` gives
  every transition a finite latest bound and keeps the net clear of what
  makes libpetri split transitions (terminals, inhibitors, resets, inputs
  taking every token), so no unbounded clock ever exists."
  [seed finite-only?]
  (let [r (Random. (+ 7 seed))
        c (random-case seed)
        c (if finite-only?
            (-> c
                (update :data dissoc :terminals)
                (update-in [:data :transitions] update-vals
                           (fn [t] (-> t
                                       (dissoc :inhibit :reset)
                                       (update :in (fn [ins] (mapv #(if (and (vector? %) (#{:all :at-least} (first %)))
                                                                      (peek %) %)
                                                                   ins)))))))
            c)]
    (update-in c [:data :transitions] update-vals #(assoc % :timing (random-timing r finite-only?)))))

(defn- gen-timed [finite-only?]
  (gen/such-that (fn [{:keys [data]}] (empty? (net/structural-errors data)))
                 (gen/fmap #(timed-case % finite-only?) gen/large-integer)
                 100))

(defspec timed-liveness-agrees-with-libpetri 200
  (prop/for-all [c (gen-timed true)]
                (= (theirs c) (ours c))))

(defspec timed-liveness-closes-whenever-libpetri-does 200
  ;; libpetri stands in 100 years for "no deadline", so a persistent clock's
  ;; bound can drift down firing after firing and its graph never close
  ;; where ours does; wherever libpetri does close, we agree.
  (prop/for-all [c (gen-timed false)]
                (let [t (theirs c) o (ours c)]
                  (or (not (:complete? t))
                      (= (select-keys t [:goal-live? :l4-live? :complete?])
                         (select-keys o [:goal-live? :l4-live? :complete?]))))))
