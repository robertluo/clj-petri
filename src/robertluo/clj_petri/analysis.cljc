(ns robertluo.clj-petri.analysis
  "Static analysis of compiled nets, on token counts: values and actions play
  no part, and an action may write any branch of its output spec.

   - `liveness`: from every reachable marking can a goal place still be
     marked, and can every transition always fire again?
   - `verify`: does a property hold in every reachable marking? Answers
     `:proven`, `:violated` with a counterexample, or `:unknown`.
   - `coverability`: which places can grow without bound?

  An analysis marking is place keyword -> token count; a vector of values
  counts as its length, so a marking given to `robertluo.clj-petri/run`
  works here too.

  The semantics are libpetri's (VER-001, VER-004, VER-010, VER-002): before
  analysing, a transition that deposits into a place some transition tests
  non-monotonically (a terminal place, or one with an inhibitor, reset, `:all`
  or `:at-least` arc) is split into a start and a completion step, as the
  executor fires it in two; and a terminal place inhibits every transition.
  libpetri puts no limit on how many firings of a split transition overlap,
  more than its executor allows. Where the net data gives a `:concurrency`,
  that is the limit here.

  Environment places (`:environment true`) behave as `:environment-mode`
  says:

   - `:ignore` (default) they are ordinary places
   - `:always-available` the environment can always supply a token
   - `[:bounded n]` it can supply up to n

  `liveness` reads these as libpetri's state class graph does: an
  environment input is satisfied (up to n for `:bounded`) and never
  consumed. `verify` reads them as its SMT encoding does: an environment
  place is a counter the environment adds tokens to (while it holds fewer
  than n for `:bounded`), and under `:ignore` a net with environment places
  is never `:proven`."
  (:require
   [robertluo.clj-petri.net :as net]
   [robertluo.digraph :as g]))

;;; Markings

(defn- ->counts
  "An analysis marking from place -> count or place -> values; zero counts
  left out."
  [marking]
  (into {} (keep (fn [[p v]] (let [n (if (number? v) v (count v))] (when (pos? n) [p n]))))
        marking))

(defn- initial
  "The analysis marking of `marking` for compiled net `compiled`; throws on
  a place the net does not declare."
  [compiled marking]
  (doseq [p (keys marking)]
    (when-not (contains? (:places compiled) p)
      (throw (ex-info "Unknown place" {:place p}))))
  (->counts marking))

(defn- add [m p n]
  (let [v (+ (get m p 0) n)] (if (zero? v) (dissoc m p) (assoc m p v))))

;;; The analysed net (VER-004, EXEC-042)

(defn- in-arc-place [arc] (if (keyword? arc) arc (peek arc)))

(defn- tested-places
  "Places some transition tests non-monotonically, and every terminal."
  [{:keys [transitions terminals]}]
  (into (set terminals)
        (for [[_ {:keys [in inhibit reset]}] transitions
              p (concat inhibit reset
                        (for [arc in :when (and (vector? arc) (#{:all :at-least} (first arc)))]
                          (peek arc)))]
          p)))

(defn- in-flight-place [k] (keyword (str "inflight:" (subs (str k) 1))))
(defn- permit-place [k] (keyword (str "permit:" (subs (str k) 1))))
(defn- completion-key [k] (keyword (str "complete:" (subs (str k) 1))))

(defn- completion-out [spec]
  (if (keyword? spec)
    spec
    (let [[tag & args] spec]
      (case tag
        (:and :xor) (into [tag] (map completion-out) args)
        :timeout    (let [[after child] args] [tag after (completion-out child)])
        :forward    (second args)))))

(defn- multi-token-forward?
  "Does a `:timeout` of `t` forward an input that is not a one-token arc?
  libpetri cannot split such a transition."
  [{:keys [in out]}]
  (let [one? (set (filter keyword? in))]
    (some (fn [node] (and (vector? node) (= :forward (first node)) (not (one? (second node)))))
          (tree-seq vector? rest out))))

(defn split-in-flight
  "Net data with every transition that deposits into a non-monotonically
  tested place split in two (VER-004): `t`, with all its arcs and timing
  but depositing only into `:inflight:t`, and `:complete:t`, immediate,
  taking that token and depositing `t`'s outputs. Returns `[data note]`;
  when libpetri would refuse the split (a timeout forwarding more than one
  token), the data is returned whole with the reason in `note`.

  A split transition with a `:concurrency` also takes a token from
  `:permit:t`; `analysis-net` says how many there are and has the completion
  give it back."
  [{:keys [transitions] :as data}]
  (let [tested (tested-places data)
        split  (filter (fn [[_ t]] (some tested (some-> (:out t) net/branches flatten)))
                       transitions)]
    (cond
      (empty? split)
      [data nil]

      (some (comp multi-token-forward? val) split)
      [data (str "not split: " (key (first (filter (comp multi-token-forward? val) split)))
                 "'s timeout forwards more than one token")]

      :else
      [(reduce (fn [data [k t]]
                 (let [place  (in-flight-place k)
                       permit (when (:concurrency t) (permit-place k))]
                   (-> data
                       (assoc-in [:places place] {})
                       (assoc-in [:transitions k] (assoc t :out place))
                       (cond-> permit (-> (assoc-in [:places permit] {})
                                          (update-in [:transitions k :in] (fnil conj []) permit)))
                       (assoc-in [:transitions (completion-key k)]
                                 (cond-> {:in [place] :out (completion-out (:out t))}
                                   (:priority t) (assoc :priority (:priority t)))))))
               data
               split)
       nil])))

(defn- inhibit-terminals
  "Every terminal place inhibits every transition (EXEC-042)."
  [{:keys [terminals] :as data}]
  (if (empty? terminals)
    data
    (update data :transitions update-vals
            (fn [t] (update t :inhibit #(vec (distinct (concat % terminals))))))))

(defn analysis-net
  "The compiled net analysis explores for compiled net `compiled`: split for
  in-flight actions, terminals turned into inhibitors. `:source` maps each
  transition back to the caller's; `:note` says why a split was refused;
  `:permits` maps each permit place to the tokens it starts with."
  [compiled]
  (let [[data note] (split-in-flight (:data compiled))
        source      (into {} (for [k (keys (:transitions data))]
                               [k (or (some (fn [[orig]] (when (= k (completion-key orig)) orig))
                                            (:transitions (:data compiled)))
                                      k)]))
        limited     (for [[k {:keys [concurrency]}] (:transitions (:data compiled))
                          :when (contains? (:places data) (permit-place k))]
                      [k concurrency])]
    (assoc (reduce (fn [anet [k]]
                     (assoc-in anet [:transitions (completion-key k) :gives-back] (permit-place k)))
                   (net/compile-net (inhibit-terminals data))
                   limited)
           :source source
           :permits (into {} (for [[k n] limited] [(permit-place k) n]))
           :note note)))

;;; Outcomes: what a firing deposits (VER-001)

(defn- outcomes
  "The outcomes of transition `t`: one per output branch, one token in each
  of its places, then the timeout outcome when it differs from every branch.
  Each is `{:places {p n}}`, plus `:forwards [[from to]]` for a timeout
  forwarding inputs. Every outcome of a completion gives its permit back."
  [{:keys [branches timeout in gives-back]}]
  (let [permit (fn [os] (if gives-back (mapv #(assoc-in % [:places gives-back] 1) os) os))
        base (if (seq branches) (mapv (fn [b] {:places (zipmap b (repeat 1))}) branches) [{:places {}}])]
    (permit
     (if-let [{:keys [places forwards]} timeout]
       (let [arc-of  (into {} (map (juxt :place identity)) in)
             static? (every? (fn [[from]] (#{:one :exactly} (:kind (arc-of from)))) forwards)
             deposit (reduce (fn [m [from to]] (if-let [a (arc-of from)] (update m to (fnil + 0) (:n a)) m))
                             (frequencies places) forwards)
             outcome (if static? {:places deposit} {:places (frequencies places) :forwards forwards})]
         (if (and static? (some #(= deposit (:places %)) base)) base (conj base outcome)))
       base))))

;;; Environment models

(defn- env-demand
  "Under the state-class model, how a demand of `n` tokens on place `p` is
  met: `:met` or `:unmet` whatever `p` holds, for an environment place
  under `:always-available` or `[:bounded k]` (met while n <= k); nil for
  an ordinary place, or under `:ignore`, where the count decides."
  [{:keys [environment]} [mode k] p n]
  (when (environment p)
    (case mode
      :always-available :met
      :bounded          (if (<= n k) :met :unmet)
      nil)))

(defn- mode-of [environment-mode]
  (if (keyword? environment-mode) [environment-mode] environment-mode))

(defn- enabled?
  "Is `t` enabled in `m`? `demand` says how an environment demand is met
  (see `env-demand`); nil leaves it to the count."
  [m t demand]
  (let [met? (fn [p n] (case (demand p n) :met true :unmet false (>= (get m p 0) n)))]
    (and (every? (fn [{:keys [place n]}] (met? place n)) (:in t))
         (every? #(met? % 1) (:read t))
         (not-any? #(pos? (get m % 0)) (:inhibit t)))))

(defn- fire
  "The marking after `t` fires in `m` with `outcome`: inputs consumed (an
  environment input the mode supplies is not), resets emptied, the outcome
  deposited."
  [m t outcome demand]
  (let [[m consumed]
        (reduce (fn [[m consumed] {:keys [place kind n]}]
                  (let [supplied? (some? (demand place n))
                        take      (cond supplied?                 0
                                        (#{:all :at-least} kind)  (get m place 0)
                                        :else                     n)]
                    [(add m place (- take)) (assoc consumed place (if supplied? n take))]))
                [m {}]
                (:in t))
        m (apply dissoc m (:reset t))
        m (reduce-kv add m (:places outcome))]
    (reduce (fn [m [from to]] (add m to (get consumed from 0))) m (:forwards outcome))))

(defn- successors
  "`(fn [m] [{:to m' :transition k :branch i} ...])` for analysed net `anet`,
  transitions in name order. Under `:counter`, environment places get a
  token from an `[:inject p]` step, while they hold fewer than n under
  `:bounded`, and no step may leave more than n there."
  [{:keys [order transitions environment] :as anet} mode model]
  (let [[tag k] mode
        demand  (if (= model :state-class)
                  (fn [p n] (env-demand anet mode p n))
                  (constantly nil))
        steps   (vec (for [key order
                           :let [t (transitions key)]
                           [i o] (map-indexed vector (outcomes t))]
                       [key t i o]))
        capped? (fn [m] (and (= model :counter) (= tag :bounded)
                             (some #(> (get m % 0) k) environment)))
        inject  (when (and (= model :counter) (#{:always-available :bounded} tag))
                  (vec (sort-by str environment)))]
    (fn [m]
      (concat
       (for [[key t i o] steps
             :when (enabled? m t demand)
             :let [m' (fire m t o demand)]
             :when (not (capped? m'))]
         {:to m' :transition key :branch i})
       (for [p inject
             :when (or (= tag :always-available) (< (get m p 0) k))]
         {:to (add m p 1) :transition [:inject p]})))))

;;; Exploration, as libpetri builds its graphs (VER-017)

(def ^:private empty-queue
  #?(:clj clojure.lang.PersistentQueue/EMPTY :cljs cljs.core/PersistentQueue.EMPTY))

(defn- explore
  "The graph reachable from `m0`, breadth first. Before each expansion,
  exploration stops if `budget` markings are known, so a graph is complete
  exactly when every marking it found was expanded. Returns `{:nodes {m
  index} :edges [edge ...] :expanded #{m} :complete?}`."
  [m0 next-edges budget]
  (loop [nodes (transient {m0 0}) queue (conj empty-queue m0)
         edges (transient []) expanded (transient #{})]
    (cond
      (empty? queue)
      {:nodes (persistent! nodes) :edges (persistent! edges) :expanded (persistent! expanded) :complete? true}

      (>= (count nodes) budget)
      {:nodes (persistent! nodes) :edges (persistent! edges) :expanded (persistent! expanded) :complete? false}

      :else
      (let [m (peek queue)
            [nodes queue edges]
            (reduce (fn [[nodes queue edges] e]
                      (let [to (:to e) new? (not (contains? nodes to))]
                        [(if new? (assoc! nodes to (count nodes)) nodes)
                         (if new? (conj queue to) queue)
                         (conj! edges (assoc e :from m))]))
                    [nodes (pop queue) edges]
                    (next-edges m))]
        (recur nodes queue edges (conj! expanded m))))))

(defn- adjacency [{:keys [nodes edges]}]
  (reduce (fn [adj {:keys [from to]}] (update adj from conj to))
          (zipmap (keys nodes) (repeat #{}))
          edges))

;;; Coverability (Karp-Miller)

(defn- monotone?
  "Can more tokens only enable more? Not with inhibitor or reset arcs,
  inputs that take every token, or a capped environment counter. Inhibitor
  and reset arcs on terminal places are the exception: a terminal place is
  never consumed, and once it is marked nothing fires again, so a firing
  sequence that left it empty can always be repeated."
  [{:keys [transitions terminals]} [tag] model]
  (and (every? (fn [{:keys [inhibit reset in]}]
                 (and (every? terminals inhibit) (every? terminals reset)
                      (every? #(#{:one :exactly} (:kind %)) in)))
               (vals transitions))
       (not (and (= model :counter) (= tag :bounded)))))

(defn- coverability*
  "The Karp-Miller coverability graph of analysed net `anet` from `m0`, or
  nil when the net is not monotone. A count of `net/inf` stands for a place
  that grows without bound. Returns `{:nodes {m index} :edges [edge]
  :complete? :unbounded #{p}}`; incomplete when more than `budget` nodes
  were needed."
  [anet m0 mode model budget]
  (when (monotone? anet mode model)
    (let [next-edges (successors anet mode model)
          dead?      (fn [m] (some #(pos? (get m % 0)) (:terminals anet)))
          ;; A marking with a terminal place marked is dead, so the path to
          ;; it cannot be repeated: it is never accelerated.
          accelerate (fn [m' ancestors]
                       (if (dead? m')
                         m'
                         (reduce (fn [m' a]
                                 (if (and (not= a m')
                                          (every? (fn [[p n]] (>= (get m' p 0) n)) a))
                                   (reduce-kv (fn [m' p n] (if (> n (get a p 0)) (assoc m' p net/inf) m'))
                                              m' m')
                                   m'))
                               m' ancestors)))]
      (loop [nodes {m0 0} edges [] stack [[m0 [m0]]]]
        (cond
          (empty? stack)
          {:nodes nodes :edges edges :complete? true
           :unbounded (into #{} (for [m (keys nodes) [p n] m :when (= n net/inf)] p))}

          (> (count nodes) budget)
          {:nodes nodes :edges edges :complete? false :unbounded #{}}

          :else
          (let [[m path] (peek stack)
                [nodes edges stack]
                (reduce (fn [[nodes edges stack] e]
                          (let [m'    (accelerate (:to e) path)
                                e     (assoc e :from m :to m')
                                new?  (not (contains? nodes m'))]
                            [(if new? (assoc nodes m' (count nodes)) nodes)
                             (conj edges e)
                             (if new? (conj stack [m' (conj path m')]) stack)]))
                        [nodes edges (pop stack)]
                        (next-edges m))]
            (recur nodes edges stack)))))))

(defn coverability
  "Which places of compiled net `compiled` can grow without bound from
  `:marking`, by the Karp-Miller construction. Only sound on monotone nets:
  no inhibitor or reset arcs except on terminal places, and no `:all` or
  `:at-least` inputs. `:inflight:t` in the answer stands for the firings of
  `t` in flight (see `split-in-flight`).

  Options: `:marking`, `:environment-mode` (`:ignore` or
  `:always-available`, an environment place being a counter the environment
  adds to), `:max-nodes` (default 10000).

  Returns `{:monotone? false}` when the net is not monotone, else
  `{:monotone? true :complete? :bounded? :unbounded #{places} :nodes n}`."
  ([compiled] (coverability compiled {}))
  ([compiled {:keys [marking environment-mode max-nodes]
              :or   {environment-mode :ignore max-nodes 10000}}]
   (let [anet  (analysis-net compiled)
         cover (coverability* anet (merge (initial compiled marking) (:permits anet)) (mode-of environment-mode) :counter max-nodes)]
     (if-not cover
       {:monotone? false}
       {:monotone? true
        :complete? (:complete? cover)
        :bounded?  (and (:complete? cover) (empty? (:unbounded cover)))
        :unbounded (:unbounded cover)
        :nodes     (count (:nodes cover))}))))

;;; The state class graph (Berthomieu-Diaz, VER-010, VER-011)
;;
;; A class is a marking, the transitions it enables (in name order), and a
;; difference-bound matrix over their clocks: entry [i j] bounds
;; theta_i - theta_j from above, index 0 being the reference clock, and
;; theta_i the time from entering the class until transition i fires.
;; Bounds are integer milliseconds, `net/inf` for none: unlike libpetri,
;; which stands in a finite 100 years for none, so a persistent clock's
;; bound never drifts down and a finite graph closes.

(defn- canonical
  "The tightest equivalent matrix (Floyd-Warshall)."
  [d]
  (let [n (count d)]
    (reduce (fn [d k]
              (reduce (fn [d i]
                        (let [dik (get-in d [i k])]
                          (if (= dik net/inf)
                            d
                            (reduce (fn [d j]
                                      (let [v (+ dik (get-in d [k j]))]
                                        (if (< v (get-in d [i j])) (assoc-in d [i j] v) d)))
                                    d (range n)))))
                      d (range n)))
            d (range n))))

(defn- empty-zone? [d]
  (some #(neg? (get-in d [% %])) (range (count d))))

(defn- let-time-pass
  "Every clock's lower bound relaxed to 0, the differences kept."
  [d]
  (canonical (assoc d 0 (vec (repeat (count d) 0)))))

(defn- zone
  "The matrix of clocks with intervals `ivs` and no difference constraints."
  [ivs]
  (let [n (inc (count ivs))]
    (vec (for [i (range n)]
           (vec (for [j (range n)]
                  (cond (= i j) 0
                        (zero? i) (- (first (ivs (dec j))))
                        (zero? j) (second (ivs (dec i)))
                        :else     net/inf)))))))

(defn- initial-class [anet m0 demand]
  (let [ts (:transitions anet)
        e  (filterv #(enabled? m0 (ts %) demand) (:order anet))]
    {:marking m0 :clocks e :zone (let-time-pass (canonical (zone (mapv #(:interval (ts %)) e))))}))

(defn- after-firing
  "The firing domain after `t` (index `ti`) fires first in constrained
  matrix `c`: persistent clocks keep what `c` says of them relative to `t`,
  newly enabled ones start at their static interval."
  [ts clocks c ti clocks' persistent]
  (let [old (zipmap clocks (range 1 (inc (count clocks))))
        idx (vec (cons nil clocks'))
        n   (count idx)]
    (-> (vec (for [i (range n)]
               (vec (for [j (range n)]
                      (let [a (idx i) b (idx j)
                            pa (persistent a) pb (persistent b)]
                        (cond
                          (= i j)            0
                          (and (zero? i) pb) (min 0 (get-in c [ti (old b)]))
                          (zero? i)          (- (first (:interval (ts b))))
                          (and (zero? j) pa) (get-in c [(old a) ti])
                          (zero? j)          (second (:interval (ts a)))
                          (and pa pb)        (get-in c [(old a) (old b)])
                          :else              net/inf))))))
        canonical
        let-time-pass)))

(defn- timed-successors
  "`(fn [class] [edge ...])` over the state class graph of `anet`."
  [anet mode]
  (let [ts     (:transitions anet)
        demand (fn [p n] (env-demand anet mode p n))
        outs   (into {} (for [k (:order anet)] [k (outcomes (ts k))]))]
    (fn [{:keys [marking clocks zone]}]
      (for [[ti t] (map vector (range 1 (inc (count clocks))) clocks)
            :let [c (canonical (reduce (fn [d j] (if (= j ti) d (update-in d [ti j] min 0)))
                                       zone (range 1 (inc (count clocks)))))]
            :when (not (empty-zone? c))
            :let [tr     (ts t)
                  m-int  (fire marking tr {:places {}} demand)]
            [i o]  (map-indexed vector (outs t))
            :let [m'         (fire marking tr o demand)
                  enabled'   (filterv #(enabled? m' (ts %) demand) (:order anet))
                  persistent (into #{} (filter #(and (not= % t) (enabled? m-int (ts %) demand))) enabled')
                  persistent (into #{} (filter (set clocks)) persistent)]]
        {:to         {:marking m' :clocks enabled'
                      :zone    (after-firing ts clocks c ti enabled' persistent)}
         :transition t
         :branch     i}))))

(defn- timed? [anet]
  (some #(not= [0 net/inf] (:interval %)) (vals (:transitions anet))))

;;; Liveness

(defn liveness
  "Liveness of compiled net `compiled` from an initial marking, on its graph
  of reachable markings.

  Options:
   - `:marking`          place -> token count (default empty)
   - `:goals`            places to reach (default the net's `:terminals`;
                         at least one is required)
   - `:max-classes`      the budget: exploration stops once this many
                         markings are known (default 100000)
   - `:environment-mode` see the namespace doc

  Returns:
   - `:goal-live?`    from every marking found, a goal place can still be
                      marked (checked on what was explored, complete or not)
   - `:l4-live?`      every transition can always fire again: each terminal
                      component of the graph fires them all; false when the
                      graph is incomplete
   - `:complete?`     the whole graph was explored within the budget
   - `:state-classes` markings found; `:sccs` and `:terminal-sccs` counts
   - `:unbounded`     when the graph is incomplete and the net is
                      monotone (see `coverability`), the places that grow
                      without bound
   - `:note`          why the in-flight split was not applied, if it was not

  On a net whose transitions are all immediate the graph is that of
  reachable markings. Otherwise it is the state class graph
  (Berthomieu-Diaz): a class is a marking with the firing domain of the
  transitions it enables, and a transition fires only when it can fire
  before every other enabled transition's latest time. Priorities play no
  part, as in libpetri (VER-023)."
  ([compiled] (liveness compiled {}))
  ([compiled {:keys [marking goals max-classes environment-mode]
              :or   {max-classes 100000 environment-mode :ignore}}]
   (let [goals (or (seq goals) (seq (:terminals compiled))
                   (throw (ex-info "liveness needs :goals, or :terminals in the net" {})))
         mode  (mode-of environment-mode)
         _     (when (= :arrivals (first mode))
                 (throw (ex-info "liveness does not support :arrivals environment mode; use verify, or :bounded"
                                 {:environment-mode environment-mode})))
         anet  (analysis-net compiled)
         m0    (merge (initial compiled marking) (:permits anet))
         timed (timed? anet)
         graph (if timed
                 (explore (initial-class anet m0 (fn [p n] (env-demand anet mode p n)))
                          (timed-successors anet mode) max-classes)
                 (explore m0 (successors anet mode :state-class) max-classes))
         adj   (adjacency graph)
         goal? (fn [node]
                 (let [m (if timed (:marking node) node)]
                   (some #(pos? (get m % 0)) goals)))
         reach (g/reachable (g/transpose adj) (filter goal? (keys adj)))
         cs    (g/components adj)
         terms (g/terminal-components adj)
         fired (fn [c] (into #{} (for [{:keys [from to transition]} (:edges graph)
                                       :when (and (c from) (c to))]
                                   ((:source anet) transition))))
         all   (set (keys (:transitions compiled)))]
     (cond-> {:goal-live?    (and (every? #(some goal? %) terms) (= (count reach) (count adj)))
              :l4-live?      (and (:complete? graph) (every? #(= all (fired %)) terms))
              :complete?     (:complete? graph)
              :state-classes (count (:nodes graph))
              :sccs          (count cs)
              :terminal-sccs (count terms)}
       (:note anet) (assoc :note (:note anet))
       (not (:complete? graph))
       (merge (when-let [cover (coverability* anet m0 mode :state-class 10000)]
                (when (:complete? cover) {:unbounded (:unbounded cover)})))))))

;;; Verification

(defn- property-places [property]
  (let [[tag & args] (if (keyword? property) [property] property)]
    (case tag
      (:deadlock-free :terminates-at-sink) []
      :mutual-exclusion args
      :place-bound      [(first args)]
      :unreachable      args
      :quiescent-count  (first args))))

(defn- upward-closed?
  "Is the property violated by every marking above a violating one?"
  [property]
  (contains? #{:mutual-exclusion :place-bound :unreachable}
             (if (keyword? property) property (first property))))

(defn- quiescence-property? [property]
  (contains? #{:deadlock-free :terminates-at-sink :quiescent-count}
             (if (keyword? property) property (first property))))

(defn- violates
  "`(fn [m])`, true when marking `m` violates `property` (VER-002)."
  [anet property mode sinks]
  (let [demand     (fn [p n] (env-demand anet mode p n))
        quiescent? (fn [m] (every? (fn [t] (or (:reapable? t) (not (enabled? m t demand))))
                                   (vals (:transitions anet))))
        terminal?  (fn [m] (some #(pos? (get m % 0)) (:terminals anet)))
        marked?    (fn [m p] (pos? (get m p 0)))
        bare       (fn [m] (reduce dissoc m (keys (:permits anet))))
        [tag & args] (if (keyword? property) [property] property)]
    (case tag
      :deadlock-free      (fn [m] (and (quiescent? m) (not (terminal? m))
                                       (some (fn [[p]] (not (sinks p))) (bare m))))
      :terminates-at-sink (fn [m] (and (quiescent? m) (not-any? #(marked? m %) sinks)))
      :mutual-exclusion   (let [[a b] args] (fn [m] (and (marked? m a) (marked? m b))))
      :place-bound        (let [[p n] args] (fn [m] (> (get m p 0) n)))
      :unreachable        (fn [m] (every? #(marked? m %) args))
      :quiescent-count    (let [[ps lo hi] args, ps (distinct ps)]
                            (fn [m] (and (quiescent? m)
                                         (let [sum (reduce + (map #(get m % 0) ps))]
                                           (or (and hi (> sum hi)) (< sum lo)))))))))

(defn- counterexample [{:keys [permits]} graph m0 target confirmed?]
  (let [steps (g/path graph m0 #{target})]
    {:markings    (mapv #(reduce dissoc % (keys permits)) (cons m0 (map :to steps)))
     :transitions (mapv :transition steps)
     :confirmed?  confirmed?}))

(defn verify
  "Proves or refutes `property` of compiled net `compiled` on the graph of
  its reachable markings.

  `property` is one of:
   - `:deadlock-free`       no reachable quiescent marking strands a token
                            outside the sinks (the empty marking is fine)
   - `:terminates-at-sink`  every quiescent marking has a sink marked
   - `[:mutual-exclusion a b]` places a and b are never marked together
   - `[:place-bound p n]`   place p never holds more than n tokens
   - `[:unreachable p ...]` the places are never all marked together
   - `[:quiescent-count [p ...] min max?]` at quiescence the places hold
                            between min and max tokens (max optional)

  A marking is quiescent when every transition enabled in it is a
  `:deadline` or `:window` one, which may lapse; a marked terminal place
  makes every place a sink.

  Options:
   - `:marking`          place -> token count (default empty)
   - `:sinks`            places where tokens may rest (default the net's
                         `:terminals`, which are always sinks)
   - `:max-states`       markings to explore at most (default 100000)
   - `:environment-mode` see the namespace doc

  Returns `:verdict`:
   - `:proven` with `:method`: `:state-space` (every reachable marking was
     checked) or `:coverability` (Karp-Miller, for `:mutual-exclusion`,
     `:place-bound` and `:unreachable` on monotone nets too large to
     enumerate);
   - `:violated` with `:counterexample` `{:markings :transitions
     :confirmed?}`, a shortest firing sequence from the initial marking.
     `:confirmed?` is false for a coverability witness, whose markings may
     hold `net/inf` for a place pumped without bound;
   - `:unknown` with `:reason`.
  `:states` is how many markings were explored."
  ([compiled property] (verify compiled property {}))
  ([compiled property {:keys [marking sinks max-states environment-mode]
                       :or   {max-states 100000 environment-mode :ignore}}]
   (let [mode      (mode-of environment-mode)
         m0        (initial compiled marking)
         env       (:environment compiled)
         unknown   (fn [reason] {:verdict :unknown :reason reason})
         undeclared (remove (:places compiled) (property-places property))]
     (cond
       (seq undeclared)
       (unknown (str "the property names places the net does not declare: " (vec undeclared)))

       (and (= :bounded (first mode))
            (or (some #(> (get m0 % 0) (second mode)) env)
                (some (fn [t] (some env (some-> (:out t) net/branches flatten))) (vals (:transitions compiled)))))
       (unknown (str "[:bounded " (second mode) "] needs every environment place to start with at most "
                     (second mode) " tokens and no transition to deposit into one"))

       :else
       (let [anet     (analysis-net compiled)
             m0       (merge m0 (:permits anet))
             sinks    (into (set (or sinks (:terminals compiled))) (:terminals compiled))
             bad?     (violates anet property mode sinks)
             graph    (explore m0 (successors anet mode :counter) max-states)
             counted  (if (quiescence-property? property) (:expanded graph) (:nodes graph))
             found    (first (filter #(and (contains? counted %) (bad? %))
                                     (map first (sort-by val (:nodes graph)))))
             states   (count (:nodes graph))
             ignored? (and (seq env) (= :ignore (first mode)))]
         (cond
           found
           {:verdict :violated :counterexample (counterexample anet graph m0 found true) :states states}

           (:complete? graph)
           (if ignored?
             (assoc (unknown "environment places under :ignore are never proven") :states states)
             {:verdict :proven :method :state-space :states states})

           (upward-closed? property)
           (if-let [cover (coverability* anet m0 mode :counter max-states)]
             (let [hit (first (filter bad? (map first (sort-by val (:nodes cover)))))]
               (cond
                 hit                       {:verdict :violated :method :coverability
                                            :counterexample (counterexample anet cover m0 hit false)
                                            :states states}
                 (not (:complete? cover))  (assoc (unknown "the coverability graph exceeds :max-states") :states states)
                 ignored?                  (assoc (unknown "environment places under :ignore are never proven") :states states)
                 :else                     {:verdict :proven :method :coverability :states states}))
             (assoc (unknown "the state space exceeds :max-states, and the net is not monotone") :states states))

           :else
           (assoc (unknown "the state space exceeds :max-states") :states states)))))))
