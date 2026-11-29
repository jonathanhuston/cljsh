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
  (:import (java.io InputStream InterruptedIOException OutputStream Reader StringReader)
           (java.nio CharBuffer)
           (java.nio.charset StandardCharsets)
           (org.jline.reader EndOfFileException LineReader LineReader$Option
                             Reference UserInterruptException Widget)
           (org.jline.terminal Attributes Attributes$LocalFlag Size Terminal
                               Terminal$Signal)
           (org.jline.terminal.impl ExternalTerminal)))

(defn- set-cooked!
  "Echo, line mode and Ctrl-C as INT on (true), or off (false)."
  [^Terminal term cooked?]
  (.setAttributes term (doto (Attributes. (.getAttributes term))
                         (.setLocalFlag Attributes$LocalFlag/ECHO (boolean cooked?))
                         (.setLocalFlag Attributes$LocalFlag/ICANON (boolean cooked?))
                         (.setLocalFlag Attributes$LocalFlag/ISIG (boolean cooked?)))))

(defn make-terminal
  "A UTF-8 terminal reading keys from `in` and writing to `out`. Until
  read-form-line! has run it does not echo and Ctrl-C is an ordinary key, so
  keys typed before the editor is drawn, Ctrl-C among them, wait silently and
  in order for it."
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
  "Ctrl-C and Ctrl-D leave; Backspace leaves when the line holds only the
  pre-filled (."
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
  ;; Ctrl-C also leaves after a prefix key (Esc, Ctrl-X) with which it
  ;; makes no binding. Other unbound keys do nothing, silently, as they did
  ;; with no no-match binding (rebel-readline and JLine set none).
  (.put (.getWidgets lr) "cljsh-unbound-keys"
        (reify Widget
          (apply [_] (if (str/includes? (str (.getLastBinding lr)) (str (char 3))) (leave) true))))
  (doseq [km-name ["emacs" "viins" "vicmd"]]
    (when-let [km (.get (.getKeyMaps lr) km-name)]
      (.bind km (Reference. "cljsh-leave") (str (char 3)))
      (.setNomatch km (Reference. "cljsh-unbound-keys"))))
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
  (Ctrl-C, Ctrl-D, a blank line, or Backspace over the first ().
  Ctrl-C is read as a key, in order with the others: as a signal it would
  reach whichever INT handler was in place, apart from the keys after it, so
  one typed before the editor was drawn could miss the editor's handler, or
  find the editor reading keys already waiting, and those keys be evaluated.
  Afterwards the terminal echoes, reads lines and raises INT for Ctrl-C (for
  the evaluation); keys it read before then are left for take-typed-ahead!."
  [^Terminal term {:keys [ns history-file]}]
  (try
    (binding [api/*terminal* term
              api/*state* (line-reader-state term (editor-config) history-file)
              *ns* ns]
      (try
        (let [line (rebel/read-line-opts :buffer "(")]
          (when-not (str/blank? line) line))
        (catch UserInterruptException _ (Thread/interrupted) nil)
        (catch EndOfFileException _ (Thread/interrupted) nil)))
    (finally (set-cooked! term true))))

(defn take-typed-ahead!
  "Call once read-form-line! has returned. The keys that the terminal read
  after the accepted line but before it raised INT for Ctrl-C (a Ctrl-C among
  them is \\u0003), taken from its input, with CR as NL as it now reads them.
  If this thread is interrupted (INT for a Ctrl-C that came meanwhile), stops
  there and leaves the interrupt pending."
  ^String [^Terminal term]
  (let [r (.reader term)
        sb (StringBuilder.)]
    (try
      (loop []
        (let [c (.read r 1)]              ; -2 when nothing comes within 1 ms
          (when-not (neg? c) (.append sb (char c)) (recur))))
      (catch InterruptedIOException _ (.interrupt (Thread/currentThread))))
    (.replace (str sb) \return \newline)))

(defn input-reader
  "A reader of `typed`, then of the terminal's input."
  ^Reader [^Terminal term ^String typed]
  (let [pending (StringReader. typed)
        r (.reader term)
        ;; Never more than one source per read: the terminal's would wait.
        read-into (fn [^chars cbuf off len]
                    (let [n (.read pending cbuf (int off) (int len))]
                      (if (pos? n) n (.read r cbuf (int off) (int len)))))]
    (proxy [Reader] []
      (read
        ([] (let [c (.read pending)] (if (neg? c) (.read r) c)))
        ([x] (if (instance? CharBuffer x)
               (let [^CharBuffer cb x
                     a (char-array (.remaining cb))
                     n (read-into a 0 (alength a))]
                 (when (pos? n) (.put cb a 0 n))
                 n)
               (read-into x 0 (alength ^chars x))))
        ([cbuf off len] (read-into cbuf off len)))
      (ready [] (or (.ready pending) (.ready r)))
      (close [] (.close pending) (.close r)))))

(defn value-printer
  "A function printing a value to `term` syntax-highlighted, as
  rebel-readline's REPL prints results."
  [^Terminal term]
  (let [state (atom (assoc (editor-config)
                           :line-reader (api/create-line-reader term "Clojure Readline")))]
    (fn [v]
      (binding [api/*state* state]
        (rebel-main/syntax-highlight-prn v)))))
