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

;; The child is a java.lang.Process on every platform. macOS builds its own over
;; posix_spawn, so these hold it to what ProcessBuilder's answers.
(defn- with-child [argv f]
  (let [p (pty/open-pty!)]
    (try (f (pty/spawn-secondary! p argv))
         (finally (pty/close-pty! p)))))

(with-child ["sh" "-c" "exit 7"]
  (fn [child]
    (assert (instance? java.lang.Process child) "a java.lang.Process")
    (assert (= 7 (.waitFor child)) "exit status")
    (assert (= 7 (.exitValue child)) "exitValue after the exit")
    (assert (not (.isAlive child)) "not alive after the exit")
    (assert (= 7 (.waitFor child)) "waitFor again")))

(with-child ["sleep" "30"]
  (fn [child]
    (assert (.isAlive child) "alive while it runs")
    (assert (pos? (.pid child)) "pid")
    (assert (false? (.waitFor child 50 java.util.concurrent.TimeUnit/MILLISECONDS)) "waitFor times out")
    (assert (= :running (try (.exitValue child) (catch IllegalThreadStateException _ :running)))
            "exitValue throws while it runs")
    (.destroy child)
    (assert (= 143 (.waitFor child)) "destroy is SIGTERM, 128 + 15")))

(with-child ["sleep" "30"]
  (fn [child]
    (.destroyForcibly child)
    (assert (= 137 (.waitFor child)) "destroyForcibly is SIGKILL, 128 + 9")
    (assert (= child (.get (.onExit child))) "onExit completes with the process")))

(println "jolt-pty: spawn-secondary! sets the controlling terminal OK")
