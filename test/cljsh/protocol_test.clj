(ns cljsh.protocol-test
  (:require [clojure.test :refer [deftest is]]
            [cljsh.protocol :as p]))

(deftest round-trips
  (doseq [[type fields payload]
          [["I" [] (.getBytes "héllo ✓" "UTF-8")]
           ["W" [24 80] nil]
           ["R" [7 130] (byte-array 0)]
           ["O" [1] (.getBytes "D 0\nX 1 t 2\n\u0000" "UTF-8")]
           ["O" [2] (byte-array (repeat 1048576 (byte 65)))]]]
    (let [bos (java.io.ByteArrayOutputStream.)]
      (p/write-frame! bos type fields payload)
      (let [f (p/read-frame! (java.io.ByteArrayInputStream. (.toByteArray bos)))]
        (is (= type (:type f)))
        (is (= (mapv str fields) (:fields f)))
        (is (= (some-> payload seq) (some-> (:payload f) seq)))))))

(deftest header-length-is-bytes
  (let [bos (java.io.ByteArrayOutputStream.)]
    (p/write-frame! bos "I" [] (.getBytes "é" "UTF-8"))
    (is (= "I 2\n" (String. (.toByteArray bos) 0 4 "UTF-8")))))

(deftest eof-and-errors
  (is (nil? (p/read-frame! (java.io.ByteArrayInputStream. (byte-array 0)))))
  (is (thrown? clojure.lang.ExceptionInfo
               (p/read-frame! (java.io.ByteArrayInputStream. (.getBytes "I 5\nab")))))
  (is (thrown? clojure.lang.ExceptionInfo
               (p/read-frame! (java.io.ByteArrayInputStream. (.getBytes "Z nope\n"))))))

(deftest context
  (let [env {"HOME" "/Users/x" "MULTI" "a\nb" "U" "é" "EQ" "a=b"}]
    (is (= {:cwd "/tmp/my dir" :env env}
           (p/decode-context (p/encode-context "/tmp/my dir" env))))
    (is (= {:code "(+ 1 2)" :cwd "/" :env env}
           (p/decode-eval-payload (p/encode-eval-payload "(+ 1 2)" "/" env))))))
