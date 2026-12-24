;; Window size round-trip, kept apart from the relay test so it runs on macOS
;; too. A fixed-arity ioctl binding returns 0 there without applying the size,
;; so the test checks the value read back, not just the rc.
(ns jolt.test.pty-winsize
  (:require [jolt.pty :as pty]))

(let [p (pty/open-pty!)]
  (assert (zero? (pty/set-winsize! (:primary-fd p) 33 101)) "TIOCSWINSZ rc")
  (assert (= {:rows 33 :cols 101} (pty/get-winsize (:primary-fd p))) "round-trip on primary")
  (assert (= {:rows 33 :cols 101} (pty/get-winsize (:secondary-fd p))) "size visible on secondary")
  (pty/close-pty! p))

(println "jolt-pty: winsize round-trip OK")
