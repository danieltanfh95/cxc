(ns cxc.hot-reload
  "S2a-v2 2026-11-30 — `cxc hot-reload <source.cxc> <class> <selector>`.

   Takes a cxc source file, lifts the named class's named method out
   of the lowered IR, wraps the body in a free function via
   `cxc.delta-emit/delta-module`, writes the delta `.m` to a temp
   dir, and compiles it to a loadable dylib with
   `clang -dynamiclib -undefined dynamic_lookup`.

   The emitted dylib exports one symbol:
     cxc_hotreload_<Class>_<sanitized-selector>

   A running cxc binary's REPL `swap` op can then dlopen the dylib,
   dlsym this symbol, and swap it in as the class's IMP for the
   selector. Workflow:
     cxc hot-reload src.cxc Counter bump          # → prints dylib path
     cxc-repl <pid> swap Counter bump <dylib> cxc_hotreload_Counter_bump

   Supported this slice:
     - Zero-arg selectors
     - Bodies that touch the target atom's own ivars + phase constants
     - Self-sends dispatched inline

   Not yet supported:
     - Typed arg selectors (S3)
     - Bodies that call cross-class helpers, use prelude trace macros,
       or dereference prelude optional types — those require the host's
       full ABI prelude visible to the delta, which this slice does not
       generate. Compile failures surface the missing decls; S2e lifts
       a full ABI header to resolve.
     - Multi-method deltas in one dylib (one method per invocation)"
  (:require [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.string :as str]
            [cxc.build :as build]
            [cxc.delta-emit :as delta-emit]
            [cxc.target :as target]
            [cxc.prelude :as prelude]))

(set! *warn-on-reflection* true)

(defn- usage []
  (println "Usage: cxc hot-reload <source.cxc> <class> <selector> [<out-dir>]")
  (println "                      [--body-file <body.c>]")
  (println "")
  (println "Produces a hot-reload dylib from one method of one class.")
  (println "The dylib exports cxc_hotreload_<Class>_<selector> which the")
  (println "running binary's REPL `:swap` op loads via dlopen+dlsym.")
  (println "")
  (println "Flags:")
  (println "  --body-file <path>   Skip IR extraction; use this C file as")
  (println "                       the raw method body.  Required for bodies")
  (println "                       that touch prelude types / trace macros")
  (println "                       until the sidecar ABI header lands (S2e)."))

(defn- parse-args
  "Thread --body-file out of argv, return {:positional :body-file}."
  [args]
  (loop [acc [] bf nil [x & more] args]
    (cond
      (nil? x) {:positional acc :body-file bf}
      (= x "--body-file") (recur acc (first more) (rest more))
      :else (recur (conj acc x) bf more))))

(defn- find-class
  "Locate a class by user-source name in the lowered program."
  [prog cls-name]
  (first (filter #(= cls-name (str (:name %))) (:classes prog))))

(defn- compile-delta-m
  "Run clang on a delta `.m` string.  Produces a dylib exporting the
   hot-reload entry symbol.  Returns {:status :stderr :out-dylib}."
  [delta-source out-dir name target-kw]
  (let [spec    (target/spec target-kw)
        m-file  (io/file out-dir (str name ".delta.m"))
        dylib   (io/file out-dir (str name ".delta.dylib"))
        prefix  (target/clang-command spec)
        tgt-args (target/clang-args spec)
        _       (.mkdirs ^java.io.File (io/file out-dir))
        _       (spit m-file delta-source)
        args    (vec (concat prefix
                             ["-fobjc-arc" "-dynamiclib"
                              "-undefined" "dynamic_lookup"]
                             tgt-args
                             ["-o" (.getAbsolutePath dylib)
                              (.getAbsolutePath m-file)]))
        {:keys [exit out err]} (apply shell/sh args)]
    {:status exit
     :stdout out
     :stderr err
     :m-path (.getAbsolutePath m-file)
     :out-dylib (when (zero? exit) (.getAbsolutePath dylib))}))

(defn run-build
  "Build a delta dylib, return its absolute path on success, throw on
   failure.  Pure function underneath the CLI so the watcher orchestrator
   (`cxc.hot-reload-watch`) can rebuild on file changes without
   re-parsing argv."
  [source-path cls-name sel-name out-dir body-file]
  (let [target-kw prelude/default-target
        source    (slurp source-path)
        prog      (build/lower-source source {:target target-kw})
        cls       (find-class prog cls-name)
        _         (when-not cls
                    (throw (ex-info (str "no such class: " cls-name)
                                    {:exit 1
                                     :available (mapv (comp str :name)
                                                      (:classes prog))})))
        delta-src (if body-file
                    (delta-emit/delta-module-raw cls-name sel-name (slurp body-file))
                    (delta-emit/delta-module prog cls-name sel-name))
        base      (-> source-path io/file .getName
                      (str/replace #"\.cxc$" "")
                      (str "." cls-name "." (delta-emit/sanitize-sel sel-name)))
        result    (compile-delta-m delta-src out-dir base target-kw)]
    (if (zero? (:status result))
      (:out-dylib result)
      (throw (ex-info "hot-reload compile failed"
                      {:exit 1
                       :stderr (:stderr result)
                       :m-path (:m-path result)})))))

(defn run
  "`cxc hot-reload <source.cxc> <class> <selector> [<out-dir>]`.
   Entry called by `cxc.core`.  On success prints the dylib path and
   exits 0; on failure prints clang stderr and throws so the dispatcher
   surfaces a non-zero exit."
  [args]
  (cond
    (or (empty? args) (contains? #{"-h" "--help"} (first args)))
    (do (usage) (when-not (empty? args) (System/exit 0)))

    (< (count args) 3)
    (do (usage)
        (throw (ex-info "bad usage: need <source> <class> <selector>"
                        {:exit 2})))

    :else
    (let [{:keys [positional body-file]} (parse-args args)
          [source-path cls-name sel-name maybe-out-dir] positional
          out-dir  (or maybe-out-dir
                       (System/getProperty "java.io.tmpdir"))]
      (try
        (let [dylib (run-build source-path cls-name sel-name out-dir body-file)]
          (println dylib)
          (binding [*out* *err*]
            (println (str "// entry symbol: "
                          (delta-emit/hotreload-symbol cls-name sel-name)))))
        (catch clojure.lang.ExceptionInfo ex
          (binding [*out* *err*]
            (println "hot-reload compile failed:")
            (when-let [se (:stderr (ex-data ex))] (println se)))
          (throw ex))))))
