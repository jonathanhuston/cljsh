(ns cljsh.server-eval-test
  (:require [clojure.test :refer [deftest is use-fixtures]]
            [cljsh.native :as native]
            [cljsh.server :as server]
            [cljsh.shell :as shell]
            [cljsh.test-client :as tc])
  (:import (java.io ByteArrayOutputStream PrintStream)
           (java.net StandardProtocolFamily UnixDomainSocketAddress)
           (java.nio ByteBuffer)
           (java.nio.channels SocketChannel)))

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

(defn- connect-and-send [sock ^String s]
  (with-open [ch (SocketChannel/open StandardProtocolFamily/UNIX)]
    (.connect ch (UnixDomainSocketAddress/of ^String sock))
    (.write ch (ByteBuffer/wrap (.getBytes s "UTF-8")))))

(deftest connection-failures-are-logged-but-a-client-leaving-is-not
  (let [captured (ByteArrayOutputStream.)
        original-err System/err]
    (System/setErr (PrintStream. captured true "UTF-8"))
    (try
      (tc/with-server [sock {}]
        (connect-and-send sock "")               ; client leaves at once
        (connect-and-send sock "E 5\n(+ 1")     ; client leaves mid-frame
        (connect-and-send sock "Z 1\n")         ; not a frame type
        (tc/wait-until #(re-find #"Unknown frame type" (.toString captured "UTF-8")) 5000)
        (is (= "2\n" (:out (tc/run-eval sock "2" {}))) "still serving"))
      (finally (System/setErr original-err)))
    (let [logged (.toString captured "UTF-8")]
      (is (re-find #"(?m)^clojure\.lang\.ExceptionInfo: Unknown frame type: Z" logged))
      (is (re-find #"\n\s+at " logged) "with its stack trace")
      (is (not (re-find #"EOF" logged)) logged))))

(deftest main-rejects-a-bad-shell-pid
  (is (thrown-with-msg? IllegalArgumentException #"--shell-pid"
                        (server/-main "--socket" "/nonexistent/s" "--shell-pid" "abc"))))

(deftest a-read-timeout-is-an-error-not-an-interrupt
  (tc/with-server [sock {}]
    (let [r (tc/run-eval sock "(throw (java.net.SocketTimeoutException. \"Read timed out\"))" {})]
      (is (= 1 (:status r)))
      (is (re-find #"Read timed out" (:err r)))
      (is (not (re-find #"Interrupted\." (:err r)))))))
