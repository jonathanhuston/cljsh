(ns cljsh.server-visit-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is use-fixtures]]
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

(def enter "\r") (def ctrl-c "\u0003") (def ctrl-d "\u0004") (def backspace "\u007f") (def tab "\t")

(deftest evaluates-and-keeps-state
  (tc/with-server [sock {}]
    (let [r (tc/run-visit sock [["* 1000 1001)" nil] [enter nil]] {})]
      (is (= 0 (:status r))) (is (re-find #"1001000" (:text r))))
    (tc/run-visit sock [["def vis-x 41)" nil] [enter nil]] {})
    (is (re-find #"42" (:text (tc/run-visit sock [["inc vis-x) (println \"said\")" nil] [enter nil]] {}))))
    (tc/run-visit sock [["in-ns 'vis.other)" nil] [enter nil]] {})
    (is (re-find #"vis\.other=> \(" (:text (tc/run-visit sock [[ctrl-c nil]] {}))))
    ;; the no-editor path starts in the session's namespace
    (is (= "\"vis.other\"\n" (:out (tc/run-eval sock "(clojure.core/str clojure.core/*ns*)" {}))))))

(deftest editor-features
  (tc/with-server [sock {}]
    (is (re-find #"map-indexed" (:text (tc/run-visit sock [["map-in" nil] [tab #"map-indexed"] [ctrl-c nil]] {}))))
    (is (re-find #"(?m)^3$" (:text (tc/run-visit sock [["let [a 1" nil] [enter nil] ["b 2]" nil] [enter nil] ["(+ a b))" nil] [enter nil]] {}))))
    (let [r (tc/run-visit sock [["/ 1 0)" nil] [enter nil]] {})]
      (is (= 1 (:status r))) (is (re-find #"Divide by zero" (:text r))))))

(deftest leaving-without-evaluating
  (tc/with-server [sock {}]
    (doseq [keys [ctrl-c ctrl-d (str backspace enter) backspace]]
      (let [r (tc/run-visit sock [[keys nil]] {})]
        (is (= 0 (:status r)) (pr-str keys))
        (is (re-matches #"user=> \([^\n]*\n?" (:text r)) "only the prompt line: nothing evaluated")))
    ;; backspace over text other than the first "(" is ordinary editing
    (is (re-find #"(?m)^7$" (:text (tc/run-visit sock [["+ 3 44" nil] [backspace nil] [")" nil] [enter nil]] {}))))))

(deftest output-between-visits-is-held
  (tc/with-server [sock {}]
    (let [r (tc/run-visit sock [["future (Thread/sleep 500) (println \"from-the-future\"))" nil] [enter nil]] {})]
      (is (not (re-find #"from-the-future" (:text r)))))
    (Thread/sleep 900)
    (is (re-find #"(?s);; --- output from earlier ---.*from-the-future.*=> \("
                 (:text (tc/run-visit sock [[ctrl-c nil]] {}))))))

(deftest startup-file-output-is-shown-at-first-visit
  (tc/with-server [sock {:rc-content "(println \"rc-said\") (/ 1 0)"}]
    (is (re-find #"(?s)rc-said.*Error in ~/\.cljshrc: Divide by zero" (:text (tc/run-visit sock [[ctrl-c nil]] {}))))))

(deftest interrupt-and-input
  (tc/with-server [sock {}]
    (let [t0 (System/currentTimeMillis)
          r (tc/run-visit sock [["Thread/sleep 60000)" nil] [enter nil] [ctrl-c #"Interrupted\."]] {})]
      (is (< (- (System/currentTimeMillis) t0) 5000))
      (is (re-find #"Interrupted\." (:text r))))
    (is (re-find #"\"typed line\"" (:text (tc/run-visit sock [["read-line)" nil] [enter nil] ["typed line\r" nil]] {}))))
    ;; Ctrl-C while the evaluation reads the terminal
    (let [r (tc/run-visit sock [["read-line)" nil] [enter #"read-line\)\n"] [ctrl-c #"Interrupted\."]] {})]
      (is (re-find #"Interrupted\." (:text r)))
      (is (not (re-find #"InterruptedIOException" (:text r)))))
    ;; Ctrl-C twice during one evaluation, as two frames and as one: one
    ;; report, the visit still ends with D, and the next visit works
    (doseq [taps [[[ctrl-c nil] [ctrl-c #"Interrupted\."]]
                  [[(str ctrl-c ctrl-c) #"Interrupted\."]]]]
      (let [r (tc/run-visit sock (into [["Thread/sleep 60000)" nil] [enter #"sleep 60000\)\n"] [{:sleep 300} nil]]
                                       taps) {})]
        (is (= 1 (:status r)))              ; an interrupted evaluation
        (is (= 1 (count (re-seq #"Interrupted\." (:text r)))) (:text r))))
    (is (re-find #"(?m)^3$" (:text (tc/run-visit sock [["+ 1 2)" nil] [enter nil]] {}))))))

(defn- within
  "The value of (f), or ::timeout if it takes more than ms (f keeps running)."
  [ms f]
  (deref (future (f)) ms ::timeout))

(def ^:private typed-ahead
  "Well over 64 KB of keys typed during an evaluation that does not read them."
  (repeat 32 [(str (apply str (repeat 4095 \a)) "\r") nil]))

(defn- without-typed-ahead
  "The text of a visit without the echo of typed-ahead, which the terminal may
  interleave with the evaluation's output character by character."
  [r]
  (str/replace (str (:text r)) "a" ""))

(deftest typed-ahead-input-never-blocks-the-connection
  (tc/with-server [sock {}]
    ;; Ctrl-C still interrupts, promptly, with one report.
    (let [t0 (System/currentTimeMillis)
          r (within 15000 #(tc/run-visit sock (concat [["Thread/sleep 60000)" nil] [enter #"sleep 60000\)\n"]]
                                                    typed-ahead
                                                    [[ctrl-c #"Interrupted\."]])
                                         {}))]
      (is (map? r) "the visit ended")
      (is (< (- (System/currentTimeMillis) t0) 10000))
      (is (= 1 (:status r)))
      (is (= 1 (count (re-seq #"Interrupted\." (without-typed-ahead r))))))
    ;; A shell request's result still arrives while those keys are unread.
    (let [r (within 15000 #(tc/run-visit sock (concat [["do (Thread/sleep 1500) (sh-str echo r-ok))" nil]
                                                        [enter #"r-ok\)\)\n"]]
                                                       typed-ahead
                                                       [[{:sleep 1} #"\"r-ok\""]])
                                          {:on-request (fn [_ _] {:out "r-ok\n"})}))]
      (is (map? r) "the visit ended")
      (is (= 0 (:status r)))
      (is (re-find #"\"r-ok\"" (without-typed-ahead r))))
    (is (re-find #"(?m)^3$" (str (within 10000 #(:text (tc/run-visit sock [["+ 1 2)" nil] [enter nil]] {}))))))))

(deftest history-size-resize-and-big-output
  (tc/with-server [sock {}]
    (tc/run-visit sock [["+ 20 22)" nil] [enter nil]] {:cwd (tc/temp-dir-with {})})
    (is (re-find #"\(\+ 20 22\)" (slurp (:history tc/*server*))))
    (let [d (tc/temp-dir-with {})]
      (tc/run-visit sock [["+ 1 1)" nil] [enter nil]] {:cwd d})
      (is (not (.exists (java.io.File. d ".rebel_readline_history")))))
    (is (re-find #"(?m)^4$" (:text (tc/run-visit sock [["+ 2" nil] [{:resize [40 120]} nil] [" 2)" nil] [enter nil]] {}))))
    (is (re-find #"x{1000}\nD 0\n" (:text (tc/run-visit sock [["print (str (apply str (repeat 1048576 \\x)) \"\\nD 0\\n\"))" nil] [enter nil]] {}))))
    (is (re-find #"héllo ✓" (:text (tc/run-visit sock [["str \"héllo ✓\")" nil] [enter nil]] {}))))))

(deftest keys-typed-before-the-editor-is-drawn
  (tc/with-server [sock {}]
    (let [r (tc/run-visit sock [["+ 1 2)\r" nil]] {:wait-for-prompt? false})]
      (is (= 0 (:status r)))
      (is (.startsWith ^String (:text r) "user=> (") "no echo before the prompt")
      (is (re-find #"(?m)^3$" (:text r))))
    ;; a typed-ahead Ctrl-C ends the visit without evaluating
    (let [r (tc/run-visit sock [[(str ctrl-c "+ 1 2)\r") nil]] {:wait-for-prompt? false})]
      (is (= 0 (:status r)))
      (is (not (re-find #"(?m)^3$" (:text r)))))
    ;; one typed after the line, with it, interrupts its evaluation (here
    ;; before it begins, so a quick one is not run either)
    (let [r (tc/run-visit sock [[(str "+ 1 2)\r" ctrl-c) #"Interrupted\."]] {:wait-for-prompt? false})]
      (is (= 1 (:status r)))
      (is (= 1 (count (re-seq #"Interrupted\." (:text r)))))
      (is (not (re-find #"(?m)^3$" (:text r)))))
    (let [r (tc/run-visit sock [[(str "Thread/sleep 60000)\r" ctrl-c) #"Interrupted\."]] {:wait-for-prompt? false})]
      (is (= 1 (:status r)))
      (is (= 1 (count (re-seq #"Interrupted\." (:text r))))))))
