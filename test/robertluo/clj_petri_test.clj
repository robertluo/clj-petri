(ns robertluo.clj-petri-test
  (:require
   [clojure.test :refer [deftest is testing]]
   [robertluo.clj-petri :as sut]))

(deftest place-test
  (testing "creates a named place"
    (is (= "input" (.name (sut/place "input" String))))))
