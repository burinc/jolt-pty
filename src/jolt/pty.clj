;; POSIX pseudo-terminal primitives over libc, via jolt.ffi.
;; Ports the PTY core of dirge's sandbox/microvm/pty_harness.rs (open_pty,
;; raw mode, termios save/restore, stdin redirect) as a reusable library.
;;
;; A pty is two fds: writes to the PRIMARY end appear as input readable on the
;; SECONDARY end, and writes to the SECONDARY end appear as output readable on
;; the PRIMARY end (with the secondary end's termios line discipline — echo,
;; canonical buffering — applied).
(ns jolt.pty
  (:require [jolt.ffi :as ffi]
            [clojure.string :as str]))

;; -- libc bindings -----------------------------------------------------------
(ffi/defcfn c-posix-openpt "posix_openpt" [:int] :int)
(ffi/defcfn c-grantpt "grantpt" [:int] :int)
(ffi/defcfn c-unlockpt "unlockpt" [:int] :int)
(ffi/defcfn c-ptsname-r "ptsname_r" [:int :pointer :size_t] :int)
(ffi/defcfn c-open "open" [:string :int :&] :int)
(ffi/defcfn c-close "close" [:int] :int)
(ffi/defcfn c-dup "dup" [:int] :int)
(ffi/defcfn c-dup2 "dup2" [:int :int] :int)
;; read and write can park for as long as the other end stays idle, so they are
;; :blocking: a call that isn't keeps its thread active and holds off the
;; collector, and the whole process deadlocks at the next GC (burinc/jolt#58).
;; With :blocking a collection can run before a later (ffi/errno), so errno is
;; captured in the call's own return path and each returns [result errno].
(ffi/defcfn c-read "read" [:int :pointer :size_t] :ssize_t
  {:blocking true :capture-native-error true})
(ffi/defcfn c-write "write" [:int :pointer :size_t] :ssize_t
  {:blocking true :capture-native-error true})
(ffi/defcfn c-tcgetattr "tcgetattr" [:int :pointer] :int)
(ffi/defcfn c-tcsetattr "tcsetattr" [:int :int :pointer] :int)
(ffi/defcfn c-cfmakeraw "cfmakeraw" [:pointer] :void)

;; -- platform constants ------------------------------------------------------
(def ^:private macos?
  (str/includes? (str/lower-case (or (System/getProperty "os.name") "")) "mac"))

(def ^:const O-RDWR 2)
(def ^:const O-NOCTTY (if macos? 0x20000 0x100))
(def ^:const TCSANOW 0)

;; struct termios is 60 bytes on glibc x86_64/aarch64 and 72 on macOS; a fixed
;; generous buffer is enough for capture/restore, since tcgetattr only writes
;; sizeof(struct termios) and tcsetattr only reads that much back.
(def ^:const termios-bytes 256)

;; -- fd helpers --------------------------------------------------------------
(defn close!
  "Close a file descriptor; safe to call more than once. Returns the close rc."
  [fd]
  (if (and fd (not (neg? fd)))
    (c-close fd)
    0))

(defn dup-fd
  "Duplicate a file descriptor; returns the new fd (or throws)."
  [fd]
  (let [n (c-dup fd)]
    (when (neg? n)
      (throw (ex-info "dup failed" {:fd fd :errno (ffi/errno)})))
    n))

(defn redirect!
  "dup2 src-fd onto dst-fd. Returns dst-fd."
  [src-fd dst-fd]
  (let [rc (c-dup2 src-fd dst-fd)]
    (when (neg? rc)
      (throw (ex-info "dup2 failed" {:src src-fd :dst dst-fd :errno (ffi/errno)})))
    dst-fd))

(defn redirect-stdin!
  "Make fd the process's standard input (dup2 onto fd 0)."
  [fd]
  (redirect! fd 0))

(defn read-fd
  "Read up to n bytes from fd; returns a byte-array (possibly shorter).
  Blocks its OS thread until data arrives. The collector keeps running, but a
  caller that needs other fibers to keep running should give readers a
  jolt.fibers pool of their own."
  [fd n]
  (let [p (ffi/alloc n)]
    (try
      (let [[m errno] (c-read fd p n)]
        (when (neg? m)
          (throw (ex-info "read failed" {:fd fd :errno errno})))
        (ffi/read-array p m))
      (finally (ffi/free p)))))

(defn write-fd
  "Write every octet of byte-array b to fd; returns the count written."
  [fd b]
  (let [n (alength b)
        p (ffi/alloc n)]
    (try
      (ffi/write-array p b)
      (let [[m errno] (c-write fd p n)]
        (when (neg? m)
          (throw (ex-info "write failed" {:fd fd :errno errno})))
        m)
      (finally (ffi/free p)))))

;; -- termios -----------------------------------------------------------------
(defn capture-termios
  "Read fd's current terminal settings into a byte-array snapshot."
  [fd]
  (let [p (ffi/alloc termios-bytes)]
    (try
      (let [rc (c-tcgetattr fd p)]
        (when-not (zero? rc)
          (throw (ex-info "tcgetattr failed" {:fd fd :errno (ffi/errno)})))
        (ffi/read-array p termios-bytes))
      (finally (ffi/free p)))))

(defn restore-termios!
  "Restore fd's terminal settings from a snapshot captured by capture-termios.
  Returns the tcsetattr rc."
  [fd snapshot]
  (let [p (ffi/alloc termios-bytes)]
    (try
      (ffi/write-array p snapshot)
      (let [rc (c-tcsetattr fd TCSANOW p)]
        (when-not (zero? rc)
          (throw (ex-info "tcsetattr failed" {:fd fd :errno (ffi/errno)})))
        rc)
      (finally (ffi/free p)))))

(defn make-raw!
  "Put fd's terminal into raw mode (no echo, no canonical buffering).
  Returns the PREVIOUS termios snapshot; pass it to restore-termios! to undo."
  [fd]
  (let [prev (capture-termios fd)
        p (ffi/alloc termios-bytes)]
    (try
      (ffi/write-array p prev)
      (c-cfmakeraw p)
      (let [rc (c-tcsetattr fd TCSANOW p)]
        (when-not (zero? rc)
          (throw (ex-info "tcsetattr(raw) failed" {:fd fd :errno (ffi/errno)})))
        prev)
      (finally (ffi/free p)))))

;; -- pty ---------------------------------------------------------------------
;; When several threads or processes call posix_openpt at the same moment, macOS
;; fails some of the calls with errno -6, which isn't a real errno. The next try
;; nearly always works. Any other errno, like the one for no ptys left, is real.
(def ^:private ^:const OPENPT-RACE-ERRNO -6)
(def ^:private ^:const OPENPT-RETRIES 50)

(defn- openpt! []
  (loop [retries OPENPT-RETRIES]
    (let [fd (c-posix-openpt (bit-or O-RDWR O-NOCTTY))
          errno (when (neg? fd) (ffi/errno))]
      (cond
        (nil? errno) fd
        (and (= errno OPENPT-RACE-ERRNO) (pos? retries)) (do (Thread/sleep 1)
                                                             (recur (dec retries)))
        :else (throw (ex-info "posix_openpt failed" {:errno errno}))))))

;; On Linux ptsname answers in one buffer the whole process shares, so a thread
;; could read the name of another thread's pty. ptsname_r fills our own.
(def ^:private ^:const ptsname-bytes 128)

(defn- secondary-name
  "The /dev path of the secondary end of primary."
  [primary]
  (with-open [arena (ffi/confined-arena)]
    (let [buf (ffi/alloc arena ptsname-bytes)
          rc (c-ptsname-r primary buf ptsname-bytes)]
      (when-not (zero? rc)
        ;; Linux returns the error number, macOS returns -1 and sets errno
        (throw (ex-info "ptsname_r failed" {:errno (if (pos? rc) rc (ffi/errno))})))
      (ffi/ptr->string buf))))

(defn open-pty!
  "Open a pseudo-terminal pair. Returns {:primary-fd :secondary-fd :secondary-name}.
  The secondary name is the /dev/pts/N path; close both fds with close-pty!."
  []
  (let [primary (openpt!)]
    (try
      (when-not (zero? (c-grantpt primary))
        (throw (ex-info "grantpt failed" {:errno (ffi/errno)})))
      (when-not (zero? (c-unlockpt primary))
        (throw (ex-info "unlockpt failed" {:errno (ffi/errno)})))
      (let [path (secondary-name primary)
            secondary (c-open path (bit-or O-RDWR O-NOCTTY))]
        (when (neg? secondary)
          (throw (ex-info "open(secondary) failed" {:secondary path :errno (ffi/errno)})))
        {:primary-fd primary :secondary-fd secondary :secondary-name path})
      (catch Throwable e
        (c-close primary)
        (throw e)))))

(defn close-pty!
  "Close both fds of a pty opened by open-pty!. Returns nil."
  [pty]
  (close! (:primary-fd pty))
  (close! (:secondary-fd pty))
  nil)

;; -- window size + relay -----------------------------------------------------
;; The console-relay half of dirge's pty_relay.rs: apply the host terminal size
;; to the pty, then copy bytes between the pty primary and host stdio until the
;; child exits. (The RFC 4254 ECHO handshake in dirge's relay exists because
;; its TUI owns /dev/tty in raw mode; a plain library consumer whose stdio is a
;; normal terminal does not need it, so it is deliberately not ported here.)
;; ioctl is variadic. Apple arm64 passes variadic arguments on the stack, so a
;; fixed-arity binding hands ioctl a garbage pointer there and it still returns 0.
(ffi/defcfn c-ioctl "ioctl" [:int :ulong :& :pointer] :int)

(def ^:const TIOCGWINSZ (if macos? 0x40087468 0x5413))  ; else Linux x86_64/aarch64
(def ^:const TIOCSWINSZ (if macos? 0x80087467 0x5414))

(defn get-winsize
  "Read a tty's window size via TIOCGWINSZ. Returns {:rows :cols}, or nil if
  fd is not a tty."
  [fd]
  (let [p (ffi/alloc 8)]
    (try
      (if (zero? (c-ioctl fd TIOCGWINSZ p))
        {:rows (ffi/read p :ushort 0) :cols (ffi/read p :ushort 2)}
        nil)
      (finally (ffi/free p)))))

(defn set-winsize!
  "Set a tty's window size via TIOCSWINSZ. Returns the ioctl rc (0 on success)."
  [fd rows cols]
  (let [p (ffi/alloc 8)]
    (try
      (ffi/write p :ushort rows 0)
      (ffi/write p :ushort cols 2)
      (c-ioctl fd TIOCSWINSZ p)
      (finally (ffi/free p)))))

(defn- apply-host-winsize!
  "Copy the host terminal's size (from stdin, fd 0) onto the pty primary,
  falling back to 80x24 when stdin is not a tty."
  [primary-fd]
  (let [{:keys [rows cols]} (or (get-winsize 0) {:rows 24 :cols 80})]
    (set-winsize! primary-fd rows cols)))

;; -- spawn -------------------------------------------------------------------
;; The child has to lead a new session, so that opening the secondary makes it
;; the controlling terminal. ProcessBuilder, and babashka.process over it, can't
;; ask for one. Linux has the setsid binary for that. macOS doesn't ship it, but
;; its posix_spawn takes POSIX_SPAWN_SETSID, so the child is started through
;; that and wrapped in a Process.
(ffi/defcfn c-posix-spawn "posix_spawn"
  [:pointer :string :pointer :pointer :pointer :pointer] :int)
(ffi/defcfn c-attr-init "posix_spawnattr_init" [:pointer] :int)
(ffi/defcfn c-attr-setflags "posix_spawnattr_setflags" [:pointer :short] :int)
(ffi/defcfn c-attr-setsigdefault "posix_spawnattr_setsigdefault" [:pointer :pointer] :int)
(ffi/defcfn c-attr-setsigmask "posix_spawnattr_setsigmask" [:pointer :pointer] :int)
(ffi/defcfn c-attr-destroy "posix_spawnattr_destroy" [:pointer] :int)
(ffi/defcfn c-actions-init "posix_spawn_file_actions_init" [:pointer] :int)
(ffi/defcfn c-actions-addopen "posix_spawn_file_actions_addopen"
  [:pointer :int :string :int :int] :int)
(ffi/defcfn c-actions-destroy "posix_spawn_file_actions_destroy" [:pointer] :int)
(ffi/defcfn c-waitpid "waitpid" [:int :pointer :int] :int
  {:blocking true :capture-native-error true})
(ffi/defcfn c-kill "kill" [:int :int] :int)

;; Darwin's <sys/spawn.h> and <sys/signal.h>. CLOEXEC_DEFAULT keeps every fd of
;; ours out of the child but the ones a file action opens.
(def ^:private ^:const SPAWN-FLAGS
  (bit-or 0x0004     ; POSIX_SPAWN_SETSIGDEF
          0x0008     ; POSIX_SPAWN_SETSIGMASK
          0x0400     ; POSIX_SPAWN_SETSID
          0x4000))   ; POSIX_SPAWN_CLOEXEC_DEFAULT
(def ^:private ^:const SIGPIPE-SET (bit-shift-left 1 12))
(def ^:private ^:const EINTR 4)
(def ^:private ^:const SIGKILL 9)
(def ^:private ^:const SIGTERM 15)

(defn- string-array
  "A NULL-terminated char*[] of strs, owned by arena."
  [arena strs]
  (let [size (ffi/sizeof :pointer)
        p (ffi/alloc arena (* size (inc (count strs))))]
    (dorun (map-indexed #(ffi/write p :pointer (ffi/string->ptr arena %2) (* size %1)) strs))
    p))

(defn- check-spawn! [call rc]
  (when-not (zero? rc)
    (throw (ex-info (str call " failed") {:errno rc}))))

(defn- posix-spawn-session!
  "Start argv, whose first element is an absolute path, as the leader of a new
  session with stdio on /dev/null. macOS only. Returns the pid."
  [argv]
  (with-open [arena (ffi/confined-arena)]
    (let [attr (ffi/alloc arena :pointer)      ; both are one pointer on Darwin
          actions (ffi/alloc arena :pointer)
          sigset (ffi/alloc arena :uint)
          pid (ffi/alloc arena :int)
          ;; JOLT_PWD is a message to this process, and ProcessBuilder drops it too
          env (map (fn [[k v]] (str k "=" v)) (dissoc (into {} (System/getenv)) "JOLT_PWD"))]
      (check-spawn! "posix_spawnattr_init" (c-attr-init attr))
      (try
        (check-spawn! "posix_spawn_file_actions_init" (c-actions-init actions))
        (try
          ;; an empty mask, and SIGPIPE back to its default: jolt blocks and
          ;; ignores signals that a child would otherwise inherit
          (check-spawn! "posix_spawnattr_setsigmask" (c-attr-setsigmask attr sigset))
          (ffi/write sigset :uint SIGPIPE-SET)
          (check-spawn! "posix_spawnattr_setsigdefault" (c-attr-setsigdefault attr sigset))
          (check-spawn! "posix_spawnattr_setflags" (c-attr-setflags attr SPAWN-FLAGS))
          (doseq [fd [0 1 2]]
            (check-spawn! "posix_spawn_file_actions_addopen"
                          (c-actions-addopen actions fd "/dev/null" O-RDWR 0)))
          (check-spawn! "posix_spawn"
                        (c-posix-spawn pid (first argv) actions attr
                                       (string-array arena argv) (string-array arena env)))
          (ffi/read pid :int)
          (finally (c-actions-destroy actions)))
        (finally (c-attr-destroy attr))))))

(defn- wait-exit
  "Block until pid exits and reap it. Returns its exit status, 128 + n for a
  child that signal n killed, or -1 if something else reaped it first."
  [pid]
  (with-open [arena (ffi/confined-arena)]
    (let [status (ffi/alloc arena :int)]
      (loop []
        (let [[rc errno] (c-waitpid pid status 0)]
          (cond
            (= rc pid) (let [st (ffi/read status :int)
                             sig (bit-and st 0x7f)]
                         (if (zero? sig)
                           (bit-and (bit-shift-right st 8) 0xff)
                           (+ 128 sig)))
            (= errno EINTR) (recur)
            :else -1))))))

(defn- pid->process
  "A java.lang.Process over a child of ours. Its streams are empty, since the
  child's stdio is on the pty."
  [pid]
  (let [status (promise)
        exited (java.util.concurrent.CompletableFuture.)
        signal! (fn [sig] (when-not (realized? status) (c-kill pid sig)))
        no-input (java.io.ByteArrayInputStream. (byte-array 0))
        process (proxy [java.lang.Process] []
                  (waitFor
                    ([] @status)
                    ([n unit] (not= ::timeout (deref status (.toMillis unit n) ::timeout))))
                  (exitValue []
                    (if (realized? status)
                      @status
                      (throw (IllegalThreadStateException. "process has not exited"))))
                  (isAlive [] (not (realized? status)))
                  (pid [] pid)
                  (toHandle [] (.get (java.lang.ProcessHandle/of pid)))
                  (onExit [] exited)
                  (supportsNormalTermination [] true)
                  (destroy [] (signal! SIGTERM) nil)
                  (destroyForcibly [] (signal! SIGKILL) this)
                  (getInputStream [] no-input)
                  (getErrorStream [] no-input)
                  (getOutputStream [] (java.io.ByteArrayOutputStream.)))]
    ;; A thread of its own reaps the child whether or not anyone waits for it.
    ;; It's a daemon so a child that's still running doesn't keep jolt alive.
    (doto (Thread. (fn []
                     (deliver status (wait-exit pid))
                     (.complete exited process)))
      (.setDaemon true)
      (.start))
    process))

(defn spawn-secondary!
  "Spawn argv with stdin/stdout/stderr attached to the pty secondary, as a
  session leader so the secondary becomes its controlling terminal. Returns the
  Process. Pair with relay!."
  [pty argv]
  (let [name (:secondary-name pty)
        ;; open the secondary once, read-write, as a login shell's fds are:
        ;; programs like tmux write to fd 0
        wrapper (str "exec \"$@\" 0<>" name " 1>&0 2>&0")
        args (concat ["-c" wrapper "sh"] (map str argv))]
    (if macos?
      (pid->process (posix-spawn-session! (cons "/bin/sh" args)))
      (.start (ProcessBuilder. (into-array String (concat ["setsid" "sh"] args)))))))

(defn- relay-read-loop! [fd out]
  (try
    (loop []
      (let [b (read-fd fd 4096)]
        (if (zero? (alength b))
          :eof
          (do (.write out b) (.flush out) (recur)))))
    (catch Throwable _ :eof)))

(defn relay!
  "Relay bytes between the pty primary and host stdio until child exits.
  Applies the host terminal size first. Returns the child's exit status.
  child must have been spawned by spawn-secondary!."
  [pty child]
  (let [master (:primary-fd pty)
        done (atom false)
        m2s (future (relay-read-loop! master System/out))
        s2m (future
              (loop []
                (when-not @done
                  (let [avail (.available System/in)]
                    (if (pos? avail)
                      (let [buf (byte-array (min avail 4096))
                            n (.read System/in buf)]
                        (when (pos? n)
                          (let [chunk (if (= n (alength buf))
                                        buf
                                        (let [c (byte-array n)]
                                          (System/arraycopy buf 0 c 0 n)
                                          c))]
                            (write-fd master chunk))))
                      (Thread/sleep 50))
                    (recur)))))
        code (.waitFor child)]
    (reset! done true)
    (close! master)                       ; unblock the primary reader
    (try (deref m2s 2000 nil) (catch Throwable _ nil))
    (try (deref s2m 2000 nil) (catch Throwable _ nil))
    code))
