(ns cljsh.server
  "The per-tab Clojure process: listens on a Unix socket, serves one zsh
  request per connection, and exits when its shell is gone."
  (:require [clojure.java.io :as io]
            [cljsh.core]
            [cljsh.output :as output]
            [cljsh.protocol :as protocol]
            [cljsh.session :as session]
            [cljsh.shell :as shell])
  (:import (java.lang ProcessHandle)
           (java.io BufferedInputStream BufferedOutputStream InputStream
                    OutputStream Writer)
           (java.net StandardProtocolFamily UnixDomainSocketAddress)
           (java.nio ByteBuffer)
           (java.nio.channels ClosedChannelException ServerSocketChannel SocketChannel)
           (java.nio.file Files Path)))

;; Plain blocking streams straight on the channel, one per direction, so a
;; read blocked on one thread never stops a write from another (the streams
;; from java.nio.channels.Channels share one lock).
(defn channel-input-stream ^InputStream [^SocketChannel ch]
  (proxy [InputStream] []
    (read
      ([] (let [b (ByteBuffer/allocate 1)
                n (.read ch b)]
            (if (neg? n) -1 (bit-and 0xff (.get b 0)))))
      ([^bytes bs] (.read ^InputStream this bs 0 (alength bs)))
      ([^bytes bs off len]
       (if (zero? len)
         0
         (let [n (.read ch (ByteBuffer/wrap bs off len))] (if (neg? n) -1 n)))))))

(defn channel-output-stream ^OutputStream [^SocketChannel ch]
  (proxy [OutputStream] []
    (write
      ([x] (if (bytes? x)
             (.write ^OutputStream this ^bytes x 0 (alength ^bytes x))
             (.write ^OutputStream this (byte-array [(unchecked-byte x)]) 0 1)))
      ([^bytes bs off len]
       (let [b (ByteBuffer/wrap bs off len)] (while (.hasRemaining b) (.write ch b)))))
    (flush [])))

(defn- ->path ^Path [^String s] (Path/of s (make-array String 0)))

(defn- quietly [f] (try (f) (catch Throwable _ nil)))

;; ---------------------------------------------------------------- startup file

(defn- load-rc!
  "Load the startup file into `user`; its output and any error are held, in
  the order written."
  [{:keys [session held]} rc]
  (when (and rc (.isFile (io/file rc)))
    ;; The session reports an error as its last write to err, so the latest
    ;; err write is held back until the next write or the end, when it gets
    ;; the error prefix if the load failed. After loading, both sinks go
    ;; straight to the held buffer (for futures started by the file).
    (let [pending (atom nil)
          release! #(when-let [s (first (reset-vals! pending nil))] (output/hold! held s))
          out (output/sink held (fn [s] (release!) (output/hold! held s)))
          err (output/sink held (fn [s] (release!) (reset! pending s)))
          _ (doseq [k [out err]] ((:set-live! k) true))
          status (session/eval-string! session (slurp rc)
                                       {:out (:writer out) :err (:writer err)
                                        :print-value (fn [_]) :persist? true})]
      (doseq [k [out err]] ((:set-live! k) false))
      (when-let [s (first (reset-vals! pending nil))]
        (output/hold! held (if (= :error status) (str "Error in ~/.cljshrc: " s) s))))))

;; ---------------------------------------------------------------- connections

(defn- eval-connection!
  "Serve an E connection whose first frame has been read."
  [{:keys [session held]} ^InputStream in ^OutputStream out payload]
  (let [{:keys [code] :as ctx} (protocol/decode-eval-payload payload)
        send-output (fn [fd ^String s]
                      (protocol/write-frame! out "O" [fd] (.getBytes s "UTF-8")))
        out-sink (output/sink held #(send-output 1 %))
        err-sink (output/sink held #(send-output 2 %))
        out-w (:writer out-sink)
        err-w (:writer err-sink)
        channel (atom nil)
        evaluating (atom true)
        eval-thread (Thread/currentThread)]
    (reset! channel
            (shell/make-channel
             (fn [id mode ^String cmd]
               (try
                 (protocol/write-frame! out "X" [id mode] (.getBytes cmd "UTF-8"))
                 (catch java.io.IOException _
                   ;; A dead connection: the waiting request sees a closed channel.
                   (shell/close-channel! @channel))))))
    ((:set-live! out-sink) true)
    ((:set-live! err-sink) true)
    (doto (Thread.
           (fn []
             (try
               (loop []
                 (when-let [{:keys [type fields payload]} (protocol/read-frame! in)]
                   (when (= "R" type)
                     (let [[id status] fields]
                       (shell/deliver-result! @channel (parse-long id) (parse-long status) payload)))
                   (recur)))
               (catch Throwable _ nil))
             ;; Client gone (or connection closed by us after D).
             (shell/close-channel! @channel)
             (locking evaluating
               (when @evaluating (.interrupt eval-thread))))
           "cljsh-connection-reader")
      (.setDaemon true)
      (.start))
    (let [status (try
                   (binding [shell/*channel* @channel *out* out-w *err* err-w]
                     (shell/set-context! ctx)
                     (session/eval-string! session code
                                           {:out out-w :err err-w :persist? false
                                            :print-value (fn [v] (.write ^Writer out-w (pr-str v))
                                                           (.write ^Writer out-w "\n"))}))
                   (finally
                     (locking evaluating (reset! evaluating false))
                     (Thread/interrupted)))]
      ((:set-live! out-sink) false)
      ((:set-live! err-sink) false)
      (shell/close-channel! @channel)
      (protocol/write-frame! out "D" [(if (= :ok status) 0 1)] nil))))

(defn- handle-connection [state ^SocketChannel ch]
  (try
    (let [in (BufferedInputStream. (channel-input-stream ch))
          out (BufferedOutputStream. (channel-output-stream ch))
          {:keys [type payload]} (protocol/read-frame! in)]
      (case type
        "E" (eval-connection! state in out payload)
        "V" (protocol/write-frame! out "D" [1] nil) ; the editor arrives in a later task
        nil))
    (catch Throwable _ nil) ; malformed first frame or connection lost
    (finally
      (quietly #(.close ch))
      (swap! (:connections state) disj ch))))

;; ---------------------------------------------------------------- lifecycle

(defn- process-alive? [pid]
  (let [^java.util.Optional h (ProcessHandle/of (long pid))]
    (and (.isPresent h) (.isAlive ^ProcessHandle (.get h)))))

(defn- watchdog
  "Calls (exit-fn 0) once the shell process has gone; checks every 2 seconds."
  [shell-pid exit-fn]
  (doto (Thread.
         (fn []
           (try
             (loop []
               (Thread/sleep 2000)
               (if (process-alive? shell-pid)
                 (recur)
                 (exit-fn 0)))
             (catch InterruptedException _ nil)))
         "cljsh-watchdog")
    (.setDaemon true)
    (.start)))

(defn- accept-loop [state ^ServerSocketChannel server]
  (doto (Thread.
         (fn []
           (try
             (loop []
               (let [ch (.accept server)]
                 (swap! (:connections state) conj ch)
                 (doto (Thread. #(handle-connection state ch) "cljsh-connection")
                   (.setDaemon true)
                   (.start)))
               (recur))
             (catch ClosedChannelException _ nil)))
         "cljsh-accept")
    (.setDaemon true)
    (.start)))

(defn start!
  "Load the startup file, then listen on `socket`. Returns {:stop! (fn [])}."
  [{:keys [socket shell-pid history rc exit-fn] :or {exit-fn #(System/exit %)}}]
  (let [state {:session (session/create)
               :held (output/held-buffer)
               :history history
               :connections (atom #{})}
        _ (binding [*ns* (the-ns 'user)] (refer 'cljsh.core))
        _ (load-rc! state rc)
        path (->path socket)
        _ (Files/deleteIfExists path)
        server (doto (ServerSocketChannel/open StandardProtocolFamily/UNIX)
                 (.bind (UnixDomainSocketAddress/of path)))
        hook (Thread. #(quietly (fn [] (Files/deleteIfExists path))))
        _ (.addShutdownHook (Runtime/getRuntime) hook)
        acceptor (accept-loop state server)
        dog (when shell-pid (watchdog shell-pid exit-fn))]
    {:stop! (fn []
              (quietly #(.close server))
              (when dog (.interrupt ^Thread dog))
              (doseq [^SocketChannel c @(:connections state)] (quietly #(.close c)))
              (.join ^Thread acceptor 2000)
              (when dog (.join ^Thread dog 2000))
              (quietly #(Files/deleteIfExists path))
              (quietly #(.removeShutdownHook (Runtime/getRuntime) hook))
              nil)}))

(defn- parse-args [args]
  (into {} (map (fn [[k v]]
                  (case k
                    "--socket" [:socket v]
                    "--shell-pid" [:shell-pid (parse-long v)]
                    "--history" [:history v]
                    "--rc" [:rc v]
                    (throw (IllegalArgumentException. (str "unknown option " k))))))
        (partition 2 args)))

(defn -main [& args]
  (start! (parse-args args))
  @(promise))
