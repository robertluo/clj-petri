(ns robertluo.clj-petri.engine
  "The executor's semantics, as functions of a state and a clock reading.

  Nothing here waits, schedules or keeps time: `robertluo.clj-petri.runtime`
  drives it. Each call takes the state, `now` (milliseconds on a monotonic
  clock) where time matters, and `fx`, a map of effects:

   - `:emit`  `(fn [event])`, called with each event as it happens
   - `:defer` `(fn [firing result])`, called when an action returns a
              deferred result (see `robertluo.clj-petri.async`), or when the
              transition has a `:timeout`; the driver must later `complete`
              the firing
   - `:instant` `(fn [])`, the wall-clock time stamped on events
   - `:step?`  true when `robertluo.clj-petri.stepper` drives. `:defer` is then
              never called: an action may return a request, which is kept
              with its firing in `:in-flight` until completed, and may not
              return a deferred result

  One cycle, as in libpetri (EXEC-001):

   1. admit finished firings, in the order they finished;
   2. inject queued environment tokens (unless closed);
   3. the enablement update: arm newly enabled transitions with `now`;
   4. the deadline step: disarm (reap) `:deadline`/`:window` transitions
      that are too late;
   5. the termination test;
   6. the firing pass: start every ready transition, highest priority
      first, then the longest armed, then by name.

  A transition is neither armed nor started while as many of its firings
  are in flight as its `:concurrency` allows: one, as in libpetri, unless
  the net says more. Below that it is armed again, with a fresh clock, at
  the cycle after a firing started.

  A marking maps places to vectors of token values, oldest first.
  `:in-flight` maps the ids of firings to firings."
  (:refer-clojure :exclude [cycle])
  (:require
   [robertluo.clj-petri.async :as async]
   [robertluo.clj-petri.net :as net]))

(defrecord Tokens [values])

;;; State

(defn- touching
  "place -> transitions whose enablement reads it (input, read and
  inhibitor arcs), and place -> transitions with any arc on it."
  [{:keys [transitions]}]
  (let [index (fn [f] (reduce-kv (fn [m k t] (reduce #(update %1 %2 (fnil conj #{}) k) m (f t)))
                                 {} transitions))]
    {:enabling (index (fn [{:keys [in read inhibit]}] (concat (map :place in) read inhibit)))
     :arcs     (index (fn [{:keys [in read inhibit reset]}] (concat (map :place in) read inhibit reset)))}))

(defn- fast-path?
  "Every transition immediate and of one priority: libpetri then fires in
  declaration order and never reads the stamps (EXEC-002)."
  [{:keys [transitions]}]
  (and (every? (fn [t] (contains? #{nil :immediate :unconstrained} (:timing t))) (vals transitions))
       (>= 1 (count (distinct (map :priority (vals transitions)))))))

(defn initial-state
  "The state of a new execution of compiled net `net` from `marking`
  (place -> vector of values).

  Options:
   - `:tolerance` milliseconds a reapable transition may run past its
     latest bound before it is reaped (default 5)."
  [net marking {:keys [tolerance] :or {tolerance 5}}]
  {:net         net
   :index       (touching net)
   :rank        (zipmap (:order net) (range))
   :fast-path?  (fast-path? net)
   :tolerance   tolerance
   :marking     (into {} (filter (comp seq val)) marking)
   :armed       {}
   :reaped      #{}
   :restart     #{}
   :dirty       (set (:order net))
   :in-flight   {}
   :completions []
   :injections  []
   :mode        :open
   :terminal?   (boolean (some #(seq (get marking %)) (:terminals net)))
   :errors      []
   :next-id     0})

(defn- emit [{:keys [emit instant]} type m]
  (when emit (emit (assoc m :type type :timestamp (instant)))))

(defn marking-snapshot
  "The marking with empty places left out."
  [state]
  (into {} (filter (comp seq val)) (:marking state)))

;;; In flight

(defn- full?
  "Are as many firings of transition `k` in flight as it may have?"
  [{:keys [net in-flight]} k]
  (>= (count (filter #(= k (:transition %)) (vals in-flight)))
      (get-in net [:transitions k :concurrency])))

;;; Writes

(defn- wrote
  "State after places `ps` were written: transitions reading them are
  re-evaluated at the next enablement update, and a write ends the reaped
  state of any transition with an arc on them."
  [state ps]
  (let [{:keys [enabling arcs]} (:index state)]
    (-> state
        (update :dirty into (mapcat enabling) ps)
        (update :reaped #(reduce disj % (mapcat arcs ps))))))

(defn- latch-terminal [state ps]
  (cond-> state
    (some (:terminals (:net state)) ps) (assoc :terminal? true)))

(defn- deposit
  "Appends `tokens`, `[[place value] ...]` in order, emitting TokenAdded."
  [state fx tokens]
  (doseq [[p v] tokens] (emit fx :token-added {:place p :value v}))
  (let [ps (distinct (map first tokens))]
    (-> (reduce (fn [s [p v]] (update-in s [:marking p] (fnil conj []) v)) state tokens)
        (wrote ps)
        (latch-terminal ps))))

;;; Outputs

(defn- output-tokens
  "The tokens an action's `outputs` ask to deposit for transition `t`, as
  `[[place value] ...]` in output-spec order, or throws why they may not
  be deposited."
  [{:keys [places check!]} {:keys [key out branches outputs]} produced]
  (when (async/request? produced)
    (throw (ex-info (str "Transition " key " made a request where none can be answered: only an "
                         "action itself may return one, and only in a net driven by `step`")
                    {:transition key :request (:data produced)})))
  (when-not (or (nil? produced) (map? produced))
    (throw (ex-info "Action must return a map of place -> value, or nil"
                    {:transition key :returned produced})))
  (let [named   (set outputs)
        tokens  (for [[p v] produced
                      :let [values (if (instance? Tokens v) (:values v) [v])]]
                  (do (when-not (contains? places p)
                        (throw (ex-info "Action wrote to an unknown place" {:transition key :place p})))
                      (when-not (named p)
                        (throw (ex-info (str "Action wrote to " p ", which is not an output of " key)
                                        {:transition key :place p})))
                      (check! p values)
                      [p values]))
        tokens  (doall tokens)
        written (set (for [[p values] tokens :when (seq values)] p))]
    (when (and out (not (some #(= written %) branches)))
      (throw (ex-info (str "Output of " key " does not match its spec: it wrote "
                           (vec (sort-by str written)) ", which no single branch claims")
                      {:transition key :written written})))
    (let [order (zipmap outputs (range))]
      (vec (for [[p values] (sort-by (comp order first) tokens), v values] [p v])))))

;;; Step 1: finished firings

(defn- finish
  "Admits a finished firing: `outcome` is `{:value outputs}`, `{:error e}`
  or `{:timeout true}`."
  [state fx {:keys [transition id] :as firing} outcome]
  (let [net    (:net state)
        t      (get-in net [:transitions transition])
        state  (-> state
                   (update :in-flight dissoc id)
                   (update :dirty conj transition))
        failed (fn [state e]
                 (emit fx :transition-failed {:transition transition
                                              :error-message (ex-message e)
                                              :error e})
                 (update state :errors conj {:transition transition :id id :error e}))]
    (cond
      (:timeout outcome)
      (let [{:keys [places forwards]} (:timeout t)
            tokens (concat (for [p places] [p nil])
                           (for [[from to] forwards, v (get-in firing [:consumed from])] [to v]))
            state  (deposit state fx tokens)]
        (emit fx :transition-completed {:transition transition :produced (mapv second tokens)})
        state)

      (:error outcome)
      (failed state (:error outcome))

      :else
      (let [tokens (try (output-tokens net t (:value outcome))
                        (catch #?(:clj Exception :cljs :default) e e))]
        (if (async/error? tokens)
          (failed state tokens)
          (let [state (deposit state fx tokens)]
            (emit fx :transition-completed {:transition transition :produced (mapv second tokens)})
            state))))))

(defn complete
  "Queues the outcome of a deferred firing for the next cycle's step 1:
  `outcome` is `{:value outputs}`, `{:error e}` or `{:timeout true}`."
  [state firing outcome]
  (update state :completions conj [firing outcome]))

(defn- admit-completions [state fx]
  (loop [state state [[firing outcome] & more :as queue] (:completions state)]
    (cond
      (empty? queue)     (assoc state :completions [])
      (:terminal? state) (assoc state :completions [])
      :else              (recur (finish state fx firing outcome) more))))

;;; Step 2: injections

(defn inject
  "Queues `value` for environment place `p`; `ack` is called with true once
  it is in the marking, or false if it never gets there."
  [state p value ack]
  (update state :injections conj [p value ack]))

(defn- admit-injections [state fx]
  (if (= :closed (:mode state))
    state
    (loop [state state [[p v ack] & more :as queue] (:injections state)]
      (cond
        (empty? queue)     (assoc state :injections [])
        (:terminal? state) state
        :else              (let [state (deposit state fx [[p v]])]
                             (when ack (ack true))
                             (recur state more))))))

(defn refuse-injections
  "Refuses every queued injection, as when the run ends or closes."
  [state]
  (doseq [[_ _ ack] (:injections state)] (when ack (ack false)))
  (assoc state :injections []))

;;; Step 3: enablement update

(defn- enablement-update [state fx now]
  (let [{:keys [net marking dirty reaped restart]} state
        state (reduce
               (fn [state k]
                 (let [armed?   (contains? (:armed state) k)
                       enabled? (net/enabled? marking (get-in net [:transitions k]))]
                   (cond
                     (full? state k) state
                     (and enabled? (not armed?) (not (reaped k)))
                     (do (emit fx :transition-enabled {:transition k})
                         (assoc-in state [:armed k] now))
                     (and (not enabled?) armed?)
                     (update state :armed dissoc k)
                     (and enabled? armed? (restart k))
                     (do (emit fx :transition-clock-restarted {:transition k})
                         (assoc-in state [:armed k] now))
                     :else state)))
               state
               (filter (into dirty restart) (:order net)))]
    (assoc state :dirty #{} :restart #{})))

;;; Step 4: deadline step

(defn- deadline-step [state fx now]
  (let [{:keys [net armed tolerance]} state]
    (reduce
     (fn [state k]
       (let [{:keys [reapable? interval]} (get-in net [:transitions k])
             stamp (armed k)]
         (if (and reapable? stamp (> (- now stamp) (+ (second interval) tolerance)))
           (do (emit fx :transition-timed-out {:transition k
                                               :deadline   (second interval)
                                               :elapsed    (- now stamp)})
               (-> state (update :armed dissoc k) (update :reaped conj k)))
           state)))
     state
     (filter armed (:order net)))))

;;; Step 5: the termination test

(defn termination
  "Why the run should stop now, or nil to go on: `:terminal`, `:quiescent`
  or `:closed`."
  [{:keys [terminal? mode armed in-flight completions net stopped?]}]
  (let [idle? (and (empty? in-flight) (empty? completions))]
    (cond
      terminal?                                    :terminal
      stopped?                                     :closed
      (and (= :closed mode) idle?)                 (if (empty? armed) :quiescent :closed)
      (and (seq (:environment net)) (= :open mode)) nil
      (and idle? (empty? armed))                   :quiescent)))

;;; Step 6: the firing pass

(defn- elapsed [state k now] (- now (get-in state [:armed k])))

(defn ready
  "Transitions ready to start at `now`, in the order they start."
  [{:keys [net armed rank fast-path?] :as state} now]
  (let [ready (filter (fn [k] (and (not (full? state k))
                                   (>= (elapsed state k now)
                                       (first (get-in net [:transitions k :interval])))))
                      (keys armed))]
    (if fast-path?
      (sort-by rank ready)
      (sort-by (fn [k] [(- (get-in net [:transitions k :priority])) (armed k) (rank k)]) ready))))

(defn- take-tokens
  "Removes the `n` oldest tokens of `p`; returns `[state values]`."
  [state p n]
  (let [tokens (get-in state [:marking p] [])]
    [(assoc-in state [:marking p] (subvec tokens n)) (subvec tokens 0 n)]))

(defn- inputs-map
  "What the action sees: a one-token arc's value, a vector for the others,
  and the oldest value of each read place."
  [t consumed reads]
  (merge (into {} (for [{:keys [place kind]} (:in t)]
                    [place (if (= :one kind) (first (consumed place)) (consumed place))]))
         reads))

(defn- start-stepped
  "State after `firing` of transition `t` returned `result` in a net driven
  by `step`. A request waits in `:in-flight`, with `:due`, the clock reading
  its `:timeout` ends at, if it has one."
  [state fx {:keys [key timeout]} {:keys [id] :as firing} result now]
  (cond
    (async/request? result)
    (assoc-in state [:in-flight id]
              (cond-> (assoc firing :request result)
                timeout (assoc :due (+ now (:after timeout)))))

    (async/deferred? result)
    (finish state fx firing
            {:error (ex-info (str "Transition " key " answers later, which `step` cannot wait for: "
                                  "return a request instead")
                             {:transition key})})

    ;; As the real-time driver does: admitted by the next cycle.
    timeout
    (-> state (assoc-in [:in-flight id] firing) (complete firing {:value result}))

    :else
    (finish state fx firing {:value result})))

(defn- start
  "Starts transition `k`, enabled on the pass-visible marking `visible`.
  Returns `[state visible]`."
  [state fx k visible now]
  (let [{:keys [net index]} state
        t        (get-in net [:transitions k])
        ;; Consume inputs, peek reads, then drain resets; all from the
        ;; front, so from the tokens the pass can see.
        [state consumed]
        (reduce (fn [[state consumed] {:keys [place kind n]}]
                  (let [n (if (#{:all :at-least} kind) (net/tokens visible place) n)
                        [state values] (take-tokens state place n)]
                    [state (assoc consumed place values)]))
                [state {}]
                (:in t))
        reads    (into {} (for [p (:read t)] [p (first (get-in state [:marking p]))]))
        visible  (reduce (fn [v [p values]] (update v p - (count values))) visible consumed)
        [state drained]
        (reduce (fn [[state drained] p]
                  (let [[state values] (take-tokens state p (net/tokens visible p))]
                    [state (assoc drained p values)]))
                [state {}]
                (:reset t))
        visible  (reduce (fn [v p] (assoc v p 0)) visible (:reset t))
        removed  (concat (for [{:keys [place]} (:in t), v (consumed place)] [place v])
                         (for [p (:reset t), v (drained p)] [p v]))
        _        (doseq [[p v] removed] (emit fx :token-removed {:place p :value v}))
        written  (distinct (concat (map :place (:in t)) (:reset t)))
        state    (wrote state written)
        ;; Every other armed transition disabled by the removal restarts
        ;; its clock at the next enablement update (TIME-012).
        state    (update state :restart into
                         (filter (fn [j] (and (not= j k)
                                              (not (net/enabled? (:marking state)
                                                                 (get-in net [:transitions j])))))
                                 (keys (:armed state))))
        firing   {:transition k :id (:next-id state) :consumed consumed}
        state    (-> state
                     (update :next-id inc)
                     (update :armed dissoc k)
                     (update :restart disj k)
                     ;; It may be able to start again beside this firing.
                     (update :dirty conj k))
        _        (emit fx :transition-started {:transition k :consumed (mapv second removed)})
        result   (try (when-let [action (:action t)] (action (inputs-map t consumed reads)))
                      (catch #?(:clj Exception :cljs :default) e e))]
    [(cond
       (async/error? result)
       (finish (update state :dirty conj k) fx firing {:error result})

       (:step? fx)
       (start-stepped state fx t firing result now)

       (or (:timeout t) (async/deferred? result))
       (do ((:defer fx) firing result)
           (assoc-in state [:in-flight (:id firing)] firing))

       :else
       (finish state fx firing {:value result}))
     visible]))

(defn- firing-pass [state fx now]
  (let [order (ready state now)]
    (loop [state state visible (into {} (map (fn [[p vs]] [p (count vs)])) (:marking state))
           [k & more :as order] order]
      (cond
        (or (empty? order) (:terminal? state)) state
        (and (contains? (:armed state) k)
             (net/enabled? visible (get-in state [:net :transitions k])))
        (let [[state visible] (start state fx k visible now)]
          (recur state visible more))
        ;; Dropped: it loses its clock, the marking is unchanged.
        :else (recur (update state :armed dissoc k) visible more)))))

;;; The cycle

(defn- cycle* [state fx now]
  (let [state (admit-completions state fx)
        state (if (:terminal? state) state (admit-injections state fx))]
    (if-let [reason (when (:terminal? state) :terminal)]
      (assoc state :reason reason)
      (let [state (-> state (enablement-update fx now) (deadline-step fx now))]
        (if-let [reason (termination state)]
          (assoc state :reason reason)
          (let [state (firing-pass state fx now)]
            (cond-> state (:terminal? state) (assoc :reason :terminal))))))))

(defn cycle
  "Runs one cycle at clock reading `now`. Returns the state, with `:reason`
  set when the run should stop."
  [state fx now]
  (if (:stopped? state)
    (assoc state :reason :closed)
    (cycle* state fx now)))

(defn next-boundary
  "Milliseconds from `now` until the next timing boundary of an armed
  transition (an earliest bound to reach, or a latest bound plus tolerance
  to pass), or nil when there is none."
  [{:keys [net armed tolerance] :as state} now]
  (let [bounds (for [[k stamp] armed
                     :let [{[earliest latest] :interval :keys [reapable?]} (get-in net [:transitions k])
                           e (elapsed state k now)]
                     b [(when (< e earliest) (- earliest e))
                        (when (and reapable? (<= e (+ latest tolerance))) (inc (- (+ latest tolerance) e)))]
                     :when b]
                 b)]
    (when (seq bounds) (max 0 (apply min bounds)))))

(defn idle?
  "Has the cycle left nothing to do until a message or a timing boundary
  arrives?"
  [{:keys [dirty completions injections mode]}]
  (and (empty? dirty) (empty? completions)
       (or (empty? injections) (= :closed mode))))
