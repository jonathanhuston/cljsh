(ns cljsh.session
  "A persistent REPL-like evaluator: one per server, called once per submitted line."
  (:require [clojure.main :as main]
            [cljsh.shell :as shell]
            [cljsh.vars :as vars]
            [clojure.spec.alpha :as spec])
  (:import (clojure.lang LineNumberingPushbackReader Var)
           (java.io InterruptedIOException StringReader)))

(def ^:private persisted-vars
  "The vars clojure.main/with-bindings establishes (see its source in
  Clojure 1.12.6), plus *e (which it also binds)."
  [#'*ns* #'*warn-on-reflection* #'*math-context* #'*print-meta*
   #'*print-length* #'*print-level* #'*print-namespace-maps*
   #'*data-readers* #'*default-data-reader-fn* #'*compile-path*
   #'*command-line-args* #'*unchecked-math* #'*assert*
   #'spec/*explain-out* #'*1 #'*2 #'*3 #'*e])

(defn create []
  (let [user (create-ns 'user)]
    (binding [*ns* user]
      (apply require main/repl-requires))
    {:bindings
     (atom (merge (zipmap persisted-vars (map var-get persisted-vars))
                  {#'*ns* user
                   #'*print-namespace-maps* true
                   #'*compile-path* (System/getProperty "clojure.compile.path" "classes")
                   #'*1 nil #'*2 nil #'*3 nil #'*e nil}))}))

(defn current-ns [session]
  (get @(:bindings session) #'*ns*))

(defn- chain [^Throwable e]
  (take-while some? (iterate #(.getCause ^Throwable %) e)))

(defn- interrupted?
  "Whether e ended the evaluation because of an interrupt. An
  InterruptedIOException (blocking I/O such as reading *in* from a visit's
  terminal) counts only when an interrupt was requested, since a socket read
  timeout is one too."
  [^Throwable e interrupt-requested?]
  (or (Thread/interrupted)
      (some #(or (instance? InterruptedException %)
                 (and (instance? InterruptedIOException %) (interrupt-requested?))
                 (:cljsh/interrupted (ex-data %)))
            (chain e))))

(defn- say [w s]
  (binding [*out* w] (print s) (flush)))

(defn- run-forms [code print-value]
  (let [rdr (LineNumberingPushbackReader. (StringReader. code))
        eof (Object.)
        opts {:read-cond :allow :eof eof}]
    (loop []
      (let [form (try (read opts rdr)
                      (catch Throwable e
                        (throw (ex-info nil {:clojure.error/phase :read-source} e))))]
        (when-not (identical? form eof)
          ;; $name reads a zsh variable only when a shell is listening; without
          ;; one (loading ~/.cljshrc) the form is plain Clojure, as in stage one.
          (let [v (eval (if (shell/listening?) (vars/wrap form) form))]
            (print-value v)
            (set! *3 *2) (set! *2 *1) (set! *1 v))
          (recur))))))

(defn eval-string!
  "Evaluate every form in code. interrupt-requested? (optional) is a fn
  saying whether someone asked to interrupt this evaluation. Several threads
  may evaluate at once (a cljsh-eval left running does not hold up a visit):
  each starts from the bindings last persisted, and with persist? writes its
  own back when it ends."
  [session code {:keys [out err print-value persist? interrupt-requested?]
                 :or {interrupt-requested? (constantly false)}}]
  (let [status (atom :ok)]
    (Var/pushThreadBindings
     (assoc @(:bindings session) #'*out* out #'*err* err #'*repl* true))
    (try
      (try
        (run-forms code print-value)
        (catch Throwable e
          (if (interrupted? e interrupt-requested?)
            (do (Thread/interrupted)
                (say err "Interrupted.\n")
                (reset! status :interrupted))
            (let [triage (-> e Throwable->map main/ex-triage)]
              (set! *e e)
              (say err (main/ex-str triage))
              (reset! status :error)))))
      (when persist?
        (reset! (:bindings session) (zipmap persisted-vars (map var-get persisted-vars))))
      (finally (Var/popThreadBindings)))
    (Thread/interrupted)
    @status))
