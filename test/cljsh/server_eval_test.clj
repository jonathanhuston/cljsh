(ns cljsh.server-eval-test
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

(deftest evaluates
  (tc/with-server [sock {}]
    (is (= {:out "3\n" :err "" :status 0} (select-keys (tc/run-eval sock "(+ 1 2)" {}) [:out :err :status])))
    (let [r (tc/run-eval sock "(/ 1 0)" {})]
      (is (= 1 (:status r))) (is (re-find #"Divide by zero" (:err r))))
    (tc/run-eval sock "(def srv-x 41)" {})
    (is (= "42\n" (:out (tc/run-eval sock "(inc srv-x)" {}))))
    (tc/run-eval sock "(in-ns 'srv.other)" {})
    (is (= "\"user\"\n" (:out (tc/run-eval sock "(str *ns*)" {}))))))

(deftest context-and-requests
  (tc/with-server [sock {}]
    (let [d (tc/temp-dir-with {"f.txt" "from-file"})]
      (is (= "\"from-file\"\n" (:out (tc/run-eval sock "(slurp \"f.txt\")" {:cwd d}))))
      (is (= "\"é\"\n" (:out (tc/run-eval sock "(getenv \"U\")" {:cwd d :env {"U" "é"}})))))
    (let [r (tc/run-eval sock "(sh-str echo hi)" {:on-request (fn [m c] {:out "hi\n"})})]
      (is (= "\"hi\"\n" (:out r))) (is (= [["c" "echo hi"]] (:requests r))))
    (let [r (tc/run-eval sock "(+ 1 1)" {:cwd "/definitely/missing"})]
      (is (= "2\n" (:out r))) (is (re-find #"cannot enter /definitely/missing" (:err r))))))

(deftest shell-request-after-connection-ends
  (tc/with-server [sock {}]
    (tc/run-eval sock "(def late (future (Thread/sleep 300) (try (sh* \"ls\") (catch Exception e (ex-message e)))))" {})
    (Thread/sleep 600)
    (is (re-find #"No shell is listening" (:out (tc/run-eval sock "@late" {}))))))

(deftest startup-file
  (tc/with-server [sock {:rc-content "(def from-rc 5) (println \"rc-said\")"}]
    (is (= "5\n" (:out (tc/run-eval sock "from-rc" {})))))
  (tc/with-server [sock {:rc-content "(/ 1 0)"}]
    (is (= "2\n" (:out (tc/run-eval sock "(+ 1 1)" {}))))))

(deftest exits-with-its-shell
  (let [p (.start (ProcessBuilder. ["sleep" "1"]))]
    (tc/with-server [sock {:shell-pid (.pid p)}]
      (tc/wait-until #(= [0] @(:exits tc/*server*)) 6000)
      (is (= [0] @(:exits tc/*server*))))))
