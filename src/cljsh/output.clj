(ns cljsh.output
  "Output produced while no terminal is attached is held, then shown later.")

(defn held-buffer
  "A buffer that keeps at most `limit-chars` of the newest text."
  ([] (held-buffer 65536))
  ([limit-chars] {:limit limit-chars :text (atom "")}))

(defn hold! [{:keys [limit text]} s]
  (swap! text (fn [old]
                (let [all (str old s)
                      n (count all)]
                  (if (> n limit) (subs all (- n limit)) all))))
  nil)

(defn drain!
  "Returns the held text (\"\" when empty) and clears it."
  [{:keys [text]}]
  (first (reset-vals! text "")))

(defn sink
  "A Writer that sends text to (write-fn string) while live, else to the
  buffer. Never throws once the connection is gone."
  [buf write-fn]
  (let [live (atom false)
        lock (Object.)
        writer (proxy [java.io.Writer] []
                 (write
                   ([x]
                    (let [s (cond
                              (integer? x) (String/valueOf (char (bit-and x 0xFFFF)))
                              (instance? (Class/forName "[C") x) (String. ^chars x)
                              :else (str x))]
                      (locking lock
                        (if @live
                          (try (write-fn s) (catch Throwable _ nil))
                          (hold! buf s)))))
                   ([x off len]
                    (let [s (if (string? x)
                              (subs x off (+ off len))
                              (String. ^chars x (int off) (int len)))]
                      (.write ^java.io.Writer this ^String s))))
                 (flush [] nil)
                 (close [] nil))]
    {:writer writer
     :set-live! (fn [live?] (locking lock (reset! live (boolean live?))))}))
