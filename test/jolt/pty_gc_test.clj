;; Regression test for burinc/jolt#58: a fiber parked in read-fd on an idle pty
;; must not hold off the collector. Before read/write were bound :blocking, the
;; collection below never started and the process deadlocked, so run this under
;; a timeout (CI uses `timeout 60`): a hang is the failure.
(ns jolt.test.pty-gc
  (:require [jolt.pty :as pty]
            [jolt.fibers :as fibers]))

(let [p (pty/open-pty!)
      got (promise)
      pool (fibers/pool {:name :pty-reader :size 1})]
  (fibers/spawn #(deliver got (pty/read-fd (:primary-fd p) 64)) {:pool pool})
  (Thread/sleep 300)
  (assert (not (realized? got)) "reader should be parked on the idle pty")

  ;; allocate and collect while the reader is parked inside read(2)
  (let [t0 (System/currentTimeMillis)]
    (dotimes [_ 200000] (vec (range 20)))
    (System/gc)
    (println :alloc+gc-ms (- (System/currentTimeMillis) t0)))

  ;; the reader still works after the collection
  (pty/write-fd (:secondary-fd p) (.getBytes "hi\n" "UTF-8"))
  (let [b (deref got 5000 nil)]
    (assert b "reader never returned after the write")
    (assert (pos? (alength b)) "reader got no bytes"))

  ;; errno still reaches the ex-info on a failed read
  (let [e (try (pty/read-fd -1 8) nil (catch Exception e e))]
    (assert e "read-fd on a bad fd should throw")
    (assert (= 9 (:errno (ex-data e))) (str "expected EBADF (9), got " (ex-data e))))

  (pty/close-pty! p))

(println "jolt-pty: parked read-fd does not block GC + errno capture OK")
(System/exit 0)
