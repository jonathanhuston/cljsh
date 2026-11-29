(ns cljsh.server-args-test
  (:require [clojure.test :refer [deftest is use-fixtures]]
            [cljsh.native :as native]
            [cljsh.shell :as shell]
            [cljsh.test-client :as tc]))

(def original (System/getProperty "user.dir"))

(use-fixtures :each
  (fn [t]
    (try (t)
         (finally
           (native/chdir! original)
           (shell/set-context! {:cwd original :env {}})))))

(deftest argument-style
  (tc/with-server [sock {}]
    (let [run #(select-keys (tc/run-eval sock % {:frame "A"}) [:out :err :status])]
      (is (= {:out "x6789\u0000" :err "" :status 0} (run "(+ 1234 5555)")))
      (is (= {:out "xa b\u0000x\u0000" :err "" :status 0} (run "[\"a b\" \"\"]")))
      (is (= {:out "" :err "" :status 0} (run "nil")))
      (is (= {:out "x2\u0000" :err "" :status 0} (run "1 2")))            ; last form's value
      (is (= {:out "x5\u0000" :err "said\n" :status 0} (run "(do (println \"said\") 5)")))
      (let [r (run "(/ 1 0)")]
        (is (= 1 (:status r))) (is (= "" (:out r))) (is (re-find #"Divide by zero" (:err r))))
      (let [r (run "(str \"a\" (char 0))")]
        (is (= 1 (:status r))) (is (= "" (:out r))) (is (re-find #"NUL" (:err r)))))
    ;; definitions are shared with E; session bindings are not persisted
    (tc/run-eval sock "(def arg-x 41)" {})
    (is (= "x42\u0000" (:out (tc/run-eval sock "(inc arg-x)" {:frame "A"}))))
    (tc/run-eval sock "(in-ns 'arg.other)" {:frame "A"})
    (is (= "\"user\"\n" (:out (tc/run-eval sock "(str *ns*)" {}))))))

(deftest shell-requests-work-in-argument-style
  (tc/with-server [sock {}]
    (let [r (tc/run-eval sock "(sh-str echo hi)" {:frame "A" :on-request (fn [_ _] {:status 0 :out "hi\n"})})]
      (is (= "xhi\u0000" (:out r)))
      (is (= [["c" "echo hi"]] (:requests r))))))

(deftest errors-while-realising-the-value
  (tc/with-server [sock {}]
    (let [r (tc/run-eval sock "(map #(/ 1 %) [1 0])" {:frame "A"})]
      (is (= 1 (:status r))) (is (= "" (:out r))) (is (re-find #"Divide by zero" (:err r))))
    (is (= "x3\u0000" (:out (tc/run-eval sock "(+ 1 2)" {:frame "A"}))))))   ; the server is still fine
