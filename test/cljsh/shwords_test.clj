(ns cljsh.shwords-test
  (:require [clojure.test :refer [deftest is]]
            [cljsh.shwords :as sw]))

(defn cmd [args] (eval (sw/command-form args)))

(deftest rules
  (is (= "ls -la *.txt" (cmd '(ls -la *.txt))))
  (is (= "git log :foo 42" (cmd '(git log :foo 42))))
  (is (= "ls ~/foo | head -3" (cmd '("ls ~/foo | head -3"))))
  (is (= "echo '3'" (cmd '(echo (+ 1 2)))))
  (is (= "echo 'a b' 'c'\\''d'" (cmd '(echo ["a b" "c'd"]))))
  (is (= "echo ''" (cmd '(echo (str)))))
  (is (= "echo " (cmd '(echo (seq [])))))
  (is (= "false && true" (cmd '(false && true))))
  (is (= "echo 'a'" (cmd '(echo #{"a"}))))
  (is (= "echo '{:a 1}'" (cmd '(echo {:a 1}))))
  (is (thrown-with-msg? IllegalArgumentException #"sh: unsupported argument"
                        (sw/command-form (list 'echo #"re")))))

(deftest quoting
  (is (= "'it'\\''s'" (sw/quote-word "it's")))
  (is (= "''" (sw/quote-word "")))
  (is (= "" (sw/quote-value nil)))
  (is (= "'1' '2'" (sw/quote-value [1 2]))))
