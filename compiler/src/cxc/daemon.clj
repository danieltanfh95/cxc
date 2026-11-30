(ns cxc.daemon
  "Persistent-JVM compile daemon. Keeps a warm JVM listening on a UNIX socket
   so repeated `cxc compile` calls skip the 3-4s cold start and benefit from
   HotSpot JIT warmup across compiles.

   Protocol (NDJSON, one line per direction, request-response, connection closes
   after single exchange):

     Request from client:
       {\"cmd\": \"compile\",
        \"args\": [\"<input-abs>\", \"<out-dir-abs>\", \"--target=...\"? , \"--trace\"?]}

     Response from daemon:
       {\"exit\": <int>,
        \"stdout\": \"<captured>\",
        \"stderr\": \"<captured>\",
        \"elapsed_ms\": <int>}

   Exit vocabulary (see `exit` map below): 0 ok, 1 handler-failed,
   2 bad-usage, 99 stale-daemon. Compiler-propagated exits (clang,
   lower) pass through as the integer the compiler produced.

   Stale-source detection (2026-10-04). The daemon records its start time on
   `serve` boot. Each `compile` request walks `src/cxc/**/*.clj` plus
   `resources/prelude/**/*.cxc` and returns exit 99 with a `stale` marker
   when any file mtime is newer than the start time, so the paired bin/cxc
   can fall through to `exec clj` for a fresh read. See memory
   corvid-stale-daemon-bites-parity for the chapter-3 near-miss that
   motivated this.

   Default socket path: /tmp/cxc-daemon.sock (overridable via env CXC_DAEMON_SOCK).

   Usage:
     clj -M -m cxc.daemon serve         # run in foreground
     clj -M -m cxc.daemon serve &       # background it yourself

   Client-side pairing lives in bin/cxc; it tries the socket first, falls back
   to a cold `clj -M -m cxc.core` on any socket error."
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.set :as set]
            [cxc.core :as core]
            [cxc.util.io :refer [eprintln swallow]])
  (:import [java.net StandardProtocolFamily UnixDomainSocketAddress]
           [java.nio.channels ServerSocketChannel SocketChannel]
           [java.nio ByteBuffer]
           [java.io ByteArrayOutputStream PrintStream]
           [java.nio.file Files Paths FileSystems Path WatchService
            StandardWatchEventKinds WatchEvent WatchKey]
           [java.util.concurrent.atomic AtomicLong]))

(set! *warn-on-reflection* true)

(def ^:private default-sock-path
  (or (System/getenv "CXC_DAEMON_SOCK") "/tmp/cxc-daemon.sock"))

(def ^:private exit
  "Exit-code vocabulary. Compiler-propagated exits (clang, lower)
   pass through as whatever integer the compiler produced; the
   values here are the daemon's own classifiers."
  {:ok              0
   :handler-failed  1
   :bad-usage       2
   :stale-daemon    99})

(defn- response
  "Single response builder. Protocol wire shape lives here."
  [exit-code stdout stderr elapsed-ms]
  {:exit       exit-code
   :stdout     (or stdout "")
   :stderr     (or stderr "")
   :elapsed_ms (or elapsed-ms 0)})

;; Source roots scanned for stale-source detection. Relative to the
;; compiler/ dir (the daemon's working directory). Keep this list small
;; because every scan happens on every compile request.
(def ^:private source-roots
  [{:dir "src/cxc"          :suffix ".clj"}
   {:dir "resources/prelude" :suffix ".cxc"}])

(defn- scan-source-inventory
  "Walk `source-roots` and return `{path → mtime}` for every matching
   file. Represents the complete source surface the daemon would load
   on cold restart; identity, not just freshness."
  []
  (into (sorted-map)
        (mapcat
         (fn [{:keys [^String dir ^String suffix]}]
           (let [root (io/file dir)]
             (when (.isDirectory root)
               (for [^java.io.File f (file-seq root)
                     :when (and (.isFile f)
                                (.endsWith (.getName f) suffix))]
                 [(.getPath f) (.lastModified f)])))))
        source-roots))

;; Snapshot of `{path → mtime}` taken once in `serve`, representing the
;; source surface at the time the JVM loaded its namespaces. Stale
;; detection compares a fresh scan against this inventory, not against
;; a wall-clock threshold.
(def ^:private daemon-start-inventory (atom nil))

(defn- stale-source-inventory-drift
  "Return a short reason string naming the first inventory difference
   from the recorded start, or nil when the live surface still matches.

   Catches additions, deletions, and any mtime change — including a
   backdated edit whose timestamp is older than the daemon start but
   different from the recorded entry. The mtime-threshold check this
   replaced (`> daemon-start-ms`) missed the latter two cases.

   hickey-cycle-288 (2026-11-21) — R3 #11."
  []
  (when-let [start-inv @daemon-start-inventory]
    (let [live-inv  (scan-source-inventory)
          start-set (set (keys start-inv))
          live-set  (set (keys live-inv))]
      (cond
        (not= start-set live-set)
        (let [added   (first (sort (set/difference live-set start-set)))
              removed (first (sort (set/difference start-set live-set)))]
          (cond
            added   (str "added: " added)
            removed (str "removed: " removed)))

        :else
        (some (fn [[path start-mt]]
                (let [live-mt (get live-inv path)]
                  (when (not= start-mt live-mt)
                    (str "changed: " path
                         " (mtime " start-mt " → " live-mt ")"))))
              start-inv)))))

(defn- delete-stale-socket! [path]
  (Files/deleteIfExists (Paths/get path (into-array String []))))

;; ---------------------------------------------------------------------------
;; S2b 2026-11-30 — file-watcher state for hot-reload orchestration.
;;
;; `watch-start {dir}` registers a one-level WatchService over `dir`.
;; A background thread drains events into an atom-held queue. `watch-events
;; {watch_id}` returns + clears the queue. `watch-stop {watch_id}` closes
;; the service and joins the thread.
;;
;; Keep this file-watcher inside the daemon — it needs to survive across
;; multiple `cxc hot-reload` invocations, and the daemon JVM is already
;; the persistent surface clients rely on.
;; ---------------------------------------------------------------------------

(def ^:private next-watch-id (AtomicLong. 1))
(def ^:private active-watches (atom {}))

(def ^:private kind-name
  {StandardWatchEventKinds/ENTRY_CREATE "create"
   StandardWatchEventKinds/ENTRY_MODIFY "modify"
   StandardWatchEventKinds/ENTRY_DELETE "delete"})

(defn- watch-poll-loop
  "Background thread body. Loops `service.take()` until interrupted,
   appending each received event to `buffer-atom` as a
   `{:path str :kind str :seq long}` map. Sequence numbers are per-
   watch monotonic.  `.take()` blocks until events are available or the
   WatchService is closed (then throws ClosedWatchServiceException,
   loop exits)."
  [^WatchService service ^Path dir buffer-atom seq-counter]
  (fn []
    (try
      (loop []
        (let [^WatchKey key (.take service)]
          (doseq [^WatchEvent ev (.pollEvents key)]
            (when-let [kname (kind-name (.kind ev))]
              (let [child  (.context ev)
                    full   (-> dir (.resolve ^Path child) (.toAbsolutePath) str)
                    s      (.getAndIncrement ^AtomicLong seq-counter)]
                (swap! buffer-atom conj {:path full :kind kname :seq s}))))
          (.reset key))
        (recur))
      (catch java.nio.channels.ClosedByInterruptException _)
      (catch java.nio.file.ClosedWatchServiceException _)
      (catch InterruptedException _)
      (catch Throwable t
        (swallow (eprintln (str "watch-poll-loop error: " (.getMessage t))))))))

(defn- start-watch!
  "Start a one-level WatchService over `dir-path`, launch a drain
   thread, register in `active-watches`. Returns the watch id."
  [^String dir-path]
  (let [f   (io/file dir-path)
        _   (when-not (.isDirectory f)
              (throw (ex-info (str "not a directory: " dir-path) {})))
        ^Path p (Paths/get dir-path (into-array String []))
        fs  (FileSystems/getDefault)
        svc (.newWatchService fs)
        _   (.register p svc ^"[Ljava.nio.file.WatchEvent$Kind;"
                       (into-array java.nio.file.WatchEvent$Kind
                                   [StandardWatchEventKinds/ENTRY_CREATE
                                    StandardWatchEventKinds/ENTRY_MODIFY
                                    StandardWatchEventKinds/ENTRY_DELETE]))
        wid (.getAndIncrement ^AtomicLong next-watch-id)
        buf (atom [])
        sc  (AtomicLong. 0)
        th  (doto (Thread. ^Runnable (watch-poll-loop svc p buf sc)
                           ^String (str "cxc-watch-" wid))
              (.setDaemon true)
              (.start))]
    (swap! active-watches assoc wid
           {:service svc :thread th :buffer buf :dir dir-path})
    wid))

(defn- stop-watch!
  "Close the WatchService and clear the registration. The drain thread
   exits on ClosedWatchServiceException so no explicit interrupt is
   needed."
  [wid]
  (when-let [{:keys [^WatchService service]} (get @active-watches wid)]
    (swallow (.close service))
    (swap! active-watches dissoc wid)
    true))

(defn- drain-events!
  "Atomically swap the buffer for an empty vec, return the old content."
  [wid]
  (when-let [{:keys [buffer]} (get @active-watches wid)]
    (let [events @buffer]
      (reset! buffer [])
      events)))

(defn- handle-compile
  "Run cxc.core/run-compile with the given args, capturing stdout+stderr.
   Returns {:exit int :stdout str :stderr str :elapsed-ms int}."
  [args]
  (let [out-baos (ByteArrayOutputStream.)
        err-baos (ByteArrayOutputStream.)
        out-ps   (PrintStream. out-baos true "UTF-8")
        err-ps   (PrintStream. err-baos true "UTF-8")
        orig-out System/out
        orig-err System/err
        start    (System/currentTimeMillis)
        exit     (atom 0)]
    (System/setOut out-ps)
    (System/setErr err-ps)
    (try
      (binding [*out* (java.io.PrintWriter. out-ps true)
                *err* (java.io.PrintWriter. err-ps true)]
        (try
          (core/run-compile (vec args))
          (catch clojure.lang.ExceptionInfo ex
            (reset! exit (:exit (ex-data ex) 1))
            (let [msg (.getMessage ex)]
              (when-not (= msg "compile failed")
                (eprintln msg))))
          (catch Throwable t
            (reset! exit 1)
            (binding [*out* *err*]
              (println (str "daemon handler exception: " (.getMessage t)))
              (.printStackTrace t)))))
      (finally
        (.flush out-ps) (.flush err-ps)
        (System/setOut orig-out)
        (System/setErr orig-err)))
    {:exit       @exit
     :stdout     (.toString out-baos "UTF-8")
     :stderr     (.toString err-baos "UTF-8")
     :elapsed-ms (- (System/currentTimeMillis) start)}))

(defn- handle-request
  "Dispatch a parsed request map. Returns a response map."
  [req]
  (case (:cmd req)
    "compile"
    (if-let [reason (stale-source-inventory-drift)]
      ;; bin/cxc inspects for :stale-daemon and falls through to
      ;; `exec clj` for a fresh read. stderr is swallowed by the
      ;; client; the message is kept for daemon logs.
      (response (:stale-daemon exit)
                ""
                (str "daemon stale (source inventory drifted): "
                     reason "; client should retry cold\n")
                0)
      (let [{:keys [exit stdout stderr elapsed-ms]} (handle-compile (:args req))]
        (response exit stdout stderr elapsed-ms)))
    "ping"    (response (:ok exit) "pong\n" "" 0)
    ;; S2b 2026-11-30 — file-watcher ops.
    ;; stdout carries JSON payload so clients can parse without a
    ;; dedicated wire field.
    "watch-start"
    (try
      (let [dir (get-in req [:args :dir])
            wid (start-watch! dir)]
        (response (:ok exit)
                  (json/write-str {:watch_id wid :dir dir}) "" 0))
      (catch Throwable t
        (response (:handler-failed exit) ""
                  (str "watch-start failed: " (.getMessage t)) 0)))
    "watch-events"
    (let [wid (get-in req [:args :watch_id])
          evs (drain-events! wid)]
      (if (nil? evs)
        (response (:bad-usage exit) ""
                  (str "unknown watch_id: " wid) 0)
        (response (:ok exit)
                  (json/write-str {:watch_id wid :events evs}) "" 0)))
    "watch-stop"
    (let [wid (get-in req [:args :watch_id])]
      (if (stop-watch! wid)
        (response (:ok exit) (json/write-str {:stopped wid}) "" 0)
        (response (:bad-usage exit) ""
                  (str "unknown watch_id: " wid) 0)))
    (response (:bad-usage exit) "" (str "unknown cmd: " (:cmd req)) 0)))

(defn- read-line-from-channel
  "Read bytes from the SocketChannel until newline. Returns the line as a String
   (without trailing newline) or nil on EOF."
  [^SocketChannel ch]
  (let [baos (ByteArrayOutputStream.)
        buf  (ByteBuffer/allocate 4096)]
    (loop []
      (.clear buf)
      (let [n (.read ch buf)]
        (cond
          (= n -1) (if (zero? (.size baos)) nil (.toString baos "UTF-8"))
          (zero? n) (recur)
          :else
          (do
            (.flip buf)
            (let [bytes (byte-array (.remaining buf))]
              (.get buf bytes)
              (.write baos bytes 0 (alength bytes)))
            (if (= (int \newline) (int (nth (.toByteArray baos) (dec (.size baos)))))
              (let [s (.toString baos "UTF-8")]
                (subs s 0 (dec (count s))))
              (recur))))))))

(defn- write-line-to-channel
  "Write a String followed by newline to the SocketChannel."
  [^SocketChannel ch ^String s]
  (let [bytes (.getBytes (str s "\n") "UTF-8")
        buf   (ByteBuffer/wrap bytes)]
    (while (.hasRemaining buf)
      (.write ch buf))))

(defn- serve-connection
  "Handle one accepted connection: read request, run, write response, close."
  [^SocketChannel ch]
  (try
    (when-let [line (read-line-from-channel ch)]
      (let [req  (json/read-str line :key-fn keyword)
            resp (handle-request req)]
        (write-line-to-channel ch (json/write-str resp))))
    (catch Throwable t
      (swallow
        (write-line-to-channel
          ch
          (json/write-str
            (response (:bad-usage exit)
                      ""
                      (str "daemon error: " (.getMessage t))
                      0)))))
    (finally
      (swallow (.close ch)))))

(defn serve
  "Run the daemon in the foreground. Blocks forever."
  ([] (serve default-sock-path))
  ([sock-path]
   (delete-stale-socket! sock-path)
   (reset! daemon-start-inventory (scan-source-inventory))
   (let [addr   (UnixDomainSocketAddress/of ^String sock-path)
         server (ServerSocketChannel/open StandardProtocolFamily/UNIX)]
     (.bind server addr)
     (println (str "cxc-daemon listening on " sock-path))
     (.flush *out*)
     ;; Shutdown-hook: swallow failures at the hook site, not inside the
     ;; helper. The JVM is going down; a throw is pointless here.
     (.addShutdownHook (Runtime/getRuntime)
                       (Thread.
                         (fn []
                           (swallow (.close server))
                           (swallow (delete-stale-socket! sock-path)))))
     (loop []
       (let [ch (.accept server)]
         ;; Run each request on the agent soloExecutor so a slow compile does
         ;; not block the next connection. Shared-pool is fine; compiles are
         ;; mostly bound by CPU/clang, not by the number of inflight requests.
         (future (serve-connection ch)))
       (recur)))))

(defn -main [& args]
  (let [[cmd & rest] args]
    (case (or cmd "serve")
      "serve" (serve (or (first rest) default-sock-path))
      (do
        (println "Usage: clj -M -m cxc.daemon serve [sock-path]")
        (System/exit 2)))))
