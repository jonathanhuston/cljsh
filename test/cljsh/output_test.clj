(ns cljsh.output-test
  (:require [clojure.test :refer [deftest is]]
            [cljsh.output :as o]))

(deftest held
  (let [b (o/held-buffer 10)]
    (is (= "" (o/drain! b)))
    (o/hold! b "abcdef") (o/hold! b "ghijkl")
    (is (= "cdefghijkl" (o/drain! b)))
    (is (= "" (o/drain! b)))))

(deftest sink-routes
  (let [b (o/held-buffer) seen (atom "")
        {:keys [writer set-live!]} (o/sink b #(swap! seen str %))]
    (binding [*out* writer] (print "early") (flush))
    (set-live! true)
    (binding [*out* writer] (print "live") (flush))
    (set-live! false)
    (binding [*out* writer] (print "late") (flush))
    (is (= "live" @seen))
    (is (= "earlylate" (o/drain! b)))))

(deftest sink-survives-dead-connection
  (let [b (o/held-buffer)
        {:keys [writer set-live!]} (o/sink b (fn [_] (throw (java.io.IOException. "gone"))))]
    (set-live! true)
    (binding [*out* writer] (print "x") (flush))
    (is (= "" (o/drain! b)))))

(deftest sink-write-overloads
  (let [b (o/held-buffer)
        {:keys [writer]} (o/sink b (fn [_]))]
    (.write ^java.io.Writer writer (char-array "ab"))
    (.write ^java.io.Writer writer (int \c))
    (.write ^java.io.Writer writer (int 0x10041))
    (.write ^java.io.Writer writer "xyz" 1 1)
    (is (= "abcAy" (o/drain! b)))))
