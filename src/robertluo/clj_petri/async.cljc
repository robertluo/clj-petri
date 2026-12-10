(ns robertluo.clj-petri.async
  "What an action may return, on either host:

   - a value (its outputs), returned at once;
   - a core.async channel that delivers the outputs, or an error (an
     exception, or in ClojureScript a `js/Error`); a channel closed with
     nothing delivers nil;
   - on the JVM a `java.util.concurrent.CompletionStage`, in ClojureScript
     a `js/Promise`."
  (:require
   [clojure.core.async :as a]
   [clojure.core.async.impl.protocols :as ap])
  #?(:clj (:import
           [java.util.concurrent CompletionException CompletionStage ExecutionException]
           [java.util.function BiConsumer])))

(defn error?
  "Is `x` an error a channel delivers in place of a value?"
  [x]
  #?(:clj (instance? Throwable x) :cljs (instance? js/Error x)))

(defn channel? [x]
  (satisfies? ap/ReadPort x))

(defn deferred?
  "Will `x` deliver its value later?"
  [x]
  (or (channel? x)
      #?(:clj (instance? CompletionStage x) :cljs (instance? js/Promise x))))

#?(:clj
   (defn- unwrap [^Throwable e]
     (if (and (or (instance? CompletionException e) (instance? ExecutionException e))
              (.getCause e))
       (.getCause e)
       e)))

(defn settle
  "Calls `(on-value v)` with the value `x` delivers, or `(on-error e)` with
  its error: at once when `x` is not deferred, otherwise when it delivers.
  Returns nil."
  [x on-value on-error]
  (cond
    (channel? x)
    (a/go (let [v (a/<! x)] (if (error? v) (on-error v) (on-value v))))

    #?@(:clj  [(instance? CompletionStage x)
               (.whenComplete ^CompletionStage x
                              (reify BiConsumer
                                (accept [_ v e] (if e (on-error (unwrap e)) (on-value v)))))]
        :cljs [(instance? js/Promise x)
               (.then x on-value on-error)])

    :else (on-value x))
  nil)

(defn then
  "`(f v)` of the value `x` delivers: at once when `x` is not deferred,
  otherwise as a promise channel that delivers `(f v)`, or the error."
  [x f]
  (if (deferred? x)
    (let [out (a/promise-chan)]
      (settle x
              (fn [v] (a/put! out (try (f v)
                                       (catch #?(:clj Throwable :cljs :default) e e))))
              (fn [e] (a/put! out e)))
      out)
    (f x)))
