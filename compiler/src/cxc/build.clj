(ns cxc.build
  "Build orchestration — write ObjC source to disk, invoke clang, return
   the resulting binary's path. Assumes clang is on PATH."
  (:require [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.string :as str]
            [cxc.parse           :as parse]
            [cxc.lower           :as lower]
            [cxc.emit            :as emit]
            [cxc.manifest        :as manifest]
            [cxc.plugin-manifest :as plugin-manifest]
            [cxc.prelude         :as prelude]
            [cxc.project         :as cxc-project]
            [cxc.resolve         :as resolve]
            [cxc.shape-sidecar   :as shape-sidecar]
            [cxc.target          :as target]
            [cxc.bundle          :as bundle]
            [cxc.util.hash       :as hash]
            [cxc.util.io         :refer [eprintln]]))

(set! *warn-on-reflection* true)

;; ---------------------------------------------------------------------------
;; Build cache (tier 1: .m → binary)
;;
;; The emit output (.m source) fully determines the binary output — no
;; hidden inputs, no timestamps, no environment. So a content-hash of
;; the .m is a safe cache key: identical .m ⇒ identical binary. When
;; the compiler internals change (parse/lower/emit), the emit output
;; changes too, and the hash naturally invalidates the entry.
;;
;; Clang dominates the build: ~200–500ms per invocation. On a repeat
;; run with no compiler change, the cache serves every example from
;; disk in a few ms total.
;;
;; Side benefit: the LAST emitted .m for every named example is copied
;; to `.cxc-cache/last/<name>.m` for browsing. Point of the cache dir
;; is convenience, not correctness — nuking it and rebuilding always
;; produces the same output.
;; ---------------------------------------------------------------------------

(def ^:private cache-root
  ;; `CXC_CACHE_DIR` env var selects the cache location. Default is a
  ;; `.cxc-cache` under the current working directory. The `cxc` shell
  ;; wrapper exports the var to the user's invoking cwd (not the
  ;; compiler install dir) so the cache always lands in a writable
  ;; project-local location. See compiler-notes.md from the mapgen
  ;; project (micro-rts-roguelite) 2026-10-21.
  (io/file (or (System/getenv "CXC_CACHE_DIR") ".cxc-cache")))
(def ^:private cache-bin-dir  (io/file cache-root "bin"))
(def ^:private cache-last-dir (io/file cache-root "last"))
(def ^:private cache-pch-dir  (io/file cache-root "pch"))

(def ^:private sha256-hex hash/sha256-hex)

(defn- codesign-creds-from-env
  "Read the device-codesign env vars once at the build edge, so the
   `bundle/codesign!` dispatch stays pure. Returns the triple
   `dev-codesign!` expects; blank strings surface as missing-env
   errors inside bundle.clj so this helper does zero validation."
  []
  {:identity     (System/getenv "CXC_IOS_CODESIGN_IDENTITY")
   :profile      (System/getenv "CXC_IOS_PROVISIONING_PROFILE")
   :entitlements (System/getenv "CXC_IOS_ENTITLEMENTS")})

(defn- ensure-executable [^java.io.File f]
  ;; Files/copy preserves mode on some platforms but not reliably —
  ;; mark the binary +x explicitly so a run after a cache-hit doesn't
  ;; hit "Permission denied".
  (.setExecutable f true false))

;; Layer 6 Step 2/3 — stdlib import manifest + validation. Defined
;; here (before compile-source-to-file) so the single-file entrypoint
;; can call validate-imports without a forward declare.

(def ^:private stdlib-manifest
  "Known exports from prelude std.* modules. Keyed by dotted module
   name → set of exported symbol names. Layer 6 seeds this from the
   current prelude's `prelude-modules` registry — each declared type
   gets its user-facing name registered under the appropriate
   std.<sub> module. Expands as later Layer 6 steps add capabilities."
  {"std.time"        #{"Duration" "Instant" "Clock"}
   "std.geometry"    #{"Position"}
   "std.random"      #{"Random"}
   "std.console"     #{"Console"}
   "std.input"       #{"TestKeyboardInput"}
   "std.math"        #{"clamp"}
   "std.stream"      #{"Stream"}
   "std.collections" #{"List" "Map" "Set"}})

(defn- validate-imports
  "Walk parsed top-nodes, check every `:from-import` and `:import`
   entry against the known-module set (prelude modules from
   `stdlib-manifest` plus the `user-modules` set for multi-file
   builds). Prelude `from`-imports also check per-name exports;
   user-module imports only check the module target — per-name export
   validation lands with F51 L3 resolution.

   F52 L1 — `import X` and `import X as Y` validate the module target
   only (no per-name list to check)."
  ([top-nodes] (validate-imports top-nodes #{}))
  ([top-nodes user-modules]
   (doseq [n top-nodes
           :when (contains? #{:from-import :import} (:node n))]
     (let [from     (:from n)
           ;; F52 L2 — `:names` entries are `{:name :as}` maps post-parse.
           ;; The source-side name (what the exporter provides) is `:name`;
           ;; the local binding is `:as` when present, else `:name`.
           names    (when (= :from-import (:node n))
                      (mapv :name (:names n)))
           exported (get stdlib-manifest from)
           user?    (contains? user-modules (keyword from))
           surface  (if (= :from-import (:node n))
                      (str "from " from " import ...")
                      (str "import " from
                           (when (:as n) (str " as " (:as n)))))]
       (cond
         user?    nil
         exported (doseq [nm names]
                    (when-not (contains? exported nm)
                      (throw (ex-info
                              (str "module `" from "` does not export `" nm
                                   "`; available: " (sort exported))
                              {:kind :unknown-import
                               :module from :name nm}))))
         :else    (throw (ex-info
                          (str "unknown module `" from "` in `" surface
                               "` — must be a prelude module or another "
                               "user module in src-dir")
                          {:kind :unknown-module :module from})))))))

(defn aggregate-bundle-overrides
  "Collapse the bundle keys (`:bundle-id`, `:display-name`,
   `:min-os-version`) across a seq of per-file plugin manifests
   (nil for non-plugin files) into a single `{bundle-key → value}`
   map. Each key may have at most one non-nil value across all
   manifests; a conflict raises `ex-info` with `:kind
   :cxc-user-error` so the user chooses one owning module.

   hickey-cycle-289 (2026-11-21) — R3 #9. Pre-cycle the directory
   build silently dropped every bundle override, while the single-
   file build carried them. One manifest, two different bundles,
   picked by entry path."
  [per-file-manifests]
  (reduce
    (fn [acc k]
      (let [vs            (into [] (keep #(get % k)) per-file-manifests)
            distinct-vals (distinct vs)]
        (cond
          (empty? distinct-vals) acc
          (= 1 (count distinct-vals))
          (assoc acc k (first distinct-vals))
          :else
          (throw (ex-info
                   (str "bundle override `" (clojure.core/name k)
                        "` disagrees across modules: "
                        (pr-str distinct-vals)
                        " — only one module may own each bundle key")
                   {:kind   :cxc-user-error
                    :key    k
                    :values distinct-vals})))))
    {}
    [:bundle-id :display-name :min-os-version]))

;; hickey-cycle-290 (2026-11-21) — R3 #1. The binary cache key now
;; describes the full clang invocation, not just emit output. Before
;; this cycle a target-registry edit (triple, SDK, frameworks, min-
;; version) or a shim-header/.o change could leave a cache hit serving
;; the previous binary, because the SHA only folded m-src + queue/
;; trace/target + extra-source hashes. The invariant we want is
;; `identical cache keys ⇒ identical binaries`; the two helpers below
;; are the single source of truth so cache-key and clang-exec cannot
;; drift.
(def ^:private linux-shim-header
  "/usr/local/include/cxc-linux-shim/cxc_linux_shim.h")
(def ^:private linux-shim-object
  "/usr/local/share/cxc_linux_shim.o")

(defn- host-is-linux? []
  (let [os-name (System/getProperty "os.name")]
    (and os-name (.startsWith (.toLowerCase ^String os-name) "linux"))))

(defn- clang-invocation
  "Return the host+spec-derived clang launch pieces: `:prefix` the argv
   prefix (either `[\"clang\"]` or an `xcrun` wrapper), `:foundation-
   args` the triple / framework / Linux-shim flags clang needs, and
   `:shim-inputs` the local files whose content participates in the
   binary (Linux shim header + .o today). The same map feeds the cache
   key and the shell/sh call so they agree token-for-token."
  [spec]
  (if (host-is-linux?)
    {:prefix          ["clang"]
     :foundation-args ["-fobjc-runtime=gnustep-2.1"
                       "-fblocks"
                       "-I/usr/GNUstep/include"
                       "-I/usr/local/include/GNUstep"
                       "-I/usr/local/include/cxc-linux-shim"
                       "-I/usr/local/include"
                       "-L/usr/GNUstep/lib"
                       "-L/usr/local/lib"
                       "-Wl,-rpath,/usr/GNUstep/lib"
                       "-Wl,-rpath,/usr/local/lib"
                       "-Wno-import"
                       "-DGNUSTEP"
                       "-DGNUSTEP_BASE_LIBRARY=1"
                       "-D_NONFRAGILE_ABI=1"
                       ;; OS_OBJECT_USE_OBJC=0 keeps libdispatch
                       ;; handles as plain C pointers rather than
                       ;; ObjC objects. libobjc2's ARC retain path
                       ;; segfaults on dispatch queues (libdispatch
                       ;; does not register them with
                       ;; `objc_class_flag_fast_arc`, so retain
                       ;; falls through to a msgSend on an isa.dtable
                       ;; that was never laid out for `retain`).
                       ;; With the OBJC bridging off, dispatch_retain
                       ;; / dispatch_release stay as plain function
                       ;; calls and the emit's `(nonatomic, assign)`
                       ;; properties no longer get an ARC
                       ;; `-Warc-unsafe-retained-assign` warning on
                       ;; `_q = dispatch_queue_create(...)`.
                       "-DOS_OBJECT_HAVE_OBJC_SUPPORT=0"
                       "-DOS_OBJECT_USE_OBJC=0"
                       ;; GNUstep NSValue stops at one-argument
                       ;; `getValue:`. The chapter-16 list-container
                       ;; shadow-struct fix emits the two-argument
                       ;; `getValue:size:` for a defensive length
                       ;; check. The shim header declares that
                       ;; selector as a category; the shim .o
                       ;; provides the forwarding implementation.
                       "-include" linux-shim-header
                       linux-shim-object
                       "-lobjc" "-lgnustep-base"
                       "-ldispatch" "-lBlocksRuntime"]
     :shim-inputs     [linux-shim-header linux-shim-object]}
    {:prefix          (target/clang-command spec)
     :foundation-args (target/clang-args spec)
     :shim-inputs     []}))

;; R3 2026-11-30 — precompiled-header support, macOS-only.  Every
;; cxc-emitted .m starts with the same eight system `#import`s:
;;   Foundation.h / objc/message.h / crt_externs.h /
;;   CommonCrypto/CommonDigest.h / stdlib.h / errno.h /
;;   libkern/OSByteOrder.h / string.h
;; Parsing those headers costs ~150ms per clang invocation on the
;; counter bench.  Compiling them once to a `.pch` and passing
;; `-include-pch` skips the reparse.
;;
;; 2026-11-30 flip: default-on.  Measured 525→300 ms on the
;; `counter` edit-compile fixture (43% faster) with no test
;; regressions.  Opt out with `CXC_NO_PCH=1` when debugging a
;; suspected PCH-induced clang bug (SDK mismatch, missing clang
;; preamble, etc.).  Linux path returns nil from `ensure-pch!` so
;; GNUstep builds still take the unaccelerated path.
(def ^:private pch-header-text
  "#import <Foundation/Foundation.h>
#import <objc/message.h>
#import <crt_externs.h>
#import <CommonCrypto/CommonDigest.h>
#import <stdlib.h>
#import <errno.h>
#import <libkern/OSByteOrder.h>
#import <string.h>
")

(defn- pch-key
  "SHA for the PCH artifact.  Keyed on: header text, clang launch
   prefix (xcrun -sdk ... vs plain clang), foundation args (triple,
   framework flags).  SDK/xcrun resolve the sysroot at build time, so
   a clang/SDK upgrade invalidates via `clang --version` + sysroot
   path, which changes via the clang-prefix argv but NOT via our
   hash directly.  Acceptable for prototype."
  [{:keys [prefix foundation-args]}]
  (sha256-hex (str pch-header-text
                   "\n;; CLANG_PREFIX="  (pr-str (vec prefix))
                   "\n;; CLANG_ARGS="    (pr-str (vec foundation-args)))))

(defn- pch-build-args
  "Filter foundation-args down to what clang's PCH-build step accepts.
   `-framework X` is a linker flag and triggers `cannot specify -o
   when generating multiple output files` on the header-compile step
   (clang treats the framework as an extra output).  Keep triple
   flags (`-target X`), drop every `-framework <name>` pair."
  [foundation-args]
  (loop [out [] args foundation-args]
    (cond
      (empty? args) out
      (= "-framework" (first args)) (recur out (drop 2 args))
      :else (recur (conj out (first args)) (rest args)))))

(defn- ensure-pch!
  "Build the PCH if missing, return its absolute path.  Linux
   (GNUstep) path is out of scope for R3 — returns nil, caller
   falls back to the unaccelerated clang invocation."
  [invocation]
  (when-not (host-is-linux?)
    (let [sha      (pch-key invocation)
          pch-file (io/file cache-pch-dir (str sha ".pch"))]
      (when-not (.exists pch-file)
        (.mkdirs ^java.io.File cache-pch-dir)
        (let [h-file (io/file cache-pch-dir (str sha ".h"))]
          (spit h-file pch-header-text)
          (let [{:keys [exit err]}
                (apply shell/sh
                       (into (conj (vec (:prefix invocation))
                                   "-x" "objective-c-header" "-fobjc-arc")
                             (concat (pch-build-args (:foundation-args invocation))
                                     [(.getPath h-file)
                                      "-o" (.getPath pch-file)])))]
            (when-not (zero? exit)
              (.delete pch-file)
              (eprintln "R3 PCH build failed, falling back:" err)))))
      (when (.exists pch-file) (.getPath pch-file)))))

(defn- pch-include-args
  "clang argv tokens to apply the PCH.  Default-on; opt out with
   `CXC_NO_PCH=1`.  Empty vec on Linux (PCH build returns nil) or
   when the PCH build fails (silent fallback)."
  [invocation]
  (if (= "1" (System/getenv "CXC_NO_PCH"))
    []
    (if-let [pch (ensure-pch! invocation)]
      ["-include-pch" pch]
      [])))

(defn- hash-file-content
  "Return `\"<path>:<sha>\"` for an existing file; `\"<path>:MISSING\"`
   if absent. Missing shim files are themselves cache-key input — a
   build that found the shim and one that didn't should not alias."
  [^String path]
  (let [f (io/file path)]
    (if (.exists f)
      (str path ":" (sha256-hex (slurp f)))
      (str path ":MISSING"))))

(defn- cache-key-input
  "Compose the canonical input to the binary-cache SHA. Every
   ingredient that changes the compiled binary belongs here. Target-
   registry edits surface through `:clang-prefix` / `:clang-foundation-
   args`; local build inputs surface through content hashes. Non-local
   toolchain state (GNUstep prefix, SDK sysroot, the clang binary
   itself) stays environmental — changing it requires a cache clean,
   same as changing compiler versions."
  [{:keys [m-src single-queue? trace? target
           clang-prefix clang-foundation-args
           extra-sources shim-inputs pch-args]}]
  (str m-src
       "\n;; CXC_SINGLE_MAIN_QUEUE=" (if single-queue? "1" "0")
       "\n;; CXC_TRACE="             (if trace? "1" "0")
       "\n;; CXC_TARGET="            (clojure.core/name target)
       "\n;; CLANG_PREFIX="          (pr-str (vec clang-prefix))
       "\n;; CLANG_ARGS="            (pr-str (vec clang-foundation-args))
       (when (seq pch-args)
         (str "\n;; PCH_ARGS="       (pr-str (vec pch-args))))
       (apply str (for [p extra-sources]
                    (str "\n;; EXTRA=" (hash-file-content p))))
       (apply str (for [p shim-inputs]
                    (str "\n;; SHIM="  (hash-file-content p))))))

(defn- compile-parsed-to-file
  "Internal — shared tail for the single-file
   (`compile-source-to-file`) and multi-file
   (`compile-directory-to-file`) paths. Both callers assemble their
   full AST by prepending the parsed prelude to the enriched user AST
   (no source-level concat, no reparse). Takes:

     - `:user-parsed` — the user program's AST (single file's parse,
       or the concat of enriched per-file ASTs interleaved with
       `:module` marker nodes).
     - `:full-parsed` — prelude AST prepended to `user-parsed`.

   Runs behavioral walkers (which need both scopes),
   `prelude/desugar-prelude-class-members`, `lower/lower`,
   `emit/emit`, then
   writes `.m`, computes cache SHA (covering emit output, queue/trace
   flags, target, full clang invocation and shim-input content — see
   `cache-key-input` for the invariant), and either restores from the
   tier-1 binary cache or runs clang.

   Returns the same shape as the public entrypoints:
   `{:m-path :bin-path :status :stdout :stderr :cache-hit?}`."
  [{:keys [user-parsed full-parsed]} name out-dir
   {:keys [single-queue? trace? source-path target bundle-overrides
           extra-sources src-dir no-repl?]
    :or {single-queue? true trace? false
         target        prelude/default-target
         bundle-overrides {}
         extra-sources []
         no-repl?      false}}]
  (let [_        (.mkdirs ^java.io.File (io/file out-dir))
        ;; Resolve the target spec early so lower can read the
        ;; target's `:default-runtime-shape` and the clang step
        ;; below can read its SDK/triple/frameworks. Unknown target
        ;; raises the same actionable error regardless of code path.
        spec     (or (target/spec target)
                     (throw (ex-info (str "unknown target: " target
                                          ". Known: "
                                          (clojure.string/join
                                            ", "
                                            (target/known-targets)))
                                     {:target target})))
        m-src    (-> full-parsed
                     prelude/desugar-prelude-class-members
                     (lower/lower {:default-runtime-shape
                                   (:default-runtime-shape spec)})
                     (assoc :no-repl? no-repl?)
                     emit/emit)
        m-file   (io/file out-dir (str name ".m"))
        bin-file (io/file out-dir name)
        _        (spit m-file m-src)
        ;; Browse-cache: always keep the last emitted .m for each name.
        _        (bundle/copy-file m-file (io/file cache-last-dir (str name ".m")))
        ;; Single source of truth for the clang launch — cache key and
        ;; shell/sh both consume this map.
        invocation (clang-invocation spec)
        pch-args   (pch-include-args invocation)
        cxc-mq   (if single-queue? "1" "0")
        sha      (sha256-hex
                   (cache-key-input
                     {:m-src                 m-src
                      :single-queue?         single-queue?
                      :trace?                trace?
                      :no-repl?              no-repl?
                      :target                target
                      :clang-prefix          (:prefix invocation)
                      :clang-foundation-args (:foundation-args invocation)
                      :extra-sources         extra-sources
                      :shim-inputs           (:shim-inputs invocation)
                      :pch-args              pch-args}))
        cache-bin (io/file cache-bin-dir sha)
        bundle?  (= :app (:bundle-kind spec))]
    (if (.exists cache-bin)
      (do (bundle/copy-file cache-bin bin-file)
          (ensure-executable bin-file)
          ;; Always regenerate the shape sidecar even on a cache hit —
          ;; the .m -> binary cache guarantees identical executables, but
          ;; the shape sidecar is a viewer aid derived from the user AST,
          ;; not the binary, so a stale sidecar from a prior build would
          ;; mislead the viewer if we skipped this step.
          (shape-sidecar/write-shape! user-parsed source-path (.getPath bin-file))
          (let [app-dir (when bundle?
                          (bundle/assemble name (io/file out-dir) bin-file spec
                                                       (assoc bundle-overrides :src-dir src-dir)))
                sign    (when bundle? (bundle/codesign! app-dir spec (codesign-creds-from-env)))]
            {:m-path     (.getPath m-file)
             :bin-path   (if bundle?
                           (.getPath ^java.io.File app-dir)
                           (.getPath bin-file))
             :status     (if (and sign (not (zero? (:exit sign))))
                           (:exit sign)
                           0)
             :stdout     (:out sign "")
             :stderr     (:err sign "")
             :cache-hit? true}))
      (let [{:keys [exit out err]}
            (apply shell/sh
                   (cond-> (into (conj (:prefix invocation) "-fobjc-arc")
                                 (:foundation-args invocation))
                     (seq pch-args) (into pch-args)
                     :always (conj (str "-DCXC_SINGLE_MAIN_QUEUE=" cxc-mq))
                     trace? (conj "-DCXC_TRACE_ENABLED=1")
                     :always (conj "-o" (.getPath bin-file) (.getPath m-file))
                     ;; S5c — co-compile user ObjC shim sources alongside
                     ;; the cxc-generated .m. Directory-mode discovers
                     ;; them from src-dir; single-file callers pass them
                     ;; explicitly via opts.
                     :always (into extra-sources)))]
        (when (zero? exit)
          (bundle/copy-file bin-file cache-bin)
          (shape-sidecar/write-shape! user-parsed source-path (.getPath bin-file)))
        (let [bundle? (and (zero? exit) (= :app (:bundle-kind spec)))
              app-dir (when bundle?
                        (bundle/assemble name
                                         (io/file out-dir)
                                         bin-file
                                         spec
                                         (assoc bundle-overrides :src-dir src-dir)))
              sign    (when bundle? (bundle/codesign! app-dir spec (codesign-creds-from-env)))
              sign-ok (or (nil? sign) (zero? (:exit sign)))]
          {:m-path     (.getPath m-file)
           :bin-path   (if bundle?
                         (.getPath ^java.io.File app-dir)
                         (.getPath bin-file))
           :status     (cond (not (zero? exit)) exit
                             (not sign-ok)      (:exit sign)
                             :else              0)
           :stdout     (if sign-ok out (str out (:out sign)))
           :stderr     (if sign-ok err (str err (:err sign)))
           :cache-hit? false})))))

(defn- process-prelude-nodes-impl
  "2c-i (2026-09-02) — assemble + parse + plugin-pipeline + enrich
   the prelude for a given target. The plugin pipeline (FL-12 objc-
   alias rewrite → manifest extract → validate → FL-1 plugin.get
   rewrite → FL-11 foreign-alias field elision) now runs on the
   prelude as well as user source, so a prelude module carrying
   `def plugin:` (e.g. `console.cxc` post-Console-retirement) gets
   its `plugin.get(LIT)` calls rewritten to `:foreign-ref` before
   lower sees the AST. Same pipeline order as user source in
   `compile-source-to-file` and per-file in `compile-directory-to-
   file`; single site of truth for prelude preprocessing."
  [target]
  (let [ps (parse/parse (prelude/assemble-source target))
        ps (plugin-manifest/rewrite-objc-type-aliases ps)
        manifest (plugin-manifest/extract ps)]
    (when manifest
      (plugin-manifest/validate-plugin-symbol-refs! ps manifest)
      (plugin-manifest/validate-plugin-callbacks!   ps manifest))
    (-> ps
        (plugin-manifest/rewrite-plugin-refs manifest)
        plugin-manifest/rewrite-foreign-alias-fields
        resolve/enrich-prelude-nodes)))

(def ^:private process-prelude-nodes
  "Opus-5.5-R1 2026-11-30 — memoize the prelude pipeline on `:target`.
   The prelude source is static per-JVM: compiler-source edits trip the
   daemon's stale-source check (see `cxc.daemon`) which forces a fresh
   JVM, so memoize cannot serve a stale AST.  Opus 5.5 compile-time
   investigation measured ~49 ms per call on fs-write-then-read, ~60 s
   of avoidable wall across the full 1259-test suite."
  (memoize process-prelude-nodes-impl))

(defn compile-source-to-file
  "Compile cxc source text through parse → lower → emit → clang.
   Parses the compiler-shipped prelude (see cxc.prelude) separately
   and prepends its AST to the enriched user AST so records/atoms
   defined there are visible to user code without an import
   statement. Writes .m to `<out-dir>/<name>.m` and produces binary
   at `<out-dir>/<name>`.

   Tier-1 cache: content-hashes the emitted .m; on hit, copies the
   cached binary into place and skips clang entirely. On miss, runs
   clang as usual and, on success, stores the binary under
   `.cxc-cache/bin/<sha>`. Regardless of hit or miss, the .m is
   copied to `.cxc-cache/last/<name>.m` so you can browse the most
   recently emitted ObjC for any named example without hunting
   through test tmpdirs.

   F55 Landing 3: optional `:target` key selects the platform prelude
   (`prelude/target/<target>/*.cxc`). Defaults to `prelude/default-target`
   (:macos) so existing callers are backward-compatible.

   F32 L6: optional `:single-queue?` key controls the
   `CXC_SINGLE_MAIN_QUEUE` preprocessor value passed to clang.
   Default `true` (Layer 4 single-main-queue mode — every atom's
   own_queue targets main; deterministic scheduling for existing
   tests). Set to `false` to opt into F32 concurrent mode
   (`-DCXC_SINGLE_MAIN_QUEUE=0` — atom queues target the global
   pool per L1's runtime check, stream queues drop main-target per
   L5, shutdown drain fires per L2). The flag value participates
   in the cache key so single-queue and concurrent builds of the
   same source don't share a binary.

   Returns {:m-path <path> :bin-path <path> :status <clang-exit-code>
            :stdout <clang-stdout> :stderr <clang-stderr>
            :cache-hit? <bool>}."
  ([source name out-dir]
   (compile-source-to-file source name out-dir {}))
  ([source name out-dir {:keys [target]
                         :or {target prelude/default-target}
                         :as opts}]
  (let [parsed   (parse/parse source)
        _        (validate-imports parsed)
        _        (prelude/validate-no-prelude-collisions! parsed)
        ;; hickey-cycle-303 (2026-11-24) — rewrite `print(x)` AST calls
        ;; into `console.write(x.to_string())` and auto-inject
        ;; `use console: Console` on atoms that pick up a rewrite. The
        ;; `lower-print` intrinsic (compiler-level bypass of the
        ;; capability model) retires; every stdout write now goes
        ;; through the Console capability. Runs before absorb so any
        ;; `console.write` rewrites get the plugin plumbing lifted on
        ;; the same pass.
        parsed   (plugin-manifest/rewrite-print-to-console-write parsed)
        ;; hickey-cycle-305b (2026-11-24) — durable rejection gate.
        ;; Any `print(x)` call that survives the pre-pass fires a
        ;; targeted diagnostic naming the retirement + the migration
        ;; path. Regression guard: a future pre-pass change that
        ;; silently misses a shape fails loudly here instead of
        ;; falling through to a cryptic lower-stage mismatch.
        parsed   (plugin-manifest/validate-no-print-remaining! parsed)
        ;; hickey-cycle-302 (2026-11-24) — absorb-atom-foreign-blocks
        ;; lifts inline `foreign "libname":` blocks declared in regular
        ;; `def Atom:` bodies into a module-level :def-plugin (append to
        ;; existing, synthesize if absent), injects `use plugin: Plugin`
        ;; into each absorbed atom, and synthesizes plugin.get wrappers
        ;; from `symbol "..." as <method>` entries. Runs BEFORE the A+B
        ;; auto-promote pass so lifted foreign surface is on a plugin
        ;; node when :plugin-atom-name synthesis walks the module.
        parsed   (plugin-manifest/absorb-atom-foreign-blocks parsed)
        ;; A+B (2026-11-20) — `def plugin X:` synthesizes a companion
        ;; wrapper atom from `symbol "..." as <method>` foreign entries.
        ;; Runs before validate-plugin-capability-uses! so the synthesized
        ;; `use plugin: Plugin` passes the linker gate alongside any
        ;; hand-written uses.
        parsed   (plugin-manifest/synthesize-plugin-wrapper-atom parsed)
        _        (plugin-manifest/validate-plugin-capability-uses! parsed)
        ;; FL-12 (2026-09-02): before extracting the manifest, rewrite
        ;; foreign-block signature type-refs matching registered
        ;; `type "NSFoo"` aliases to `Any` (id). This way B5's
        ;; foreign-index + FL-1's :foreign-ref nodes carry the
        ;; substituted signatures.
        parsed   (plugin-manifest/rewrite-objc-type-aliases parsed)
        ;; B5 (2026-09-02): resolve `plugin.get(LIT)` against the
        ;; module's `foreign "..."` blocks. Extract manifest first;
        ;; nil when this module isn't a plugin — resolver no-ops then.
        module-manifest (plugin-manifest/extract parsed)
        _        (plugin-manifest/validate-plugin-symbol-refs!
                   parsed module-manifest)
        _        (plugin-manifest/validate-plugin-callbacks!
                   parsed module-manifest)
        ;; FL-1 (2026-09-02): rewrite `plugin.get(LIT)` calls into
        ;; `:foreign-ref` AST nodes so lower/emit deal in resolved
        ;; symbols rather than `plugin.<method>` grammar. Runs after
        ;; B5 validation — every literal is guaranteed to resolve.
        parsed   (plugin-manifest/rewrite-plugin-refs parsed module-manifest)
        ;; FL-11 (2026-09-02): elide foreign-alias fields — fields
        ;; typed as `:foreign-fn-type` with `:foreign-ref` defaults
        ;; become source-level aliases; `self.<name>(args)` in the same
        ;; atom body gets rewritten to a direct foreign-ref call.
        parsed   (plugin-manifest/rewrite-foreign-alias-fields parsed)
        ;; F51 L3b(b.ii)-5c (2026-08-27) — enrich user AST with
        ;; `:resolves-to` provenance before concatenating with prelude.
        ;; Single-file callers implicitly declare into the `:main`
        ;; module (F51 L1 convention). Parse prelude separately and
        ;; concat ASTs so `:resolves-to` survives — no reparse of
        ;; concatenated source (mirrors b.ii-3 for multi-file).
        enriched-parsed
        (-> [{:module :main :nodes parsed}]
            resolve/resolve-references
            first
            :nodes)
        prelude-nodes (process-prelude-nodes target)
        full-parsed   (into (vec prelude-nodes) enriched-parsed)
        ;; S5b — surface the user's bundle overrides so compile-
        ;; parsed-to-file can thread them to bundle/assemble.
        bundle-overrides (select-keys module-manifest
                                      [:bundle-id :display-name
                                       :min-os-version])
        result        (compile-parsed-to-file
                        {:user-parsed enriched-parsed :full-parsed full-parsed}
                        name out-dir
                        (-> opts
                            (assoc :source-path (or (:source-path opts) name))
                            (assoc :bundle-overrides bundle-overrides)))]
    ;; B7 / F77 — emit `<binary>.cxc-caps` on successful compile. Single-
    ;; file entry has at most one plugin manifest (the source itself if it
    ;; carries `def plugin:`).
    (when (zero? (:status result))
      (plugin-manifest/emit-caps!
        (:bin-path result)
        (plugin-manifest/build-caps-map
          [(plugin-manifest/extract parsed)]
          target
          manifest/compiler-version)))
    result)))

(defn run-binary
  "Execute the compiled binary and return {:exit :stdout :stderr}."
  [bin-path]
  (let [{:keys [exit out err]} (shell/sh bin-path)]
    {:exit exit :stdout out :stderr err}))

(defn lower-source
  "S2a-v2 2026-11-30 — run the full parse → resolve → desugar →
   plugin-rewrite → lower pipeline on cxc source and return the
   lowered program (what `emit/emit` consumes).  No emit, no clang,
   no disk writes.  `cxc.hot-reload` uses this to pull a class +
   method AST out of a source file for delta generation.

   Pipeline must mirror `compile-source-to-file`'s pre-emit chain
   byte-for-byte or the delta-extracted method body would diverge
   from the host's lowered form."
  ([source]
   (lower-source source {}))
  ([source {:keys [target] :or {target prelude/default-target}}]
   (let [spec    (or (target/spec target)
                     (throw (ex-info (str "unknown target: " target
                                          ". Known: "
                                          (str/join ", " (target/known-targets)))
                                     {:target target})))
         parsed  (parse/parse source)
         _       (validate-imports parsed)
         _       (prelude/validate-no-prelude-collisions! parsed)
         parsed  (plugin-manifest/rewrite-print-to-console-write parsed)
         parsed  (plugin-manifest/validate-no-print-remaining! parsed)
         parsed  (plugin-manifest/absorb-atom-foreign-blocks parsed)
         parsed  (plugin-manifest/synthesize-plugin-wrapper-atom parsed)
         _       (plugin-manifest/validate-plugin-capability-uses! parsed)
         parsed  (plugin-manifest/rewrite-objc-type-aliases parsed)
         mm      (plugin-manifest/extract parsed)
         _       (plugin-manifest/validate-plugin-symbol-refs! parsed mm)
         _       (plugin-manifest/validate-plugin-callbacks! parsed mm)
         parsed  (plugin-manifest/rewrite-plugin-refs parsed mm)
         parsed  (plugin-manifest/rewrite-foreign-alias-fields parsed)
         enriched (-> [{:module :main :nodes parsed}]
                      resolve/resolve-references
                      first
                      :nodes)
         prelude-nodes (process-prelude-nodes target)
         full    (into (vec prelude-nodes) enriched)]
     (-> full
         prelude/desugar-prelude-class-members
         (lower/lower {:default-runtime-shape (:default-runtime-shape spec)})))))

;; ---------------------------------------------------------------------------
;; Multi-file compile (F51 L3b(b.ii)-3 — per-module AST-in path)
;;
;; Reads every `*.cxc` file under a root directory, parses each file
;; individually, validates imports against the stdlib manifest + user
;; modules, sorts modules topologically, enriches the per-file ASTs
;; with `:resolves-to` provenance metadata via
;; `resolve/resolve-references`, assembles a flat top-node stream
;; (synthetic `:module` marker per file for lower's attribution walk),
;; prepends the prelude AST, and feeds the whole thing directly to
;; `compile-parsed-to-file`. No source-level concatenation, no reparse
;; of a synthesized combined source — `:resolves-to` metadata now
;; flows all the way to `lower`.
;;
;; Stdlib import validation: `from std.<sub> import <name>` is
;; checked against the prelude — if the name isn't exported from
;; that module (or the module doesn't exist), compile fails cleanly
;; instead of hitting an inscrutable downstream unresolved-ref error.
;; ---------------------------------------------------------------------------

(def ^:private main-module-kw
  "F51 L1 — root of src-dir (and single-file compile) is module `:main`.
   Subdirectory named `main` collides with this — see
   `reject-reserved-main-subdir!`."
  :main)

(defn- derive-module-name
  "F51 L1 — derive a module keyword from a file's containing directory
   relative to `src-dir`. Files directly in `src-dir/` → `:main`;
   files in `src-dir/foo/` → `:foo`; files in `src-dir/foo/bar/` →
   `:foo.bar`."
  [^java.io.File src-dir ^java.io.File file]
  (let [parent (.getParentFile file)]
    (if (or (nil? parent) (= (.getCanonicalPath parent)
                             (.getCanonicalPath src-dir)))
      main-module-kw
      (let [src-path    (.getCanonicalPath src-dir)
            parent-path (.getCanonicalPath parent)
            rel         (if (clojure.string/starts-with? parent-path
                                                         (str src-path "/"))
                          (subs parent-path (inc (count src-path)))
                          parent-path)
            dotted      (clojure.string/replace rel "/" ".")]
        (keyword dotted)))))

;; `reject-user-module-header!` retired 2026-08-20 (F73). The parser
;; now hard-rejects `module <name>` at parse-time with a targeted
;; diagnostic; the build-time check is unreachable and removed.

(defn- rethrow-with-file
  "Prefix an `ExceptionInfo` message with the file name and tag the data
   with `:file`. Shared by the per-file preparation sites so the
   downstream diagnostic points at the offending input."
  [^java.io.File f ^clojure.lang.ExceptionInfo e]
  (throw (ex-info (str "in " (.getName f) ": " (.getMessage e))
                  (assoc (ex-data e) :file (.getPath f))
                  e)))

(defn- prepare-file
  "F51 L1 — parse one source file, run per-file validations, apply the
   plugin pipeline, and return `{:file :module :nodes}`. Any
   `ExceptionInfo` from parse, validation, or plugin extraction gets
   re-raised with the file prefix via `rethrow-with-file`.

   Validations run in order:
     1. parse
     2. import validity against prelude + user modules
     3. prelude-name collision (spec §4.20)
     4. plugin capability-use linker gate (F76 B4)
     5. plugin symbol-ref resolution against the file's own foreign
        blocks (F76 B5)

   Plugin pipeline (idempotent on non-plugin files):
     - FL-12 rewrite `type \"NSFoo\" as Alias` → `Any`
     - FL-1  rewrite `plugin.get(LIT)` → `:foreign-ref`
     - FL-11 elide foreign-alias fields"
  [^java.io.File f src module user-modules]
  (try
    (let [parsed        (parse/parse src)
          _             (validate-imports parsed user-modules)
          _             (prelude/validate-no-prelude-collisions! parsed)
          ;; hickey-cycle-303 (2026-11-24) — rewrite print(x) →
          ;; console.write(x.to_string()) + inject use-console on
          ;; atoms that pick up a rewrite. Runs before absorb so any
          ;; synthesized console.write gets the plugin plumbing lifted
          ;; on the same pass.
          parsed        (plugin-manifest/rewrite-print-to-console-write
                          parsed)
          ;; hickey-cycle-305b (2026-11-24) — durable rejection gate.
          ;; Any `print(x)` that survives the pre-pass fires a
          ;; targeted diagnostic. Regression guard against future
          ;; pre-pass walker drift.
          parsed        (plugin-manifest/validate-no-print-remaining!
                          parsed)
          ;; hickey-cycle-302 (2026-11-24) — absorb inline foreign
          ;; blocks declared in regular `def Atom:` bodies into a
          ;; module-level :def-plugin, synthesize `use plugin: Plugin`
          ;; + wrapper observables on the owning atoms.
          parsed        (plugin-manifest/absorb-atom-foreign-blocks
                          parsed)
          ;; A+B (2026-11-20) — synthesize the plugin wrapper atom from
          ;; `def plugin X:` + `symbol "..." as <method>` entries before
          ;; the linker gate walks top-nodes.
          parsed        (plugin-manifest/synthesize-plugin-wrapper-atom
                          parsed)
          _             (plugin-manifest/validate-plugin-capability-uses!
                          parsed)
          parsed        (plugin-manifest/rewrite-objc-type-aliases parsed)
          file-manifest (plugin-manifest/extract parsed)
          _             (plugin-manifest/validate-plugin-symbol-refs!
                          parsed file-manifest)
          _             (plugin-manifest/validate-plugin-callbacks!
                          parsed file-manifest)
          parsed        (plugin-manifest/rewrite-plugin-refs
                          parsed file-manifest)
          parsed        (plugin-manifest/rewrite-foreign-alias-fields
                          parsed)]
      {:file f :module module :nodes parsed})
    (catch clojure.lang.ExceptionInfo e
      (rethrow-with-file f e))))

(defn- reject-reserved-main-subdir!
  "F51 L1 — a subdirectory named `main` at any level under `src-dir`
   would collide with the reserved `:main` module (root of src-dir /
   single-file compile). Refuse at compile start."
  [^java.io.File src-dir]
  (doseq [^java.io.File d (file-seq src-dir)]
    (when (and (.isDirectory d)
               (= "main" (.getName d))
               (not= (.getCanonicalPath d) (.getCanonicalPath src-dir)))
      (throw (ex-info
              (str "F51 L1: subdirectory `" (.getPath d)
                   "` collides with the reserved `:main` module "
                   "(root of src-dir / single-file compile). Rename "
                   "the directory (any other name works).")
              {:kind :cxc-f51-reserved-directory-name
               :dir (.getPath d)})))))

(defn- reject-reserved-std-subdir!
  "A7 (2026-09-03) — `std.*` is the prelude/stdlib namespace. A user
   directory `<src-dir>/std/` (at src-dir root) would produce a
   `:std` (or `:std.foo`) user module that collides with the
   prelude-owned import namespace (`from std.args import Args`,
   `from std.collections import List`). Reject at compile start with
   a targeted diagnostic + rename suggestion. Nested `<src-dir>/foo/std/`
   is fine — the collision is only at the top level."
  [^java.io.File src-dir]
  (let [top-std (io/file src-dir "std")]
    (when (.isDirectory top-std)
      (throw (ex-info
              (str "A7: top-level `std/` directory in src-dir would "
                   "produce a user module in the reserved `std.*` namespace "
                   "(prelude/stdlib). Rename the directory — any other name "
                   "works, DNS-reverse (`com.<vendor>.<pkg>/`) or flat "
                   "(`vendor/<pkg>/`) are the recommended shapes.")
              {:kind :cxc-a7-reserved-std-namespace
               :dir (.getPath top-std)})))))

(defn- decls-by-module
  "Group declaration occurrences by `{module → {name → [file ...]}}`
   across a `files-with-nodes` sequence. Shared by the duplicate-decl
   and import-decl-collision guards."
  [files-with-nodes]
  (reduce (fn [acc {:keys [module nodes file]}]
            (reduce (fn [acc n]
                      (if (contains? resolve/declaration-kinds (:node n))
                        (update-in acc [module (:name n)]
                                   (fnil conj []) file)
                        acc))
                    acc nodes))
          {}
          files-with-nodes))

(defn- reject-duplicate-declarations-per-module!
  "F51 L1 — a declared name may appear at most once per module. Fires
   with the offending name and both module positions so the user can
   fix the collision."
  [files-with-nodes]
  (let [by-module (decls-by-module files-with-nodes)]
    (doseq [[module by-name] by-module
            [nm files] by-name
            :when (> (count files) 1)]
      (throw (ex-info
              (str "F51 L1: declaration `" nm "` appears more than once "
                   "in module `" (name module) "` (files: "
                   (mapv #(.getName ^java.io.File %) files) ").")
              {:kind :cxc-f51-duplicate-declaration-in-module
               :module module :name nm
               :files (mapv #(.getPath ^java.io.File %) files)})))))

;; F51 L3a (2026-08-23) — user declarations must not collide with a
;; locally-bound imported name in the same module. Local binding of
;; `from X import Foo` is `Foo`; `from X import Foo as Bar` binds
;; `Bar` (so `def Foo:` alongside the aliased import is fine, but
;; `def Bar:` collides). `import X` binds `X`; `import X as Y` binds
;; `Y`. Fix-it: drop one, or add `as` to the import.
;;
;; Full namespace-scoped resolution (L3b) retired the flat-namespace
;; source concatenation (b.ii-3/4). Unresolved-name / ambiguous-import
;; diagnostics still WARN today via `warn-unscoped-type-refs!` and
;; harden into errors at b.ii-5e when the short-name fallback in
;; `lower/decl-lookup` retires.

(defn- import-local-bindings
  "Return [{:name <local-binding> :source <surface>} ...] for a parsed
   file — the names the import statements bind into local scope. Used
   by `reject-import-collides-with-decl!` for collision detection."
  [nodes]
  (into []
        (mapcat
          (fn [n]
            (case (:node n)
              :from-import
              (map (fn [entry]
                     {:name   (or (:as entry) (:name entry))
                      :source (str "from " (:from n) " import "
                                   (:name entry)
                                   (when (:as entry)
                                     (str " as " (:as entry))))})
                   (:names n))
              :import
              [{:name   (or (:as n) (:from n))
                :source (str "import " (:from n)
                             (when (:as n) (str " as " (:as n))))}]
              nil)))
        nodes))

(defn- reject-import-collides-with-decl!
  "F51 L3a — a user declaration and an imported name that bind the
   same identifier in the same module cannot coexist. Fires with the
   colliding name, the module, both file positions, and the import
   surface so the user can either drop one or add `as`."
  [files-with-nodes]
  (let [decls             (decls-by-module files-with-nodes)
        imports-by-module (reduce
                            (fn [acc {:keys [module nodes file]}]
                              (reduce (fn [acc {:keys [name source]}]
                                        (update-in acc [module name]
                                                   (fnil conj [])
                                                   {:file file :source source}))
                                      acc (import-local-bindings nodes)))
                            {} files-with-nodes)]
    (doseq [[module by-name] imports-by-module
            [nm entries]     by-name
            :let [decl-files (get-in decls [module nm])]
            :when (seq decl-files)]
      (throw (ex-info
              (str "F51 L3a: `" nm "` in module `" (name module)
                   "` is both declared (in "
                   (mapv #(.getName ^java.io.File %) decl-files)
                   ") and imported (via `"
                   (:source (first entries)) "` in "
                   (mapv #(.getName ^java.io.File (:file %)) entries)
                   "). Rename the declaration, drop the import, or "
                   "add `as <alias>` to the import.")
              {:kind          :cxc-f51-import-collides-with-decl
               :module        module :name nm
               :decl-files    (mapv #(.getPath ^java.io.File %) decl-files)
               :import-files  (mapv #(.getPath ^java.io.File (:file %)) entries)
               :import-source (:source (first entries))})))))

;; ---------------------------------------------------------------------------
;; F51 L3b (a) — compat-scan for unscoped type references.
;;
;; Warn users about cross-module type references that would fail once
;; `lower/decl-lookup`'s short-name fallback retires (b.ii-5e). The
;; b.ii-5a-c wiring already consumes the `:resolves-to` hint that
;; b.ii-1's resolver produces (multi-file: b.ii-3; single-file:
;; b.ii-5c), so cross-module refs with a hint resolve strictly today
;; — the short-name fallback catches unmigrated sites and cases
;; where the hint is nil. The check remains advisory; hardens into
;; an error at b.ii-5e. Users see one line per unresolved ref
;; pointing at the file and the module the ref would need to import.
;; ---------------------------------------------------------------------------

(defn- warn-unscoped-type-refs!
  "Emit a stderr warning per type-ref whose name doesn't resolve inside
   its module's scope (own decls + imports + prelude). Fires from
   `compile-directory-to-file` after collision + cycle checks so users
   see the harder-error diagnostics first.

   L3b (b.i) enhancement: when the unscoped name IS declared somewhere
   in the program, the warning names the declaring module(s) so users
   have a concrete import to add. Three shapes:
   - Declared in exactly one module → point at that module.
   - Declared in multiple modules → list them; user must qualify to
     disambiguate.
   - Not declared anywhere → surfaces as `undefined`; user needs to
     define the type or fix a typo."
  [files-with-nodes]
  (binding [*out* *err*]
    (doseq [{:keys [module file name declared-in]}
            (resolve/find-unscoped-type-refs files-with-nodes)]
      (let [where (str "type-ref `" name
                       "` in module `" (clojure.core/name module)
                       "` (" (.getName ^java.io.File file) ")")]
        (println
         (str "warning: F51 L3b: " where
              (case (count declared-in)
                0 (str " is undefined — no module in this program declares `"
                       name "`. Check for a typo or add the declaration.")
                1 (str " isn't imported here — `" name "` is declared in module `"
                       (clojure.core/name (first declared-in))
                       "`. Add `from " (clojure.core/name (first declared-in))
                       " import " name "` before lower's short-"
                       "name fallback is retired.")
                (str " is ambiguous — `" name "` is declared in "
                     (count declared-in) " modules ("
                     (str/join ", " (map clojure.core/name declared-in))
                     "). Qualify the reference (`<module>." name "`) or "
                     "add a `from <module> import " name " as <alias>` "
                     "before lower's short-name fallback is retired."))))))))

;; ---------------------------------------------------------------------------
;; F51 L2 — Module import dependency graph + topological order + cycle detection.
;; ---------------------------------------------------------------------------

(def ^:private prelude-module-kws
  "Prelude modules pre-seeded as `already resolved` in the dep graph;
   user modules never wait on them and cycles across them are impossible."
  (into #{} (map keyword) (keys stdlib-manifest)))

(defn- file-imports
  "F51 L2 + F52 L1 — return a set of imported module keywords for a
   parsed file. Both `:from-import` (`from X import a`) and `:import`
   (`import X` / `import X as Y`) contribute an edge to module `X`."
  [nodes]
  (into #{}
        (comp (filter #(contains? #{:from-import :import} (:node %)))
              (map #(keyword (:from %))))
        nodes))

(defn- module-dependency-graph
  "F51 L2 — `{module-kw → #{imported-module-kws}}` from per-file parsed
   nodes tagged with their derived module. Files in the same module
   contribute additively; prelude edges stay in the graph and are
   filtered out at cycle/topsort time."
  [files-with-nodes]
  (reduce (fn [acc {:keys [module nodes]}]
            (update acc module (fnil into #{}) (file-imports nodes)))
          {} files-with-nodes))

(defn- reject-self-imports!
  "F51 L2 — a module importing itself is trivially wrong."
  [graph]
  (doseq [[m deps] graph
          :when (contains? deps m)]
    (throw (ex-info
            (str "F51 L2: module `" (name m) "` imports itself "
                 "(`from " (name m) " import ...`) — remove the self-import")
            {:kind :cxc-f51-self-import :module m}))))

(defn- reject-unknown-imports!
  "F51 L2 — every imported module must be a known user module or prelude."
  [graph user-modules]
  (let [known (into prelude-module-kws user-modules)]
    (doseq [[m deps] graph
            d deps
            :when (not (contains? known d))]
      (throw (ex-info
              (str "F51 L2: module `" (name m) "` imports unknown module `"
                   (name d) "` — must be another user module in src-dir "
                   "or a prelude module")
              {:kind :cxc-f51-unknown-module :module m :imported d})))))

(defn- find-cycle
  "F51 L2 — DFS with in-path / fully-done marking. Returns a vector of
   module keywords `[m1 m2 ... mN m1]` forming a cycle, or nil if
   `user-graph` (user-module edges only) is acyclic. Deterministic —
   nodes and children visited in sorted-name order."
  [user-graph]
  (let [in-path    (atom #{})
        fully-done (atom #{})
        cycle      (atom nil)]
    (letfn [(dfs [node path]
              (when-not @cycle
                (cond
                  (contains? @in-path node)
                  (let [idx (.indexOf ^clojure.lang.PersistentVector
                                      path node)]
                    (reset! cycle (conj (subvec path idx) node)))

                  (contains? @fully-done node) nil

                  :else
                  (do
                    (swap! in-path conj node)
                    (doseq [child (sort (get user-graph node #{}))
                            :while (not @cycle)]
                      (dfs child (conj path node)))
                    (swap! in-path disj node)
                    (swap! fully-done conj node)))))]
      (doseq [n (sort (keys user-graph))
              :while (not @cycle)]
        (dfs n []))
      @cycle)))

(defn- topological-sort
  "F51 L2 — Kahn's algorithm on user modules (prelude edges pruned).
   Returns a vector of module keywords in dependency order (imports
   first). Throws `:cxc-f51-module-cycle` with the offending cycle path
   if the graph is cyclic. Deterministic tie-break by sorted module
   name."
  [graph user-modules]
  (let [user-graph (into {} (map (fn [m]
                                   [m (into #{} (filter user-modules)
                                            (get graph m #{}))]))
                        user-modules)]
    (when-let [c (find-cycle user-graph)]
      (throw (ex-info
              (str "F51 L2: module import cycle: "
                   (clojure.string/join " → " (map name c)))
              {:kind :cxc-f51-module-cycle :cycle c})))
    (let [in-degree (into {} (map (fn [[m deps]] [m (count deps)])) user-graph)
          consumers (reduce (fn [acc [m deps]]
                              (reduce (fn [a d]
                                        (update a d (fnil conj #{}) m))
                                      acc deps))
                            {} user-graph)]
      (loop [in-deg in-degree
             sorted []
             ready  (into (sorted-set)
                          (keep (fn [[m d]] (when (zero? d) m)) in-deg))]
        (if (empty? ready)
          sorted
          (let [m (first ready)
                cs (get consumers m #{})
                in-deg' (reduce (fn [acc c] (update acc c dec))
                                in-deg cs)
                new-ready (keep (fn [c] (when (zero? (get in-deg' c 1)) c))
                                cs)]
            (recur in-deg' (conj sorted m)
                   (into (disj ready m) new-ready))))))))

(defn- sort-files-by-module-order
  "F51 L2 — reorder `files-with-nodes` so that a module's files appear
   after every module they import. Within a module, files keep their
   incoming sorted-path order for determinism."
  [files-with-nodes sorted-modules]
  (let [module-rank (zipmap sorted-modules (range))]
    (sort-by (fn [{:keys [module file]}]
               [(get module-rank module Long/MAX_VALUE)
                (.getPath ^java.io.File file)])
             files-with-nodes)))

;; ---------------------------------------------------------------------------
;; F53 L1 — per-module manifest emission (post-successful-compile).
;;
;; For every user module, group its files, compute a source hash across
;; the sorted file contents, gather its import nodes, and hand the
;; per-module descriptor to `manifest/emit-manifest!`. The symbol
;; table is derived from the concatenated file nodes so entries carry
;; correct `:module` provenance for filtering downstream.
;; ---------------------------------------------------------------------------

(defn- iso-utc-now
  "Return the current UTC instant formatted as an ISO-8601 string
   without sub-second precision (`2026-08-23T12:34:56Z`). Kept in one
   place so future manifest changes can shift to a fixed clock for
   deterministic tests."
  []
  (let [inst (java.time.Instant/now)]
    (-> inst
        (.truncatedTo java.time.temporal.ChronoUnit/SECONDS)
        (.toString))))

(defn- symbol-table-across-modules
  "Build a unified symbol table across every file in every user
   module. Prepends a synthetic `:module <name>` node before each
   file's parsed nodes so `resolve/build-symbol-table` attributes
   each declaration to its owning module. Prelude decls aren't part
   of these files, so per-module filtering later yields only
   user-declared entries."
  [files-with-nodes]
  (let [tagged (mapcat (fn [{:keys [module nodes]}]
                         (cons {:node :module :name (clojure.core/name module)}
                               nodes))
                       files-with-nodes)]
    (resolve/build-symbol-table (vec tagged))))

(defn- for-module
  "Shared filter head for the per-module aggregation helpers below —
   restrict `files-with-nodes` to entries whose `:module` matches
   `module`, then run the caller's `xform` over them."
  [files-with-nodes module xform]
  (into [] (comp (filter #(= module (:module %))) xform) files-with-nodes))

(defn- import-nodes-for-module [files-with-nodes module]
  (for-module files-with-nodes module
              (comp (mapcat :nodes)
                    (filter #(contains? #{:from-import :import} (:node %))))))

(defn- source-hash-for-module [files-with-nodes module]
  (sha256-hex
    (clojure.string/join
      "\n"
      (for-module files-with-nodes module (map #(slurp (:file %)))))))

(defn- source-files-for-module [files-with-nodes module]
  (for-module files-with-nodes module
              (comp (map #(.getPath ^java.io.File (:file %)))
                    (map str))))

;; `user-metadata-from-symbol-table` retired 2026-08-30 with the
;; annotation-grammar-retirement wave. `:metadata-annotations` no
;; longer exists on symbol-table entries (resolve.clj pipe-through
;; deleted alongside `@metadata(...)` grammar retirement). When a
;; replacement user-metadata surface lands, a new source function
;; goes here.

(defn- emit-module-manifests!
  "F53 L1 — write `<out-dir>/<module>.cxc-manifest.json` for every
   user module present in `files-with-nodes`. Deterministic order:
   modules sorted by name for reproducible builds."
  [out-dir files-with-nodes]
  (let [symbol-table (symbol-table-across-modules files-with-nodes)
        compiled-at  (iso-utc-now)
        modules      (into (sorted-set) (map :module) files-with-nodes)]
    (doseq [module modules]
      (manifest/emit-manifest!
        (io/file out-dir)
        module
        (manifest/build-manifest
          {:module        module
           :source-files  (source-files-for-module files-with-nodes module)
           :source-hash   (source-hash-for-module files-with-nodes module)
           :symbol-table  symbol-table
           :imports       (import-nodes-for-module files-with-nodes module)
           :compiled-at   compiled-at})))))

(defn compile-directory-to-file
  "Compile every `*.cxc` file under `src-dir` as one program. Files
   are read in sorted order (stable across runs), imports are
   validated against the stdlib manifest, per-file ASTs are enriched
   with `:resolves-to` provenance via `resolve/resolve-references`
   (F51 L3b(b.ii)-3), and the assembled top-node stream (synthetic
   `:module` markers per file + prepended prelude AST) feeds directly
   to `compile-parsed-to-file` — no source-level concat, no reparse.

   Cross-module scoping surfaces as WARN via
   `warn-unscoped-type-refs!` today; b.ii-5e retires
   `lower/decl-lookup`'s short-name fallback and turns the check into
   a hard error.

   F55 Landing 3: `opts` map with `:target` selects the platform
   prelude; passed through to `compile-source-to-file`.

   F53 L1: on successful compile, emits `<module>.cxc-manifest.json`
   for every user module under `out-dir`.

   F52 L3: `opts :source-overrides {module → path}` replaces the
   on-disk source for the named module with `(slurp path)`. The
   file's provenance (path, derived module) stays unchanged — only
   the source string is substituted. Overrides for modules that
   aren't discovered under `src-dir` are silently ignored with a
   stderr warning (they don't add new modules; that's a follow-up).
   Useful for tests, mocks, or platform-specific implementations.

   Same return shape as compile-source-to-file."
  ([src-dir name out-dir]
   (compile-directory-to-file src-dir name out-dir {}))
  ([src-dir name out-dir opts]
  (let [dir     (io/file src-dir)
        _       (when-not (.isDirectory dir)
                  (throw (ex-info (str "src-dir is not a directory: " src-dir)
                                  {:src-dir src-dir})))
        ;; F51 L1 — refuse `src-dir/main/` up front; it would produce
        ;; a `:main` module colliding with the root's default.
        _       (reject-reserved-main-subdir! dir)
        ;; A7 (2026-09-03) — refuse `src-dir/std/` up front; user
        ;; modules must not squat on the prelude namespace.
        _       (reject-reserved-std-subdir! dir)
        ;; A7 — read `project.cxc` at src-dir root (if present),
        ;; fetch any declared deps, then walk src-dir + each cached
        ;; dep path as extra roots. Files under a dep's cache path
        ;; derive their module name from THAT cache path (not src-dir),
        ;; so `<cache>/<sha>/com/acme/http_claude/*.cxc` resolves as
        ;; module `:com.acme.http_claude` regardless of where the
        ;; user's src-dir lives.
        manifest         (cxc-project/read-manifest dir)
        resolved-deps    (when manifest
                           (cxc-project/resolve-and-populate! dir manifest))
        extra-roots      (mapv #(io/file (:cache-path %)) resolved-deps)
        manifest-file    (cxc-project/manifest-file dir)
        ;; S6b — never scoop files from the current out-dir. The
        ;; cxc-generated .m lives there, and if the user's out-dir
        ;; sits under src-dir (e.g. `./build/` next to the sources)
        ;; a second compile would collect the previous run's .m as
        ;; an "extra source" and clang would double-link every
        ;; cxc-emitted class, producing hundreds of duplicate
        ;; symbols. Canonical-path comparison tolerates `.` / `..`
        ;; in either path.
        out-dir-canon    (.getCanonicalPath (io/file out-dir))
        under-out-dir?   (fn [^java.io.File f]
                           (let [p (.getCanonicalPath f)]
                             (or (= p out-dir-canon)
                                 (.startsWith p (str out-dir-canon "/")))))
        exclude-file?    (fn [^java.io.File f]
                           (or (and manifest-file
                                    (= (.getCanonicalPath f)
                                       (.getCanonicalPath ^java.io.File manifest-file)))
                               (under-out-dir? f)))
        collect-cxc      (fn [^java.io.File root]
                           (->> (file-seq root)
                                (filter #(and (.isFile ^java.io.File %)
                                              (.endsWith (.getName ^java.io.File %) ".cxc")
                                              (not (exclude-file? %))))))
        ;; S5c — co-located ObjC shim sources. clang compiles them
        ;; alongside the cxc-generated .m. Lets a user plugin ship a
        ;; `foreign "lib":` block AND its backing C functions in one
        ;; project without a separate .dylib or build.sh. Discovery
        ;; filters by path only: anything under the current build's
        ;; out-dir or a `.cxc-cache` subtree is excluded.
        under-cache?     (fn [^java.io.File f]
                           (loop [p (.getParentFile f)]
                             (cond
                               (nil? p) false
                               (= ".cxc-cache" (.getName p)) true
                               :else (recur (.getParentFile p)))))
        collect-objc     (fn [^java.io.File root]
                           (->> (file-seq root)
                                (filter #(and (.isFile ^java.io.File %)
                                              (.endsWith (.getName ^java.io.File %) ".m")
                                              (not (under-out-dir? %))
                                              (not (under-cache? %))))))
        ;; Shipped per-target prelude extensions (e.g. appkit on macOS).
        ;; We pre-scan user cxc files for `from <module> import` of a
        ;; known shipped module, and when one matches, add the shipped
        ;; target dir as an extra-root. The multi-file compile then
        ;; discovers the shipped <module>/*.cxc + co-located libappkit.m
        ;; through the same path as any other dep, deriving module
        ;; keyword from the subdir name. Non-GUI programs incur no
        ;; shipped-dep scan cost (dir not added).
        src-cxc-pre     (collect-cxc dir)
        import-pattern  #"(?m)^\s*from\s+([a-z_][a-z0-9_]*)\s+import\b"
        src-imports     (into #{}
                              (comp (mapcat (fn [^java.io.File f]
                                              (re-seq import-pattern (slurp f))))
                                    (map second))
                              src-cxc-pre)
        target-kw       (:target opts prelude/default-target)
        shipped-ext-dir (fn [mod-name]
                          (when (and (= target-kw :macos)
                                     (contains? src-imports mod-name))
                            (some-> (io/resource
                                      (str "prelude/target/macos/" mod-name))
                                    io/file)))
        shipped-roots   (into [] (keep shipped-ext-dir) ["appkit"])
        ;; Each shipped extension root sits at the module-dir level
        ;; (e.g. .../macos/appkit/), so pass the PARENT as the extra
        ;; root — derive-module-name is relative to the extra root, and
        ;; we want files under appkit/ to derive module `:appkit`.
        shipped-extra-roots (into []
                                  (distinct)
                                  (map #(.getParentFile ^java.io.File %)
                                       shipped-roots))
        extra-roots     (vec (concat extra-roots shipped-extra-roots))
        files-with-roots (->> (into [{:root dir :files (collect-cxc dir)}]
                                    (map (fn [r] {:root r :files (collect-cxc r)}))
                                    extra-roots)
                              (mapcat (fn [{:keys [root files]}]
                                        (map (fn [f] {:root root :file f}) files)))
                              (sort-by #(.getPath ^java.io.File (:file %)))
                              vec)
        files            (mapv :file files-with-roots)
        ;; S5c — auto-discover .m files anywhere under src-dir (and
        ;; declared dep roots). Caller-provided :extra-sources in
        ;; opts are additive.
        objc-files       (vec (concat (collect-objc dir)
                                      (mapcat collect-objc extra-roots)))
        objc-paths       (mapv #(.getPath ^java.io.File %) objc-files)
        root-for-file    (into {} (map (juxt :file :root) files-with-roots))
        module-of-file   (fn [^java.io.File f]
                           (derive-module-name (root-for-file f) f))
        ;; F52 L3 — resolve source overrides against discovered modules.
        ;; Keys accept string or keyword; normalize to keyword to match
        ;; `derive-module-name`'s return type. CLI callers pass strings;
        ;; Clojure callers may pass keywords directly.
        source-overrides (reduce-kv (fn [m k v]
                                      (assoc m (keyword (clojure.core/name k)) v))
                                    {}
                                    (:source-overrides opts {}))
        discovered-modules (into #{} (map module-of-file) files)
        _        (doseq [[m _] source-overrides
                         :when (not (contains? discovered-modules m))]
                   (eprintln (str "warning: source override for `"
                                  (clojure.core/name m)
                                  "` targets a module not discovered under "
                                  src-dir " — ignored (F52 L3).")))
        srcs    (mapv (fn [^java.io.File f]
                        (let [m (module-of-file f)]
                          (if-let [override-path (get source-overrides m)]
                            (slurp override-path)
                            (slurp f))))
                      files)
        ;; F51 L2 — enumerate user modules up-front so per-file import
        ;; validation can accept `from <user-module> import ...`.
        user-modules (into #{} (map module-of-file) files)
        ;; F51 L1 — parse each file separately, tag with derived
        ;; module, and check import validity against prelude + user modules.
        files-with-nodes
        (mapv (fn [[^java.io.File f src]]
                (prepare-file f src (module-of-file f) user-modules))
              (map vector files srcs))
        _       (reject-duplicate-declarations-per-module! files-with-nodes)
        ;; F51 L2 — build the module import dep graph, reject self-imports
        ;; and unknown-module imports, then topologically sort user modules.
        ;; Files re-ordered so imported modules appear in the flat top-node
        ;; stream before their consumers (deterministic tie-break by sorted
        ;; file path within a module).
        dep-graph        (module-dependency-graph files-with-nodes)
        _                (reject-self-imports! dep-graph)
        _                (reject-unknown-imports! dep-graph user-modules)
        ;; F51 L3a — collision check runs after structural import validity
        ;; so more specific diagnostics (self-import, unknown-module) fire
        ;; first when both would apply.
        _                (reject-import-collides-with-decl! files-with-nodes)
        ;; F51 L3b (a) — compat scan: emit a WARN for every type-ref that
        ;; wouldn't resolve under strict per-module scoping (own decls +
        ;; imports + prelude). Lower's short-name fallback still accepts
        ;; these references today; a future consumer-wiring landing will
        ;; retire the fallback and turn each unresolved ref into a hard
        ;; error. Fires only for cross-module implicit references —
        ;; same-module and prelude refs stay silent.
        _                (warn-unscoped-type-refs! files-with-nodes)
        sorted-modules   (topological-sort dep-graph user-modules)
        files-with-nodes (sort-files-by-module-order files-with-nodes
                                                     sorted-modules)
        ;; F51 L3b(b.ii)-3 — retire the concat+reparse shim. Enrich each
        ;; per-file AST with `:resolves-to` provenance metadata via
        ;; `resolve/resolve-references`, then assemble a flat top-node
        ;; stream (synthetic `:module` marker per file for lower's
        ;; module-attribution walk), prepend the prelude AST, and feed
        ;; directly into `compile-parsed-to-file`. The `:resolves-to`
        ;; metadata now survives to lower (previously stripped by the
        ;; reparse) — activating the qualified-lookup path in
        ;; `resolve-decl-lookup` for any future consumer.
        enriched-files   (resolve/resolve-references files-with-nodes)
        user-parsed      (into []
                               (mapcat (fn [{:keys [module nodes]}]
                                         (cons {:node :module
                                                :name (clojure.core/name module)}
                                               nodes)))
                               enriched-files)
        prelude-nodes    (process-prelude-nodes
                           (:target opts prelude/default-target))
        full-parsed      (into (vec prelude-nodes) user-parsed)
        ;; S5c — merge directory-discovered .m files with any caller-
        ;; supplied :extra-sources; dedup to avoid double-compilation.
        extra-sources    (vec (distinct (concat (:extra-sources opts [])
                                                objc-paths)))
        ;; hickey-cycle-289 — R3 #9 slice. Aggregate bundle overrides
        ;; across module manifests; single-file build already did this,
        ;; directory build was dropping them.
        bundle-overrides (aggregate-bundle-overrides
                           (plugin-manifest/extract-all-manifests
                             (map :nodes files-with-nodes)))
        result           (compile-parsed-to-file
                           {:user-parsed user-parsed :full-parsed full-parsed}
                           name out-dir
                           (-> opts
                               (assoc :source-path (or (:source-path opts) name))
                               (assoc :extra-sources extra-sources)
                               (assoc :src-dir src-dir)
                               (assoc :bundle-overrides bundle-overrides)))]
    ;; F53 L1 — emit one `<module>.cxc-manifest.json` per user module.
    ;; F53 L2 — emit `cxc-deps.json` at out-dir root capturing the
    ;; program-wide module dependency graph.
    ;; Only fires on successful compile so a clang failure doesn't
    ;; leave behind manifests for code that didn't build.
    (when (zero? (:status result))
      (emit-module-manifests! out-dir files-with-nodes)
      (manifest/emit-dep-graph!
        (io/file out-dir)
        (manifest/build-dep-graph
          {:graph          dep-graph
           :user-modules   user-modules
           :sorted-modules sorted-modules
           :compiled-at    (iso-utc-now)}))
      ;; B7 / F77 — union all reachable plugin modules' manifests into
      ;; one `<binary>.cxc-caps` sidecar. Per-file manifests come from
      ;; `files-with-nodes` (post-import validation); non-plugin files
      ;; contribute nil (filtered by build-caps-map).
      (plugin-manifest/emit-caps!
        (:bin-path result)
        (plugin-manifest/build-caps-map
          (plugin-manifest/extract-all-manifests
            (map :nodes files-with-nodes))
          (:target opts prelude/default-target)
          manifest/compiler-version)))
    result)))
