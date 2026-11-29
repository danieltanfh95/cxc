#!/usr/bin/env bb
;; cxc-repl — client for the in-binary REPL socket.
;;
;; Every cxc binary opens a REPL socket at startup by default (S0,
;; 2026-11-28). Path resolution matches the runtime:
;;   1. $XDG_RUNTIME_DIR/cxc-repl-<pid>.sock
;;   2. ~/.cache/cxc/cxc-repl-<pid>.sock
;;   3. /tmp/cxc-repl-<pid>.sock         (pre-S0 binaries + backcompat)
;;
;; Protocol:
;;   ping
;;   atoms
;;   read <atom-id> <obs-or-field-name>
;;   send <atom-id> <selector>
;;   chaos <rate>            ; needs CXC_REPL_CHAOS=1 in the binary's env
;;   swap  <class> <sel> <dylib> <symbol>
;;   swap_batch <class> <dylib> <sel1> <sym1> <sel2> <sym2> ...
;;
;; Usage:
;;   cxc-repl <pid> <op> [args...]     ; one-shot by pid
;;   cxc-repl <pid>                    ; interactive — reads stdin lines
;;   cxc-repl auto <op> [args...]      ; picks the newest cxc-repl-*.sock
;;
;; Examples:
;;   ./my-binary &                     ; REPL opens on default path
;;   cxc-repl $! ping
;;   cxc-repl $! atoms
;;   cxc-repl auto read 0x104936060 n
;;   cxc-repl auto send 0x104936060 bump
;;   cxc-repl auto chaos 0.1           ; requires CXC_REPL_CHAOS=1 at launch
;;
;; Return: the socket response on stdout, exit 0. Error on stderr with
;; exit 1 for missing socket / connection failure.

(require '[babashka.fs :as fs]
         '[clojure.string :as str])

(import [java.net UnixDomainSocketAddress StandardProtocolFamily]
        [java.nio.channels SocketChannel]
        [java.nio ByteBuffer]
        [java.nio.charset StandardCharsets])

(defn- candidate-socket-dirs
  "Return the base directories to search for cxc REPL sockets, in
   the same resolution order the runtime uses (S0, 2026-11-28):
     1. $XDG_RUNTIME_DIR
     2. $HOME/.cache/cxc
     3. /tmp  (pre-S0 binaries, kept for backcompat)"
  []
  (->> [(System/getenv "XDG_RUNTIME_DIR")
        (when-let [home (System/getenv "HOME")]
          (str home "/.cache/cxc"))
        "/tmp"]
       (remove nil?)
       distinct
       (filter #(.isDirectory (java.io.File. ^String %)))))

(defn- resolve-sock-path [pid]
  (cond
    (= pid "auto")
    ;; fs/glob skips sockets on some platforms. Walk each candidate
    ;; directory with the plain File API and pick the newest hit.
    (->> (candidate-socket-dirs)
         (mapcat (fn [dir]
                   (->> (fs/list-dir dir)
                        (filter #(re-matches
                                   #"cxc-repl-\d+\.sock"
                                   (str (fs/file-name %)))))))
         (sort-by #(.toMillis ^java.nio.file.attribute.FileTime
                              (fs/last-modified-time %)))
         last
         str)

    (re-matches #"\d+" pid)
    ;; Try each candidate directory for a socket with this pid; return
    ;; the first that exists. Falls through to the legacy /tmp path
    ;; as the last candidate when neither XDG nor cache dir has it.
    (or (some (fn [dir]
                (let [p (str dir "/cxc-repl-" pid ".sock")]
                  (when (fs/exists? p) p)))
              (candidate-socket-dirs))
        (str "/tmp/cxc-repl-" pid ".sock"))

    :else
    pid))

(defn- send-op [sock-path op args]
  (let [msg (if (seq args)
              (str op " " (str/join " " args) "\n")
              (str op "\n"))
        addr (UnixDomainSocketAddress/of sock-path)
        ch   (SocketChannel/open StandardProtocolFamily/UNIX)]
    (try
      (.connect ch addr)
      (.write ch (ByteBuffer/wrap (.getBytes msg StandardCharsets/UTF_8)))
      (.shutdownOutput ch)
      (let [buf (ByteBuffer/allocate 65536)
            sb  (StringBuilder.)]
        (loop []
          (.clear buf)
          (let [n (.read ch buf)]
            (when (pos? n)
              (.flip buf)
              (.append sb
                       (String. (.array buf) 0 (.limit buf)
                                StandardCharsets/UTF_8))
              (recur))))
        (str/trim-newline (.toString sb)))
      (finally (.close ch)))))

(defn- die! [msg]
  (binding [*out* *err*] (println msg))
  (System/exit 1))

(let [[pid op & args] *command-line-args*]
  (when-not pid
    (die! (str "usage: cxc-repl <pid|auto|/path/to/sock> <op> [args...]\n"
               "       cxc-repl <pid|auto|/path>                    (interactive)")))
  (let [sock-path (resolve-sock-path pid)]
    (when (or (nil? sock-path) (str/blank? sock-path))
      (die! (str "no cxc-repl socket found for " pid
                 " (is the binary running with CXC_REPL=1?)")))
    (when-not (fs/exists? sock-path)
      (die! (str "socket missing: " sock-path)))
    (if op
      (println (send-op sock-path op args))
      (do
        (println (str "cxc-repl connected: " sock-path "  (ctrl-d to exit)"))
        (loop []
          (print "cxc> ") (flush)
          (when-let [line (read-line)]
            (when (seq (str/trim line))
              (let [[o & as] (str/split (str/trim line) #"\s+")]
                (try
                  (println (send-op sock-path o as))
                  (catch Exception e
                    (binding [*out* *err*]
                      (println (str "error: " (.getMessage e))))))))
            (recur)))))))
