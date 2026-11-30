(ns cljsh.shell
  "Requests from Clojure to the zsh side of a connection, and the shell
  context (directory and environment) that follows the shell."
  (:require [cljsh.native :as native]))

(def ^:dynamic *channel*
  "The channel of the current connection; nil outside one."
  nil)

(defonce ^:private context (atom {:cwd (System/getProperty "user.dir") :env {}}))

(defn listening?
  "Whether a shell is listening: the current connection's channel is open."
  []
  (let [ch *channel*]
    (boolean (and ch (not (:closed? @(:state ch)))))))

(defn cwd [] (:cwd @context))
(defn env [] (:env @context))

(defn set-context!
  "Store the shell's directory and environment and move the process there. If
  the directory cannot be entered, warn on *err* and keep the previous one."
  [{:keys [cwd env]}]
  (let [previous (:cwd @context)]
    (try
      (native/chdir! cwd)
      (reset! context {:cwd cwd :env env})
      (catch Exception _
        (swap! context assoc :env env)
        (binding [*out* *err*]
          (println (str "cljsh: cannot enter " cwd "; staying in " previous)))))
    nil))

(defn set-cwd!
  "Record a directory the shell has already entered, and follow it."
  [dir]
  (native/chdir! dir)
  (swap! context assoc :cwd dir)
  nil)

(defn set-env-var! [k v]
  (swap! context update :env assoc k v)
  nil)

(defn- no-shell []
  (ex-info "No shell is listening: sh, cd and setenv only work during a visit or cljsh-eval."
           {:cljsh/no-shell true}))

(defn make-channel
  "A channel; (send-request! id mode-letter command-string) writes the X frame."
  [send-request!]
  {:send! send-request!
   :state (atom {:closed? false :next-id 0 :pending {}})})

(defn deliver-result!
  "Hand the result of request id to whoever waits for it."
  [channel id status ^bytes out]
  (when-let [p (get-in @(:state channel) [:pending id])]
    (deliver p {:status status :out out}))
  nil)

(defn close-channel!
  "Close the channel and wake any waiting request with the no-shell exception."
  [channel]
  (let [[old _] (swap-vals! (:state channel) assoc :closed? true)]
    (doseq [p (vals (:pending old))]
      (deliver p ::closed)))
  nil)

(def ^:private mode-letter {:tty "t" :capture "c" :quiet "q"})

(defn request!
  "Run command string cmd in the shell. mode is :tty, :capture or :quiet.
  Returns {:status long :out bytes}. One request at a time per channel."
  [mode cmd]
  (let [ch *channel*
        letter (or (mode-letter mode)
                   (throw (IllegalArgumentException. (str "unknown mode " mode))))]
    (when (or (nil? ch) (:closed? @(:state ch)))
      (throw (no-shell)))
    (locking ch
      (let [p (promise)
            id (:next-id (swap! (:state ch) update :next-id inc))]
        (swap! (:state ch) assoc-in [:pending id] p)
        (try
          (when (:closed? @(:state ch)) (throw (no-shell)))
          ((:send! ch) id letter cmd)
          (let [r @p]
            (when (= ::closed r) (throw (no-shell)))
            (when (= 130 (:status r))
              (throw (ex-info "Interrupted." {:cljsh/interrupted true})))
            r)
          (finally
            (swap! (:state ch) update :pending dissoc id)))))))
