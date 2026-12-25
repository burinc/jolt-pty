;; Runs every *_test.clj in this directory: jolt test, or jolt test winsize spawn
;; for the files whose names contain those words. jolt -M:test does the same.
;; Each file gets a jolt of its own, because some end with shutdown-agents and
;; a regression in pty_gc_test.clj shows up as a hang.
(ns jolt.test-runner
  (:require [babashka.process :as process]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(def ^:private timeout-ms 60000)

(defn- test-files [words]
  (->> (.listFiles (io/file "test" "jolt"))
       (map str)
       (filter #(str/ends-with? % "_test.clj"))
       (filter (fn [path] (or (empty? words) (some #(str/includes? path %) words))))
       sort))

(defn- run-file
  "Run one test file, with its output on ours. Returns true if it passed."
  [path]
  (println "==" path)
  (flush)
  (let [child (process/process ["jolt" "run" path] {:in "" :out :inherit :err :inherit})
        result (deref child timeout-ms nil)]
    (cond
      (nil? result) (do (process/destroy-tree child)
                        (println "FAILED: still running after" (quot timeout-ms 1000) "s")
                        false)
      (zero? (:exit result)) true
      :else (do (println "FAILED: exit" (:exit result)) false))))

(defn -main [& words]
  (let [files (test-files words)
        failed (vec (remove run-file files))]
    (println)
    (if (empty? files)
      (println "No test files matched")
      (println (- (count files) (count failed)) "of" (count files) "test files passed"))
    (run! #(println "  failed:" %) failed)
    (flush)
    (System/exit (if (and (seq files) (empty? failed)) 0 1))))
