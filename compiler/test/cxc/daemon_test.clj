(ns cxc.daemon-test
  "hickey-cycle-288 (2026-11-21) — R3 #11. Daemon freshness detection
   now compares a full source-inventory snapshot against a fresh scan,
   catching additions, deletions and any mtime change. The pre-cycle
   `mtime > daemon-start` threshold missed deletions and any backdated
   edit whose timestamp was older than daemon start.

   S2b 2026-11-30 — file-watcher state ops (start/events/stop) for
   hot-reload orchestration."
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.java.io :as io]))

(require 'cxc.daemon)

(defn- with-fake-inventory
  "Install `inv` as `daemon-start-inventory` for the body, restore after."
  [inv f]
  (let [atom-var #'cxc.daemon/daemon-start-inventory
        old      @@atom-var]
    (try
      (reset! @atom-var inv)
      (f)
      (finally (reset! @atom-var old)))))

(defn- with-redef-scan
  "Replace `scan-source-inventory` with `scan-fn` for the body."
  [scan-fn f]
  (with-redefs [cxc.daemon/scan-source-inventory scan-fn]
    (f)))

(deftest stale-source-inventory-drift-catches-every-change-shape
  (let [start {"src/cxc/parse.clj" 100
               "src/cxc/lower.clj" 200}]

    (testing "no drift → nil"
      (with-fake-inventory start
        (fn []
          (with-redef-scan (constantly start)
            (fn []
              (is (nil? (#'cxc.daemon/stale-source-inventory-drift))))))))

    (testing "added file flagged as :added"
      ;; Pre-cycle an added file was only caught if its mtime happened to be
      ;; newer than daemon start; a touch -t with an old timestamp slipped in.
      (with-fake-inventory start
        (fn []
          (with-redef-scan (constantly (assoc start "src/cxc/new.clj" 50))
            (fn []
              (let [r (#'cxc.daemon/stale-source-inventory-drift)]
                (is (some? r))
                (is (re-find #"added: src/cxc/new.clj" r))))))))

    (testing "deleted file flagged as :removed"
      ;; Pre-cycle this was invisible: file-seq simply didn't yield the path,
      ;; so no mtime check fired and the daemon kept serving a universe that
      ;; had just lost a namespace.
      (with-fake-inventory start
        (fn []
          (with-redef-scan (constantly (dissoc start "src/cxc/lower.clj"))
            (fn []
              (let [r (#'cxc.daemon/stale-source-inventory-drift)]
                (is (some? r))
                (is (re-find #"removed: src/cxc/lower.clj" r))))))))

    (testing "backdated edit flagged as :changed"
      ;; Pre-cycle a touch -t to an older timestamp with new content read as
      ;; fresh because mtime < daemon-start. Post-cycle any mtime difference
      ;; from the recorded snapshot is drift.
      (with-fake-inventory start
        (fn []
          (with-redef-scan (constantly
                             (assoc start "src/cxc/lower.clj" 50))
            (fn []
              (let [r (#'cxc.daemon/stale-source-inventory-drift)]
                (is (some? r))
                (is (re-find #"changed: src/cxc/lower.clj" r))
                (is (re-find #"200.*→.*50" r)
                    "drift message records the specific mtime transition"))))))))

  (testing "nil snapshot → nil (daemon never recorded a start — don't claim drift)"
    (with-fake-inventory nil
      (fn []
        (is (nil? (#'cxc.daemon/stale-source-inventory-drift)))))))

;; ---------------------------------------------------------------------------
;; S2b 2026-11-30 — watch ops.
;; ---------------------------------------------------------------------------

(defn- make-temp-dir []
  (.toFile (java.nio.file.Files/createTempDirectory
            "cxc-watch-test"
            (into-array java.nio.file.attribute.FileAttribute []))))

(defn- wait-for-events
  "Poll drain-events! until at least one event accumulates or deadline hits.
   WatchService on macOS is occasionally sluggish; a busy-wait with timeout
   keeps the test deterministic without false-failing on slow hosts."
  [wid deadline-ms]
  (loop []
    (let [evs (#'cxc.daemon/drain-events! wid)]
      (cond
        (seq evs) evs
        (> (System/currentTimeMillis) deadline-ms) []
        :else (do (Thread/sleep 50) (recur))))))

(deftest watch-start-events-stop-roundtrip
  (testing "start-watch → file change → drain-events sees it → stop clears registration"
    (let [dir  (make-temp-dir)
          wid  (#'cxc.daemon/start-watch! (.getAbsolutePath dir))]
      (try
        (is (pos? wid) "start returns a monotonic positive id")
        (is (contains? @@#'cxc.daemon/active-watches wid)
            "watch registered in active-watches")
        ;; Touch a file; WatchService should pick it up.
        (spit (io/file dir "a.cxc") "// hot-reload test")
        (let [deadline (+ (System/currentTimeMillis) 5000)
              evs (wait-for-events wid deadline)]
          (is (seq evs) "at least one event observed within 5s")
          (is (every? #(= "create" (:kind %)) (take 1 evs))
              "first event is a create (the write-then-close flow)")
          (is (every? #(.endsWith ^String (:path %) "a.cxc") evs)
              "event path matches the file we created"))
        (finally
          (#'cxc.daemon/stop-watch! wid)
          (is (not (contains? @@#'cxc.daemon/active-watches wid))
              "watch cleared after stop")
          (.delete (io/file dir "a.cxc"))
          (.delete dir))))))

(deftest watch-stop-rejects-unknown-id
  (is (nil? (#'cxc.daemon/stop-watch! -1))
      "stop on an unregistered id returns nil, no throw"))

(deftest watch-drain-rejects-unknown-id
  (is (nil? (#'cxc.daemon/drain-events! -1))
      "drain on an unregistered id returns nil, no throw"))
