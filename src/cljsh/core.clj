(ns cljsh.core
  "The API user code sees: sh and friends, cd, setenv, getenv, path."
  (:require [clojure.string :as str]
            [cljsh.shell :as shell]
            [cljsh.shwords :as shwords])
  (:import (java.nio.file Path)))

(defn- decode ^String [{:keys [^bytes out]}]
  (String. out "UTF-8"))

(defn- strip-newlines [^String s]
  (str/replace s #"\n+\z" ""))

(defn sh* "Run one command string attached to the terminal; returns its status."
  [cmd]
  (:status (shell/request! :tty cmd)))

(defn sh-str* "Run cmd, return its stdout as a string without trailing newlines."
  [cmd]
  (strip-newlines (decode (shell/request! :capture cmd))))

(defn sh-lines* "Run cmd, return its stdout as a vector of lines."
  [cmd]
  (let [s (sh-str* cmd)]
    (if (str/blank? s) [] (str/split s #"\n" -1))))

(defn sh-ok* "Run cmd quietly; true when its status is 0."
  [cmd]
  (zero? (:status (shell/request! :quiet cmd))))

(defmacro sh "Run a command attached to the terminal; returns its status."
  [& args] `(sh* ~(shwords/command-form args)))
(defmacro sh-str "Run a command, return its stdout as a string."
  [& args] `(sh-str* ~(shwords/command-form args)))
(defmacro sh-lines "Run a command, return its stdout as a vector of lines."
  [& args] `(sh-lines* ~(shwords/command-form args)))
(defmacro sh-ok "Run a command quietly; true when it succeeds."
  [& args] `(sh-ok* ~(shwords/command-form args)))

(defn cd
  "Change the shell's directory (no argument: home) and follow it. Returns the
  new directory."
  ([] (cd nil))
  ([dir]
   (let [target (if (nil? dir) "\"$HOME\"" (shwords/quote-word (str dir)))
         r (shell/request! :capture
                           ;; What cd itself prints (cd -, a CDPATH match, a chpwd
                           ;; hook) goes to stderr: stdout is the new directory only.
                           (str "{ builtin cd -- " target " } >&2 && print -rn -- \"$PWD\""))]
     (when-not (zero? (:status r))
       (throw (ex-info (str "cd: cannot enter " (or dir "home")) {:dir dir})))
     (let [new-dir (decode r)]
       (shell/set-cwd! new-dir)
       new-dir))))

(defn setenv
  "Export NAME=value in the shell and record it. Returns the value."
  [k v]
  (let [k (name k) v (str v)]
    (shell/request! :tty (str "export " k "=" (shwords/quote-word v)))
    (shell/set-env-var! k v)
    v))

(defn getenv
  "The shell's environment as a map, or one variable's value."
  ([] (shell/env))
  ([k] (get (shell/env) (name k))))

(defn- decode-var
  "A parameter record: the type, a NUL, then each value and a NUL."
  [^String record]
  (let [[type-word & vals] (butlast (str/split record #"\u0000" -1))
        kind (first (str/split type-word #"-"))
        number (fn [parse] (fn [^String s] (or (try (parse s) (catch Exception _ nil)) s)))]
    (case kind
      "scalar" (first vals)
      "integer" ((number parse-long) (first vals))
      "float" ((number parse-double) (first vals))
      "array" (vec vals)
      "association" (into {} (map vec (partition 2 vals)))
      (first vals))))

(defn getvar
  "The value of the zsh variable name (a string, symbol or keyword): a
  string, number, vector (an array) or map (an association); nil when unset.
  Throws for argv and ARGC, which would be cljsh's own, not the caller's."
  [name']
  (let [n (name name')]
    (when-not (re-matches #"[A-Za-z_][A-Za-z0-9_]*" n)
      (throw (IllegalArgumentException. (str "Not a zsh variable name: " (pr-str n)))))
    (when (#{"argv" "ARGC"} n)
      (throw (IllegalArgumentException.
              (str "$" n " cannot be read: while Clojure code runs, argv and ARGC belong to "
                   "cljsh's own functions, not yours. Copy them to another variable first "
                   "(args=(\"$@\")) and read that."))))
    (let [r (shell/request! :capture (str "_cljsh_getvar " n))]
      (when (zero? (:status r))
        (decode-var (decode r))))))

(defn path
  "A java.nio Path for the parts, resolved against the shell's directory."
  [& parts]
  (reduce (fn [^Path p part] (.resolve p (str part)))
          (Path/of (shell/cwd) (make-array String 0))
          parts))
