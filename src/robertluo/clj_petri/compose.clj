(ns robertluo.clj-petri.compose
  "Building nets from reusable pieces, as plain data transformations.

  A subnet is ordinary net data. `instance` copies it under a prefix: its
  place and transition keywords get the prefix as namespace (`:in` ->
  `:w1/in`), except places bound to the host's places. `compose` merges
  instances into a host net, and `fuse` merges several places into one. The
  results are net data, so they are validated and compiled like any other.

  Prefixed keywords become libpetri names like \"w1/in\", libpetri's own
  convention for subnet instances, so `robertluo.clj-petri/dot` draws each
  instance as a cluster.

  A subnet's `:terminals` are not carried into instances: reaching one would
  stop the whole host net.

  Function actions keep working after renaming: they are wrapped so they
  still see and write the place keywords they were written against. Actions
  given as `org.libpetri.core.TransitionAction` objects are carried over
  unchanged and must not depend on place identity."
  (:require
   [robertluo.clj-petri.schema :as schema])
  (:import
   [java.util.concurrent CompletionStage]
   [java.util.function Function]))

(defn- prefixed
  "`k` under `prefix`: `:in` -> `:w1/in`; nested, `:w1/in` -> `:outer.w1/in`."
  [prefix k]
  (keyword (str (name prefix) (when-let [ns (namespace k)] (str "." ns)))
           (name k)))

(defn- rename-out [f spec]
  (if (keyword? spec)
    (f spec)
    (let [[tag & args] spec]
      (case tag
        (:and :xor) (into [tag] (map (partial rename-out f)) args)
        :timeout    (let [[after child] args] [tag after (rename-out f child)])
        :forward    (into [tag] (map f) args)))))

(defn- rename-in [f arc]
  (if (keyword? arc) (f arc) (conj (pop arc) (f (peek arc)))))

(defn- wrap-action
  "Action `action` of transition `t`, made to work after its places are
  renamed by `f`: inputs are keyed by the original places again, and output
  keys are renamed forward."
  [f t action]
  (let [originals (concat (map schema/in-arc-place (:in t)) (:read t))
        back      (into {} (map (fn [k] [(f k) k])) originals)
        forward   (fn [outputs]
                    (if (map? outputs) (update-keys outputs f) outputs))]
    (fn [inputs]
      (let [result (action (update-keys inputs #(get back % %)))]
        (if (instance? CompletionStage result)
          (.thenApply ^CompletionStage result
                      (reify Function (apply [_ outputs] (forward outputs))))
          (forward result))))))

(defn- rename-transition [f t]
  (cond-> t
    (fn? (:action t)) (update :action (partial wrap-action f t))
    (:in t)      (update :in #(mapv (partial rename-in f) %))
    (:out t)     (update :out (partial rename-out f))
    (:read t)    (update :read #(mapv f %))
    (:inhibit t) (update :inhibit #(mapv f %))
    (:reset t)   (update :reset #(mapv f %))))

(defn rename-places
  "Net data with every place keyword `k` replaced by `(f k)`, in places,
  arcs and terminals. When several places map to one, the first place spec
  (in `:places` order) is kept."
  [net f]
  (cond-> net
    (:places net)      (update :places #(reduce (fn [acc [k spec]]
                                                   (update acc (f k) (fnil identity spec)))
                                                 {} %))
    (:transitions net) (update :transitions update-vals (partial rename-transition f))
    (:terminals net)   (update :terminals #(vec (distinct (map f %))))))

(defn instance
  "An instance of `subnet` (net data) under `prefix`, a keyword or string
  without \"/\". `bindings` maps subnet places (its ports) to host places;
  bound places are not part of the instance, the host provides them.

  Returns `{:places … :transitions …}`, to be passed to `compose`."
  ([subnet prefix] (instance subnet prefix {}))
  ([subnet prefix bindings]
   (when (re-find #"/" (name prefix))
     (throw (ex-info "Instance prefix must not contain /" {:prefix prefix})))
   (when-let [unknown (seq (remove (:places subnet) (keys bindings)))]
     (throw (ex-info "Bindings name places the subnet does not have"
                     {:places (vec unknown) :subnet (:name subnet)})))
   (let [place (fn [k] (get bindings k (prefixed prefix k)))]
     {:places      (into {}
                         (keep (fn [[k spec]]
                                 (when-not (contains? bindings k) [(place k) spec])))
                         (:places subnet))
      :transitions (into {}
                         (map (fn [[k t]] [(prefixed prefix k) (rename-transition place t)]))
                         (:transitions subnet))})))

(defn compose
  "Merges `instances` (see `instance`) into `host` net data. Throws when an
  instance's place or transition keywords clash with the host's or each
  other's."
  [host & instances]
  (reduce
   (fn [net {:keys [places transitions]}]
     (let [clashes (concat (filter (or (:places net) {}) (keys places))
                           (filter (or (:transitions net) {}) (keys transitions)))]
       (when (seq clashes)
         (throw (ex-info "Composed names clash" {:names (vec clashes)})))
       (-> net
           (update :places merge places)
           (update :transitions merge transitions))))
   host
   instances))

(defn fuse
  "Merges places into one: `fusions` maps each resulting place keyword to the
  places merged into it. The first member's place spec is kept unless the
  resulting place is already declared."
  [net fusions]
  (let [into-place (into {}
                         (for [[target members] fusions
                               m members]
                           [m target]))
        specs      (into {}
                         (for [[target [first-member]] fusions]
                           [target (get-in net [:places target]
                                           (get-in net [:places first-member] {}))]))]
    (-> net
        (update :places #(apply dissoc % (keys into-place)))
        (rename-places #(get into-place % %))
        (update :places merge specs))))
