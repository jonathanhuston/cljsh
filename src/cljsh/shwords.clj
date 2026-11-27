(ns cljsh.shwords
  "Argument rules for the sh family of macros: turn macro arguments into a
  form that builds one zsh command line."
  (:require [clojure.string :as str]))

(defn quote-word
  "Single-quote s for zsh; an embedded ' is written as '\\''."
  [^String s]
  (str "'" (str/replace s "'" "'\\''") "'"))

(defn quote-value
  "Quote an evaluated value: nil is empty, a sequential or set value is its
  elements quoted and space-joined, anything else is quoted via str."
  [v]
  (cond
    (nil? v) ""
    (or (sequential? v) (set? v)) (str/join " " (map #(quote-word (str %)) v))
    :else (quote-word (str v))))

(defn- part-form
  "The form for one argument: literal text, or a quote-value call on code."
  [arg]
  (cond
    (nil? arg) "nil"
    (or (symbol? arg) (keyword? arg) (number? arg)
        (boolean? arg) (char? arg)) (str arg)
    (string? arg) arg
    (or (seq? arg) (vector? arg) (map? arg) (set? arg)) `(quote-value ~arg)
    :else (throw (IllegalArgumentException.
                  (str "sh: unsupported argument " (pr-str arg))))))

(defn command-form
  "A form that evaluates to the command string for args. Symbols, keywords,
  numbers, booleans, characters and nil are literal text; strings pass through
  as written; lists, vectors, maps and sets are evaluated and quoted with
  quote-value. Anything else throws IllegalArgumentException. Parts are joined
  by single spaces."
  [args]
  `(str/join " " [~@(map part-form args)]))
