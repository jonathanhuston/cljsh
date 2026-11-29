(ns cljsh.vars-test
  (:require [clojure.test :refer [deftest is are]]
            [cljsh.core :refer [sh sh-str sh-lines sh-ok]]
            [cljsh.vars :as vars]))

(def $defined 1)

(defmacro ^:private in-test-ns [& body]
  `(binding [*ns* (the-ns 'cljsh.vars-test)] ~@body))

(deftest wrap-binds-unresolved-dollar-symbols
  (in-test-ns
    (is (= '(clojure.core/let [$a (cljsh.core/getvar "a")] (count $a)) (vars/wrap '(count $a))))
    (is (= '(clojure.core/let [$a (cljsh.core/getvar "a")] $a) (vars/wrap '$a)))
    (is (= '(clojure.core/let [$a (cljsh.core/getvar "a") $b_2 (cljsh.core/getvar "b_2")] [$b_2 {$a #{$a}}])
           (vars/wrap '[$b_2 {$a #{$a}}])))))                    ; sorted by name, each once

(deftest wrap-leaves-everything-else
  (in-test-ns
    (are [form] (identical? form (vars/wrap form))
      '(+ 1 2)
      '(quote $a)
      '(sh echo $a)  '(sh-str echo $a)  '(sh-lines ls $a)  '(sh-ok test -n $a)
      '$defined
      '(f $1 $ $a-b a$b $a.b))))

(deftest wrap-skips-sh-forms-but-not-their-neighbours
  (in-test-ns
    (is (= '(clojure.core/let [$a (cljsh.core/getvar "a")] (do (sh echo $b) $a))
           (vars/wrap '(do (sh echo $b) $a))))))
