(ns cljsh.test-client
  "Plays the zsh side of the protocol against a server running in this JVM."
  (:require [clojure.java.io :as io]
            [cljsh.protocol :as protocol]
            [cljsh.server :as server])
  (:import (java.lang ProcessHandle)
           (java.io BufferedInputStream BufferedOutputStream ByteArrayOutputStream File)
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
  "Send an E frame and play zsh until D. on-request (mode cmd) returns
  {:status n :out \"…\"}."
  [sock code {:keys [cwd env on-request]
              :or {cwd (System/getProperty "user.dir") env {} on-request (fn [_ _] {})}}]
  (with-open [ch (SocketChannel/open StandardProtocolFamily/UNIX)]
    (.connect ch (UnixDomainSocketAddress/of ^String sock))
    (let [in (BufferedInputStream. (server/channel-input-stream ch))
          out (BufferedOutputStream. (server/channel-output-stream ch))
          bufs {"1" (ByteArrayOutputStream.) "2" (ByteArrayOutputStream.)}
          text (fn [fd] (.toString ^ByteArrayOutputStream (bufs fd) "UTF-8"))]
      (protocol/write-frame! out "E" [] (protocol/encode-eval-payload code cwd env))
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
