(ns cljsh.core-test
  (:require [clojure.test :refer [deftest is use-fixtures]]
            [cljsh.core :as c]
            [cljsh.native :as native]
            [cljsh.shell :as shell]))

(def original (System/getProperty "user.dir"))

(use-fixtures :each
  (fn [t]
    (try (t)
         (finally
           (native/chdir! original)
           (shell/set-context! {:cwd original :env {}})))))

(defn with-shell* [answer f]
  (let [sent (atom []) ch (atom nil)]
    (reset! ch (shell/make-channel
                (fn [id mode cmd]
                  (swap! sent conj [mode cmd])
                  (let [{:keys [status out] :or {status 0 out ""}} (answer mode cmd)]
                    (future (shell/deliver-result! @ch id status (.getBytes ^String out "UTF-8")))))))
    (binding [shell/*channel* @ch] [(f) @sent])))

(deftest capture-forms
  (is (= ["hi" [["c" "echo hi"]]] (with-shell* (fn [_ _] {:out "hi\n\n"}) #(c/sh-str echo hi))))
  (is (= ["hi"] (take 1 (with-shell* (fn [_ _] {:out "hi\n"}) #(c/sh-str* "echo hi")))))
  (is (= [["a" "b"]] (take 1 (with-shell* (fn [_ _] {:out "a\nb\n"}) #(c/sh-lines ls)))))
  (is (= [[]] (take 1 (with-shell* (fn [_ _] {:out ""}) #(c/sh-lines ls))))))

(deftest status-forms
  (is (= [3 [["t" "false"]]] (with-shell* (fn [_ _] {:status 3}) #(c/sh false))))
  (is (= [true [["q" "test -f deps.edn"]]] (with-shell* (fn [_ _] {}) #(c/sh-ok test -f deps.edn))))
  (is (= [false] (take 1 (with-shell* (fn [_ _] {:status 1}) #(c/sh-ok false))))))

(deftest interrupted-command
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Interrupted"
        (with-shell* (fn [_ _] {:status 130}) #(c/sh sleep 30)))))

(deftest no-shell
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"No shell is listening" (c/sh* "ls"))))

(deftest closed-channel-wakes-waiter
  (let [ch (shell/make-channel (fn [& _]))
        f (future (binding [shell/*channel* ch] (c/sh* "sleep 30")))]
    (Thread/sleep 100)
    (shell/close-channel! ch)
    (is (thrown-with-msg? Exception #"No shell is listening" @f))))

(deftest cd-and-env
  (let [d (str (.getCanonicalPath (java.io.File. (System/getProperty "java.io.tmpdir"))))]
    (shell/set-context! {:cwd (System/getProperty "user.dir") :env {"A" "1"}})
    (let [[r sent] (with-shell* (fn [_ _] {:out d}) #(c/cd d))]
      (is (= d r))
      (is (= [["c" (str "{ builtin cd -- '" d "' } >&2 && print -rn -- \"$PWD\"")]] sent))
      (is (= d (shell/cwd)))
      (is (= (str d "/x.txt") (str (c/path "x.txt"))))
      (is (= "/abs/y" (str (c/path "/abs/y")))))
    (is (thrown? clojure.lang.ExceptionInfo
                 (with-shell* (fn [_ _] {:status 1}) #(c/cd "/nope"))))
    (is (= "1" (c/getenv "A")))
    (let [[r sent] (with-shell* (fn [_ _] {}) #(c/setenv "K" "it's"))]
      (is (= "it's" r))
      (is (= [["t" "export K='it'\\''s'"]] sent))
      (is (= "it's" (c/getenv "K")))
      (is (= {"A" "1" "K" "it's"} (c/getenv))))))

(deftest argv-and-argc-are-refused
  ;; They would be cljsh's own functions' positional parameters, not the user's.
  (doseq [n ["argv" "ARGC" 'argv :ARGC]]
    (let [[e sent] (with-shell* (fn [_ _] {:out "array\u0000x\u0000"})
                     #(try (c/getvar n) nil (catch Exception e e)))]
      (is (instance? IllegalArgumentException e) (str n))
      (is (re-find #"cljsh's own functions" (str (ex-message e))) (str n))
      (is (= [] sent) (str n)))))
