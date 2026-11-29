(ns cljsh.args
  "The argument encoding: how the value of an inline form becomes the
  arguments of a zsh command. Each argument is the character x, its text,
  and a NUL; no arguments is the empty string.")

(defn- arg-text
  "The text of one argument, or nil for none."
  ^String [x]
  (cond
    (nil? x) nil
    (string? x) x
    (coll? x) (pr-str x)
    :else (str x)))

(defn encode
  "The argument encoding of the value v. Throws IllegalArgumentException
  when an argument contains a NUL character."
  ^String [v]
  (let [items (if (or (sequential? v) (set? v)) v [v])
        sb (StringBuilder.)]
    (doseq [item items
            :let [s (arg-text item)]
            :when s]
      (when (.contains s "\u0000")
        (throw (IllegalArgumentException. "An argument cannot contain a NUL character")))
      (.append sb \x) (.append sb s) (.append sb \u0000))
    (str sb)))
