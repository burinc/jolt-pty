;; spawn-secondary! gives the child a read-write stdin on the pty, like a login
;; shell, so a program that writes to fd 0 (tmux does) reaches the terminal.
(ns jolt.test.pty-stdin
  (:require [jolt.pty :as pty]
            [clojure.string :as str]))

(let [p (pty/open-pty!)
      ;; fd 2 is written last and always, so the reader knows when to stop even
      ;; if the fd 0 write fails.
      child (pty/spawn-secondary! p ["sh" "-c" "echo via-fd0 >&0; s=$?; echo via-fd2 >&2; exit $s"])
      ;; Read while the child runs: on macOS a session leader's exit waits for
      ;; the pty's unread output to drain.
      reader (future (loop [acc ""]
                       (if (str/includes? acc "via-fd2")
                         acc
                         (recur (str acc (String. (pty/read-fd (:primary-fd p) 4096) "UTF-8"))))))
      out (deref reader 10000 ::timeout)
      code (.waitFor child)]
  (assert (not= ::timeout out) "no via-fd2 from the child within 10 s")
  (assert (not (str/includes? out "Bad file descriptor")) (str "fd 0 is not writable: " (pr-str out)))
  (assert (zero? code) (str "child exited " code ", output " (pr-str out)))
  (assert (str/includes? out "via-fd0") (str "fd 0 write missing: " (pr-str out)))
  (pty/close-pty! p))

(println "jolt-pty: spawn-secondary! child can write to fd 0 OK")
(shutdown-agents)
