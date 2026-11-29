;; spawn-secondary! makes the pty secondary the child's controlling terminal.
;; The child writes its controlling tty, as ps reports it, to a temp file.
;; It's kept apart from the relay test so it doesn't depend on winsize support.
(ns jolt.test.pty-spawn
  (:require [jolt.pty :as pty]
            [clojure.string :as str]))

(let [p (pty/open-pty!)
      out (java.io.File/createTempFile "jolt-pty-ctty" ".txt")
      child (pty/spawn-secondary! p ["sh" "-c" (str "ps -o tty= -p $$ > " (.getPath out))])
      code (.waitFor child)
      ctty (str/trim (slurp out))]
  (.delete out)
  (assert (zero? code) (str "child exited " code))
  (assert (= (str/replace-first (:secondary-name p) "/dev/" "") ctty)
          (str "controlling tty " (pr-str ctty) ", expected " (:secondary-name p)))
  (pty/close-pty! p))

(println "jolt-pty: spawn-secondary! sets the controlling terminal OK")
