(ns user
  (:require
   [robertluo.clj-petri :as petri]
   [robertluo.clj-petri.schema :as schema]))

(comment
  (def order-flow
    {:name   :order-flow
     :places {:order {} :paid {} :shipped {} :cancelled {}}
     :transitions
     {:pay  {:in [:order] :out [:xor :paid :cancelled] :timing [:window 0 5000]}
      :ship {:in [:paid] :out :shipped :inhibit [:cancelled]}}
     :terminals [:shipped :cancelled]})

  (some-> (schema/explain order-flow) schema/humanize)
  (petri/compile-net order-flow))
