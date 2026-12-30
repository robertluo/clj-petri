(ns robertluo.clj-petri.net
  "Compiled nets: net data checked and normalised into the form the runtime
  and the analysis read.

  A compiled net is a map:

   - `:data`        the net data it came from
   - `:name`        the net's name
   - `:places`      place keyword -> place spec, as in the data
   - `:transitions` transition keyword -> normalised transition (below)
   - `:order`       transition keywords sorted by name: the order ties are
                    broken in, since a map keeps none
   - `:terminals`   set of terminal place keywords
   - `:environment` set of environment place keywords
   - `:check!`      `(fn [place values])`, throws when a value fails the
                    place's `:schema`

  A normalised transition is the transition's data with:

   - `:key`       its keyword
   - `:in`        input arcs as `{:place p :kind k :n n}`, `k` one of `:one`,
                  `:exactly`, `:at-least` or `:all`; `:n` is the number of
                  tokens the arc needs to be enabled
   - `:out`       the output spec, every duration in milliseconds, or nil
   - `:read` `:inhibit` `:reset` vectors of place keywords
   - `:interval`  `[earliest latest]` in milliseconds; `latest` may be `inf`
   - `:reapable?` true for `:deadline` and `:window` timing: such a
                  transition is disarmed, not fired, once it is too late
   - `:priority`  an integer, 0 by default; higher fires first
   - `:concurrency` how many of its firings may be in flight at once, 1 by
                  default
   - `:branches`  the output branches (see `branches`), each a set of places
   - `:outputs`   every place the output spec names, in the order it names
                  them: the order an outcome's tokens are deposited in
   - `:timeout`   `{:after ms :places [p ...] :forwards [[from to] ...]}`
                  when the output spec has a `:timeout`, else nil"
  (:require
   [robertluo.clj-petri.schema :as schema]))

(def inf #?(:clj Double/POSITIVE_INFINITY :cljs js/Infinity))

(defn ->ms
  "Milliseconds of a duration: a number of milliseconds, or on the JVM a
  `java.time.Duration`."
  [d]
  #?(:clj  (if (instance? java.time.Duration d) (.toMillis ^java.time.Duration d) d)
     :cljs d))

;;; Timing

(defn interval
  "`[earliest latest]` in milliseconds for timing data. Immediate timing may
  fire at once and has no deadline."
  [timing]
  (if (keyword? timing)
    (case timing
      (:immediate :unconstrained) [0 inf])
    (let [[tag a b] timing]
      (case tag
        :delayed  [(->ms a) inf]
        :deadline [0 (->ms a)]
        :exact    [(->ms a) (->ms a)]
        :window   [(->ms a) (->ms b)]))))

(defn- reapable? [timing]
  (and (vector? timing) (contains? #{:deadline :window} (first timing))))

(defn- timing-error [timing]
  (when (vector? timing)
    (let [[tag a b] timing]
      (case tag
        :deadline (when-not (pos? (->ms a)) "a :deadline must be positive")
        :window   (when (> (->ms a) (->ms b)) "a :window must not end before it starts")
        nil))))

;;; Output specs

(defn branches
  "The branches of output spec `spec`: what an action may write, each a
  vector of the places it writes, in enumeration order. A place's branch is
  itself; an `:and` takes one branch of each child, every combination, the
  first child varying slowest; an `:xor` is the branches of each child in
  turn; a `:timeout` is its child's; a `:forward` writes its target."
  [spec]
  (if (keyword? spec)
    [[spec]]
    (let [[tag & args] spec]
      (case tag
        :and     (reduce (fn [acc child]
                           (vec (for [a acc, b (branches child)] (into a b))))
                         [[]]
                         args)
        :xor     (vec (mapcat branches args))
        :timeout (branches (second args))
        :forward [[(second args)]]))))

(defn- nodes
  "Every node of output spec `spec`, depth first, with whether it lies
  inside a `:timeout` child: `[[node inside-timeout?] ...]`."
  [spec]
  (letfn [(walk [spec inside?]
            (cons [spec inside?]
                  (when (vector? spec)
                    (let [[tag & args] spec]
                      (case tag
                        (:and :xor) (mapcat #(walk % inside?) args)
                        :timeout    (walk (second args) true)
                        :forward    nil)))))]
    (walk spec false)))

(defn- tag [node] (when (vector? node) (first node)))

(defn- timeout-of
  "The `:timeout` node of `spec` as `{:after :places :forwards}`, or nil."
  [spec]
  (when-let [[_ after child] (some (fn [[node]] (when (= :timeout (tag node)) node))
                                   (nodes spec))]
    (let [inner (map first (nodes child))]
      {:after    (->ms after)
       :places   (vec (filter keyword? inner))
       :forwards (vec (for [node inner :when (= :forward (tag node))] (vec (rest node))))})))

(defn- output-errors [inputs spec]
  (let [ns       (nodes spec)
        timeouts (filter (comp #{:timeout} tag first) ns)
        bs       (branches spec)]
    (concat
     (for [[node] ns
           :let [[t & args] (when (vector? node) node)]
           error [(when (and (= :xor t) (< (count args) 2)) "an :xor needs at least two children")
                  (when (and (= :timeout t) (not (pos? (->ms (first args)))))
                    "a :timeout must be positive")]
           :when error]
       error)
     (when (< 1 (count timeouts))
       [(str "an output spec has at most one :timeout, this one has " (count timeouts))])
     (for [[node inside?] ns
           :when (and inside? (= :xor (tag node)))]
       "an :xor may not appear inside a :timeout: the timeout outcome is one fixed set of places")
     (for [[node inside?] ns
           :when (= :forward (tag node))
           error [(when-not inside? ":forward may only appear inside a :timeout")
                  (when-not (inputs (second node))
                    (str ":forward must forward an input place, not " (second node)))]
           :when error]
       error)
     (for [b bs
           [p n] (frequencies b)
           :when (< 1 n)]
       (str "an output branch names " p " twice"))
     (let [sets (map set bs)]
       (for [[s n] (frequencies sets)
             :when (< 1 n)]
         (str "two output branches both claim " (vec (sort-by str s))
              ": no write can tell them apart"))))))

;;; Structural rules

(defn structural-errors
  "The structural rules net data must keep beyond its shape, broken, as
  `[{:transition k :error message}]` or `[{:place p :error message}]`;
  empty when there are none.

   - a transition has at most one input arc per place, and does not read a
     place it consumes from;
   - a `:deadline` is positive and a `:window` does not end before it
     starts;
   - an output spec has at most one `:timeout`, which is positive and holds
     no `:xor`; an `:xor` has at least two children; `:forward` appears only
     inside a `:timeout` and forwards an input place; no branch names a
     place twice, and no two branches claim the same places;
   - a terminal place is neither consumed nor read."
  [{:keys [transitions terminals]}]
  (vec
   (concat
    (for [[k {:keys [in out read timing]}] transitions
          :let [inputs (map schema/in-arc-place in)
                input? (set inputs)]
          error (concat
                 (for [[p n] (frequencies inputs) :when (< 1 n)]
                   (str "two input arcs on " p ": use one arc with :exactly or :at-least"))
                 (for [p read :when (input? p)]
                   (str "reads " p ", which it consumes: the input arc already gives the action its tokens"))
                 (some-> timing timing-error vector)
                 (when out (output-errors input? out)))]
      {:transition k :error error})
    (for [p terminals
          [k {:keys [in read]}] transitions
          :let [why (cond (some #{p} (map schema/in-arc-place in)) "consumed"
                          (some #{p} read)                         "read")]
          :when why]
      {:place p :error (str "terminal place " p " is " why " by " k ": a terminal place must be neither")}))))

;;; Compilation

(defn- ->in-arc [arc]
  (if (keyword? arc)
    {:place arc :kind :one :n 1}
    (let [[tag a b] arc]
      (case tag
        :exactly  {:place b :kind :exactly :n a}
        :at-least {:place b :kind :at-least :n a}
        :all      {:place a :kind :all :n 1}))))

(defn- ->out [spec]
  (if (keyword? spec)
    spec
    (let [[tag & args] spec]
      (case tag
        (:and :xor) (into [tag] (map ->out) args)
        :timeout    (let [[after child] args] [tag (->ms after) (->out child)])
        :forward    spec))))

(defn- ->transition [k {:keys [in out read inhibit reset timing priority concurrency] :as t}]
  (let [out (some-> out ->out)]
    (assoc t
           :key       k
           :in        (mapv ->in-arc in)
           :out       out
           :read      (vec read)
           :inhibit   (vec inhibit)
           :reset     (vec reset)
           :interval  (interval (or timing :immediate))
           :reapable? (reapable? timing)
           :priority  (or priority 0)
           :concurrency (or concurrency 1)
           :branches  (if out (mapv set (branches out)) [])
           :outputs   (if out (vec (distinct (mapcat identity (branches out)))) [])
           :timeout   (some-> out timeout-of))))

(defn compile-net
  "Checks net data (see `robertluo.clj-petri.schema/Net`) and compiles it.
  Throws `ex-info` \"Invalid net data\" with `:errors`: humanized malli
  errors when the data is malformed, or the broken structural rules (see
  `structural-errors`)."
  [net-data]
  (when-let [explanation (schema/explain net-data)]
    (throw (ex-info "Invalid net data"
                    {:errors  (schema/humanize explanation)
                     :explain explanation})))
  (when-let [errors (seq (structural-errors net-data))]
    (throw (ex-info "Invalid net data" {:errors (vec errors)})))
  (let [{:keys [name places transitions terminals]} net-data]
    {:data        net-data
     :name        name
     :places      places
     :transitions (into {} (map (fn [[k t]] [k (->transition k t)])) transitions)
     :order       (vec (sort-by str (keys transitions)))
     :terminals   (set terminals)
     :environment (into #{} (keep (fn [[k {:keys [environment]}]] (when environment k))) places)
     :check!      (schema/value-checker places)}))

;;; Enablement on token counts

(defn tokens
  "How many tokens place `p` holds in `marking`, whose values are counts or
  sequences of token values."
  [marking p]
  (let [v (get marking p)]
    (cond (nil? v) 0 (number? v) v :else (count v))))

(defn enabled?
  "Is transition `t` (normalised) enabled in `marking`: every input place
  holds what its arc needs, every read place is marked, and no inhibitor
  place is? Reset arcs play no part."
  [marking {:keys [in read inhibit]}]
  (and (every? (fn [{:keys [place n]}] (>= (tokens marking place) n)) in)
       (every? #(pos? (tokens marking %)) read)
       (not-any? #(pos? (tokens marking %)) inhibit)))
