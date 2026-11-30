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
;;   browse                   ; show every class + arm in the program
;;                            ; (whole-program tree from shape sidecar)
;;   eval <atom-id> <expr>    ; evaluate arithmetic / comparison expr against
;;                            ; the atom's field env (reads over server `read`)
;;   redef <src.cxc> <Cls> <sel>
;;                            ; rebuild the named method's IMP via
;;                            ; `cxc hot-reload` and hot-swap it in the
;;                            ; running binary via the server `swap` op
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

(defn- browse-lookup [shape]
  (if-not shape
    "error: shape sidecar not found next to binary (did the binary get built by this cxc?)"
    (let [atoms (:atoms shape)
          main  (:main_atom shape)
          header (str "program: " (:source shape)
                      "  (main = " main ")")
          rendered (map format-class-doc atoms)
          marked   (map (fn [cls block]
                          (if (= (:name cls) main)
                            (str block "\n  [main atom]")
                            block))
                        atoms rendered)]
      (str/join "\n\n" (cons header marked)))))

(defn- help-text []
  (str/join
    "\n"
    ["Trace capability — cxc-repl is a live view onto the TRACE,"
     "the run-time artefact of a cxc program. See"
     "docs/design/trace-as-runtime-artifact.md for the framing."
     ""
     "query(trace-frontier) — peek at the current state:"
     "  ping                              ; protocol liveness"
     "  atoms                             ; list live atoms"
     "  read <atom-id> <name>             ; one field / observation"
     "  inspect <atom-id>                 ; phase + all field values"
     "  restarts <atom-id>                ; restart arms for atom"
     "  last_error <atom-id>              ; last F48-caught exception"
     "  eval <atom-id> <expr>             ; arith / cmp over fields (client)"
     ""
     "append(trace, event) — perturb the running program:"
     "  send <atom-id> <sel>              ; async send, no args"
     "  send-typed <atom-id> <sel> <json> ; typed send, JSON args"
     "  restart <atom-id> <arm-tag>       ; validated restart via rrm"
     "  chaos <rate>                      ; drop fraction of sends"
     "  swap  <cls> <sel> <lib> <sym>     ; hot-swap one IMP"
     "  redef <src.cxc> <Cls> <sel>       ; compile + swap (client)"
     ""
     "trace-recording control (append side, no event):"
     "  set_pause_on_raise <0|1>          ; toggle F48 pause-on-raise"
     "  pause <atom-id>                   ; suspend atom's own_queue"
     "  resume <atom-id>                  ; resume atom's own_queue"
     ""
     "shape (edit-time, from shape sidecar — not trace):"
     "  doc <Class>                       ; class layout"
     "  doc <Class>.<selector>            ; one arm's guard + source line"
     "  browse                            ; whole-program tree"
     "  reflection <q> [cls]              ; names queries"
     ""
     "session:"
     "  *e <atom-id>                      ; alias for last_error"
     "  help                              ; this message"
     "  quit                              ; exit"]))

;; -------------------------------------------------------------------
;; REPL #1 (2026-11-30) — expression evaluator over an atom's fields.
;; Client-side mini-Pratt parser + tree-walking interp. Field refs are
;; resolved against the server `read` op, cached per eval call so a
;; repeated `n` reads the atom's current n once. No side-effecting
;; exprs (send/restart stay as explicit ops). Keeps the binary unchanged.
;; -------------------------------------------------------------------

(defn- lex-expr
  "Tokenize an expression string into a vec of `[kind value]`.
   kinds: :num :str :ident :op :lparen :rparen :end. Operators are
   returned as a single token even for 2-char glyphs."
  [^String s]
  (let [two-char #{"<=" ">=" "==" "!=" "&&" "||"}
        one-char #{\+ \- \* \/ \% \< \> \! \( \)}]
    (loop [i 0 out []]
      (cond
        (>= i (count s))
        (conj out [:end nil])

        (Character/isWhitespace ^char (.charAt s i))
        (recur (inc i) out)

        (and (< (+ i 1) (count s))
             (two-char (subs s i (+ i 2))))
        (recur (+ i 2) (conj out [:op (subs s i (+ i 2))]))

        (= \( (.charAt s i)) (recur (inc i) (conj out [:lparen "("]))
        (= \) (.charAt s i)) (recur (inc i) (conj out [:rparen ")"]))
        (one-char (.charAt s i))
        (recur (inc i) (conj out [:op (str (.charAt s i))]))

        (Character/isDigit ^char (.charAt s i))
        (let [j (loop [j i]
                  (if (and (< j (count s))
                           (Character/isDigit ^char (.charAt s j)))
                    (recur (inc j))
                    j))]
          (recur j (conj out [:num (parse-long (subs s i j))])))

        (= \" (.charAt s i))
        (let [j (loop [j (inc i)]
                  (cond
                    (>= j (count s))
                    (throw (ex-info "unterminated string" {:pos i}))
                    (= \" (.charAt s j)) j
                    :else (recur (inc j))))]
          (recur (inc j) (conj out [:str (subs s (inc i) j)])))

        (or (Character/isLetter ^char (.charAt s i))
            (= \_ (.charAt s i)))
        (let [j (loop [j i]
                  (if (and (< j (count s))
                           (or (Character/isLetterOrDigit ^char (.charAt s j))
                               (= \_ (.charAt s j))))
                    (recur (inc j))
                    j))
              w (subs s i j)]
          (cond
            (= w "true")  (recur j (conj out [:num 1]))
            (= w "false") (recur j (conj out [:num 0]))
            :else         (recur j (conj out [:ident w]))))

        :else
        (throw (ex-info (str "unexpected char at pos " i ": " (.charAt s i))
                        {:pos i}))))))

(def ^:private precedence
  {"||" 1, "&&" 2,
   "==" 3, "!=" 3, "<" 4, ">" 4, "<=" 4, ">=" 4,
   "+"  5, "-"  5,
   "*"  6, "/"  6, "%" 6})

(defn- parse-expr
  "Pratt parser → AST. AST nodes:
     [:lit v]
     [:str s]
     [:ref name]
     [:bin op lhs rhs]
     [:neg x]
     [:not x]"
  [tokens]
  (let [pos (atom 0)
        peek* (fn [] (nth tokens @pos))
        advance (fn [] (let [t (nth tokens @pos)] (swap! pos inc) t))
        expect (fn [kind]
                 (let [[k v] (peek*)]
                   (if (= k kind)
                     (advance)
                     (throw (ex-info (str "expected " kind ", got " k " " v)
                                     {:pos @pos})))))]
    (letfn [(parse-primary []
              (let [[k v] (peek*)]
                (cond
                  (= k :num)    (do (advance) [:lit v])
                  (= k :str)    (do (advance) [:str v])
                  (= k :ident)  (do (advance) [:ref v])
                  (= k :lparen) (do (advance)
                                    (let [e (parse-or)]
                                      (expect :rparen)
                                      e))
                  (and (= k :op) (= v "-"))
                  (do (advance) [:neg (parse-unary)])

                  (and (= k :op) (= v "!"))
                  (do (advance) [:not (parse-unary)])

                  :else
                  (throw (ex-info (str "unexpected token: " k " " v)
                                  {:pos @pos})))))
            (parse-unary [] (parse-primary))
            (parse-bin [min-prec]
              (loop [lhs (parse-unary)]
                (let [[k v] (peek*)
                      p    (when (= k :op) (precedence v))]
                  (if (or (nil? p) (< p min-prec))
                    lhs
                    (do (advance)
                        (let [rhs (parse-bin (inc p))]
                          (recur [:bin v lhs rhs])))))))
            (parse-or [] (parse-bin 1))]
      (let [ast (parse-or)]
        (when (not= :end (first (peek*)))
          (throw (ex-info (str "trailing tokens after expression: "
                               (vec (drop @pos tokens)))
                          {:pos @pos})))
        ast))))

(defn- read-field
  "Call the server `read` op to get an atom's field value. Returns the
   raw response string; attempts a long/double parse for numeric ops."
  [sock-path atom-id field]
  (let [raw (send-op sock-path "read" [atom-id field])]
    (cond
      (and (not (str/blank? raw))
           (re-matches #"-?\d+" raw))
      (parse-long raw)

      (re-matches #"-?\d+(?:\.\d+)?" raw)
      (parse-double raw)

      :else raw)))

(defn- as-truthy [x]
  (cond
    (number? x)  (not (zero? x))
    (boolean? x) x
    (string? x)  (not (str/blank? x))
    :else        (some? x)))

(defn- as-num [x op]
  (cond
    (number? x)  x
    (boolean? x) (if x 1 0)
    :else (throw (ex-info (str "non-numeric operand for " op ": " x) {}))))

(defn- eval-ast [ast sock-path atom-id cache]
  (case (first ast)
    :lit (second ast)
    :str (second ast)
    :ref (let [field (second ast)]
           (if-let [c (get @cache field)] c
             (let [v (read-field sock-path atom-id field)]
               (swap! cache assoc field v)
               v)))
    :neg (- (as-num (eval-ast (second ast) sock-path atom-id cache) "-"))
    :not (if (as-truthy (eval-ast (second ast) sock-path atom-id cache)) 0 1)
    :bin (let [[_ op lhs rhs] ast
               a (eval-ast lhs sock-path atom-id cache)
               b-lazy (delay (eval-ast rhs sock-path atom-id cache))]
           (case op
             "&&" (if (as-truthy a) (if (as-truthy @b-lazy) 1 0) 0)
             "||" (if (as-truthy a) 1 (if (as-truthy @b-lazy) 1 0))
             "==" (if (= a @b-lazy) 1 0)
             "!=" (if (not= a @b-lazy) 1 0)
             "<"  (if (< (as-num a op) (as-num @b-lazy op)) 1 0)
             ">"  (if (> (as-num a op) (as-num @b-lazy op)) 1 0)
             "<=" (if (<= (as-num a op) (as-num @b-lazy op)) 1 0)
             ">=" (if (>= (as-num a op) (as-num @b-lazy op)) 1 0)
             "+"  (if (or (string? a) (string? @b-lazy))
                    (str a @b-lazy)
                    (+ (as-num a op) (as-num @b-lazy op)))
             "-"  (- (as-num a op) (as-num @b-lazy op))
             "*"  (* (as-num a op) (as-num @b-lazy op))
             "/"  (let [b (as-num @b-lazy op)]
                    (if (zero? b)
                      (throw (ex-info "divide by zero" {}))
                      (if (and (integer? a) (integer? b)) (quot a b) (/ a b))))
             "%"  (mod (as-num a op) (as-num @b-lazy op))))))

(defn- eval-expr [sock-path atom-id expr-str]
  (try
    (let [toks (lex-expr expr-str)
          ast  (parse-expr toks)
          r    (eval-ast ast sock-path atom-id (atom {}))]
      (cond
        (string? r) r
        :else       (str r)))
    (catch Exception e
      (str "error: " (.getMessage e)))))

;; -------------------------------------------------------------------
;; REPL #5 (2026-11-30) — redef: rebuild one method's IMP + hot-swap.
;; Wires existing `cxc hot-reload` (compiles a delta dylib from a full
;; cxc source file) to the server-side `swap` op. The user edits the
;; source in their own editor, then issues `redef` to compile + swap.
;; Keeps the REPL small — no in-REPL cxc parser needed.
;; -------------------------------------------------------------------

(defn- sanitize-sel
  "Match cxc.delta-emit/sanitize-sel: `foo:bar:` → `foo_bar_`."
  [sel]
  (str/replace sel #"[^A-Za-z0-9_]" "_"))

(defn- hotreload-symbol [cls-name sel-name]
  (str "cxc_hotreload_" cls-name "_" (sanitize-sel sel-name)))

(defn- do-redef [sock-path src-path cls-name sel-name body-file]
  (cond
    (not (fs/exists? src-path))
    (str "error: source file not found: " src-path)

    (and body-file (not (fs/exists? body-file)))
    (str "error: body file not found: " body-file)

    :else
    (let [tmp-dir (str (System/getProperty "java.io.tmpdir")
                       "/cxc-redef-" (System/currentTimeMillis))]
      (fs/create-dir tmp-dir)
      (let [cmd (cond-> ["cxc" "hot-reload" src-path cls-name sel-name tmp-dir]
                  body-file (into ["--body-file" body-file]))
            res (apply p/sh cmd)
            stdout (-> (:out res) str/trim-newline)
            stderr (-> (:err res) str/trim-newline)]
        (if (zero? (:exit res))
          (let [dylib-path (last (str/split-lines stdout))
                sym (hotreload-symbol cls-name sel-name)
                swap-resp (send-op sock-path "swap" [cls-name sel-name dylib-path sym])]
            (str "swapped: " cls-name "." sel-name
                 "\n  dylib: " dylib-path
                 "\n  sym:   " sym
                 "\n  resp:  " swap-resp))
          (str "error: cxc hot-reload exit " (:exit res)
               "\n" stderr))))))

(defn- handle-client-op [op args sock-path]
  (case op
    ("help" "?")          (help-text)
    ("quit" "exit" "q")   ::quit
    "doc"                 (if-let [target (first args)]
                            (doc-lookup (find-shape sock-path) target)
                            "usage: doc <Class> OR doc <Class>.<selector>")
    "browse"              (browse-lookup (find-shape sock-path))
    "eval"                (if (< (count args) 2)
                            "usage: eval <atom-id> <expr>"
                            (eval-expr sock-path (first args)
                                       (str/join " " (rest args))))
    "redef"               (let [[bf+ bf-val+] (split-with
                                                  (complement #{"--body-file"})
                                                  args)
                                body-file (second bf-val+)
                                positional (vec
                                             (concat bf+ (drop 2 bf-val+)))]
                            (if (< (count positional) 3)
                              (str "usage: redef <src.cxc> <Class> <selector>"
                                   " [--body-file <body.c>]")
                              (do-redef sock-path
                                        (nth positional 0)
                                        (nth positional 1)
                                        (nth positional 2)
                                        body-file)))
    nil))

(defn- client-side? [op]
  (contains? #{"help" "?" "quit" "exit" "q" "doc" "browse" "eval" "redef"} op))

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
