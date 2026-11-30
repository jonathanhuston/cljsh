(ns cljsh.args
  "The argument encoding: how the value of an inline form becomes the
  arguments of a zsh command. Each argument is the character x, its text,
  and a NUL; no arguments is the empty string.")

(defn- spread?
  "Whether v gives one argument per element: a Clojure sequential collection
  or set, a Java array, or any other java.util.Collection (not a map)."
  [v]
  (or (sequential? v) (set? v)
      (and (some? v) (.isArray (class v)))
      (and (instance? java.util.Collection v) (not (map? v)))))

(defn- arg-text
  "The text of one element, or nil for none: a collection or map element is
  its pr-str (a Java array as a vector)."
  ^String [x]
  (cond
    (nil? x) nil
    (string? x) x
    (.isArray (class x)) (pr-str (vec x))
    (or (coll? x) (instance? java.util.Collection x) (instance? java.util.Map x)) (pr-str x)
    :else (str x)))

(defn encode
  "The argument encoding of the value v. Throws IllegalArgumentException
  when an argument contains a NUL character, and InterruptedException when
  the thread is interrupted (an endless sequence is never finished)."
  ^String [v]
  (binding [*print-length* nil
            *print-level* nil]
    (let [items (if (spread? v) (seq v) [v])
          sb (StringBuilder.)]
      (doseq [item items
              :let [_ (when (.isInterrupted (Thread/currentThread))
                        (throw (InterruptedException.)))
                    s (arg-text item)]
              :when s]
        (when (.contains s "\u0000")
          (throw (IllegalArgumentException. "An argument cannot contain a NUL character")))
        (.append sb \x) (.append sb s) (.append sb \u0000))
      (str sb))))
