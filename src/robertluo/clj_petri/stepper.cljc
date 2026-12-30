(ns robertluo.clj-petri.stepper
  "Drives `robertluo.clj-petri.engine` one step at a time, for a caller that
  performs the requests its actions return and brings the answers back. The
  public API is in `robertluo.clj-petri`: `request`, `initial` and `step`."
  (:require
   [robertluo.clj-petri.engine :as engine]))

(defn- timed?
  "Does the clock matter to `net`?"
  [{:keys [transitions]}]
  (boolean (some (fn [{:keys [timing timeout]}]
                   (or timeout (not (contains? #{nil :immediate :unconstrained} timing))))
                 (vals transitions))))

(defn initial
  "See `robertluo.clj-petri/initial`; `marking` has been checked."
  [net marking opts]
  (assoc (engine/initial-state net marking opts)
         :timed? (timed? net)
         ;; Nothing can be injected, so environment places do not keep the
         ;; run open.
         :mode :draining))

(defn- open-firings
  "The firings waiting for an answer, oldest first."
  [state]
  (sort-by :id (vals (:in-flight state))))

(defn- check-answers! [open answers]
  (when-let [ids (seq (remove open (keys answers)))]
    (throw (ex-info "Answers to requests that are not open"
                    {:ids (vec ids) :open (vec (sort (keys open)))})))
  (doseq [[id answer] answers]
    (when-not (and (map? answer)
                   (or (= [:value] (keys answer))
                       (and (= [:error] (keys answer)) (some? (:error answer)))))
      (throw (ex-info "An answer must be {:value answer} or {:error e}"
                      {:id id :answer answer})))))

(defn- outcome
  "What answer `answer` makes of `firing`."
  [{:keys [request]} answer]
  (if-let [then (when (contains? answer :value) (:then request))]
    (try {:value (then (:value answer))}
         (catch #?(:clj Exception :cljs :default) e {:error e}))
    answer))

(defn- answer
  "The state with `answers` queued in id order, then the requests that are
  overdue at `now` and got none, in the order they fell due."
  [state answers now]
  (let [firings (open-firings state)
        open    (into {} (map (juxt :id identity)) firings)
        _       (check-answers! open answers)
        overdue (->> firings
                     (filter (fn [{:keys [id due]}]
                               (and due (<= due now) (not (contains? answers id)))))
                     (sort-by (juxt :due :id)))
        state   (reduce (fn [state [id a]]
                          (let [firing (open id)]
                            (engine/complete state firing (outcome firing a))))
                        state
                        (sort-by key answers))]
    (reduce #(engine/complete %1 %2 {:timeout true}) state overdue)))

(defn- settle
  "Runs cycles at `now` until the run ends or has to wait."
  [state now]
  (loop [state state]
    (let [state (engine/cycle state {:step? true} now)]
      (cond
        ;; The run is over: what is still open will not be answered.
        (:reason state)                        (assoc state :in-flight {})
        (and (engine/idle? state)
             (or (seq (:in-flight state))
                 (seq (:armed state))))        state
        :else                                  (recur state)))))

(defn- wait-ms
  "Milliseconds from `now` to the next timing boundary or timeout, or nil."
  [state now]
  (let [waits (cond-> (keep (fn [{:keys [due]}] (when due (- due now))) (vals (:in-flight state)))
                (engine/next-boundary state now) (conj (engine/next-boundary state now)))]
    (when (seq waits) (max 0 (apply min waits)))))

(defn- result [state now]
  (let [reason (:reason state)
        wait   (when-not reason (wait-ms state now))]
    (cond-> {:state     state
             :requests  (mapv (fn [{:keys [id transition request]}]
                                {:id id :transition transition :request (:data request)})
                              (open-firings state))
             :marking   (engine/marking-snapshot state)
             :errors    (:errors state)
             :complete? (some? reason)}
      reason (assoc :reason reason)
      wait   (assoc :wait-ms wait))))

(defn step
  "See `robertluo.clj-petri/step`."
  [state answers now]
  (when-not (and (map? state) (contains? state :timed?))
    (throw (ex-info (str "Not a state: step takes what `initial` returns, or the :state of an "
                         "earlier step's result")
                    {:keys (when (map? state) (vec (keys state)))})))
  (when (and (:timed? state) (not (number? now)))
    (throw (ex-info "This net has timing: step needs a clock reading in milliseconds"
                    {:net (get-in state [:net :name]) :now now})))
  (let [now   (if (:timed? state) now 0)
        state (answer state answers now)]
    (result (if (:reason state) state (settle state now)) now)))
