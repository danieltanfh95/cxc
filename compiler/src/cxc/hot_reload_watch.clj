(ns cxc.hot-reload-watch
  "S2c 2026-11-30 — `cxc hot-reload-watch <source.cxc> <class>
   <selector> <pid> --body-file <body.c>`.

   Watches the body file, rebuilds the delta dylib on every change,
   connects to the running binary's REPL socket, and sends `:swap`.
   One-method MVP; the multi-method orchestrator (AST diff between
   compiles) lands with the full S2c once body auto-extraction (S2a-v3)
   is in.

   Socket path resolution matches `compiler/tools/cxc-repl.bb`:
   `$XDG_RUNTIME_DIR/cxc-repl-<pid>.sock`, falling back to
   `~/.cache/cxc/cxc-repl-<pid>.sock`, then `/tmp/cxc-repl-<pid>.sock`.

   Exit vocabulary: 0 clean stop (SIGINT), 1 setup error, 2 bad usage."
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.string :as str]
            [cxc.delta-emit :as delta-emit]
            [cxc.hot-reload :as hot-reload])
  (:import [java.net StandardProtocolFamily UnixDomainSocketAddress]
           [java.nio.channels SocketChannel]
           [java.nio ByteBuffer]
           [java.nio.file Paths FileSystems StandardWatchEventKinds
            WatchEvent WatchKey Path WatchService]))

(set! *warn-on-reflection* true)

(defn- usage []
  (println "Usage: cxc hot-reload-watch <source.cxc> <class> <selector> <pid>")
  (println "                             --body-file <body.c> [--out-dir <dir>]")
  (println "")
  (println "Watches the body file, rebuilds the delta on every change,")
  (println "sends `:swap <class> <selector> <dylib> <symbol>` to the")
  (println "REPL socket for <pid>.  Blocks until SIGINT.")
  (println "")
  (println "Resolves the REPL socket under $XDG_RUNTIME_DIR, then")
  (println "~/.cache/cxc, then /tmp — matches the cxc-repl.bb client."))

(defn- parse-args [args]
  (loop [acc [] bf nil od nil [x & more] args]
    (cond
      (nil? x) {:positional acc :body-file bf :out-dir od}
      (= x "--body-file") (recur acc (first more) od (rest more))
      (= x "--out-dir")   (recur acc bf (first more) (rest more))
      :else (recur (conj acc x) bf od more))))

(defn- socket-candidates [pid]
  (keep identity
        [(when-let [xdg (System/getenv "XDG_RUNTIME_DIR")]
           (str xdg "/cxc-repl-" pid ".sock"))
         (str (System/getProperty "user.home") "/.cache/cxc/cxc-repl-" pid ".sock")
         (str "/tmp/cxc-repl-" pid ".sock")]))

(defn- resolve-sock [pid]
  (first (filter #(.exists (io/file ^String %)) (socket-candidates pid))))

(defn- open-repl [^String sock-path]
  (let [addr (UnixDomainSocketAddress/of sock-path)
        ch   (SocketChannel/open StandardProtocolFamily/UNIX)]
    (.connect ch addr)
    ch))

(defn- send-line!
  "One request, one response.  Writes `req\\n`, reads until `\\n`."
  [^String sock-path ^String req]
  (let [^SocketChannel ch (open-repl sock-path)]
    (try
      (let [out-bytes (.getBytes (str req "\n") "UTF-8")]
        (.write ch (ByteBuffer/wrap out-bytes)))
      (let [buf (ByteBuffer/allocate 65536)
            out (java.io.ByteArrayOutputStream.)]
        (loop []
          (.clear buf)
          (let [n (.read ch buf)]
            (if (or (neg? n) (zero? n))
              (.toString out "UTF-8")
              (do (.flip buf)
                  (let [ba (byte-array (.remaining buf))]
                    (.get buf ba)
                    (.write out ba 0 (alength ba)))
                  (if (some #(= (int \newline) (int %))
                            (.toByteArray out))
                    (str/trim-newline (.toString out "UTF-8"))
                    (recur)))))))
      (finally (.close ch)))))

(defn- build-and-swap!
  "Compile the delta for the current body file, send :swap to the REPL.
   Returns {:ok? :dylib :repl-resp :error}."
  [source-path cls sel pid body-file out-dir sock-path]
  (try
    (let [out-file (hot-reload/run-build
                     source-path cls sel out-dir body-file)
          sym     (delta-emit/hotreload-symbol cls sel)
          req     (str "swap " cls " " sel " " out-file " " sym)
          resp    (send-line! sock-path req)]
      {:ok? (= "ok" resp)
       :dylib out-file
       :repl-resp resp})
    (catch Throwable t
      {:ok? false :error (.getMessage t)})))

(defn- watch-service-for [^String body-file]
  (let [bf   (io/file body-file)
        dir  (.getAbsoluteFile (.getParentFile bf))
        _    (when-not (.exists bf)
               (throw (ex-info (str "body file not found: " body-file) {})))
        p    ^Path (Paths/get (.getAbsolutePath dir) (into-array String []))
        fs   (FileSystems/getDefault)
        svc  (.newWatchService fs)]
    (.register p svc ^"[Ljava.nio.file.WatchEvent$Kind;"
               (into-array java.nio.file.WatchEvent$Kind
                           [StandardWatchEventKinds/ENTRY_MODIFY
                            StandardWatchEventKinds/ENTRY_CREATE]))
    {:service svc :file-name (.getName bf) :dir (.getAbsolutePath dir)}))

(defn- watch-loop
  "Drain WatchService events; on every event whose context name matches
   `file-name`, invoke the rebuild+swap closure.  Blocks forever (SIGINT
   terminates)."
  [{:keys [^WatchService service file-name]} rebuild!]
  (loop []
    (let [^WatchKey key (.take service)]
      (doseq [^WatchEvent ev (.pollEvents key)]
        (let [^Path child (.context ev)]
          (when (= file-name (str child))
            (let [{:keys [ok? dylib repl-resp error]} (rebuild!)]
              (if ok?
                (println (str "[reload] " dylib " → " repl-resp))
                (binding [*out* *err*]
                  (println (str "[reload-error] "
                                (or error repl-resp)))))))))
      (.reset key))
    (recur)))

(defn run
  [args]
  (cond
    (or (empty? args) (contains? #{"-h" "--help"} (first args)))
    (usage)

    :else
    (let [{:keys [positional body-file out-dir]} (parse-args args)
          [source-path cls sel pid-str] positional
          _  (when (< (count positional) 4)
               (usage)
               (throw (ex-info "bad usage" {:exit 2})))
          _  (when-not body-file
               (binding [*out* *err*]
                 (println "--body-file is required (S2a-v3 unblocks auto-extraction)"))
               (throw (ex-info "missing --body-file" {:exit 2})))
          pid (Integer/parseInt pid-str)
          out-dir (or out-dir (System/getProperty "java.io.tmpdir"))
          sock (or (resolve-sock pid)
                   (do (binding [*out* *err*]
                         (println (str "no REPL socket for pid " pid
                                       "; tried " (socket-candidates pid))))
                       (throw (ex-info "no socket" {:exit 1}))))
          wsvc (watch-service-for body-file)
          rebuild! #(build-and-swap! source-path cls sel pid body-file out-dir sock)]
      (println (str "watching " body-file
                    " → swap " cls "/" sel " on pid " pid
                    " via " sock))
      ;; Initial build on start so a fresh watch immediately applies
      ;; the current body file content.
      (let [{:keys [ok? dylib repl-resp error]} (rebuild!)]
        (if ok?
          (println (str "[initial] " dylib " → " repl-resp))
          (binding [*out* *err*]
            (println (str "[initial-error] " (or error repl-resp))))))
      (watch-loop wsvc rebuild!))))
