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

;; On macOS the setsid() stand-in is the system perl. Without it, spawn fails
;; with an ex-info that says so rather than a bare IOException.
(when (str/includes? (str/lower-case (or (System/getProperty "os.name") "")) "mac")
  (let [p (pty/open-pty!)
        e (with-redefs [jolt.pty/macos-perl "/nonexistent/perl"]
            (try (pty/spawn-secondary! p ["true"]) nil (catch Exception e e)))]
    (pty/close-pty! p)
    (assert e "spawn-secondary! should throw when perl is missing")
    (assert (= "/nonexistent/perl" (:perl (ex-data e))) (str "ex-data " (ex-data e)))
    (assert (str/includes? (ex-message e) "perl") (ex-message e))))

(println "jolt-pty: spawn-secondary! sets the controlling terminal OK")
