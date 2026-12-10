(ns robertluo.clj-petri.runtime
  "Drives `robertluo.clj-petri.engine` in real time, on core.async.

  The driver owns the state. Everything that reaches it from outside (an
  action finishing, an injection, drain, close, stop) is a message in a
  mailbox, and a one-slot wake-up channel tells it something arrived, so
  no wake-up is lost and the mailbox never fills. Between cycles it waits
  only as libpetri does (CONC-010): for a message, or until the next
  timing boundary.

  Actions run inline on the driver, like libpetri's orchestrator: an action
  that blocks blocks the net. Anything slow should return a channel (or a
  `CompletionStage`, or a `js/Promise`)."
  (:require
   [clojure.core.async :as a]
   [robertluo.clj-petri.async :as async]
   [robertluo.clj-petri.engine :as engine]))

(defn now-ms
  "A monotonic clock reading in milliseconds."
  []
  #?(:clj  (quot (System/nanoTime) 1000000)
     :cljs (js/Math.floor (.now js/performance))))

(defn- instant []
  #?(:clj (java.time.Instant/now) :cljs (js/Date.)))

(defn- post!
  "Puts `message` in the mailbox of `execution` and wakes its driver."
  [{:keys [mailbox wake]} message]
  (swap! mailbox conj message)
  (a/put! wake true))

(defn- take-mail! [mailbox]
  (let [[messages] (swap-vals! mailbox (constantly []))] messages))

(defn- deferrer
  "The `:defer` effect: settles a deferred action result, racing it against
  the transition's `:timeout` if it has one, and posts the outcome."
  [execution fx net]
  (fn [{:keys [transition] :as firing} result]
    (let [settled  (atom false)
          outcome! (fn [outcome]
                     (when (compare-and-set! settled false true)
                       (post! execution [:complete firing outcome])))]
      (async/settle result #(outcome! {:value %}) #(outcome! {:error %}))
      (when-let [{:keys [after]} (get-in net [:transitions transition :timeout])]
        (a/go
          (a/<! (a/timeout after))
          (when-not @settled
            (when-let [emit (:emit fx)]
              (emit {:type :action-timed-out :transition transition :timeout after
                     :timestamp (instant)}))
            (outcome! {:timeout true})))))))

(defn- absorb
  "The state after the driver's mail."
  [state messages]
  (reduce (fn [state [tag a b c]]
            (case tag
              :complete  (engine/complete state a b)
              :inject    (engine/inject state a b c)
              :drain     (cond-> state (= :open (:mode state)) (assoc :mode :draining))
              :close     (-> state (assoc :mode :closed) engine/refuse-injections)
              :terminate (assoc state :stopped? true)))
          state
          messages))

(defn- wait-ms
  "How long the driver may wait for mail after a cycle: 0 not at all,
  a number of milliseconds, or nil for as long as it takes."
  [state now]
  (let [boundary (engine/next-boundary state now)]
    (cond
      (not (engine/idle? state))         0
      (seq (:in-flight state))           boundary
      (or (seq (:armed state))
          (and (seq (get-in state [:net :environment]))
               (= :open (:mode state)))) boundary
      :else                              0)))

(defn- result-of [state events]
  (cond-> {:marking   (engine/marking-snapshot state)
           :reason    (:reason state)
           :complete? (contains? #{:quiescent :terminal} (:reason state))
           :errors    (:errors state)}
    events (assoc :events @events)))

(defn start
  "Starts compiled net `net` from `marking` (place -> vector of values).
  Returns an execution map; its `:result` is a promise channel that
  delivers the result map. See `robertluo.clj-petri/start`."
  [net marking {:keys [events? on-event tolerance]}]
  (let [events    (when events? (atom []))
        emit      (when (or events? on-event)
                    (fn [e]
                      (when events (swap! events conj e))
                      (when on-event (on-event e))))
        execution {:net     net
                   :mailbox (atom [])
                   :wake    (a/chan (a/dropping-buffer 1))
                   :control (atom {:mode :open})
                   :view    (atom nil)
                   :result  (a/promise-chan)}
        fx        {:emit emit :instant instant}
        fx        (assoc fx :defer (deferrer execution fx net))
        state     (engine/initial-state net marking {:tolerance (or tolerance 5)})
        say       (fn [type m] (when emit (emit (assoc m :type type :timestamp (instant)))))]
    (reset! (:view execution) state)
    (say :execution-started {:net (:name net)})
    (say :marking-snapshot {:marking (engine/marking-snapshot state)})
    (a/go-loop [state state]
      (let [state (engine/cycle (absorb state (take-mail! (:mailbox execution))) fx (now-ms))]
        (reset! (:view execution) state)
        (if (:reason state)
          (let [state (-> (absorb state (take-mail! (:mailbox execution)))
                          (assoc :reason (:reason state))
                          engine/refuse-injections)]
            (swap! (:control execution) assoc :mode :done)
            (reset! (:view execution) state)
            (say :marking-snapshot {:marking (engine/marking-snapshot state)})
            (say :execution-completed {:net (:name net)})
            (a/>! (:result execution) (result-of state events)))
          (let [ms (wait-ms state (now-ms))]
            (cond
              (nil? ms) (a/<! (:wake execution))
              (pos? ms) (a/alts! [(:wake execution) (a/timeout ms)]))
            (recur state)))))
    execution))

(defn inject!
  "Queues `value` for environment place `p`. Returns a promise channel
  that delivers true once the value is in the marking, or false when the
  execution is draining, closed or finished, or ends before taking it."
  [{:keys [control] :as execution} p value]
  (let [ack (a/promise-chan)]
    (if (= :open (:mode @control))
      (post! execution [:inject p value #(a/put! ack %)])
      (a/put! ack false))
    ack))

(defn snapshot
  "`{:marking :in-flight?}` of a running execution."
  [{:keys [view]}]
  (let [state @view]
    {:marking    (engine/marking-snapshot state)
     :in-flight? (boolean (or (seq (:in-flight state)) (seq (:completions state))))}))

(defn drain!
  "Refuses new injections, takes the queued ones, and lets the run end once
  it is quiescent."
  [{:keys [control] :as execution}]
  (swap! control update :mode #(if (= :open %) :draining %))
  (post! execution [:drain]))

(defn close!
  "Refuses new injections and drops the queued ones; actions in flight still
  finish."
  [{:keys [control] :as execution}]
  (swap! control update :mode #(if (= :done %) % :closed))
  (post! execution [:close]))

(defn terminate!
  "Stops the run at its next cycle, abandoning actions in flight. The run
  ends `:closed`."
  [{:keys [control] :as execution}]
  (swap! control update :mode #(if (= :done %) % :closed))
  (post! execution [:terminate]))
