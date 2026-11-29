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
