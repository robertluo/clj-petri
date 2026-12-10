(ns user
  (:require
   [robertluo.clj-petri :as petri]
   [robertluo.clj-petri.schema :as schema]))

(comment
  (def order-flow
    {:name   :order-flow
     :places {:order {:schema [:map [:id :int] [:total :int]]}
              :paid {} :rejected {} :shipped {}}
     :transitions
     {:pay  {:in [:order] :out [:xor :paid :rejected]
             :action (fn [{:keys [order]}]
                       (if (< (:total order) 100) {:paid order} {:rejected order}))}
      :ship {:in [:paid] :out :shipped
             :action (fn [{:keys [paid]}] {:shipped (:id paid)})}}})

  (some-> (schema/explain order-flow) schema/humanize)
  (def compiled (petri/compile-net order-flow))
  (petri/run compiled {:order [{:id 1 :total 10} {:id 2 :total 500}]})

  ;; Open nets: environment places take values while running
  (def echo (petri/compile-net
             {:name   :echo
              :places {:req {:environment true} :resp {}}
              :transitions {:echo {:in [:req] :out :resp
                                   :action (fn [{:keys [req]}] {:resp req})}}}))
  (def execution (petri/start echo {}))
  (clojure.core.async/<!! (petri/inject! execution :req "hello"))
  (petri/snapshot execution)
  (petri/drain! execution)
  @execution)
