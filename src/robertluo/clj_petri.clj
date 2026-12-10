(ns robertluo.clj-petri
  "Clojure wrapper for libpetri (https://github.com/debe/libpetri),
  a Coloured Time Petri Net engine for Java."
  (:import
   [org.libpetri.core Place]))

(defn place
  "Creates a typed place named `name` holding tokens of class `type`
  (defaults to `Object`)."
  ([name] (place name Object))
  ([name ^Class type] (Place/of (str name) type)))
