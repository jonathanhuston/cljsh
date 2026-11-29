(ns cljsh.terminal-test
  "Ctrl-C is read in order with the keys around it, whenever it reaches the
  terminal: these tests put it at each point deterministically."
  (:require [clojure.test :refer [deftest is]]
            [cljsh.terminal :as terminal]
            [cljsh.test-client :as tc])
  (:import (java.io ByteArrayOutputStream File OutputStream)
           (org.jline.terminal.impl ExternalTerminal)
           (org.jline.utils NonBlockingPumpInputStream)))

(defn- type! [^NonBlockingPumpInputStream keys ^String s]
  (doto (.getOutputStream keys) (.write (.getBytes s "UTF-8")) (.flush)))

(defn- read-line-within
  "read-form-line! on term in another thread: its result, or ::timeout."
  [term]
  (let [history (File/createTempFile "cljsh-history" "")]
    (try
      (deref (future (terminal/read-form-line! term {:ns (the-ns 'user) :history-file (str history)}))
             10000 ::timeout)
      (finally (.delete history)))))

(defn- typed-in-full!
  "Type s and wait until the terminal has read all of it."
  [keys ^ExternalTerminal term ^String s]
  (type! keys s)
  (tc/wait-until #(>= (.available (.input term)) (alength (.getBytes s "UTF-8"))) 5000))

(deftest ctrl-c-typed-before-the-editor-leaves-it
  (let [keys (NonBlockingPumpInputStream. 8192)
        term (terminal/make-terminal keys (ByteArrayOutputStream.) 24 80 "xterm-256color")]
    (try
      (typed-in-full! keys term "\u0003+ 1 2)\r")
      (is (nil? (read-line-within term)))
      (finally (.close keys) (.close term)))))

(deftest ctrl-c-reaching-the-editor-with-keys-after-it-waiting-leaves-it
  ;; The Ctrl-C and the keys after it go through the terminal's input
  ;; processing while the editor draws its prompt (its own INT handler in
  ;; place), so the editor finds them all waiting when it starts reading.
  (let [keys (NonBlockingPumpInputStream. 8192)
        term-ref (promise)
        shown (StringBuilder.)
        fired (atom false)
        out (proxy [OutputStream] []
              (write
                ([x] (if (bytes? x)
                       (.write ^OutputStream this ^bytes x 0 (alength ^bytes x))
                       (.write ^OutputStream this (byte-array [(unchecked-byte x)]) 0 1)))
                ([^bytes bs off len]
                 (.append shown (String. bs (int off) (int len) "UTF-8"))
                 (when (and (.contains (str shown) "=> (") (compare-and-set! fired false true))
                   (.processInputBytes ^ExternalTerminal @term-ref (.getBytes "\u0003+ 1 2)\r" "UTF-8")))))
              (flush []))
        term (terminal/make-terminal keys out 24 80 "xterm-256color")]
    (deliver term-ref term)
    (try
      (is (nil? (read-line-within term)))
      (is @fired "the prompt was drawn")
      (finally (.close keys) (.close term)))))

(deftest keys-typed-after-the-line-are-left-in-order
  (let [keys (NonBlockingPumpInputStream. 8192)
        term (terminal/make-terminal keys (ByteArrayOutputStream.) 24 80 "xterm-256color")]
    (try
      (typed-in-full! keys term "+ 1 2)\rab\u0003cd")
      (is (= "(+ 1 2)" (read-line-within term)))
      (is (= "ab\u0003cd" (terminal/take-typed-ahead! term)))
      (is (= "" (terminal/take-typed-ahead! term)))
      (finally (.close keys) (.close term)))))

(deftest an-interrupt-while-taking-typed-ahead-keys-stays-pending
  ;; INT for a Ctrl-C interrupts the thread taking the keys: no exception,
  ;; and the interrupt is left for the evaluation.
  (let [keys (NonBlockingPumpInputStream. 8192)
        term (terminal/make-terminal keys (ByteArrayOutputStream.) 24 80 "xterm-256color")]
    (try
      (typed-in-full! keys term "ab")
      (let [[taken interrupted?] (deref (future
                                          (.interrupt (Thread/currentThread))
                                          (let [taken (try (terminal/take-typed-ahead! term)
                                                           (catch Throwable e e))]
                                            [taken (Thread/interrupted)]))
                                        5000 ::timeout)]
        (is (string? taken) (pr-str taken))
        (is (true? interrupted?)))
      (finally (.close keys) (.close term)))))
