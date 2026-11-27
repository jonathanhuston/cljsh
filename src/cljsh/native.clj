(ns cljsh.native
  "Native calls the JVM cannot make itself: changing the process directory."
  (:import (java.lang.foreign Arena FunctionDescriptor Linker Linker$Option
                              MemoryLayout ValueLayout)))

(def ^:private chdir-handle
  (delay
    (let [linker (Linker/nativeLinker)
          sym (.orElseThrow (.find (.defaultLookup linker) "chdir"))
          fd (FunctionDescriptor/of ValueLayout/JAVA_INT
                                    (into-array MemoryLayout [ValueLayout/ADDRESS]))]
      (.downcallHandle linker sym fd (make-array Linker$Option 0)))))

(defn chdir!
  "Change the working directory of the whole process (libc chdir), so relative
  paths resolve there. Returns nil; throws ex-info if the directory cannot be
  entered."
  [^String path]
  (let [rc (with-open [arena (Arena/ofConfined)]
             (.invokeWithArguments ^java.lang.invoke.MethodHandle @chdir-handle
                                   (java.util.ArrayList. [(.allocateFrom arena path)])))]
    (when-not (zero? (long rc))
      (throw (ex-info (str "Cannot enter directory " path) {:path path})))
    nil))
