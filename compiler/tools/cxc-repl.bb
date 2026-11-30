#!/usr/bin/env bb
;; cxc-repl — client for the in-binary REPL socket.
;;
;; Every cxc binary opens a REPL socket at startup by default (S0,
;; 2026-11-28). Path resolution matches the runtime:
;;   1. $XDG_RUNTIME_DIR/cxc-repl-<pid>.sock
;;   2. ~/.cache/cxc/cxc-repl-<pid>.sock
;;   3. /tmp/cxc-repl-<pid>.sock         (pre-S0 binaries + backcompat)
;;
;; Server protocol (one op per line, newline-terminated):
;;   ping
;;   atoms
;;   read <atom-id> <obs-or-field-name>
;;   send <atom-id> <selector>
;;   send-typed <atom-id> <selector> <json-args>
;;   restart <atom-id> <arm-tag>
;;   restarts <atom-id>
;;   inspect <atom-id>
;;   chaos <rate>            ; needs CXC_REPL_CHAOS=1 in the binary's env
;;   swap  <class> <sel> <dylib> <symbol>
;;   swap_batch <class> <dylib> <sel1> <sym1> <sel2> <sym2> ...
;;   reflection <class-names|class-field-names|class-method-names|class-phase-names> [cls]
;;
;; Client-side ops (resolved locally, no socket traffic):
;;   doc <Class>              ; show class layout from the shape sidecar
;;   doc <Class>.<selector>   ; show one arm's guard / arity / source line
;;   help                     ; this message
;;
;; Usage:
;;   cxc-repl <pid> <op> [args...]     ; one-shot by pid
;;   cxc-repl <pid>                    ; interactive — reads stdin lines
;;   cxc-repl auto <op> [args...]      ; picks the newest cxc-repl-*.sock
;;
;; Readline: run through the `cxc-repl` shell wrapper in bin/ for
;; rlwrap-backed line editing + history + tab completion. Direct
;; `bb cxc-repl.bb` works but gives you no editing.
;;
;; Examples:
;;   ./my-binary &                     ; REPL opens on default path
;;   cxc-repl $! ping
;;   cxc-repl $! atoms
;;   cxc-repl auto read 0x104936060 n
;;   cxc-repl auto send 0x104936060 bump
;;   cxc-repl auto doc Counter
;;   cxc-repl auto doc Counter.bump
;;   cxc-repl auto chaos 0.1           ; requires CXC_REPL_CHAOS=1 at launch

(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[clojure.string :as str]
         '[cheshire.core :as json])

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
    (or (some (fn [dir]
                (let [p (str dir "/cxc-repl-" pid ".sock")]
                  (when (fs/exists? p) p)))
              (candidate-socket-dirs))
        (str "/tmp/cxc-repl-" pid ".sock"))

    :else
    pid))

(defn- pid-from-sock [sock-path]
  (when sock-path
    (when-let [m (re-matches #".*cxc-repl-(\d+)\.sock$" sock-path)]
      (parse-long (nth m 1)))))

(defn- binary-path-for-pid [pid]
  (when pid
    (try
      (let [res (p/sh ["ps" "-p" (str pid) "-o" "comm="])]
        (when (zero? (:exit res))
          (-> (:out res) str/trim)))
      (catch Exception _ nil))))

(defn- shape-sidecar-for-binary [bin-path]
  (when (and bin-path (fs/exists? bin-path))
    (let [p (str bin-path ".shape.json")]
      (when (fs/exists? p)
        (try (json/parse-string (slurp p) true)
             (catch Exception _ nil))))))

(defn- find-shape [sock-path]
  (some-> sock-path pid-from-sock binary-path-for-pid shape-sidecar-for-binary))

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

(defn- format-arm [arm]
  (let [guard (if (:has_guard arm) " |: <guard>" "")
        params (str/join ", " (map :name (:params arm)))
        param-tail (if (seq params) (str "(" params ")") "")
        head (if (:msg arm)
               (format "%s%s: %s -> %s"
                       (:msg arm) param-tail (:from arm) (:to arm))
               (format "%s -> %s" (:from arm) (:to arm)))]
    (format "  %s%s (line %d)" head guard (:line arm))))

(defn- format-class-doc [cls]
  (let [fields (:fields cls)
        phases (:phases cls)
        trans  (:transitions cls)
        obs    (:observations cls)]
    (str/join
      "\n"
      (cond-> []
        :always   (conj (str "class " (:name cls)))
        :always   (conj (str "  phases: " (str/join " -> " phases)
                             " (initial: " (:initial_phase cls) ")"))
        (seq fields)
        (conj (str "  fields:\n"
                   (str/join "\n"
                             (map #(str "    " (:name %) ": " (:type %))
                                  fields))))
        (seq obs)
        (conj (str "  observations:\n"
                   (str/join "\n"
                             (map #(str "    " (:name %))
                                  obs))))
        (seq trans)
        (conj (str "  transitions:\n"
                   (str/join "\n" (map format-arm trans))))))))

(defn- doc-lookup [shape target]
  (if-not shape
    "error: shape sidecar not found next to binary (did the binary get built by this cxc?)"
    (let [[cls-name sel] (str/split target #"\." 2)
          cls (some #(when (= (:name %) cls-name) %) (:atoms shape))]
      (cond
        (nil? cls)
        (str "error: no class named " cls-name
             " (known: " (str/join ", " (map :name (:atoms shape))) ")")

        (nil? sel)
        (format-class-doc cls)

        :else
        (let [hit (filter #(= (:msg %) sel) (:transitions cls))]
          (if (empty? hit)
            (str "error: no arm named " sel " on " cls-name)
            (str/join "\n"
                      (cons (str cls-name "." sel ":")
                            (map format-arm hit)))))))))

(defn- help-text []
  (str/join
    "\n"
    ["server ops:"
     "  ping                              ; liveness check"
     "  atoms                             ; list live atoms"
     "  read <atom-id> <name>             ; read field / observation"
     "  send <atom-id> <sel>              ; async send, no args"
     "  send-typed <atom-id> <sel> <json> ; typed send, args as JSON array"
     "  restart <atom-id> <arm-tag>       ; validated restart via rrm table"
     "  restarts <atom-id>                ; list restart arms for atom"
     "  inspect <atom-id>                 ; phase + all field values"
     "  last_error <atom-id>              ; snapshot of F48-caught exception"
     "  chaos <rate>                      ; drop fraction of async sends"
     "  swap  <cls> <sel> <lib> <sym>     ; hot-swap one method IMP"
     "  reflection <q> [cls]              ; names queries"
     ""
     "client ops:"
     "  doc <Class>                       ; class layout from shape sidecar"
     "  doc <Class>.<selector>            ; one arm's guard + source line"
     "  *e <atom-id>                      ; alias for last_error"
     "  help                              ; this message"
     "  quit                              ; exit"]))

(defn- handle-client-op [op args sock-path]
  (case op
    ("help" "?")          (help-text)
    ("quit" "exit" "q")   ::quit
    "doc"                 (if-let [target (first args)]
                            (doc-lookup (find-shape sock-path) target)
                            "usage: doc <Class> OR doc <Class>.<selector>")
    nil))

(defn- client-side? [op]
  (contains? #{"help" "?" "quit" "exit" "q" "doc"} op))

(defn- normalize-op
  "Rewrite a few client-facing aliases to canonical server op names."
  [op]
  (case op
    "*e"         "last_error"
    "last-error" "last_error"
    op))

(defn- dispatch-line [sock-path op args]
  (let [op (normalize-op op)]
    (if (client-side? op)
      (handle-client-op op args sock-path)
      (send-op sock-path op args))))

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
      (let [r (dispatch-line sock-path op args)]
        (when-not (= r ::quit) (println r)))
      (do
        (println (str "cxc-repl connected: " sock-path "  (help / quit / ctrl-d)"))
        (loop []
          (print "cxc> ") (flush)
          (when-let [line (read-line)]
            (when (seq (str/trim line))
              (let [[o & as] (str/split (str/trim line) #"\s+")]
                (try
                  (let [r (dispatch-line sock-path o as)]
                    (cond
                      (= r ::quit) (System/exit 0)
                      (some? r)    (println r)))
                  (catch Exception e
                    (binding [*out* *err*]
                      (println (str "error: " (.getMessage e))))))))
            (recur)))))))
