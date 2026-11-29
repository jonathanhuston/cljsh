(ns cljsh.server
  "The per-tab Clojure process: listens on a Unix socket, serves one zsh
  request per connection, and exits when its shell is gone."
  (:require [clojure.java.io :as io]
            [clojure.main]
            [clojure.string :as str]
            [cljsh.args :as args]
            [cljsh.core]
            [cljsh.output :as output]
            [cljsh.protocol :as protocol]
            [cljsh.session :as session]
            [cljsh.shell :as shell]
            [cljsh.terminal :as terminal])
  (:import (clojure.lang DynamicClassLoader LineNumberingPushbackReader)
           (java.lang ProcessHandle)
           (java.io BufferedInputStream BufferedOutputStream ByteArrayOutputStream
                    InputStream IOException OutputStream Writer)
           (java.net StandardProtocolFamily UnixDomainSocketAddress)
           (java.nio ByteBuffer)
           (java.nio.channels ClosedChannelException ServerSocketChannel SocketChannel)
           (java.nio.file Files Path)
           (java.util.concurrent ArrayBlockingQueue BlockingQueue)
           (org.jline.terminal Terminal$Signal Terminal$SignalHandler)
           (org.jline.utils NonBlockingPumpInputStream)))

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

(defn- error-message
  "The message of an evaluation error, as Clojure's REPL reports its cause."
  [^Throwable e]
  (or (some-> e Throwable->map clojure.main/ex-triage :clojure.error/cause)
      (some-> e ex-message)
      (some-> e class .getName)))

(defn- with-context-loader
  "Call (f) with loader as the current thread's context class loader."
  [loader f]
  (let [t (Thread/currentThread)
        before (.getContextClassLoader t)]
    (.setContextClassLoader t loader)
    (try (f) (finally (.setContextClassLoader t before)))))

(defn- load-rc!
  "Load the startup file into `user`; its output and any error are held, in
  the order written."
  [{:keys [session held]} rc]
  (when (and rc (.isFile (io/file rc)))
    ;; The session reports an error as its last write to err, so the latest
    ;; err write is held back until the next write or the end, when it is
    ;; replaced by the one-line error if the load failed. After loading, both sinks go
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
      (let [s (first (reset-vals! pending nil))]
        (if (= :error status)
          (output/hold! held (str "Error in ~/.cljshrc: "
                                  (error-message (get @(:bindings session) #'*e)) "\n"))
          (when s (output/hold! held s)))))))

;; ---------------------------------------------------------------- connections

(defn- report-unexpected!
  "Log a connection failure to stderr (the server log), unless it is the
  client going away or the connection being closed."
  [^Throwable e]
  (when-not (or (instance? IOException e) (:cljsh/eof (ex-data e)))
    (.printStackTrace e)))

(defn- put-uninterruptibly!
  "Put x on q, waiting for room even if interrupted; the interrupt is kept."
  [^BlockingQueue q x]
  (loop [interrupted? false]
    (if (try (.put q x) true (catch InterruptedException _ false))
      (when interrupted? (.interrupt (Thread/currentThread)))
      (recur true))))

(defn- frame-writer
  "Start the one thread that writes to a connection's socket. A thread that
  has been interrupted (Ctrl-C) must never touch the channel, which would
  close it, so every other thread only queues frames. Returns
  {:send! (fn [type fields payload]) :finish! (fn [])}: finish! returns once
  every queued frame has been written. If a write fails, (on-error) is called
  once and later frames are dropped."
  [^OutputStream out on-error]
  (let [q (ArrayBlockingQueue. 64)
        end (Object.)
        t (doto (Thread.
                 (fn []
                   (loop [ok? true]
                     (let [x (.take q)]
                       (when-not (identical? x end)
                         (recur (and ok?
                                     (try (apply protocol/write-frame! out x)
                                          true
                                          (catch Throwable e
                                            (report-unexpected! e)
                                            (on-error)
                                            false))))))))
                 "cljsh-connection-writer")
            (.setDaemon true)
            (.start))]
    {:send! (fn [type fields payload] (put-uninterruptibly! q [type fields payload]))
     :finish! (fn []
                (put-uninterruptibly! q end)
                (loop [] (when-not (try (.join t) true (catch InterruptedException _ false))
                           (recur))))}))

(defn- frame-reader
  "Start a thread that reads the client's frames after the first, calling
  (on-frame frame) for each and (on-end) when the client has gone or the
  connection has been closed."
  [^InputStream in on-frame on-end]
  (doto (Thread.
         (fn []
           (try
             (loop []
               (when-let [frame (protocol/read-frame! in)]
                 (on-frame frame)
                 (recur)))
             (catch Throwable e (report-unexpected! e)))
           (on-end))
         "cljsh-connection-reader")
    (.setDaemon true)
    (.start)))

(defn- interrupt-guard
  "{:interrupt! :fired? :disarm!} for the current thread: interrupt!
  interrupts it until disarm! is called; fired? says whether it has;
  disarm! also clears a pending interrupt."
  []
  (let [t (Thread/currentThread)
        armed (atom true)
        fired (atom false)]
    {:interrupt! #(locking armed (when @armed (reset! fired true) (.interrupt t)))
     :fired? #(deref fired)
     :disarm! #(do (locking armed (reset! armed false)) (Thread/interrupted))}))

(defn- framed-output
  "An OutputStream that sends what is written as (send! bytes), in chunks
  of at most chunk-bytes, and on flush."
  ^OutputStream [send!]
  (let [chunk-bytes 8192
        buf (ByteArrayOutputStream. chunk-bytes)
        emit! #(when (pos? (.size buf))
                 (send! (.toByteArray buf))
                 (.reset buf))]
    (proxy [OutputStream] []
      (write
        ([x] (if (bytes? x)
               (.write ^OutputStream this ^bytes x 0 (alength ^bytes x))
               (locking buf
                 (.write buf (int x))
                 (when (>= (.size buf) chunk-bytes) (emit!)))))
        ([^bytes bs off len]
         (locking buf
           (loop [off (int off) len (int len)]
             (when (pos? len)
               (let [n (min len (- chunk-bytes (.size buf)))]
                 (.write buf bs off n)
                 (when (>= (.size buf) chunk-bytes) (emit!))
                 (recur (+ off n) (- len n))))))))
      (flush [] (locking buf (emit!)))
      (close [] (.flush ^OutputStream this)))))

(def ^:private abandoned-grace-ms 5000)

(defn- end-if-abandoned!
  "Called when the client of an evaluation has gone, after interrupting it. An
  evaluation that ignores the interrupt would run on unseen for as long as the
  process lives, so if it has not finished (finished is not realized) within
  abandoned-grace-ms, say so in the log and call (exit-fn 1)."
  [finished exit-fn]
  (when (= ::running (deref finished abandoned-grace-ms ::running))
    (.println System/err (str "cljsh: an evaluation whose client has gone ignored the interrupt for "
                              (quot abandoned-grace-ms 1000) " seconds; exiting."))
    (exit-fn 1)))

(defn- key-feeder
  "Start a thread that writes the byte arrays given to (offer! bytes) to out,
  in order. offer! never blocks: during an evaluation that does not read the
  terminal nobody drains out, and keys that no longer fit in the queue are
  dropped. (stop!) ends the thread."
  [^OutputStream out]
  (let [q (ArrayBlockingQueue. 256)
        t (doto (Thread.
                 (fn []
                   (try
                     (loop []
                       (doto out (.write ^bytes (.take q)) (.flush))
                       (recur))
                     (catch InterruptedException _ nil)
                     (catch IOException _ nil)))      ; stopped while writing, or closed
                 "cljsh-connection-keys")
            (.setDaemon true)
            (.start))]
    {:offer! (fn [^bytes bs] (.offer q bs))
     :stop! #(.interrupt t)}))

(defn- deliver-shell-result! [channel fields payload]
  (let [[id status] fields]
    (shell/deliver-result! channel (parse-long id) (parse-long status) payload)))

(defn- eval-connection!
  "Serve an E (style :repl) or A (style :args) connection whose first frame
  has been read. In :args style nothing is printed to fd 1 during the
  evaluation: the last value, encoded as arguments, is written there when the
  evaluation succeeds (encoded as each form is evaluated, so an error while
  encoding is an ordinary evaluation error), and everything the code prints goes to fd 2."
  [{:keys [session held exit-fn]} style ^InputStream in ^OutputStream out payload]
  (let [{:keys [code] :as ctx} (protocol/decode-eval-payload payload)
        channel (atom nil)
        finished (promise)
        {:keys [send! finish!]} (frame-writer out #(some-> @channel shell/close-channel!))
        sink-to (fn [fd] (output/sink held #(send! "O" [fd] (.getBytes ^String % "UTF-8"))))
        out-sink (sink-to 1)
        err-sink (sink-to 2)
        out-w (:writer out-sink)
        err-w (:writer err-sink)
        last-value (atom "")                 ; the last value, encoded (:args style)
        {:keys [interrupt! fired? disarm!]} (interrupt-guard)]
    (reset! channel
            (shell/make-channel
             (fn [id mode ^String cmd] (send! "X" [id mode] (.getBytes cmd "UTF-8")))))
    ((:set-live! out-sink) true)
    ((:set-live! err-sink) true)
    (frame-reader in
                  (fn [{:keys [type fields payload]}]
                    (when (= "R" type) (deliver-shell-result! @channel fields payload)))
                  (fn []
                    ;; Client gone (or connection closed by us after D).
                    (shell/close-channel! @channel)
                    (interrupt!)
                    (end-if-abandoned! finished exit-fn)))
    (let [status (try
                   (binding [shell/*channel* @channel
                             *out* (if (= :args style) err-w out-w)
                             *err* err-w]
                     (shell/set-context! ctx)
                     (session/eval-string! session code
                                           {:out (if (= :args style) err-w out-w)
                                            :err err-w :persist? false
                                            :interrupt-requested? fired?
                                            :print-value (if (= :args style)
                                                           #(reset! last-value (args/encode %))
                                                           (fn [v] (.write ^Writer out-w (pr-str v))
                                                             (.write ^Writer out-w "\n")))}))
                   (finally (disarm!) (deliver finished true)))
          _ (when (and (= :args style) (= :ok status))
              (.write ^Writer out-w ^String @last-value))]
      ((:set-live! out-sink) false)
      ((:set-live! err-sink) false)
      (shell/close-channel! @channel)
      (send! "D" [(if (= :ok status) 0 1)] nil)
      (finish!))))

(def ^:private held-marker ";; --- output from earlier ---\n")

(defn- visit-connection!
  "Serve a V connection whose first frame has been read: edit one line with
  rebel-readline on a terminal over the connection, then evaluate it."
  [{:keys [session held history exit-fn]} ^InputStream in ^OutputStream out [rows cols] payload]
  (let [ctx (protocol/decode-context payload)
        channel (atom nil)
        evaluating (atom false)
        finished (promise)
        {:keys [send! finish!]} (frame-writer out #(some-> @channel shell/close-channel!))
        term-out (framed-output #(send! "O" [1] %))
        keys-in (NonBlockingPumpInputStream. 8192)
        {:keys [offer! stop!]} (key-feeder (.getOutputStream keys-in))
        term (terminal/make-terminal keys-in term-out (parse-long rows) (parse-long cols)
                                     (or (not-empty (get (:env ctx) "TERM")) "xterm-256color"))
        tw (.writer term)
        show! (fn [^String s] (.write tw s) (.flush tw))
        show-held! #(let [s (output/drain! held)]
                      (when (seq s)
                        (show! (str held-marker s (when-not (str/ends-with? s "\n") "\n")))))
        sink (output/sink held show!)
        {:keys [interrupt! fired? disarm!]} (interrupt-guard)]
    (reset! channel
            (shell/make-channel
             (fn [id mode ^String cmd]
               (.flush tw)
               (send! "X" [id mode] (.getBytes cmd "UTF-8")))))
    ;; Until the line is accepted Ctrl-C is a key, and leaves the editor
    ;; (even when typed before it is drawn); after that it interrupts the
    ;; evaluation, as INT from the terminal or from the frame reader.
    (.handle term Terminal$Signal/INT (reify Terminal$SignalHandler (handle [_ _] (interrupt!))))
    (frame-reader in
                  (fn [{:keys [type fields payload]}]
                    (case type
                      ;; Never blocks, so R frames and Ctrl-C always get through.
                      ;; During the evaluation a Ctrl-C interrupts it from here:
                      ;; keys typed before it may be stuck in a full queue.
                      "I" (let [^bytes bs payload]
                            (if (and @evaluating (some #(= 3 %) bs))
                              (do (interrupt!)
                                  (let [others (byte-array (remove #(= 3 %) bs))]
                                    (when (pos? (alength others)) (offer! others))))
                              (offer! bs)))
                      "W" (let [[r c] fields] (terminal/resize! term (parse-long r) (parse-long c)))
                      "R" (deliver-shell-result! @channel fields payload)
                      nil))
                  (fn []
                    (stop!)
                    (quietly #(.close keys-in))
                    (shell/close-channel! @channel)
                    (interrupt!)
                    (when @evaluating (end-if-abandoned! finished exit-fn))))
    (let [status (try
                   (binding [*out* tw *err* tw] (shell/set-context! ctx))
                   (show-held!)
                   (let [line (terminal/read-form-line! term {:ns (session/current-ns session)
                                                              :history-file history})]
                     (show-held!)
                     (if-not line
                       :ok
                       (let [w (:writer sink)
                             ;; A Ctrl-C typed after the line, but read as a key,
                             ;; interrupts too, and drops the keys typed before it.
                             typed (terminal/take-typed-ahead! term)
                             ctrl-c (str/last-index-of typed (char 3))
                             typed (if ctrl-c (subs typed (inc ctrl-c)) typed)]
                         (when ctrl-c (interrupt!))
                         (reset! evaluating true)
                         ((:set-live! sink) true)
                         (if (fired?)
                           ;; Ctrl-C between accepting the line and starting it,
                           ;; as a key or as INT: interrupted before it began.
                           (do (.write ^Writer w "Interrupted.\n") (.flush ^Writer w) :interrupted)
                           (binding [shell/*channel* @channel
                                     *in* (LineNumberingPushbackReader. (terminal/input-reader term typed))]
                             (session/eval-string! session line
                                                   {:out w :err w :persist? true
                                                    :interrupt-requested? fired?
                                                    :print-value (terminal/value-printer term)}))))))
                   (catch Throwable e
                     ;; The editor itself failed (a bad rebel_readline.edn, say).
                     (report-unexpected! e)
                     (quietly #(show! (str "cljsh: " (ex-message e) "\n")))
                     :error)
                   (finally
                     (disarm!)
                     (deliver finished true)
                     ((:set-live! sink) false)))]
      (shell/close-channel! @channel)
      (quietly #(.flush tw))
      (stop!)
      (quietly #(.close term))
      (.flush term-out)
      (send! "D" [(if (= :ok status) 0 1)] nil)
      (finish!))))

(defn- handle-connection [state ^SocketChannel ch]
  (try
    (let [in (BufferedInputStream. (channel-input-stream ch))
          out (BufferedOutputStream. (channel-output-stream ch))
          {:keys [type fields payload]} (protocol/read-frame! in)]
      (case type
        "E" (eval-connection! state :repl in out payload)
        "A" (eval-connection! state :args in out payload)
        "V" (visit-connection! state in out fields payload)
        nil))
    (catch Throwable e (report-unexpected! e))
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

(defn- accept-loop [{:keys [^ClassLoader loader] :as state} ^ServerSocketChannel server]
  (doto (Thread.
         (fn []
           (try
             (loop []
               (let [ch (.accept server)]
                 (swap! (:connections state) conj ch)
                 (doto (Thread. #(handle-connection state ch) "cljsh-connection")
                   (.setContextClassLoader loader)
                   (.setDaemon true)
                   (.start)))
               (recur))
             (catch ClosedChannelException _ nil)))
         "cljsh-accept")
    (.setContextClassLoader loader)
    (.setDaemon true)
    (.start)))

(defn start!
  "Load the startup file, then listen on `socket`. Returns {:stop! (fn [])}."
  [{:keys [socket shell-pid history rc exit-fn] :or {exit-fn #(System/exit %)}}]
  (let [state {:session (session/create)
               :held (output/held-buffer)
               :history history
               :exit-fn exit-fn
               ;; One loader for every evaluation, as clojure.main/repl sets
               ;; one up: add-lib adds the library's jars to it.
               :loader (DynamicClassLoader. (.getContextClassLoader (Thread/currentThread)))
               :connections (atom #{})}
        _ (binding [*ns* (the-ns 'user)] (refer 'cljsh.core))
        _ (with-context-loader (:loader state) #(load-rc! state rc))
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
                    "--shell-pid" [:shell-pid
                                   (or (parse-long v)
                                       (throw (IllegalArgumentException.
                                               (str "--shell-pid needs a process id, not " v))))]
                    "--history" [:history v]
                    "--rc" [:rc v]
                    (throw (IllegalArgumentException. (str "unknown option " k))))))
        (partition 2 args)))

(defn -main [& args]
  (start! (parse-args args))
  @(promise))
