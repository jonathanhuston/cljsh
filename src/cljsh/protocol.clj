(ns cljsh.protocol
  "Wire-protocol framing between the zsh plugin and the Clojure server.

  A frame is an ASCII header line (fields separated by one space, ended by
  \\n), followed for payload types by exactly <len> bytes, where <len> is the
  last header field. Callers never see or supply <len>."
  (:require [clojure.string :as str])
  (:import (java.io InputStream OutputStream ByteArrayOutputStream)))

(def payload-types #{"V" "E" "A" "I" "R" "O" "X"})

(def ^:private max-header-bytes 256)

(def ^:private shapes
  "Per type: the kinds of the header fields excluding the length (:int, or
  :word for a non-numeric token), and whether a payload follows."
  {"V" {:fields [:int :int] :payload? true}
   "E" {:fields []          :payload? true}
   "A" {:fields []          :payload? true}
   "I" {:fields []          :payload? true}
   "W" {:fields [:int :int] :payload? false}
   "R" {:fields [:int :int] :payload? true}
   "O" {:fields [:int]      :payload? true}
   "X" {:fields [:int :word] :payload? true}
   "D" {:fields [:int]      :payload? false}})

(defn- protocol-error [msg data]
  (ex-info msg (assoc data :cljsh/protocol-error true)))

(defn write-frame!
  "Writes one frame and flushes. `fields` excludes the length; the length is
  appended for payload types. `payload` is a byte array or nil. The header
  and payload are written under a lock on `out`."
  [^OutputStream out ^String type fields payload]
  (let [^bytes payload (when (contains? payload-types type) (or payload (byte-array 0)))
        header (str/join " " (concat [type] fields (when payload [(alength payload)])))
        ^bytes header-bytes (.getBytes (str header "\n") "UTF-8")]
    (locking out
      (.write out header-bytes)
      (when payload (.write out payload))
      (.flush out))
    nil))

(defn- read-header
  "Reads header bytes up to \\n. Returns the line, or nil on EOF before any byte."
  [^InputStream in]
  (let [buf (ByteArrayOutputStream.)]
    (loop []
      (let [b (.read in)]
        (cond
          (neg? b) (if (zero? (.size buf))
                     nil
                     (throw (protocol-error "EOF inside frame header" {:cljsh/eof true})))
          (= b 10) (.toString buf "UTF-8")
          (>= (.size buf) max-header-bytes) (throw (protocol-error "Frame header too long" {}))
          :else (do (.write buf b) (recur)))))))

(defn read-frame!
  "Reads one frame: {:type :fields :payload}, with :fields excluding the
  length (strings) and :payload a byte array or nil. Returns nil on EOF at a
  frame boundary; throws ex-info with :cljsh/protocol-error otherwise."
  [^InputStream in]
  (when-let [line (read-header in)]
    (let [[type & args] (str/split line #" " -1)
          shape (get shapes type)
          _ (when-not shape (throw (protocol-error (str "Unknown frame type: " type) {:header line})))
          kinds (:fields shape)
          expected (+ (count kinds) (if (:payload? shape) 1 0))
          _ (when-not (= expected (count args))
              (throw (protocol-error "Wrong number of header fields" {:header line})))
          _ (doseq [[kind arg] (map vector (concat kinds (when (:payload? shape) [:int])) args)]
              (when-not (if (= kind :int) (re-matches #"\d+" arg) (re-matches #"[^ ]+" arg))
                (throw (protocol-error "Malformed header field" {:header line}))))
          fields (vec (take (count kinds) args))]
      (if (:payload? shape)
        (let [len (try (Integer/parseInt (last args))
                       (catch NumberFormatException _
                         (throw (protocol-error "Bad payload length" {:header line}))))
              ^bytes payload (.readNBytes in len)]
          (when (< (alength payload) len)
            (throw (protocol-error "EOF inside frame payload" {:header line :cljsh/eof true})))
          {:type type :fields fields :payload payload})
        {:type type :fields fields :payload nil}))))

(defn- ->bytes ^bytes [^String s] (.getBytes s "UTF-8"))

(defn- context-string [cwd env]
  (apply str cwd "\u0000" (map (fn [[k v]] (str k "=" v "\u0000")) env)))

(defn- parse-context [^String s]
  (let [[cwd & records] (butlast (str/split s #"\u0000" -1))]
    {:cwd cwd
     :env (into {} (map (fn [r]
                          (let [i (.indexOf ^String r "=")]
                            [(subs r 0 i) (subs r (inc i))])))
                records)}))

(defn encode-context
  "cwd \\0 NAME=value \\0 ... as UTF-8 bytes; every record ends with \\0."
  [cwd env]
  (->bytes (context-string cwd env)))

(defn decode-context [^bytes bs]
  (parse-context (String. bs "UTF-8")))

(defn encode-eval-payload
  "code \\0 context, as UTF-8 bytes."
  [code cwd env]
  (->bytes (str code "\u0000" (context-string cwd env))))

(defn decode-eval-payload [^bytes bs]
  (let [s (String. bs "UTF-8")
        i (.indexOf s "\u0000")]
    (assoc (parse-context (subs s (inc i))) :code (subs s 0 i))))
