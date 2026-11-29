(ns cljsh.server-eval-test
  (:require [clojure.test :refer [deftest is use-fixtures]]
            [cljsh.native :as native]
            [cljsh.protocol :as protocol]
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

(defn- within
  "The value of (f), or ::timeout if it takes more than ms (f keeps running)."
  [ms f]
  (deref (future (f)) ms ::timeout))

(deftest a-long-evaluation-blocks-nothing
  (tc/with-server [sock {}]
    (try
      (future (tc/run-eval sock "(System/setProperty \"cljsh.test.long\" \"started\") (Thread/sleep 60000)" {}))
      (tc/wait-until #(System/getProperty "cljsh.test.long") 5000)
      (let [eval-out (within 5000 #(:out (tc/run-eval sock "(+ 1 2)" {})))
            visit-text (within 5000 #(:text (tc/run-visit sock [["+ 2 3)" nil] ["\r" nil]] {})))
            ;; A shell request whose command calls cljsh-eval (sh my-fn, where my-fn does)
            answer (fn [_ _] {:out (:out (tc/run-eval sock "(+ 40 2)" {}))})
            nested-out (within 5000 #(:out (tc/run-eval sock "(sh-str my-fn)" {:on-request answer})))]
        (is (= "3\n" eval-out))
        (is (re-find #"(?m)^5$" (str visit-text)))
        (is (= "\"42\"\n" nested-out)))
      (finally (System/clearProperty "cljsh.test.long")))))

(def ^:private loader-code
  "(let [l (.getContextClassLoader (Thread/currentThread))]
     [(instance? clojure.lang.DynamicClassLoader l) (System/identityHashCode l)])")

(deftest one-dynamic-class-loader-for-every-connection
  (tc/with-server [sock {:rc-content "(def rc-loader (.getContextClassLoader (Thread/currentThread)))"}]
    (let [a (:out (tc/run-eval sock loader-code {}))
          b (:out (tc/run-eval sock loader-code {}))]
      (is (re-matches #"\[true \d+\]\n" a))
      (is (= a b) "two connections, one loader"))
    (is (= "true\n" (:out (tc/run-eval sock "(identical? rc-loader (.getContextClassLoader (Thread/currentThread)))" {})))
        "the startup file loads with it too")
    ;; What add-lib does once it has resolved a library: add its directory to
    ;; the loader, then require it, here from another connection.
    (let [d (tc/temp-dir-with {"cljsh_probe_lib.clj" "(ns cljsh-probe-lib) (def answer 42)"})
          url (str (.toURL (.toURI (java.io.File. ^String d))))
          r (tc/run-eval sock (str "(#'clojure.repl.deps/add-loader-url \"" url "\")") {})]
      (is (= 0 (:status r)) (:err r))
      (is (= "nil\n42\n" (:out (tc/run-eval sock "(require 'cljsh-probe-lib) cljsh-probe-lib/answer" {})))))))

(defn- abandon-eval
  "Send an E frame for code, then leave without waiting."
  [sock code]
  (with-open [ch (SocketChannel/open StandardProtocolFamily/UNIX)]
    (.connect ch (UnixDomainSocketAddress/of ^String sock))
    (let [payload (protocol/encode-eval-payload code "/" {})
          header (.getBytes (str "E " (alength payload) "\n") "UTF-8")]
      (.write ch (ByteBuffer/wrap header))
      (.write ch (ByteBuffer/wrap payload)))
    (Thread/sleep 200)))

(deftest an-abandoned-evaluation-that-ignores-the-interrupt-ends-the-process
  (let [captured (ByteArrayOutputStream.)
        original-err System/err]
    (System/setErr (PrintStream. captured true "UTF-8"))
    (try
      (tc/with-server [sock {}]
        ;; One that stops when interrupted, and one that ignores it (for a while).
        (abandon-eval sock "(Thread/sleep 60000)")
        (abandon-eval sock "(loop [] (when (try (Thread/sleep 8000) false (catch InterruptedException _ true)) (recur)))")
        (let [t0 (System/currentTimeMillis)]
          (tc/wait-until #(seq @(:exits tc/*server*)) 9000)
          (is (<= 4500 (- (System/currentTimeMillis) t0)) "after 5 seconds, not at once")
          (is (= [1] @(:exits tc/*server*)) "once, for the one that ignored it")))
      (finally (System/setErr original-err)))
    (is (re-find #"(?m)^cljsh: an evaluation whose client has gone ignored the interrupt for 5 seconds; exiting\.$"
                 (.toString captured "UTF-8")))))

(deftest a-read-timeout-is-an-error-not-an-interrupt
  (tc/with-server [sock {}]
    (let [r (tc/run-eval sock "(throw (java.net.SocketTimeoutException. \"Read timed out\"))" {})]
      (is (= 1 (:status r)))
      (is (re-find #"Read timed out" (:err r)))
      (is (not (re-find #"Interrupted\." (:err r)))))))

(defn- shell-vars [vars]
  (fn [_mode cmd]
    (if-let [[_ n] (re-matches #"_cljsh_getvar (\w+)" cmd)]
      (if-let [o (vars n)] {:status 0 :out o} {:status 1})
      {:status 0 :out ""})))

(deftest dollar-names-read-shell-variables
  (tc/with-server [sock {}]
    (let [vars {"s" "scalar\u0000hello world\u0000"     "e" "scalar-export\u0000\u0000"
                "i" "integer\u000042\u0000"              "f" "float\u00001.5\u0000"
                "a" "array\u0000a\u0000\u0000b c\u0000"  "none" "array\u0000"
                "m" "association\u0000k1\u0000v1\u0000k2\u0000v2\u0000"}
          out #(:out (tc/run-eval sock % {:on-request (shell-vars vars)}))]
      (is (= "\"hello world\"\n" (out "$s")))
      (is (= "\"\"\n" (out "$e")))
      (is (= "43\n" (out "(inc $i)")))
      (is (= "1.5\n" (out "$f")))
      (is (= "[\"a\" \"\" \"b c\"]\n" (out "$a")))
      (is (= "[]\n" (out "$none")))
      (is (= "{\"k1\" \"v1\", \"k2\" \"v2\"}\n" (out "$m")))
      (is (= "\"vi\"\n" (out "(or $unset \"vi\")")))
      (is (= "[\"hello world\" \"hello world\"]\n" (out "[(getvar \"s\") (getvar 's)]"))))
    (let [r (tc/run-eval sock "(+ (count $s) (count $s))" {:on-request (shell-vars {"s" "scalar\u0000ab\u0000"})})]
      (is (= "4\n" (:out r)))
      (is (= [["c" "_cljsh_getvar s"]] (:requests r))))                           ; read once per top-level form
    (let [r (tc/run-eval sock "(sh-str echo $s)" {:on-request (shell-vars {})})]
      (is (= [["c" "echo $s"]] (:requests r))))                                    ; left for zsh
    (let [r (tc/run-eval sock "(getvar \"a;b\")" {:on-request (shell-vars {})})]
      (is (= 1 (:status r))) (is (= [] (:requests r))))))
