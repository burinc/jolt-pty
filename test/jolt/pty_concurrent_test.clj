;; Many threads can open a pty at the same moment. macOS's posix_openpt fails
;; at random when they do, and open-pty! retries it. Each primary must also come
;; back with its own secondary, which ptsname's shared buffer didn't guarantee.
(ns jolt.test.pty-concurrent
  (:require [jolt.pty :as pty]))

(defn- at-once
  "Call f with each of xs from its own thread, all together. Returns the results
  in order, with {:error e} for a call that threw."
  [f xs]
  (let [go (promise)
        calls (mapv (fn [x]
                      (future @go (try (f x) (catch Exception e {:error e}))))
                    xs)]
    (deliver go true)
    (mapv deref calls)))

(defn- mismatched
  "The ptys whose secondary belongs to another primary: a size set on a primary
  shows up on its own secondary only."
  [ptys]
  (let [sized (map-indexed (fn [i p] [(+ 10 i) p]) ptys)]
    (doseq [[rows p] sized]
      (pty/set-winsize! (:primary-fd p) rows 80))
    (vec (for [[rows p] sized
               :when (not= rows (:rows (pty/get-winsize (:secondary-fd p))))]
           p))))

(dotimes [_ 20]
  (let [results (at-once (fn [_] (pty/open-pty!)) (range 24))
        ptys (remove :error results)
        errors (keep :error results)
        wrong (mismatched ptys)]
    (run! pty/close-pty! ptys)
    (assert (empty? errors)
            (str (count errors) " of 24 opens failed, the first with "
                 (ex-message (first errors)) " " (ex-data (first errors))))
    (assert (empty? wrong) (str "primary paired with another's secondary: " wrong))))

;; Opening rarely overlaps closely enough to mix names up, so ask for the names
;; of open ptys over and over.
(let [ptys (vec (repeatedly 8 pty/open-pty!))
      wrong (at-once (fn [{:keys [primary-fd secondary-name]}]
                       (count (remove #(= secondary-name %)
                                      (repeatedly 5000 #(#'pty/secondary-name primary-fd)))))
                     ptys)]
  (run! pty/close-pty! ptys)
  (assert (every? #(= 0 %) wrong) (str "wrong names per pty, of 5000: " wrong)))

(println "jolt-pty: 24 ptys opened at once, 20 times over, each with its own secondary OK")
(shutdown-agents)
