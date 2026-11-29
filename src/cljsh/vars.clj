(ns cljsh.vars
  "$name in Clojure code: a symbol that resolves to nothing stands for the
  zsh variable of that name. wrap binds each such symbol, once, around a
  top-level form."
  (:require [clojure.string :as str]))

(def ^:private dollar-name #"\$[A-Za-z_][A-Za-z0-9_]*")

(defn- resolves-to-sh? [head]
  (and (symbol? head)
       (let [v (try (resolve head) (catch Throwable _ nil))]
         (contains? #{#'cljsh.core/sh #'cljsh.core/sh-str #'cljsh.core/sh-lines #'cljsh.core/sh-ok} v))))

(defn- unresolved? [sym]
  (and (re-matches dollar-name (name sym))
       (nil? (namespace sym))
       (nil? (try (resolve sym) (catch Throwable _ nil)))))

(defn- collect
  "Add to acc the unresolved $name symbols in form, outside quote and sh forms."
  [acc form]
  (cond
    (symbol? form) (if (unresolved? form) (conj acc form) acc)
    (seq? form) (let [h (first form)]
                  (if (or (= 'quote h) (resolves-to-sh? h))
                    acc
                    (reduce collect acc form)))
    (map? form) (reduce collect acc (mapcat identity form))
    (coll? form) (reduce collect acc form)
    :else acc))

(defn wrap
  "form, or (clojure.core/let [$a (cljsh.core/getvar \"a\") ...] form) when it
  uses $name symbols the shell should supply. Resolves against *ns*."
  [form]
  (let [syms (sort-by name (collect #{} form))]
    (if (empty? syms)
      form
      `(clojure.core/let ~(vec (mapcat (fn [s] [s (list 'cljsh.core/getvar (subs (name s) 1))]) syms))
         ~form))))
