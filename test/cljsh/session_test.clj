(ns cljsh.session-test
  (:require [clojure.test :refer [deftest is]]
            [cljsh.session :as s]))

(defn run [s code & {:as opts}]
  (let [out (java.io.StringWriter.) err (java.io.StringWriter.) vals (atom [])]
    {:status (s/eval-string! s code (merge {:out out :err err :persist? true
                                            :print-value #(swap! vals conj %)} opts))
     :out (str out) :err (str err) :vals @vals}))

(deftest persists
  (let [s (s/create)]
    (is (= {:status :ok :vals [3 4]} (select-keys (run s "(+ 1 2) (+ 2 2)") [:status :vals])))
    (run s "(def sess-x 41)")
    (is (= [42] (:vals (run s "(inc sess-x)"))))
    (is (= [42] (:vals (run s "*1"))))
    (run s "(in-ns 'sess.other)")
    (is (= "sess.other" (str (s/current-ns s))))
    (run s "(clojure.core/in-ns 'user) (set! *print-length* 3)")
    (is (= [3] (:vals (run s "*print-length*"))))))

(deftest no-persist
  (let [s (s/create)]
    (run s "(in-ns 'sess.temp) 7" :persist? false)
    (is (= "user" (str (s/current-ns s))))
    (is (not= [7] (:vals (run s "*1"))))))

(deftest errors
  (let [s (s/create) r (run s "(/ 1 0) (def never-defined 1)")]
    (is (= :error (:status r)))
    (is (re-find #"Divide by zero" (:err r)))
    (is (= [ArithmeticException] (:vals (run s "(class *e)"))))
    (is (= :error (:status (run s "never-defined"))))
    (is (= :error (:status (run s "(+ 1"))))))

(deftest printed-output
  (is (= "hi\n" (:out (run (s/create) "(println \"hi\")")))))

(deftest interrupted
  (let [s (s/create) t (Thread/currentThread)]
    (future (Thread/sleep 200) (.interrupt t))
    (let [r (run s "(Thread/sleep 30000)")]
      (is (= :interrupted (:status r)))
      (is (re-find #"Interrupted\." (:err r)))
      (is (false? (Thread/interrupted))))))

(deftest interrupted-by-ex-data
  (let [s (s/create)
        r (run s "(throw (ex-info \"x\" {:cljsh/interrupted true}))")
        r2 (run s "(eval '(throw (ex-info \"x\" {:cljsh/interrupted true})))")]
    (is (= :interrupted (:status r)))
    (is (= :interrupted (:status r2)))
    (is (re-find #"Interrupted\." (:err r2)))))

(deftest other-threads
  (let [s (s/create)]
    (run s "(def from-main 5)")
    (is (= [5] (:vals @(future (run s "from-main")))))))

(deftest interrupted-io-counts-only-when-an-interrupt-was-requested
  (let [s (s/create)
        code "(throw (java.io.InterruptedIOException. \"blocked read\"))"]
    (is (= :interrupted (:status (run s code :interrupt-requested? (constantly true)))))
    (let [r (run s code)]
      (is (= :error (:status r)))
      (is (re-find #"blocked read" (:err r))))
    (let [r (run s "(throw (java.net.SocketTimeoutException. \"Read timed out\"))")]
      (is (= :error (:status r)))
      (is (re-find #"Read timed out" (:err r))))))

(deftest dollar-names-without-a-shell
  ;; Outside a connection (loading ~/.cljshrc) $name is plain Clojure, as in stage one.
  (let [s (s/create)]
    (is (= [1] (:vals (run s "(let [$x 1] $x)"))))
    (is (= [2] (:vals (run s "((fn [$z] $z) 2)"))))
    (is (= 3 (last (:vals (run s "(def $y 3) $y")))))
    (let [r (run s "(count $sess_nope)")]
      (is (= :error (:status r)))
      (is (re-find #"Unable to resolve symbol: \$sess_nope" (:err r))))))
