(ns cljsh.native-test
  (:require [clojure.test :refer [deftest is use-fixtures]]
            [cljsh.native :as n]))

(def original (System/getProperty "user.dir"))

(use-fixtures :each
  (fn [t] (try (t) (finally (n/chdir! original)))))

(deftest chdir-follows
  (let [d (str (java.nio.file.Files/createTempDirectory "cljsh" (make-array java.nio.file.attribute.FileAttribute 0)))]
    (spit (str d "/f.txt") "here")
    (n/chdir! d)
    (is (= "here" (slurp "f.txt")))
    (is (thrown? clojure.lang.ExceptionInfo (n/chdir! (str d "/missing"))))
    (is (= "here" (slurp "f.txt")))))
