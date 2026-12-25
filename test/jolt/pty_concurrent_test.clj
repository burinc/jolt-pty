;; Many threads can open a pty at the same moment. macOS's posix_openpt fails
;; at random when they do, and open-pty! retries it.
(ns jolt.test.pty-concurrent
  (:require [jolt.pty :as pty]))

(defn- open-at-once
  "Open n ptys from n threads together, then close them. Returns the errors."
  [n]
  (let [go (promise)
        opens (mapv (fn [_]
                      (future @go (try (pty/open-pty!) (catch Exception e {:error e}))))
                    (range n))]
    (deliver go true)
    (let [results (mapv deref opens)]
      (run! pty/close-pty! (remove :error results))
      (keep :error results))))

(let [errors (vec (mapcat (fn [_] (open-at-once 24)) (range 20)))]
  (assert (empty? errors)
          (str (count errors) " of 480 opens failed, the first with "
               (ex-message (first errors)) " " (ex-data (first errors)))))

(println "jolt-pty: 24 ptys opened at once, 20 times over, OK")
(shutdown-agents)
