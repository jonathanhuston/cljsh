(ns cljsh.terminal
  "rebel-readline's line editor on a JLine terminal whose input and output are
  the visit's connection rather than the process's own tty."
  (:require [clojure.string :as str]
            [rebel-readline.clojure.line-reader :as clj-line-reader]
            [rebel-readline.clojure.main :as rebel-main]
            [rebel-readline.clojure.service.local :as clj-service]
            [rebel-readline.core :as rebel]
            [rebel-readline.jline-api :as api]
            [rebel-readline.tools :as tools])
  (:import (java.io InputStream OutputStream)
           (java.nio.charset StandardCharsets)
           (org.jline.reader EndOfFileException LineReader LineReader$Option
                             Reference UserInterruptException Widget)
           (org.jline.terminal Attributes Attributes$LocalFlag Size Terminal
                               Terminal$Signal)
           (org.jline.terminal.impl ExternalTerminal)))

(defn- set-cooked!
  "Echo and line mode on (true), or off with signals kept (false)."
  [^Terminal term cooked?]
  (.setAttributes term (doto (Attributes. (.getAttributes term))
                         (.setLocalFlag Attributes$LocalFlag/ECHO (boolean cooked?))
                         (.setLocalFlag Attributes$LocalFlag/ICANON (boolean cooked?)))))

(defn make-terminal
  "A UTF-8 terminal reading keys from `in` and writing to `out`. Until
  read-form-line! has run it does not echo, so keys typed before the editor
  is drawn wait silently for it; Ctrl-C still raises INT."
  ^ExternalTerminal [^InputStream in ^OutputStream out rows cols ^String term-type]
  (doto (ExternalTerminal. "cljsh" term-type in out StandardCharsets/UTF_8)
    (.setSize (Size. cols rows))
    (set-cooked! false)))

(defn resize!
  "Set the terminal's size and tell the line editor."
  [^Terminal term rows cols]
  (.setSize term (Size. cols rows))
  (.raise term Terminal$Signal/WINCH))

(defn- editor-config
  "rebel-readline's defaults and the user's config, merged as
  rebel-readline.clojure.main/repl* does it. Output is never redirected: the
  server shows output itself, and only while evaluating."
  []
  (merge clj-line-reader/default-config
         (tools/user-config ::tools/arg-map nil)
         {:redirect-output false}))

(defn- leave [] (throw (EndOfFileException.)))

(defn- bind-leaving-keys!
  "Ctrl-D leaves; Backspace leaves when the line holds only the pre-filled (."
  [^LineReader lr]
  (doto (.getWidgets lr)
    (.put "cljsh-leave" (reify Widget (apply [_] (leave))))
    (.put "cljsh-backward-delete-char"
          (reify Widget
            (apply [_]
              (if (= "(" (str (.getBuffer lr)))
                (leave)
                (.callWidget lr LineReader/BACKWARD_DELETE_CHAR))
              true))))
  (doseq [km-name ["emacs" "viins"]]
    (when-let [km (.get (.getKeyMaps lr) km-name)]
      (.bind km (Reference. "cljsh-leave") (str (char 4)))
      (.bind km (Reference. "cljsh-backward-delete-char") (str (char 127)))
      (.bind km (Reference. "cljsh-backward-delete-char") (str (char 8))))))

(defn- line-reader-state
  "The state atom of a fresh rebel-readline line reader on `term`. This is
  rebel-readline.clojure.line-reader/create* except for the history file,
  which create* always makes in the current directory."
  [^Terminal term config history-file]
  (let [lr (api/create-line-reader term "Clojure Readline")
        service (clj-service/create config)
        state (atom (assoc service :line-reader lr))]
    (doto lr
      (.setCompleter (clj-line-reader/clojure-completer))
      (.setHighlighter (clj-line-reader/clojure-highlighter state))
      (.setParser (clj-line-reader/make-parser))
      (.setOpt LineReader$Option/DISABLE_EVENT_EXPANSION)
      (.unsetOpt LineReader$Option/INSERT_TAB)
      (.setVariable LineReader/SECONDARY_PROMPT_PATTERN "%P #_=> ")
      (.setVariable LineReader/HISTORY_FILE
                    (clj-line-reader/ensure-secure-history-file! history-file))
      (.setOpt LineReader$Option/HISTORY_REDUCE_BLANKS)
      (.setOpt LineReader$Option/HISTORY_IGNORE_DUPS)
      (.setOpt LineReader$Option/HISTORY_INCREMENTAL))
    (binding [api/*state* state]
      (clj-line-reader/add-widgets-and-bindings)
      (api/apply-key-bindings!)
      (api/set-main-key-map! (get service :key-map :emacs))
      (bind-leaving-keys! lr))
    state))

(defn read-form-line!
  "Edit one line, pre-filled with (, with the prompt and completion in `ns`.
  Returns the accepted line, or nil when the user left without evaluating
  (Ctrl-C, Ctrl-D, a blank line, or Backspace over the first (). When
  (cancelled?) is true once the editor is ready (Ctrl-C was typed before it
  was drawn), returns nil without reading. Afterwards the terminal echoes and
  reads lines (for *in* during the evaluation)."
  [^Terminal term {:keys [ns history-file cancelled?] :or {cancelled? (constantly false)}}]
  (try
    (binding [api/*terminal* term
              api/*state* (line-reader-state term (editor-config) history-file)
              *ns* ns]
      (when-not (cancelled?)
        (try
          (let [line (rebel/read-line-opts :buffer "(")]
            (when-not (str/blank? line) line))
          (catch UserInterruptException _ (Thread/interrupted) nil)
          (catch EndOfFileException _ (Thread/interrupted) nil))))
    (finally (set-cooked! term true))))

(defn value-printer
  "A function printing a value to `term` syntax-highlighted, as
  rebel-readline's REPL prints results."
  [^Terminal term]
  (let [state (atom (assoc (editor-config)
                           :line-reader (api/create-line-reader term "Clojure Readline")))]
    (fn [v]
      (binding [api/*state* state]
        (rebel-main/syntax-highlight-prn v)))))
