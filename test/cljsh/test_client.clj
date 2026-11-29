(ns cljsh.test-client
  "Plays the zsh side of the protocol against a server running in this JVM."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [cljsh.protocol :as protocol]
            [cljsh.server :as server])
  (:import (java.lang ProcessHandle)
           (java.io BufferedInputStream BufferedOutputStream ByteArrayOutputStream File
                    IOException)
           (java.net StandardProtocolFamily UnixDomainSocketAddress)
           (java.nio.channels SocketChannel)
           (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)))

(def ^:dynamic *server*
  "{:exits atom-of-vector :history path :rc path} for the server of with-server."
  nil)

(defn temp-dir-with
  "Path of a new temp dir holding the files {name content}."
  [files]
  (let [d (str (Files/createTempDirectory "cs" (make-array FileAttribute 0)))]
    (doseq [[n content] files] (spit (io/file d n) content))
    d))

(defn- delete-tree [^File f]
  (doseq [^File c (reverse (file-seq f))] (.delete c)))

(defn call-with-server
  [{:keys [rc-content shell-pid]} f]
  (let [dir (temp-dir-with {})          ; a short path: Unix socket paths are limited
        sock (str dir "/s")
        rc (str dir "/rc")
        history (str dir "/h")
        exits (atom [])
        _ (when rc-content (spit rc rc-content))
        {:keys [stop!]} (server/start! {:socket sock
                                        :shell-pid (or shell-pid (.pid (ProcessHandle/current)))
                                        :history history :rc rc
                                        :exit-fn #(swap! exits conj %)})]
    (try
      (binding [*server* {:exits exits :history history :rc rc}]
        (f sock))
      (finally
        (stop!)
        (delete-tree (io/file dir))))))

(defmacro with-server
  "Run body with a server on a temp socket; sock is bound to its path."
  [[sock opts] & body]
  `(call-with-server ~opts (fn [~sock] ~@body)))

(defn run-eval
  "Send an E (or A, with :frame) frame and play zsh until D. on-request (mode cmd) returns
  {:status n :out \"…\"}."
  [sock code {:keys [cwd env on-request frame]
              :or {cwd (System/getProperty "user.dir") env {} on-request (fn [_ _] {}) frame "E"}}]
  (with-open [ch (SocketChannel/open StandardProtocolFamily/UNIX)]
    (.connect ch (UnixDomainSocketAddress/of ^String sock))
    (let [in (BufferedInputStream. (server/channel-input-stream ch))
          out (BufferedOutputStream. (server/channel-output-stream ch))
          bufs {"1" (ByteArrayOutputStream.) "2" (ByteArrayOutputStream.)}
          text (fn [fd] (.toString ^ByteArrayOutputStream (bufs fd) "UTF-8"))]
      (protocol/write-frame! out frame [] (protocol/encode-eval-payload code cwd env))
      (loop [requests []]
        (let [{:keys [type fields ^bytes payload] :as frame} (protocol/read-frame! in)]
          (case type
            "O" (do (.write ^ByteArrayOutputStream (bufs (first fields)) payload)
                    (recur requests))
            "X" (let [[id mode] fields
                      cmd (String. payload "UTF-8")
                      {:keys [status] :or {status 0} :as answer} (on-request mode cmd)]
                  (protocol/write-frame! out "R" [id status]
                                         (.getBytes (str (if (= "c" mode) (:out answer "") "")) "UTF-8"))
                  (recur (conj requests [mode cmd])))
            "D" {:out (text "1") :err (text "2")
                 :status (parse-long (first fields)) :requests requests}
            (throw (ex-info "Unexpected frame or EOF before D" {:frame frame}))))))))

(defn wait-until
  "Polls pred until it is truthy (returned) or timeout-ms passes (throws)."
  [pred timeout-ms]
  (let [deadline (+ (System/currentTimeMillis) timeout-ms)]
    (loop []
      (or (pred)
          (if (> (System/currentTimeMillis) deadline)
            (throw (ex-info "Timed out waiting for condition" {:timeout-ms timeout-ms}))
            (do (Thread/sleep 20) (recur)))))))

(defn- strip-ansi
  "Text without ANSI escape sequences or carriage returns."
  [^String s]
  (-> s
      (str/replace #"\u001b\[[0-?]*[ -/]*[@-~]" "")                 ; CSI
      (str/replace #"\u001b\][^\u0007\u001b]*(?:\u0007|\u001b\\)" "") ; OSC
      (str/replace #"\u001b[()][0-9A-Za-z]" "")                      ; charset
      (str/replace #"\u001b[=>78]" "")                               ; keypad, cursor save
      (str/replace "\r" "")))

(defn run-visit
  "Send a V frame and play zsh until D. Waits for the => ( prompt, then for
  each [input wait] step sends input (a string as an I frame,
  {:resize [rows cols]} as a W frame, or {:sleep ms} to pause) and, if wait is a regex, waits for it
  in the output. With :wait-for-prompt? false the steps start at once, as
  keys typed before the editor is drawn. Returns
  {:text output-without-ANSI :status n}."
  [sock steps {:keys [rows cols cwd env on-request wait-for-prompt?]
               :or {rows 24 cols 80 cwd (System/getProperty "user.dir") env {}
                    on-request (fn [_ _] {}) wait-for-prompt? true}}]
  (with-open [ch (SocketChannel/open StandardProtocolFamily/UNIX)]
    (.connect ch (UnixDomainSocketAddress/of ^String sock))
    (let [in (BufferedInputStream. (server/channel-input-stream ch))
          out (BufferedOutputStream. (server/channel-output-stream ch))
          buf (ByteArrayOutputStream.)
          text #(strip-ansi (locking buf (.toString buf "UTF-8")))
          done (promise)
          reader (doto (Thread.
                        (fn []
                          (try
                            (loop []
                              (let [{:keys [type fields ^bytes payload] :as frame} (protocol/read-frame! in)]
                                (case type
                                  "O" (do (locking buf (.write buf payload)) (recur))
                                  "X" (let [[id mode] fields
                                            {:keys [status] :or {status 0} :as answer}
                                            (on-request mode (String. payload "UTF-8"))]
                                        (protocol/write-frame! out "R" [id status]
                                                               (.getBytes (str (if (= "c" mode) (:out answer "") ""))
                                                                          "UTF-8"))
                                        (recur))
                                  "D" (deliver done (parse-long (first fields)))
                                  (deliver done {:unexpected frame}))))
                            (catch Throwable e (deliver done {:unexpected e})))))
                   (.setDaemon true)
                   (.start))
          wait-for (fn [re]
                     (try (wait-until #(or (re-find re (text)) (realized? done)) 10000)
                          (catch Exception e
                            (throw (ex-info "Timed out waiting for output" {:wait re :text (text)} e)))))]
      (protocol/write-frame! out "V" [rows cols] (protocol/encode-context cwd env))
      (when wait-for-prompt? (wait-for #"=> \("))
      (doseq [[input wait] steps]
        (try
          (cond
            (:sleep input) (Thread/sleep (long (:sleep input)))
            (map? input) (let [[r c] (:resize input)] (protocol/write-frame! out "W" [r c] nil))
            :else (protocol/write-frame! out "I" [] (.getBytes ^String input "UTF-8")))
          ;; The visit may have ended, but then its D must have come: a test
          ;; must not send keys into a closed visit unknowingly.
          (catch IOException e
            (when (= ::none (deref done 2000 ::none))
              (throw (ex-info "Could not send to the visit, and it has not ended"
                              {:input input :text (text)} e)))))
        (when wait (wait-for wait)))
      (let [status (deref done 10000 ::timeout)]
        (.join reader 1000)
        (when-not (integer? status)
          (throw (ex-info "No D frame from the visit" {:status status :text (text)})))
        {:text (text) :status status}))))
