(ns cljsh.args-test
  (:require [clojure.test :refer [deftest is are]]
            [cljsh.args :as args]))

(deftest encode-rules
  (are [v s] (= s (args/encode v))
    "a b"            "xa b\u0000"
    ""               "x\u0000"
    "c\nd\n"         "xc\nd\n\u0000"
    nil              ""
    42               "x42\u0000"
    1.5              "x1.5\u0000"
    :k               "x:k\u0000"
    'sym             "xsym\u0000"
    true             "xtrue\u0000"
    \c               "xc\u0000"
    (java.io.File. "a/b") "xa/b\u0000"
    ["a" 2 nil ""]   "xa\u0000x2\u0000x\u0000"
    '("a" "b")       "xa\u0000xb\u0000"
    (map inc [1 2])  "x2\u0000x3\u0000"
    #{:only}         "x:only\u0000"
    []               ""
    [[1 2] {:a 1}]   "x[1 2]\u0000x{:a 1}\u0000"
    {:a 1}           "x{:a 1}\u0000"))

(deftest nul-is-an-error
  (is (thrown? IllegalArgumentException (args/encode "a\u0000b")))
  (is (thrown? IllegalArgumentException (args/encode ["ok" "a\u0000b"]))))

(deftest java-arrays-and-collections-spread
  (are [v s] (= s (args/encode v))
    (.split "a,b" ",")                               "xa\u0000xb\u0000"
    (int-array [1 2])                                "x1\u0000x2\u0000"
    (object-array [])                                ""
    (java.util.ArrayList. [1 nil "c d"])             "x1\u0000xc d\u0000"
    (java.util.LinkedHashSet. ["s"])                 "xs\u0000"
    (doto (java.util.LinkedHashMap.) (.put "k" 1))   "x{\"k\" 1}\u0000"
    [(java.util.ArrayList. [1 2]) (into-array ["a"])] "x[1 2]\u0000x[\"a\"]\u0000"))

(deftest print-settings-do-not-shorten-arguments
  (binding [*print-length* 2 *print-level* 1]
    (is (= "x{:a [1 2 3 4]}\u0000" (args/encode {:a [1 2 3 4]})))
    (is (= "x1\u0000x[2 [3]]\u0000x4\u0000" (args/encode [1 [2 [3]] 4])))))

(deftest an-endless-sequence-can-be-interrupted
  (let [result (promise)
        t (doto (Thread. #(deliver result (try (args/encode (range)) :finished
                                               (catch InterruptedException _ :interrupted))))
            (.setDaemon true)
            (.start))]
    (Thread/sleep 200)
    (.interrupt t)
    (is (= :interrupted (deref result 5000 :still-running)))))
