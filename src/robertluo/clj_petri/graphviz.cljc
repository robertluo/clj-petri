(ns robertluo.clj-petri.graphviz
  "Graphviz DOT for compiled nets.

  Places are circles, transitions boxes. Environment places are drawn
  double, terminal places filled. An input arc that takes more than one
  token is labelled with its count (`2`, `>=2`, `*` for all of them), a
  read arc is dashed, an inhibitor ends in a circle and a reset arc is
  bold. An output arc inside an `:xor` is labelled `xor`, and one inside a
  `:timeout` with the timeout.

  Places and transitions whose keywords share a namespace (as
  `robertluo.clj-petri.compose/instance` makes them) are drawn as a
  cluster."
  (:require
   [clojure.string :as str]
   [robertluo.clj-petri.net :as net]))

(defn- id
  "A DOT identifier: `prefix` and the keyword's name, quoted when needed."
  [prefix k]
  (let [s (str prefix (subs (str k) 1))]
    (if (re-matches #"[A-Za-z_][A-Za-z0-9_]*" s) s (pr-str s))))

(defn- label [k] (pr-str (subs (str k) 1)))

(defn- ms [x] (if (= x net/inf) "∞" (str x)))

(defn- transition-label [{:keys [key interval timing priority concurrency]} {:keys [intervals? priority?]}]
  (let [[e l] interval]
    (str/join "\\n"
              (cond-> [(subs (str key) 1)]
                (and intervals? timing (not (#{:immediate :unconstrained} timing)))
                (conj (str "[" (ms e) ", " (ms l) "]ms"))
                (and priority? (not= 0 priority))
                (conj (str "prio=" priority))
                (< 1 concurrency)
                (conj (str "max " concurrency " at once"))))))

(defn- out-edges
  "`[place edge-label]` for every place output spec `spec` writes."
  [spec context]
  (if (keyword? spec)
    [[spec context]]
    (let [[tag & args] spec]
      (case tag
        :and     (mapcat #(out-edges % context) args)
        :xor     (mapcat #(out-edges % (or context "xor")) args)
        :timeout (let [[after child] args] (out-edges child (str "timeout " after "ms")))
        :forward (let [[_ to] args] [[to context]])))))

(defn- attrs [m]
  (let [kvs (keep (fn [[k v]] (when v (str (name k) "=" v))) m)]
    (if (seq kvs) (str " [" (str/join ", " kvs) "]") "")))

(defn- in-label [{:keys [kind n]}]
  (case kind :one nil :exactly (pr-str (str n)) :at-least (pr-str (str ">=" n)) :all "\"*\""))

(defn- cluster-of [k] (namespace k))

(defn dot
  "DOT source for compiled net `net`. Options:

   - `:direction`  `:top-bottom` (default), `:bottom-top`, `:left-right` or
                   `:right-left`
   - `:intervals?` show timing intervals (default true)
   - `:priority?`  show priorities other than 0 (default true)
   - `:clusters?`  draw each keyword namespace as a cluster (default true)"
  ([net] (dot net {}))
  ([{:keys [name places transitions environment terminals order]}
    {:keys [direction intervals? priority? clusters?]
     :or   {direction :top-bottom intervals? true priority? true clusters? true}}]
   (let [opts   {:intervals? intervals? :priority? priority?}
         nodes  (concat
                 (for [p (sort-by str (keys places))]
                   [p (str "  " (id "p_" p)
                           (attrs {:label     (label p)
                                   :shape     (if (environment p) "doublecircle" "circle")
                                   :style     (when (terminals p) "filled")
                                   :fillcolor (when (terminals p) "lightgrey")}))])
                 (for [k order :let [t (transitions k)]]
                   [k (str "  " (id "t_" k)
                           (attrs {:label (pr-str (transition-label t opts)) :shape "box"}))]))
         body   (if clusters?
                  (let [groups (group-by (comp cluster-of first) nodes)]
                    (concat
                     (map second (groups nil))
                     (for [[c members] (sort-by key (dissoc groups nil))]
                       (str "  subgraph " (pr-str (str "cluster_" c)) " {\n"
                            "    label=" (pr-str c) ";\n"
                            (str/join "\n" (map (comp #(str "  " %) second) members))
                            "\n  }"))))
                  (map second nodes))
         edges  (for [k order
                      :let [{:keys [in read inhibit reset out]} (transitions k)
                            t (id "t_" k)]
                      line (concat
                            (for [arc in]
                              (str "  " (id "p_" (:place arc)) " -> " t (attrs {:label (in-label arc)})))
                            (for [p read]
                              (str "  " (id "p_" p) " -> " t (attrs {:style "dashed" :arrowhead "none"})))
                            (for [p inhibit]
                              (str "  " (id "p_" p) " -> " t (attrs {:arrowhead "odot"})))
                            (for [p reset]
                              (str "  " t " -> " (id "p_" p) (attrs {:style "bold" :label "\"reset\""})))
                            (for [[p context] (when out (out-edges out nil))]
                              (str "  " t " -> " (id "p_" p) (attrs {:label (some-> context pr-str)}))))]
                  line)]
     (str "digraph " (id "" (if (keyword? name) name (keyword (str name)))) " {\n"
          "  rankdir=" ({:top-bottom "TB" :bottom-top "BT" :left-right "LR" :right-left "RL"} direction) ";\n"
          (str/join "\n" (concat body edges))
          "\n}\n"))))
