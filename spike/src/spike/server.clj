(ns spike.server
  "THROWAWAY SPIKE. Question it answers: does rebel-readline behave when its
  terminal is a Unix socket fed by a relay in zsh, instead of the real tty?

  Each connection = one prompt: read a header line, read ONE rebel-readline
  line (pre-filled with \"(\"), eval every form in it, print, hang up."
  (:require [clojure.main :as clj-main]
            [clojure.string :as str]
            [rebel-readline.clojure.line-reader :as clj-line-reader]
            [rebel-readline.clojure.main :as rebel-main]
            [rebel-readline.clojure.service.local :as clj-service]
            [rebel-readline.core :as core]
            [rebel-readline.jline-api :as api])
  (:import [java.io InputStream OutputStream StringReader]
           [java.net StandardProtocolFamily UnixDomainSocketAddress]
           [java.nio ByteBuffer]
           [java.nio.channels ServerSocketChannel SocketChannel]
           [java.nio.charset StandardCharsets]
           [java.nio.file Files Path]
           [clojure.lang LineNumberingPushbackReader]
           [org.jline.reader EndOfFileException UserInterruptException]
           [org.jline.terminal Size]
           [org.jline.terminal.impl ExternalTerminal]))

;; State that survives between prompts (what makes the JVM worth keeping warm).
(defonce session (atom {:ns (the-ns 'user) :cwd nil :count 0}))

(defn shell-cwd "Directory the shell was in when it last handed over." []
  (:cwd @session))

;; Plain blocking streams straight on the channel, so a blocked read on one
;; thread never stops a write from another.
(defn- channel-in ^InputStream [^SocketChannel ch]
  (proxy [InputStream] []
    (read
      ([] (let [b (ByteBuffer/allocate 1)
                n (.read ch b)]
            (if (neg? n) -1 (bit-and 0xff (.get b 0)))))
      ([^bytes bs] (let [n (.read ch (ByteBuffer/wrap bs))] (if (neg? n) -1 n)))
      ([^bytes bs off len]
       (if (zero? len)
         0
         (let [n (.read ch (ByteBuffer/wrap bs off len))] (if (neg? n) -1 n)))))))

(defn- channel-out ^OutputStream [^SocketChannel ch]
  (proxy [OutputStream] []
    (write
      ([x] (if (bytes? x)
             (let [b (ByteBuffer/wrap ^bytes x)] (while (.hasRemaining b) (.write ch b)))
             (let [b (ByteBuffer/wrap (byte-array [(unchecked-byte x)]))]
               (while (.hasRemaining b) (.write ch b)))))
      ([^bytes bs off len]
       (let [b (ByteBuffer/wrap bs off len)] (while (.hasRemaining b) (.write ch b)))))
    (flush [])))

(defn- read-header-line [^InputStream in]
  (loop [sb (java.io.ByteArrayOutputStream.)]
    (let [b (.read in)]
      (if (or (neg? b) (= b 10))
        (String. (.toByteArray sb) StandardCharsets/UTF_8)
        (do (.write sb b) (recur sb))))))

(defn- eval-line! [line]
  (let [rdr (LineNumberingPushbackReader. (StringReader. line))]
    (binding [*ns* (:ns @session) *1 nil *2 nil *3 nil *e nil]
      (try
        (loop []
          (let [form (read {:eof ::eof :read-cond :allow} rdr)]
            (when-not (= form ::eof)
              (let [v (eval form)]
                (flush)
                (rebel-main/syntax-highlight-prn v))
              (recur))))
        (catch Throwable t
          (println (-> t Throwable->map clj-main/ex-triage clj-main/ex-str))))
      (flush)
      (swap! session assoc :ns *ns*))))

(defn- handle [^SocketChannel ch]
  (let [in  (channel-in ch)
        out (channel-out ch)
        ;; header: "<rows> <cols> <TERM>\t<cwd>\n"
        [dims cwd] (str/split (read-header-line in) #"\t" 2)
        [rows cols term-type] (str/split (or dims "") #" ")
        term (ExternalTerminal. "cljsh-spike" (or term-type "xterm-256color")
                                in out StandardCharsets/UTF_8)]
    (.setSize term (Size. (parse-long (or cols "80")) (parse-long (or rows "24"))))
    (swap! session #(-> % (assoc :cwd cwd) (update :count inc)))
    (try
      (binding [api/*terminal* term]
        (core/with-line-reader
          (clj-line-reader/create
           (clj-service/create (assoc clj-line-reader/default-config
                                      :redirect-output false)))
          (let [w (.writer term)
                line (try (core/read-line-opts :buffer "(")
                          (catch UserInterruptException _ nil)
                          (catch EndOfFileException _ nil))]
            (when-not (str/blank? line)
              (binding [*out* w *err* w]
                (eval-line! line)))
            (.flush w))))
      (finally
        (try (.close term) (catch Throwable _))
        (try (.close ch) (catch Throwable _))))))

(defn -main [sock-path]
  (let [path (Path/of sock-path (make-array String 0))
        _ (Files/deleteIfExists path)
        server (doto (ServerSocketChannel/open StandardProtocolFamily/UNIX)
                 (.bind (UnixDomainSocketAddress/of path)))]
    (.addShutdownHook (Runtime/getRuntime)
                      (Thread. #(try (Files/deleteIfExists path) (catch Throwable _))))
    (println "cljsh spike server ready on" sock-path)
    (flush)
    (loop []
      (let [ch (.accept server)]
        (doto (Thread. (bound-fn []
                         (try (handle ch)
                              (catch Throwable t
                                (binding [*out* *err*]
                                  (println "connection failed:" (ex-message t))
                                  (.printStackTrace t))))))
          (.setDaemon true)
          (.start)))
      (recur))))
