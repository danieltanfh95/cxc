(ns cxc.build-test
  "End-to-end regression: cxc source → binary → run → verify stdout.

   Each source program lives as a standalone `.cxc` file under
   `compiler/examples/` so it can be read, hand-run, and iterated on
   outside the test harness. See `examples/README.md` for the current
   coverage table and how to add a new one."
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.string :as str]
            [clojure.java.shell :as shell]
            [cxc.build :as build]
            [cxc.diagnostics :as diag]
            [cxc.parse]
            [cxc.prelude :as prelude]
            [cxc.resolve :as resolve]
            [cxc.target]))

(defmacro ^:private is-cxc-error
  "Shorthand for `(is (thrown-with-msg? clojure.lang.ExceptionInfo re body))`."
  [re & body]
  `(is (~'thrown-with-msg? clojure.lang.ExceptionInfo ~re ~@body)))

(defn- tmp-dir []
  (let [d (java.nio.file.Files/createTempDirectory
           "cxc-test-" (into-array java.nio.file.attribute.FileAttribute []))]
    (.toFile d)))

(defn- write-file! [^java.io.File dir rel-path content]
  (let [f (java.io.File. dir rel-path)]
    (.mkdirs (.getParentFile f))
    (spit f content)
    f))

(defn- example [name] (slurp (str "examples/" name ".cxc")))

(defn- compile-and-run
  "Compile the named example, run the binary, return {:status :stdout}.
   Fails the surrounding test with clang stderr if compilation fails."
  [example-name]
  (let [src     (example example-name)
        out-dir (tmp-dir)
        {:keys [status stderr bin-path]}
        (build/compile-source-to-file src example-name (.getPath out-dir))]
    (is (zero? status) (str "clang failed for " example-name ":\n" stderr))
    (when (zero? status)
      (build/run-binary bin-path))))

(defn- compile-and-run-concurrent
  "F32 L1b — compile the named example under concurrent mode
   (`:single-queue? false`), run the binary, return {:status :stdout}.
   Exercises the F32 concurrent runtime end-to-end (L1 emit-guarded
   queue target selection, L2 shutdown drain, L3 runtime cycle
   detector, L5 stream queue). Only safe pre-L4 for programs whose
   cross-atom reads all go through observables/methods (which hop
   via cxc_send_async / cxc_wait_for_processing) rather than direct
   `.field` reads (which would need atomic-pointer-swap)."
  [example-name]
  (let [src     (example example-name)
        out-dir (tmp-dir)
        {:keys [status stderr bin-path]}
        (build/compile-source-to-file src example-name (.getPath out-dir)
                                      {:single-queue? false})]
    (is (zero? status)
        (str "concurrent-mode clang failed for " example-name ":\n" stderr))
    (when (zero? status)
      (build/run-binary bin-path))))

(deftest hickey-cycle-289-aggregate-bundle-overrides
  (testing "hickey-cycle-289 (2026-11-21) — R3 #9. Single-file compilation honored :bundle-id / :display-name / :min-os-version from the module manifest and passed them as :bundle-overrides. Directory compilation dropped them silently — the same manifest produced two different bundles depending on entry path. The aggregator walks every file's manifest, keeps each bundle key when exactly one module names it, and raises on conflict so the user picks one owning module."
    (testing "empty manifests → empty overrides"
      (is (= {} (build/aggregate-bundle-overrides []))))

    (testing "non-plugin files (nil manifests) contribute nothing"
      (is (= {} (build/aggregate-bundle-overrides [nil nil nil]))))

    (testing "one module owns all three keys → forwarded verbatim"
      (is (= {:bundle-id      "com.example.app"
              :display-name   "ExampleApp"
              :min-os-version "14.0"}
             (build/aggregate-bundle-overrides
               [nil
                {:bundle-id      "com.example.app"
                 :display-name   "ExampleApp"
                 :min-os-version "14.0"}
                nil]))))

    (testing "distinct keys from different modules merge"
      (is (= {:bundle-id    "a"
              :display-name "B"}
             (build/aggregate-bundle-overrides
               [{:bundle-id "a"}
                {:display-name "B"}]))))

    (testing "two modules naming the same bundle-id with the same value is fine"
      ;; A plugin module and an app module can both carry the same display
      ;; metadata; only a *disagreement* is the user error.
      (is (= {:bundle-id "a"}
             (build/aggregate-bundle-overrides
               [{:bundle-id "a"} {:bundle-id "a"}]))))

    (testing "conflicting bundle-ids raise, naming both values"
      (let [ex (try
                 (build/aggregate-bundle-overrides
                   [{:bundle-id "a"} {:bundle-id "b"}])
                 nil
                 (catch Exception e e))]
        (is (some? ex))
        (is (= :bundle-id (:key (ex-data ex))))
        (is (= [:cxc-user-error] [(:kind (ex-data ex))]))
        (is (re-find #"bundle-id" (.getMessage ^Exception ex)))
        (is (re-find #"\"a\".*\"b\"|\"b\".*\"a\"" (.getMessage ^Exception ex)))))))

(deftest hickey-cycle-290-cache-key-covers-clang-invocation
  (testing "hickey-cycle-290 (2026-11-21) — R3 #1. Pre-cycle the tier-1 binary-cache SHA hashed only emit output, queue/trace flags, target keyword and extra-source content. A target-spec edit (triple, SDK, frameworks, min-version) or a Linux shim-header / shim-.o change could leave a stale cache hit serving the previous binary because nothing about the clang invocation participated in the key. The post-cycle key folds the full clang argv plus every local build input's content hash; identical keys now imply identical binaries."
    (let [cache-key-input #'cxc.build/cache-key-input
          hash-file       #'cxc.build/hash-file-content
          base {:m-src                 "int main(){return 0;}"
                :single-queue?         true
                :trace?                false
                :target                :macos
                :clang-prefix          ["clang"]
                :clang-foundation-args ["-framework" "Foundation"]
                :extra-sources         []
                :shim-inputs           []}]

      (testing "identical ingredients → identical key"
        (is (= (cache-key-input base) (cache-key-input base))))

      (testing "m-src change moves the key"
        (is (not= (cache-key-input base)
                  (cache-key-input (assoc base :m-src "int main(){return 1;}")))))

      (testing "clang prefix change (xcrun wrap) moves the key"
        ;; Pre-cycle: cxc.target/clang-command edits (switching between
        ;; `[\"clang\"]` and `[\"xcrun\" \"-sdk\" \"...\" \"clang\"]`)
        ;; left the SHA unchanged because prefix never entered the hash.
        (is (not= (cache-key-input base)
                  (cache-key-input
                    (assoc base :clang-prefix
                                ["xcrun" "-sdk" "iphonesimulator" "clang"])))))

      (testing "clang foundation-args change (framework addition) moves the key"
        ;; Target-registry edits that add a framework — e.g. an iOS target
        ;; picking up `AVFoundation` — now invalidate the cached binary.
        (is (not= (cache-key-input base)
                  (cache-key-input
                    (update base :clang-foundation-args
                            conj "-framework" "UIKit")))))

      (testing "target keyword change moves the key even when clang argv agrees"
        (is (not= (cache-key-input base)
                  (cache-key-input (assoc base :target :ios-sim)))))

      (testing "queue-mode flag moves the key"
        (is (not= (cache-key-input base)
                  (cache-key-input (assoc base :single-queue? false)))))

      (testing "trace flag moves the key"
        (is (not= (cache-key-input base)
                  (cache-key-input (assoc base :trace? true)))))

      (testing "shim content change moves the key"
        ;; The Linux shim header + .o are part of the compiled binary;
        ;; pre-cycle a shim edit would leave a cache hit from the prior
        ;; header's compile.
        (let [tmp (tmp-dir)
              shim (write-file! tmp "shim.h" "/* v1 */\n")
              k1 (cache-key-input (assoc base :shim-inputs [(.getPath shim)]))
              _  (spit shim "/* v2 — behavior changed */\n")
              k2 (cache-key-input (assoc base :shim-inputs [(.getPath shim)]))]
          (is (not= k1 k2))))

      (testing "missing shim path is itself a key ingredient"
        ;; A build that found the shim and one that didn't must not alias.
        (let [tmp (tmp-dir)
              shim (write-file! tmp "shim.h" "content\n")
              with-shim (cache-key-input
                          (assoc base :shim-inputs [(.getPath shim)]))
              _         (.delete shim)
              without   (cache-key-input
                          (assoc base :shim-inputs [(.getPath shim)]))]
          (is (not= with-shim without))
          (is (re-find #"MISSING" without))))

      (testing "extra-source content participates in the key"
        (let [tmp (tmp-dir)
              src (write-file! tmp "extra.m" "void foo(void){}\n")
              k1 (cache-key-input (assoc base :extra-sources [(.getPath src)]))
              _  (spit src "void foo(void){ return; }\n")
              k2 (cache-key-input (assoc base :extra-sources [(.getPath src)]))]
          (is (not= k1 k2))))

      (testing "hash-file-content reports MISSING for absent files"
        (is (re-find #":MISSING$"
                     (hash-file "/absolutely/does/not/exist/cxc-290.sentinel"))))))

  (testing "clang-invocation is deterministic for a given host+spec"
    (let [invocation #'cxc.build/clang-invocation
          spec       (cxc.target/spec :macos)]
      (is (= (invocation spec) (invocation spec)))
      (is (contains? (invocation spec) :prefix))
      (is (contains? (invocation spec) :foundation-args))
      (is (contains? (invocation spec) :shim-inputs)))))

(defn- compile-dir-and-run
  "Compile every `*.cxc` file under `examples/<dir-name>` as one
   program (Layer 6 Step 2/3 multi-file compile), run the binary,
   return {:status :stdout}."
  [dir-name]
  (let [src-dir (str "examples/" dir-name)
        out-dir (tmp-dir)
        {:keys [status stderr bin-path]}
        (build/compile-directory-to-file src-dir dir-name (.getPath out-dir))]
    (is (zero? status) (str "clang failed for " dir-name ":\n" stderr))
    (when (zero? status)
      (build/run-binary bin-path))))

(defn- expect-output
  "Compile the named example, assert zero exit, assert stdout equals `expected`."
  [example-name expected]
  (let [{:keys [exit stdout]} (compile-and-run example-name)]
    (is (zero? exit))
    (is (= expected stdout))))

(deftest user-declaration-collides-with-prelude-name-rejected
  (testing "the registry matches declarations shipped for every target"
    (doseq [target [:macos :ios-sim :ios-device]
            :let [nodes (cxc.parse/parse (prelude/assemble-source target))
                  declarations (filter #(contains? prelude/declaration-kinds (:node %))
                                       nodes)]]
      (is (= (into #{} (mapcat :names) prelude/prelude-modules)
             (into #{} (map :name) declarations))
          (str "prelude declarations for " target))
      (is (= prelude/atom-names
             (into #{} (comp (filter #(= :def-atom (:node %))) (map :name)) nodes))
          (str "prelude atoms for " target))))
  (testing "prelude names are rejected before the prelude is prepended (spec §4.20)"
    (doseq [name ["Duration" "RandomError"]
            :let [out-dir (tmp-dir)]]
      (is-cxc-error #"collides with a protected prelude name"
           (build/compile-source-to-file
            (str "def " name ":\n    n: Int\n\ndef main:\n    use console: Console\n    -> running\n        then: console.write(\"1\")\n")
            "collision-check"
            (.getPath out-dir)))))
  (testing "collision diagnostics retain the AST node and its location"
    (let [node {:node :record :name "Duration" :line 3 :col 1}
          ex (binding [diag/*current-file* "collision.cxc"]
               (try
                 (prelude/validate-no-prelude-collisions! [node])
                 nil
                 (catch clojure.lang.ExceptionInfo e e)))]
      (is (= {:kind :prelude-name-collision
              :name "Duration"
              :node node
              :location {:file "collision.cxc" :line 3 :col 1}
              :file "collision.cxc"}
             (select-keys (ex-data ex) [:kind :name :node :location :file])))
      (is (= (ex-message ex) (:what (ex-data ex)))))))

(deftest end-to-end-hello-world
  (testing "hello.cxc — print of a string literal"
    (expect-output "hello" "hello, world\n")))

(deftest end-to-end-reserved-observation-params
  (testing "reserved parameter names are safe in C while source argument labels and ObjC selectors stay unchanged"
    (let [src (str "def Card:\n"
                   "    id: Int!\n"
                   "    dmg: Int!\n"
                   "def Bag:\n"
                   "    cards: List of Card :- []\n"
                   "    best(default: Card) :- cards.sort_by(c => -c.dmg).at(0) ?? default\n"
                   "    captured(default: Card) :- cards.filter(id => id.dmg > default.dmg).at(0) ?? default\n"
                   "extend Bag:\n"
                   "    fallback(default: Card) :- default\n"
                   "def Picker:\n"
                   "    best(default: Card) :- default\n"
                   "    -> idle\n"
                   "    * <: fallback(default: Card) -> self\n"
                   "        then: print(default.id)\n"
                   "def main:\n"
                   "    -> init\n"
                   "        s : Card! => Card(id: -1, dmg: 0)\n"
                   "        b : Bag! => Bag()\n"
                   "        p : Picker! => Picker()\n"
                   "    init -> boot\n"
                   "        then:\n"
                   "            print(\"best id=\" + b.best(default: s).id.to_string())\n"
                   "            print(b.captured(default: s).id)\n"
                   "            print(b.fallback(default: s).id)\n"
                   "            print(p.best(default: s).id)\n"
                   "            p.fallback(default: s)\n"
                   "    -> end\n")
          out-dir (tmp-dir)
          {:keys [status stderr bin-path]}
          (build/compile-source-to-file src "reserved-observation-params" (.getPath out-dir))]
      (is (zero? status) (str "clang failed:\n" stderr))
      (when (zero? status)
        (let [{:keys [exit stdout]} (build/run-binary bin-path)]
          (is (zero? exit))
          (is (= "best id=-1\n-1\n-1\n-1\n-1\n" stdout)))))))

(deftest end-to-end-reserved-constructor-and-message-params
  (let [src (str "def Emitter(id: String!):\n"
                 "    -> idle\n"
                 "    idle <: fire(default: Int!) -> idle\n"
                 "        then: :> value(default: default)\n"
                 "def main:\n    -> init\n        source : Emitter! => Emitter(id: \"ready\")\n    init -> running\n"
                 "        then:\n"
                 "            print(source.id)\n"
                 "            |> source.fire(default: 7)\n"
                 "    running <: source.value(default: Int!) -> end\n"
                 "        then: print(default)\n")
        out-dir (tmp-dir)
        {:keys [status stderr bin-path]}
        (build/compile-source-to-file src "reserved-constructor-and-message-params" (.getPath out-dir))]
    (is (zero? status) (str "clang failed:\n" stderr))
    (when (zero? status)
      (let [{:keys [exit stdout]} (build/run-binary bin-path)]
        (is (zero? exit))
        (is (= "ready\n7\n" stdout))))))

(deftest end-to-end-cancel-token
  (testing "cancel-token.cxc — CancelToken from std.async prelude: `cancelled` field starts false, `|> cancel()` flips it to true. hickey-cycle-303 (2026-11-24): `print(bool)` routes through `console.write(bool.to_string())` which renders `false`/`true` (was `0`/`1` under the pre-cycle-303 printf intrinsic)."
    (expect-output "cancel-token" "false\ntrue\n")))

(deftest end-to-end-ctor-param-as-field
  (testing "ctor-param-as-field.cxc — 2026-09-15 raw parenthesized ctor-param mirror. `def Counter(start: Int!):` makes `start` a persistent field; the guard `|: n < start + 3` reads it inside a message-triggered transition (pre-mirror path failed with `no local-binding env yet`), and `c.start` externally-reads it after construction."
    (expect-output "ctor-param-as-field" "13\n10\n")))

(deftest end-to-end-plugin-marker-b8
  (testing "B8 (2026-09-02) — a source file with `def plugin:` + `def main:` compiles through the full pipeline (parse → B3 manifest resolver → B4 linker gate → B5 symbol resolver → lower elides :def-plugin → emit → clang), the binary runs, and B7 emits a `<binary>.cxc-caps` sidecar with the plugin listed."
    (let [src     (example "hello-plugin")
          out-dir (tmp-dir)
          {:keys [status stderr bin-path]}
          (build/compile-source-to-file src "hello-plugin" (.getPath out-dir))]
      (is (zero? status) (str "clang failed:\n" stderr))
      (when (zero? status)
        (let [{:keys [exit stdout]} (build/run-binary bin-path)]
          (is (zero? exit))
          (is (= "hello from plugin-module\n" stdout)))
        (let [caps-file (java.io.File. (str bin-path ".cxc-caps"))]
          (is (.exists caps-file)
              "B7: .cxc-caps sidecar written next to binary")
          (let [content (slurp caps-file)]
            (is (str/includes? content "\"schema\": \"cxc-caps/v1\""))
            (is (str/includes? content "\"name\": \"hello-plugin\""))
            (is (str/includes? content "\"version\": \"0.1.0\""))
            (is (str/includes? content "\"os_primitives\": []"))))))))

(deftest gate-rejects-use-plugin-outside-plugin-module-b4-integration
  (testing "B4 (2026-09-02) — compile pipeline rejects `use plugin: Plugin` inside an atom when the module has no `def plugin:` marker (R11 plugin-only wave)."
    (let [out-dir (tmp-dir)]
      (is-cxc-error #"plugin capability"
            (build/compile-source-to-file
              "def App:\n    use plugin: Plugin\n    x: Int! :- 1\n\ndef main:\n    use console: Console\n    -> ready\n        then: console.write(\"1\")\n"
              "gate-check"
              (.getPath out-dir))))))

(deftest end-to-end-ffi-lowering-fl-5-and-fl-6
  (testing "FL-5 + FL-6 (2026-09-02) — full FFI pipeline including CString marshaling: def plugin: with `foreign \"libc\":` block declaring abs + puts, `plugin.get(\"puts\")(\"hello via FFI\")` uses FL-6's String→CString marshaling via `[expr UTF8String]`, `plugin.get(\"abs\")(-42)` exercises FL-3's plain call path. Foundation.h covers both symbols. Golden two-line stdout."
    (expect-output "hello-plugin-ffi" "hello via FFI\n42\n")))

(deftest end-to-end-plugin-auto-wrapper-a-plus-b
  (testing "plugin-auto-wrapper.cxc — A+B (2026-11-20) — `def plugin <AtomName>:` + `symbol \"...\" as <method>(...)` auto-promote. Parse extension: `as` suffix on a symbol entry carries a Corvid method signature; the C-side foreign signature derives from the Corvid types via a small mapping (primitives pass-through, String!/String → CString). Post-parse synthesis in plugin-manifest: the companion `<AtomName>` atom gets built with `use plugin: Plugin`, one observable per auto-method forwarding to `plugin.get(\"<c-sym>\")(args)`, and the two-phase `-> running` / `-> end` lifecycle. The author writes zero wrapper-method lines. Collision rule rejects a module that declares `def <AtomName>:` separately; orphan-`as` rule rejects an `as` suffix without a plugin atom-name to receive it."
    (expect-output "plugin-auto-wrapper" "hello via auto-wrapper\n42\n")))

(deftest ^:skip-phase-c ffi-foreign-alias-field-fl-11
  (testing "FL-11 (2026-09-02) — RETIRED at hickey-cycle-314 Phase C
  (2026-11-30).  The foreign-alias field-elision shape required a
  field with `:foreign-fn-type` and a `plugin.get(SYM)` default;
  field-body `=` defaults retire with Phase C, so no user source can
  construct such a field.  The rewriter code path lives on in
  plugin-manifest.clj for AST shapes produced by older cycles, but is
  unreachable from parse under the current surface.  Call sites that
  previously relied on the alias inline `plugin.get(SYM)(args)`
  directly."))

(deftest ffi-ptr-of-byte-signature-fl-7
  (testing "FL-7 (2026-09-02) — `Ptr of T` parametric renders as `T *` in foreign signatures. `write -> (Int32, Ptr of Byte, SizeT) -> SsizeT` type-checks, and FL-6 auto-marshaling recognizes String args against `Ptr of Byte` slots (byte-buffer target) same as against `String`. Verifies plugin-draft-realistic write() signature works end-to-end."
    (let [src (str "def plugin:\n"
                   "    name:    String!      :- \"p\"\n"
                   "    version: SemVer!      :- SemVer(0, 1, 0)\n"
                   "    compat:  VersionRange! :- VersionRange(min: SemVer(1, 0, 0), max: SemVer(2, 0, 0))\n"
                   "\n"
                   "    foreign \"libc\":\n"
                   "        symbol \"write\" -> (Int32, Ptr of Byte, SizeT) -> SsizeT\n"
                   "\n"
                   "def main:\n"
                   "    use plugin: Plugin\n"
                   "    -> ready\n"
                   "        then: print(plugin.get(\"write\")(1, \"hi\\n\", 3))\n")
          out-dir (tmp-dir)
          {:keys [status stderr bin-path]}
          (build/compile-source-to-file src "ffi-ptr" (.getPath out-dir))]
      (is (zero? status) (str "clang failed:\n" stderr))
      (when (zero? status)
        (let [{:keys [exit stdout]} (build/run-binary bin-path)]
          (is (zero? exit))
          (is (= "hi\n3\n" stdout)))))))

(deftest ffi-multi-arg-mixed-marshaling
  (testing "FL-3 + FL-6 (2026-09-02) — multi-arg foreign call with mixed types. `write(1, \"hello\\n\", 6)` — fd (Int32) passes through, buf (String) marshals via [UTF8String], nbyte (SizeT) passes through. Verifies FL-6 per-arg marshaling correctly indexes into the signature's `:type-tuple` args and only wraps positions where the signature-C-type is CString."
    (let [src (str "def plugin:\n"
                   "    name:    String!      :- \"p\"\n"
                   "    version: SemVer!      :- SemVer(0, 1, 0)\n"
                   "    compat:  VersionRange! :- VersionRange(min: SemVer(1, 0, 0), max: SemVer(2, 0, 0))\n"
                   "\n"
                   "    foreign \"libc\":\n"
                   "        symbol \"write\" -> (Int32, String, SizeT) -> SsizeT\n"
                   "\n"
                   "def main:\n"
                   "    use plugin: Plugin\n"
                   "    -> ready\n"
                   "        then: print(plugin.get(\"write\")(1, \"hello\\n\", 6))\n")
          out-dir (tmp-dir)
          {:keys [status stderr bin-path]}
          (build/compile-source-to-file src "ffi-write" (.getPath out-dir))]
      (is (zero? status) (str "clang failed:\n" stderr))
      (when (zero? status)
        (let [{:keys [exit stdout]} (build/run-binary bin-path)]
          (is (zero? exit))
          (is (= "hello\n6\n" stdout)
              "write(2) drops 'hello\\n' onto stdout and returns 6"))))))

(deftest ffi-selector-call-fl-13
  (testing "FL-13 (2026-09-02) — plugin.send(SEL, recv, args...) resolves against `foreign \"...\": selector \"cls\" \"sel:\"` entries and emits `[recv sel:args]` via lower's :objc-msg. Zero-arg selector `length` reaches emit as `[recv length]`; one-arg selector `stringByAppendingString:` reaches emit as `[recv stringByAppendingString:arg]`. Verifies end-to-end that (a) B5 accepts .send with a receiver, (b) FL-13 rewrite produces :foreign-selector-call, (c) FL-12 collapses NSString-typed slots to id so the compile succeeds, (d) lower emits :objc-msg with the correct selector-parts interleaving, and (e) the resulting binary computes `[[@\"hello, world\" length] intValue]` = 12."
    (let [src (str "def plugin:\n"
                   "    name:    String!      :- \"p\"\n"
                   "    version: SemVer!      :- SemVer(0, 1, 0)\n"
                   "    compat:  VersionRange! :- VersionRange(min: SemVer(1, 0, 0), max: SemVer(2, 0, 0))\n"
                   "\n"
                   "    foreign \"Foundation\":\n"
                   "        type \"NSString\" as NSStr\n"
                   "        selector \"NSString\" \"stringByAppendingString:\" -> (NSStr) -> NSStr\n"
                   "        selector \"NSString\" \"length\" -> () -> Int\n"
                   "\n"
                   "def main:\n"
                   "    use plugin: Plugin\n"
                   "    -> ready\n"
                   "        then:\n"
                   "            let greet = \"hello, \"\n"
                   "            let world = \"world\"\n"
                   "            let combined = plugin.send(\"stringByAppendingString:\", greet, world)\n"
                   "            let n = plugin.send(\"length\", combined)\n"
                   "            print(n)\n")
          out-dir (tmp-dir)
          {:keys [status stderr bin-path m-path]}
          (build/compile-source-to-file src "ffi-selector" (.getPath out-dir))]
      (is (zero? status) (str "clang failed:\n" stderr))
      (when (zero? status)
        (let [emitted (slurp m-path)]
          (is (re-find #"\[greet stringByAppendingString:world\]" emitted)
              "one-arg selector emits [recv sel:arg]")
          (is (re-find #"\[combined length\]" emitted)
              "zero-arg selector emits [recv sel]"))
        (let [{:keys [exit stdout]} (build/run-binary bin-path)]
          (is (zero? exit))
          (is (= "12\n" stdout)
              "[@\"hello, world\" length] returns 12"))))))

(deftest ffi-class-selector-call-fl-14
  (testing "FL-14 (2026-09-02) — plugin.class_send(SEL, args...) resolves against `foreign \"...\": class_selector \"cls\" \"sel:\"` entries and emits `[ClassName sel:args]` via lower's :objc-msg with a `:name` receiver. Verifies (a) B5 accepts .class_send with no explicit receiver, (b) FL-14 rewrite produces :foreign-class-selector-call, (c) FL-12 collapses NSString-typed slots to id, (d) lower emits `[NSString stringWithUTF8String:...]` with FL-6 String→CString marshaling on the arg, and (e) chaining with FL-13 `.send` on the returned id yields `[[NSString stringWithUTF8String:...] length]` = 9."
    (let [src (str "def plugin:\n"
                   "    name:    String!      :- \"p\"\n"
                   "    version: SemVer!      :- SemVer(0, 1, 0)\n"
                   "    compat:  VersionRange! :- VersionRange(min: SemVer(1, 0, 0), max: SemVer(2, 0, 0))\n"
                   "\n"
                   "    foreign \"Foundation\":\n"
                   "        type \"NSString\" as NSStr\n"
                   "        class_selector \"NSString\" \"stringWithUTF8String:\" -> (CString) -> NSStr\n"
                   "        selector \"NSString\" \"length\" -> () -> Int\n"
                   "\n"
                   "def main:\n"
                   "    use plugin: Plugin\n"
                   "    -> ready\n"
                   "        then:\n"
                   "            let raw = \"greetings\"\n"
                   "            let s = plugin.class_send(\"stringWithUTF8String:\", raw)\n"
                   "            let n = plugin.send(\"length\", s)\n"
                   "            print(n)\n")
          out-dir (tmp-dir)
          {:keys [status stderr bin-path m-path]}
          (build/compile-source-to-file src "ffi-cls-selector" (.getPath out-dir))]
      (is (zero? status) (str "clang failed:\n" stderr))
      (when (zero? status)
        (let [emitted (slurp m-path)]
          (is (re-find #"\[NSString stringWithUTF8String:" emitted)
              "class-send emits [ClassName sel:args] with the class name as receiver"))
        (let [{:keys [exit stdout]} (build/run-binary bin-path)]
          (is (zero? exit))
          (is (= "9\n" stdout)
              "[[NSString stringWithUTF8String:greetings] length] = 9"))))))

(deftest ffi-ptr-deref-and-index-fl-15
  (testing "FL-15 (2026-09-02) — pointer methods on `Ptr of T`. `.deref()` emits `(*p)`, `.at(i)` emits `(p)[i]`. Enables the libc errno pattern: `plugin.get(\"__error\")()` returns `Ptr of Int32`; `.deref()` yields the current errno as Int32. No bounds checks — caller's responsibility (raw C pointer)."
    (let [src (str "def plugin:\n"
                   "    name:    String!      :- \"p\"\n"
                   "    version: SemVer!      :- SemVer(0, 1, 0)\n"
                   "    compat:  VersionRange! :- VersionRange(min: SemVer(1, 0, 0), max: SemVer(2, 0, 0))\n"
                   "\n"
                   "    foreign \"libc\":\n"
                   "        symbol \"__error\" -> () -> Ptr of Int32\n"
                   "\n"
                   "def main:\n"
                   "    use plugin: Plugin\n"
                   "    -> ready\n"
                   "        then:\n"
                   "            let ep = plugin.get(\"__error\")()\n"
                   "            let via_deref = ep.deref()\n"
                   "            let via_at    = ep.at(0)\n"
                   "            print(via_deref)\n"
                   "            print(via_at)\n")
          out-dir (tmp-dir)
          {:keys [status stderr bin-path m-path]}
          (build/compile-source-to-file src "ffi-ptr-deref" (.getPath out-dir))]
      (is (zero? status) (str "clang failed:\n" stderr))
      (when (zero? status)
        (let [emitted (slurp m-path)]
          (is (re-find #"\(\*ep\)" emitted)
              ".deref() emits (*ep)")
          (is (re-find #"\(ep\)\[0LL\]" emitted)
              ".at(0) emits (ep)[0LL] (Int widened to int64_t literal)"))
        (let [{:keys [exit stdout]} (build/run-binary bin-path)]
          (is (zero? exit))
          (let [lines (clojure.string/split stdout #"\n")]
            (is (= 2 (count (filter seq lines))))
            (is (= (first lines) (second lines))
                "both deref forms read the same underlying int32")))))))

(deftest ffi-ptr-deref-arity-mismatch-fl-15
  (testing "FL-15 — arity checks on pointer methods. `.deref(x)` and `.at()` both reject with actionable diagnostics."
    (let [src-base (str "def plugin:\n"
                        "    name:    String!      :- \"p\"\n"
                        "    version: SemVer!      :- SemVer(0, 1, 0)\n"
                        "    compat:  VersionRange! :- VersionRange(min: SemVer(1, 0, 0), max: SemVer(2, 0, 0))\n"
                        "\n"
                        "    foreign \"libc\":\n"
                        "        symbol \"__error\" -> () -> Ptr of Int32\n"
                        "\n"
                        "def main:\n"
                        "    use plugin: Plugin\n")
          bad-deref (str src-base
                         "    -> ready\n"
                         "        then:\n"
                         "            let ep = plugin.get(\"__error\")()\n"
                         "            print(ep.deref(0))\n")
          bad-at    (str src-base
                         "    -> ready\n"
                         "        then:\n"
                         "            let ep = plugin.get(\"__error\")()\n"
                         "            print(ep.at())\n")
          out-dir   (tmp-dir)]
      (is-cxc-error #"FL-15.*deref\(\) takes no args" (build/compile-source-to-file bad-deref "fl15-bad-deref" (.getPath out-dir)))
      (is-cxc-error #"FL-15.*at\(idx\) takes one arg" (build/compile-source-to-file bad-at "fl15-bad-at" (.getPath out-dir))))))

(deftest ffi-stackalloc-out-param-array-fl-16
  (testing "FL-16 (2026-09-02) — `stackalloc(T, N)` intrinsic yields `Ptr of T` backed by a fixed-size stack array. Enables out-param arrays like `pipe(int[2])`: allocate `stackalloc(Int32, 2)`, hand it to a foreign `pipe -> (Ptr of Int32) -> Int32` symbol, then read back via FL-15 `.at(i)`. Emits a GNU stmt-expr `({ T __cxc_sa[N] = {0}; (T *)__cxc_sa; })`. Verifies (a) the intrinsic type-checks as `Ptr of Int32`, (b) it composes with FL-6/FL-7 marshaling (Ptr of Int32 passes verbatim, no wrap), (c) FL-15 `.at(0)` / `.at(1)` reads the written fds, and (d) `pipe(2)` returns 0 with fds ≥ 3 on macOS."
    (let [src (str "def plugin:\n"
                   "    name:    String!      :- \"p\"\n"
                   "    version: SemVer!      :- SemVer(0, 1, 0)\n"
                   "    compat:  VersionRange! :- VersionRange(min: SemVer(1, 0, 0), max: SemVer(2, 0, 0))\n"
                   "\n"
                   "    foreign \"libc\":\n"
                   "        symbol \"pipe\" -> (Ptr of Int32) -> Int32\n"
                   "\n"
                   "def main:\n"
                   "    use plugin: Plugin\n"
                   "    -> ready\n"
                   "        then:\n"
                   "            let fds = stackalloc(Int32, 2)\n"
                   "            let rc = plugin.get(\"pipe\")(fds)\n"
                   "            print(rc)\n"
                   "            print(fds.at(0))\n"
                   "            print(fds.at(1))\n")
          out-dir (tmp-dir)
          {:keys [status stderr bin-path m-path]}
          (build/compile-source-to-file src "ffi-stackalloc" (.getPath out-dir))]
      (is (zero? status) (str "clang failed:\n" stderr))
      (when (zero? status)
        (let [emitted (slurp m-path)]
          (is (re-find #"int32_t __cxc_sa\[2\] = \{0\}" emitted)
              "emit produces `T __cxc_sa[N] = {0}`")
          (is (re-find #"\(int32_t \*\)__cxc_sa" emitted)
              "emit yields `(T *)__cxc_sa` as the stmt-expr value")
          (is (re-find #"pipe\(fds\)" emitted)
              "foreign call passes the pointer verbatim"))
        (let [{:keys [exit stdout]} (build/run-binary bin-path)]
          (is (zero? exit))
          (let [lines (clojure.string/split stdout #"\n")]
            (is (>= (count lines) 3))
            (is (= "0" (first lines))
                "pipe(2) returns 0 on success")
            (is (every? (fn [ln] (>= (Integer/parseInt ln) 3))
                        (take 2 (rest lines)))
                "read/write fds are ≥ 3 (0/1/2 reserved for stdio)")))))))

(deftest ffi-stackalloc-arity-and-shape-diagnostics-fl-16
  (testing "FL-16 — arity and shape diagnostics on `stackalloc`. Wrong-arity, non-ident first arg, non-literal second arg, and non-positive length all reject with actionable messages."
    (let [preamble (str "def plugin:\n"
                        "    name:    String!      :- \"p\"\n"
                        "    version: SemVer!      :- SemVer(0, 1, 0)\n"
                        "    compat:  VersionRange! :- VersionRange(min: SemVer(1, 0, 0), max: SemVer(2, 0, 0))\n"
                        "\n"
                        "def main:\n"
                        "    use plugin: Plugin\n")
          out-dir (tmp-dir)]
      (is-cxc-error #"stackalloc expects 2 args"
            (build/compile-source-to-file
              (str preamble
                   "    -> ready\n"
                   "        then: print(stackalloc(Int32))\n")
              "fl16-arity" (.getPath out-dir)))
      (is-cxc-error #"stackalloc first arg must be a bare type identifier"
            (build/compile-source-to-file
              (str preamble
                   "    -> ready\n"
                   "        then: print(stackalloc(\"Int32\", 2))\n")
              "fl16-shape-ty" (.getPath out-dir)))
      (is-cxc-error #"stackalloc second arg must be a compile-time integer literal"
            (build/compile-source-to-file
              (str preamble
                   "    -> init\n"
                   "        n : Int! => 2\n"
                   "    init -> ready\n"
                   "        then: print(stackalloc(Int32, self.n))\n")
              "fl16-shape-n" (.getPath out-dir))))))

(deftest ffi-cstring-to-string-fl-17
  (testing "FL-17 (2026-09-02) — `CString.to_string() -> String` intrinsic. NULL-tolerant: `getenv` returning NULL on an unset name yields nil String rather than crashing `+stringWithUTF8String:` (which is documented unsafe with NULL). Emits `((c) ? [NSString stringWithUTF8String:c] : nil)` — a ternary guard around the Foundation constructor. Verifies (a) the emitted C carries the guarded ternary, (b) a present env var round-trips through the intrinsic and prints, (c) an absent env var prints NSLog's nil rendering `(null)` with a clean exit code (no crash)."
    (let [src (str "def plugin:\n"
                   "    name:    String!      :- \"p\"\n"
                   "    version: SemVer!      :- SemVer(0, 1, 0)\n"
                   "    compat:  VersionRange! :- VersionRange(min: SemVer(1, 0, 0), max: SemVer(2, 0, 0))\n"
                   "\n"
                   "    foreign \"libc\":\n"
                   "        symbol \"getenv\" -> (CString) -> CString\n"
                   "\n"
                   "def main:\n"
                   "    use plugin: Plugin\n"
                   "    use console: Console\n"
                   "    -> ready\n"
                   "        then:\n"
                   "            print(plugin.get(\"getenv\")(\"FL17_PRESENT\").to_string())\n"
                   "            print(plugin.get(\"getenv\")(\"FL17_DEFINITELY_UNSET_XYZ\").to_string())\n")
          out-dir (tmp-dir)
          {:keys [status stderr bin-path m-path]}
          (build/compile-source-to-file src "ffi-cstring-to-string" (.getPath out-dir))]
      (is (zero? status) (str "clang failed:\n" stderr))
      (when (zero? status)
        (let [emitted (slurp m-path)]
          (is (re-find #"\?\s*\[NSString stringWithUTF8String:" emitted)
              "emit includes NULL-tolerant ternary around stringWithUTF8String:")
          (is (re-find #":\s*nil\)" emitted)
              "ternary's nil-branch present"))
        (let [pb  (java.lang.ProcessBuilder. [bin-path])
              env (.environment pb)
              _   (.put env "FL17_PRESENT" "hello-from-fl17")
              _   (.remove env "FL17_DEFINITELY_UNSET_XYZ")
              ;; 44aa460 lit the REPL listener by default; its
              ;; `listening` / `ready` lines land on stderr, which
              ;; this test folds back into stdout. Opt out so the
              ;; asserted lines stay at index 0 and 1.
              _   (.put env "CXC_REPL" "0")
              _   (.redirectErrorStream pb true)
              p   (.start pb)
              _   (.waitFor p)
              exit   (.exitValue p)
              stdout (slurp (.getInputStream p))]
          (is (zero? exit))
          (let [lines (clojure.string/split stdout #"\n")]
            (is (>= (count lines) 2))
            (is (= "hello-from-fl17" (first lines))
                "present var round-trips through CString.to_string()")
            (is (= "(null)" (second lines))
                "absent var yields nil String → NSLog prints (null); no crash")))))))

(deftest ffi-per-symbol-header-augment-fl-18
  (testing "FL-18 (2026-09-02) — foreign-symbol-driven include augmentation. `_NSGetArgv` / `_NSGetArgc` live in `<crt_externs.h>` (outside cxc's default include set of `<Foundation/…>` / `<stdlib.h>` / `<string.h>` / `<libkern/OSByteOrder.h>` / `<execinfo.h>`). A foreign-block declaring either symbol causes the compiler to add `<crt_externs.h>` to the file's `#import` list. Extern generation from plugin manifests is deliberately NOT done (cxc's Int / CString types don't match libc's int / char*, so machine-generated externs conflict with stdlib prototypes); the narrower per-symbol header map is what makes `_NSGetArgv`-style symbols usable at v1.0. Verifies (a) `<crt_externs.h>` appears in the emit when `_NSGetArgv` is referenced, (b) the resulting binary runs argv iteration end-to-end (`_NSGetArgv().deref.at(i).to_string()` composes FL-15 / FL-17 to yield the ith arg as String), (c) argv[0] is the program path (crt1 invariant)."
    (let [src (str "def plugin:\n"
                   "    name:    String!      :- \"p\"\n"
                   "    version: SemVer!      :- SemVer(0, 1, 0)\n"
                   "    compat:  VersionRange! :- VersionRange(min: SemVer(1, 0, 0), max: SemVer(2, 0, 0))\n"
                   "\n"
                   "    foreign \"libc\":\n"
                   "        symbol \"_NSGetArgc\" -> () -> Ptr of Int32\n"
                   "        symbol \"_NSGetArgv\" -> () -> Ptr of Ptr of CString\n"
                   "\n"
                   "def main:\n"
                   "    use plugin: Plugin\n"
                   "    use console: Console\n"
                   "    -> ready\n"
                   "        then:\n"
                   "            console.write(plugin.get(\"_NSGetArgv\")().deref().at(0).to_string())\n")
          out-dir (tmp-dir)
          {:keys [status stderr bin-path m-path]}
          (build/compile-source-to-file src "fl18-argv" (.getPath out-dir))]
      (is (zero? status) (str "clang failed:\n" stderr))
      (when (zero? status)
        (let [emitted (slurp m-path)]
          (is (re-find #"#import <crt_externs\.h>" emitted)
              "<crt_externs.h> augmented into the include set"))
        (let [{:keys [exit stdout]} (build/run-binary bin-path)]
          (is (zero? exit))
          (is (str/includes? stdout bin-path)
              "argv[0] resolves to the program path (crt1 invariant)"))))))

(deftest ffi-cstring-to-string-arity-mismatch-fl-17
  (testing "FL-17 — arity check. `.to_string(x)` rejects with actionable diagnostic."
    (let [src (str "def plugin:\n"
                   "    name:    String!      :- \"p\"\n"
                   "    version: SemVer!      :- SemVer(0, 1, 0)\n"
                   "    compat:  VersionRange! :- VersionRange(min: SemVer(1, 0, 0), max: SemVer(2, 0, 0))\n"
                   "\n"
                   "    foreign \"libc\":\n"
                   "        symbol \"getenv\" -> (CString) -> CString\n"
                   "\n"
                   "def main:\n"
                   "    use plugin: Plugin\n"
                   "    -> ready\n"
                   "        then:\n"
                   "            print(plugin.get(\"getenv\")(\"HOME\").to_string(1))\n")
          out-dir (tmp-dir)]
      (is-cxc-error #"FL-17.*to_string\(\).* takes no args" (build/compile-source-to-file src "fl17-bad-arity" (.getPath out-dir))))))

(deftest ffi-foreign-call-arity-check-cycle-274
  (testing "hickey-cycle-274 (2026-11-20) — foreign call-lowering paths used `(nth arg-tys i nil)` and silently coerced excess args through `marshal-foreign-arg` with a nil signature-type. A zero-arg signature accepted one argument. Three call forms (direct `plugin.get(SYM)`, `:foreign-selector-call`, `:foreign-class-selector-call`) now share `check-foreign-call-arity!` at the ABI seam; arity mismatch raises before marshaling runs. Foreign signatures are fixed-arity at v1.0 (no variadic ABI)."
    (let [src (str "def plugin:\n"
                   "    name:    String!      :- \"p\"\n"
                   "    version: SemVer!      :- SemVer(0, 1, 0)\n"
                   "    compat:  VersionRange! :- VersionRange(min: SemVer(1, 0, 0), max: SemVer(2, 0, 0))\n"
                   "\n"
                   "    foreign \"libc\":\n"
                   "        symbol \"abs\" -> (Int32) -> Int32\n"
                   "\n"
                   "def main:\n"
                   "    use plugin: Plugin\n"
                   "    -> ready\n"
                   "        then:\n"
                   "            let _n: Int32 = plugin.get(\"abs\")(1, 2)\n"
                   "            print(\"ok\")\n")
          out-dir (tmp-dir)]
      (is-cxc-error #"foreign signature declares 1 arg, call passes 2"
                    (build/compile-source-to-file src "cycle274-arity"
                                                  (.getPath out-dir))))))

(deftest ffi-bare-foreign-ref-not-called-rejected
  (testing "FL-3 diagnostic — storing plugin.get(SYM) as a function pointer (not calling it inline) rejected with a fail-nyi pointing at the MVP-supported call form."
    (let [src (str "def plugin:\n"
                   "    name:    String!      :- \"p\"\n"
                   "    version: SemVer!      :- SemVer(0, 1, 0)\n"
                   "    compat:  VersionRange! :- VersionRange(min: SemVer(1, 0, 0), max: SemVer(2, 0, 0))\n"
                   "\n"
                   "    foreign \"libc\":\n"
                   "        symbol \"abs\" -> (Int) -> Int\n"
                   "\n"
                   "def main:\n"
                   "    use plugin: Plugin\n"
                   "    handle: Int! :- plugin.get(\"abs\")\n"
                   "    -> ready\n"
                   "        then: print(handle)\n")
          out-dir (tmp-dir)]
      (is-cxc-error #"FL-3.*plugin\.get.*not immediately called" (build/compile-source-to-file src "ffi-bare" (.getPath out-dir))))))

(deftest resolver-rejects-unresolved-plugin-get-b5-integration
  (testing "B5 (2026-09-02) — compile pipeline rejects `plugin.get(\"nope\")` when the symbol is not declared in any foreign block."
    (let [src (str "def plugin:\n"
                   "    name:    String!      :- \"p\"\n"
                   "    version: SemVer!      :- SemVer(0, 1, 0)\n"
                   "    compat:  VersionRange! :- VersionRange(min: SemVer(1, 0, 0), max: SemVer(2, 0, 0))\n"
                   "\n"
                   "    foreign \"libc\":\n"
                   "        symbol \"write\" -> Int32\n"
                   "\n"
                   "def MyShim:\n"
                   "    use plugin: Plugin\n"
                   "    x: Int! :- plugin.get(\"nope\")\n"
                   "\n"
                   "def main:\n"
                   "    -> ready\n"
                   "        then: print(1)\n")
          out-dir (tmp-dir)]
      (is-cxc-error #"plugin\.get\(\"nope\"\)" (build/compile-source-to-file src "unresolved-check" (.getPath out-dir))))))

;; end-to-end-f52-l4-module-let-basic removed (R3, 2026-08-31):
;; module-scope `let` retired universally; the f52-l4-module-let-basic
;; example was deleted alongside.

(deftest end-to-end-direct-field-syntax
  (testing "L6 — custom-section.cxc migrated to direct field syntax; the field is folded into :data-section and remains observable end-to-end"
    (expect-output "custom-section" "42\n")))

(deftest end-to-end-f8-computed
  (testing "L8 — direct observable syntax at def-body position. `V { n: Int = 21 }` declares `doubled :- n * 2` directly; `V().doubled` dispatches through the observable path and prints 42."
    (expect-output "f8-computed" "42\n")))

(deftest end-to-end-f39-optional-bytes
  (testing "F39 L9 — mixed bare `Int32` (Optional-boxed) + `Int32!` (non-nil) fields. Bare field emits 1-byte presence + 4-byte payload (when present); `Int32!` emits 4 bytes flat. `Opt(x:1, y:2)` yields 1+4+4 = 9 bytes."
    (expect-output "f39-optional-bytes" "9\n")))

(deftest end-to-end-f37-nested-record-bytes
  (testing "F37 L4 — nested record `Outer{ i: Inner!, k: Int32! }` where Inner is `{ n: Int32! }`. Encoding recurses into Inner's synthesized fn via `appendData:`. Inner emits 4 bytes; Outer contributes those 4 + k's 4 = 8 total (no length prefix per §3.10.10 record row)."
    (expect-output "f37-nested-record-bytes" "8\n")))

(deftest end-to-end-f37-string-bytes
  (testing "F37 L3 — record with mixed Int32! + String! fields. `n` encodes as 4-byte big-endian Int32; `text` encodes as 4-byte UInt32 length prefix + UTF-8 bytes. `\"hi\"` is 2 UTF-8 bytes; total = 4 + 4 + 2 = 10."
    (expect-output "f37-string-bytes" "10\n")))

(deftest end-to-end-f37-primitive-bytes
  (testing "F37 L2 — end-to-end canonical bytes for a record with primitive Int32! fields. `Vec(x:1, y:2).as()` synthesizes `Vec_cxc_as_bytes` which returns an NSMutableData * of exactly 8 bytes (2 × 4-byte Int32, big-endian). `b.length` prints 8."
    (expect-output "f37-primitive-bytes" "8\n")))

(deftest end-to-end-f37-l6a-bytes-at
  (testing "F37 L6a — `Bytes.at(offset)` reads a single byte and widens to Int. `Vec(x:1, y:2).as()` produces big-endian bytes `00 00 00 01 00 00 00 02`; `b.at(3)` reads the low byte of x = 1."
    (expect-output "f37-l6a-bytes-at" "1\n")))

(deftest end-to-end-f37-l6-from-bytes
  (testing "F37 L6 — `<Record>.from(source: b)` primitive-only decoder synthesis end-to-end. `Vec(x:1,y:2).as()` produces 8 big-endian bytes; `Vec.from(source: b)` dispatches to the synthesized `Vec_cxc_from_bytes` returning `_Cxc_DecodeOutcome_Vec`. Consumer surface (cxc-visible DecodeOutcome enum) waits on F16 integration, so the call's return value is discarded — the test proves compile+link cleanliness of the synth pipeline (struct + factories + decoder) plus intercept dispatch. `b.length` prints 8 as it does in the L2 fixture."
    (expect-output "f37-l6-from-bytes" "8\n")))

(deftest end-to-end-f37-l6-string-from-bytes
  (testing "F37 L6 String field extension — round-trip `.as()` then `.from(source:)` on a String!-only record. `Msg(text: \"hello\").as()` produces UInt32 big-endian length prefix (4 bytes) + UTF-8 payload (5 bytes for \"hello\") = 9 bytes; `Msg.from(source: b)` dispatches to the synthesized `Msg_cxc_from_bytes` which reads the prefix + payload + validates UTF-8. DecodeOutcome result discarded (waits on F16 consumer surface); `b.length` prints 9 confirming compile+link cleanliness of the String decode path."
    (expect-output "f37-l6-string-from-bytes" "9\n")))

(deftest end-to-end-f37-l6-nested-from-bytes
  (testing "F37 L6 nested-record extension — round-trip `.as()` then `.from(source:)` on an Outer record with a fixed-size Inner nested field. `Outer(i: Inner(n: 7), k: 42).as()` produces 4 bytes (Inner) + 4 bytes (k) = 8 bytes; `Outer.from(source: b)` dispatches to `Outer_cxc_from_bytes` which slices Inner's fixed 4 bytes, calls `Inner_cxc_from_bytes` on the slice, unpacks the outcome, then reads k. DecodeOutcome discarded (waits on F16 consumer surface); `b.length` prints 8 confirming compile+link cleanliness of the nested-record decode path."
    (expect-output "f37-l6-nested-from-bytes" "8\n")))

(deftest end-to-end-f37-l6-optional-from-bytes
  (testing "F37 L6 Optional-primitive extension — round-trip `.as()` then `.from(source:)` on a record with a bare-T (Optional-boxed) primitive field. `Opt(x: 42).as()` produces 1 presence byte + 4 payload bytes = 5 bytes; `Opt.from(source: b)` reads presence + payload into `_Cxc_Optional_Int32 __x_val`, then constructs Opt via designated initializer. DecodeOutcome discarded; `b.length` prints 5."
    (expect-output "f37-l6-optional-from-bytes" "5\n")))

(deftest end-to-end-f37-l6-enum-from-bytes
  (testing "F37 L6 value-only enum extension + F37 encoder-symmetry — round-trip `.as()` then `.from(source:)` on a record with a value-only enum field. `R(sig: Signal.green).as()` produces 1 discriminator byte (Signal has ≤256 cases so UInt8). `R.from(source: b)` reads the discriminator, range-checks against case count 3, casts to Signal. DecodeOutcome discarded; `b.length` prints 1."
    (expect-output "f37-l6-enum-from-bytes" "1\n")))

(deftest end-to-end-f37-l6-optional-nested-from-bytes
  (testing "F37 L6 Optional-nested-record extension — round-trip on a record with a bare-T value-typed field where T is a fixed-size nested record. `R(i: Inner(n: 7)).as()` produces 1 presence byte + 4 payload bytes = 5 bytes; `R.from(source: b)` reads the presence, slices Inner's fixed 4 bytes on present, dispatches to Inner_cxc_from_bytes, unpacks into `_Cxc_Optional_Inner.value`. DecodeOutcome discarded; `b.length` prints 5."
    (expect-output "f37-l6-optional-nested-from-bytes" "5\n")))

(deftest end-to-end-f37-l6-tagged-enum-from-bytes
  (testing "F37 L6 tagged-enum extension — round-trip on a record with a tagged enum field. `R(msg: Msg.pong(seq: 42)).as()` produces 1 discriminator byte + 4 payload bytes = 5 bytes; `R.from(source: b)` reads the discriminator, writes the tag, dispatches to the pong arm which decodes seq into `.data.pong.seq`. DecodeOutcome discarded; `b.length` prints 5. Also exercises the `memcmp`-based tagged-enum equals/hash fix landing alongside."
    (expect-output "f37-l6-tagged-enum-from-bytes" "5\n")))

(deftest end-to-end-f37-l6-optional-enum-from-bytes
  (testing "F37 L6 Optional-value-only-enum extension (2026-08-27) — round-trip on a record with a bare-T value-typed field where T is a value-only enum. `R(sig: Signal.green).as()` produces 1 presence byte + 1 discriminator byte = 2 bytes; `R.from(source: b)` reads presence, on present reads + range-checks the discriminator, casts to Signal into `_Cxc_Optional_Signal.value`. DecodeOutcome discarded; `b.length` prints 2."
    (expect-output "f37-l6-optional-enum-from-bytes" "2\n")))

(deftest end-to-end-f37-l6-optional-tagged-enum-from-bytes
  (testing "F37 L6 Optional-tagged-enum extension (2026-08-27) — round-trip on a record with a bare-T value-typed field where T is a tagged enum with primitive payload cases. `R(msg: Msg.pong(seq: 42)).as()` produces 1 presence + 1 discriminator + 4 payload = 6 bytes; `R.from(source: b)` reads presence, on present reads + range-checks the discriminator, writes tag + switches to decode payload into `_Cxc_Optional_Msg.value.data.pong.seq`. DecodeOutcome discarded; `b.length` prints 6."
    (expect-output "f37-l6-optional-tagged-enum-from-bytes" "6\n")))

(deftest end-to-end-f37-l6-nullable-string-from-bytes
  (testing "F37 L6 nullable-String extension (2026-08-27) — round-trip on a record with a bare `String` field (nullable; storage is `NSString *` directly, not Optional-boxed). `R(msg: \"hi\").as()` produces 1 presence + 4 length-prefix + 2 UTF-8 payload = 7 bytes; `R.from(source: b)` reads presence, on present reads + validates length prefix + payload bytes + UTF-8 into `NSString *__msg_val`. DecodeOutcome discarded; `b.length` prints 7."
    (expect-output "f37-l6-nullable-string-from-bytes" "7\n")))

(deftest end-to-end-f37-l6-varlen-nested-from-bytes
  (testing "F37 L6 variable-length nested-record (2026-08-27 ABI change) — round-trip on Outer{i: Inner!, k: Int32!} where Inner{text: String!, n: Int32!} is variable-length. Encoding: Inner text (4 length prefix + 2 UTF-8) + Inner n (4) + Outer k (4) = 14 bytes. Decoder calls `Inner_cxc_from_bytes(src, __off, &__consumed)` with the new ABI; Inner reports 10 consumed; Outer advances __off by 10 and reads k. DecodeOutcome discarded; `b.length` prints 14."
    (expect-output "f37-l6-varlen-nested-from-bytes" "14\n")))

(deftest end-to-end-f37-l6-optional-varlen-nested-from-bytes
  (testing "F37 L6 Optional-nested-record + variable-length ABI (both 2026-08-27) — round-trip on R{i: Inner} where Inner{text: String!, n: Int32!} is variable-length. Encoding: 1 presence + 4 length prefix + 2 UTF-8 + 4 n = 11 bytes. Decoder reads presence, on present dispatches to Inner with the ABI, Inner reports 10 consumed. DecodeOutcome discarded; `b.length` prints 11."
    (expect-output "f37-l6-optional-varlen-nested-from-bytes" "11\n")))


(deftest end-to-end-r6-multi-arm-dispatch
  (testing "R6 (2026-08-31, decisions-frozen-2026-08-31-glyphs.md) — expression-position `||: <cond> : <body>` chain replaces retired `if <cond>: <then> else: <else>` (K5 L1 retirement). Reads the same shape (chained conditional producing a value into `let`) via the ratified multi-arm-dispatch form; lowers to the same C ternary. `let grade = ||: x > 15 : 3 ||: x > 5 : 2 ||: else : 1` with x=10 selects the 2 branch; prints 2."
    (expect-output "r6-multi-arm-dispatch" "2\n")))

(deftest end-to-end-f18-do-expression
  (testing "F18 L2 — `do:` at expression position (spec §3.8.2). Indented `do:` block with two `let` bindings; the final expression `a + b` is the block's value. Lowered as GNU statement-expression `({ ... })`; the enclosing `let r = ...` binds `r` to that value; `print(r)` yields 7."
    (expect-output "f18-do-expression" "7\n")))

(deftest end-to-end-f13-weak-nils-out
  (testing "F13 L3 — `weak <AtomType>` field on `Parent` nils out when the target Child's last strong ref goes away. Parent stores `ref: weak Child`; the Child() passed to Parent's ctor is a temporary with no other __strong owner, so ARC releases at end-of-full-expression and zeroes the weak ivar. Reading `p.ref.value` observes the nilled weak → auto-lift produces Optional-nil for `Int` (F39 L5b-ii-c) → print renders `nil\\n`. Failure mode this catches: ARC unexpectedly keeps Child alive (autorelease-pool or accidental __strong storage) → print would render `42`."
    (expect-output "f13-weak-nils-out" "nil\n")))

(deftest end-to-end-different-message
  (testing "greet.cxc — different string round-trips through the pipeline"
    (expect-output "greet" "cxc is running\n")))

(deftest end-to-end-arithmetic-in-print
  (testing "arithmetic.cxc — int binops through print; precedence preserved"
    (expect-output "arithmetic" "11\n")))

(deftest end-to-end-record-construction-and-field-access
  (testing "record-value.cxc — record → C struct; V(x:,y:).x + 100 = 103"
    (expect-output "record-value" "103\n")))

(deftest end-to-end-nested-record-field-chain
  (testing "nested-record.cxc — record-of-record; .a.b field chain works"
    (expect-output "nested-record" "1.500000\n")))

(deftest end-to-end-record-defaults
  (testing "record-defaults.cxc — omitted fields fall back to declared defaults"
    (expect-output "record-defaults" "3\n")))

(deftest end-to-end-def-atom-alloc-init
  (testing "atom-simple.cxc — def-atom → ObjC class; Counter() → alloc/init; .n → property"
    (expect-output "atom-simple" "42\n")))

(deftest end-to-end-record-methods
  (testing "record-methods.cxc — v.plus(other) → V_plus(v, other); result field access chains"
    (expect-output "record-methods" "4.000000\n")))

(deftest end-to-end-atom-ctor-params
  (testing "atom-ctor-params.cxc — Counter(initial: 42) → initWith selector; default fills for Counter()"
    (expect-output "atom-ctor-params" "42\n")))

(deftest end-to-end-nullable-nil-punning
  (testing (str "nullable-nil-punning.cxc — F39 L5b-ii-c update: `.n` on the "
                "nil `other` slot now propagates nil through the Optional "
                "boxing (was scalar zero-pun pre-flip 2026-08-22). print "
                "renders Optional-nil as `nil\\n`.")
    (expect-output "nullable-nil-punning" "nil\n")))

(deftest end-to-end-enum-cases
  (testing "enum-cases.cxc — enum decl + Key.arrow_down accesses index-1 case. hickey-cycle-303 (2026-11-24): `print(enum)` routes through `console.write(enum.to_string())` which renders the case name (was integer tag under the pre-cycle-303 printf intrinsic)."
    (expect-output "enum-cases" "arrow_down\n")))

(deftest end-to-end-f16-payload-enum
  (testing "F16 L1 — payload-carrying enum case. `Msg.pong(reply_to: 7, seq: 42)` lowers to a tagged-union compound literal `((Msg){.tag = Msg_Tag_pong, .data.pong = {.reply_to = 7, .seq = 42}})`. Dispatch on `m` binds `r` and `s` via `<field>: let name` in the matched arm; `r + s = 49`."
    (expect-output "f16-payload-enum" "49\n")))

(deftest end-to-end-f37-enum-bytes
  (testing "F37 L5 — enum canonical bytes. Discriminator is 1 byte (≤256 cases per §3.10.10). `Msg.pong(seq: 42).as()` yields 1 tag byte + 4 payload bytes = 5."
    (expect-output "f37-enum-bytes" "5\n")))

(deftest end-to-end-f16-raw-value-enum
  (testing "F16 L2 — raw-value enum. `case not_found = 404` lowers to `HTTP_not_found = 404` in a typed C enum `typedef enum : uint16_t { … } HTTP;`. hickey-cycle-303 (2026-11-24): `print(enum)` renders the case name via `.to_string()`; the integer raw value is recoverable via an explicit `.as(<IntType>)` if needed."
    (expect-output "f16-raw-value-enum" "not_found\n")))

(deftest end-to-end-dispatch-basic
  (testing "dispatch-basic.cxc — F69 L4b `<:` receive-glyph dispatch on a tagged-variant scrutinee. Binds `s = Signal.yellow`, dispatches with case + wildcard arms; the `yellow` branch fires and prints 200."
    (expect-output "dispatch-basic" "200\n")))

(deftest end-to-end-dispatch-multi-pattern
  (testing "dispatch-multi-pattern.cxc — F69 L4c2 comma-separated multi-pattern arms per spec §3.7. `c = Warmth.orange` matches the `red, orange, yellow` arm; prints 1."
    (expect-output "dispatch-multi-pattern" "1\n")))

(deftest end-to-end-dispatch-guard
  (testing "dispatch-guard.cxc — F69 L4c3 guards (`<: pattern when: <cond>:`). Reuses the class-body-transition `when:` guard keyword. `l = Level.medium`, `strict = true`; the `medium when: strict` arm fires and prints 5."
    (expect-output "dispatch-guard" "5\n")))

(deftest end-to-end-dispatch-literal
  (testing "dispatch-literal.cxc — F69 L4c4 integer-literal patterns. Scrutinee `n = 42` matches the `<: 42:` arm; prints 2."
    (expect-output "dispatch-literal" "2\n")))

(deftest end-to-end-dispatch-leading-dot
  (testing "dispatch-leading-dot.cxc — F69 L4c5 leading-dot shorthand per spec §3.7.2. `<: .ok:` resolves to `<: Outcome.ok:` via the scrutinee's inferred type. Prints 1."
    (expect-output "dispatch-leading-dot" "1\n")))

(deftest end-to-end-bool-and-is
  (testing "bool-and-is.cxc — and/or/is lower to C boolean ops; identity check on nil. hickey-cycle-303 (2026-11-24): `print(bool)` renders `true`/`false` via `.to_string()`."
    (expect-output "bool-and-is" "true\n")))

(deftest end-to-end-atom-methods
  (testing "atom-methods.cxc — def-atom methods → ObjC instance methods; both zero-arg and multi-arg"
    (expect-output "atom-methods" "26\n")))

(deftest end-to-end-atom-handler
  (testing "atom-handler.cxc — F14: `-> shout(msg: Int):` on an atom lowers as a void ObjC method sharing the atom's dispatch table (spec §1265, §2160). Externally invoked via `logger.shout(42)` from main."
    (expect-output "atom-handler" "42\n")))

(deftest end-to-end-then-bare-value
  (testing "then-bare-value.cxc — BOARD-26 (hickey-cycle-259) follow-on: a bare value-expr as the final stmt of a `then:` body must compile for every post-lowered expression kind, not only `:objc-str`. Covers `:int` / `:nil` / `:float` / `:bool` / `:field` / `:binop` / `:unary` — each a crash-site pre-fix."
    (expect-output "then-bare-value" "99\n")))

(deftest end-to-end-dispatch-nested-raise
  (testing "dispatch-nested-raise.cxc — BOARD-28 (hickey-cycle-262) follow-on: a nested all-raise `||:` sub-chain must NOT poison the outer dispatch's inferred type to `:any`, AND the inner `:raise-emit` leaves must peer against the outer concrete value-arm rather than against sibling raises. Pre-fix this emitted a `void *` vs `int32_t` mismatch warning under -Wconditional-type-mismatch."
    (expect-output "dispatch-nested-raise" "ok\n")))

(deftest end-to-end-f41-mixed-body-order
  (testing "f41-mixed-body-order.cxc — BOARD-25 (hickey-cycle-260) follow-on: a body field with a literal default (`pants: String! = \"\"`) can appear BEFORE a body field without a default (`horses: Int!`). Pre-fix, the f41 segment of the merged ctor list preserved body order, violating §3.8.5 inside the segment, and the diagnostic told the user to reorder ctor-params they never wrote in the header. Partition the f41 segment the same way explicit-ctor-params are partitioned so body-declaration order stays authorial."
    (expect-output "f41-mixed-body-order" "/7\n")))

(deftest end-to-end-atom-on-enter
  (testing "atom-on-enter.cxc — `-> ready then: n => 100` fires during init, overrides data default"
    (expect-output "atom-on-enter" "100\n")))

(deftest end-to-end-cycle-315-p2-init-elision
  (testing "p2-init-elision.cxc — hickey-cycle-315 Phase 2: an atom whose `-> init` would be empty drops the bare keyword; `init -> running` alone declares the entry. Parser synthesizes an empty implicit entry when the first named-source phase is `init` and no implicit-source transition exists. Pinger has no `-> init` line; main uses the explicit shape (field init in init body) and verifies the full lifecycle still completes."
    (expect-output "p2-init-elision" "ok\n")))

(deftest end-to-end-cycle-315-list-all-any
  (testing "list-all-any.cxc — hickey-cycle-315: `.all(p)` and `.any(p)` on List return Bool. `.all(p)` desugars to filter(p).count == count; `.any(p)` to filter(p).count > 0. Verified against [2,4,6,8] with four predicates covering all four truth combinations."
    (expect-output "list-all-any" "all-pos\nany-gt5\nnot-all-gt5\nnone-huge\n")))

(deftest end-to-end-cycle-315-atom-phase-obs
  (testing "atom-phase-obs.cxc — hickey-cycle-315: `.phase()` on a non-container atom returns the current phase name as a String, backed by the existing `@property phase` already declared on every atom class. No method-index entry; lower-method-call sugar emits `:objc-msg` with selector `phase` directly. Worker transitions init→end; after dispatch settles, `w.phase()` reads `end` and the completion-guard idiom `w.phase() == \"end\"` matches."
    (expect-output "atom-phase-obs" "end\nended\n")))

(deftest end-to-end-cycle-315-bracket-list-arm
  (testing "bracket-list-arm.cxc — hickey-cycle-315: `<: [a.ev, b.ev] -> phase` arm-head expands at post-parse into N single-source transitions sharing the body. Payload destructure is rejected in the parser (payload types may differ across sources); authors discriminate via `.phase()` post-hoc. Two atoms Fetcher and Timer each emit `:> died`; main's `waiting <: [f.died, t.died] -> end` fires on whichever lands first."
    (expect-output "bracket-list-arm" "one-died\n")))

(deftest end-to-end-cycle-317-bracket-list-first
  (testing "cycle-317-bracket-list-first.cxc — hickey-cycle-317 (2026-12-07): bracket-list arm head composes with `.first()`. Surface: `[f, t].died.first() -> end` exercises the parse-time atom-list lift (`[f, t].died` → `[f.died, t.died]`) and the arm-head combinator chain in one shape. `lift-bracket-list-field-chains` distributes `.died` across sources; `expand-stream-combinators` stores the `.first()` chain on the shared msg; `expand-bracket-list-arms` splits into two single-source arms each carrying the combinator chain. Winner's body fires once, the other arm's subscription is torn down by the `-> end` phase transition. Equivalent output to `stream-combinator-first.cxc` because the race winner is the only arm that dispatches."
    (expect-output "cycle-317-bracket-list-first" "first-arrived\n")))

(deftest end-to-end-cycle-317-bracket-list-refs-first
  (testing "cycle-317-bracket-list-refs-first.cxc — hickey-cycle-317 (2026-12-07): explicit event-ref bracket-list `[a.fired, b.fired].first() -> end` composes with `.first()`. No parse-time lift fires because the bracket-list elements are already dot-ref expressions, but the same `strip-stream-combinator-chain` + `expand-bracket-list-arms` pipeline runs. Verifies the ref-form and the atom-list form converge at the AST level — both produce N per-source arms carrying a combinator chain."
    (expect-output "cycle-317-bracket-list-refs-first" "ref-form\n")))

(deftest end-to-end-cycle-317-bracket-list-payload-first
  (testing "cycle-317-bracket-list-payload-first.cxc — hickey-cycle-317 (2026-12-07): payload destructure `[f, t].fired(v: Int).first() -> end` composes bracket-list + payload + combinator in one chain. Parse-postfix wraps `.fired(v: Int)` as a `:msg-shape` whose target is the dot-of-bracket-list; the lift pass's bottom-up walk distributes `.fired` into the bracket-list sources, leaving `:msg-shape` wrapping the lifted bracket-list. `strip-stream-combinator-chain` strips `.first`; `expand-stream-combinators` sees msg-shape at base and unwraps payload fields onto the arm; `expand-bracket-list-arms` splits the bracket-list, each arm inheriting `v: Int` as `:payload`. Fetcher emits 10, Timer emits 20; winner's payload reaches the arm."
    (expect-output "cycle-317-bracket-list-payload-first" "10\n")))

(deftest end-to-end-cycle-317-bracket-list-filter-first
  (testing "cycle-317-bracket-list-filter-first.cxc — hickey-cycle-317 (2026-12-07): bracket-list composes with the full combinator chain `.filter(p).first()`. Source payloads must be structurally uniform for `.filter` to lower under the per-stream typed signature; the lift ensures each lifted source carries the identical `(v: Int)` destructure. Low emits v=3, High emits v=7; `.filter(x => x > 5)` rejects v=3, forwards v=7; `.first()` captures the forwarded event and transitions to end. Exercises all three unification axes: inline atom-list lift, payload destructure, combinator chain of length 2."
    (expect-output "cycle-317-bracket-list-filter-first" "7\n")))

(deftest end-to-end-cycle-317-heterogeneous-race
  (testing "cycle-317-heterogeneous-race.cxc — hickey-cycle-317 (2026-12-07): `[p, s].died.first() -> end` composes across sources whose died-emissions have different payload shapes (Producer emits `died(v: Int)`, Sentinel emits bare `died`). The arm head declares no payload, which the lower-side payload-discard path reads as explicit discard: `validate-stream-subscribe` skips the shape-mismatch check when subscriber-declared keys are empty, and the per-source selector + method signature are synthesized from the source's `:stream-payload-index` so dispatch lines up. Verifies the race can still resolve against an atom whose event carries data without forcing every source in the bracket list to agree on payload shape."
    (expect-output "cycle-317-heterogeneous-race" "heterogeneous-race-done\n")))

(deftest end-to-end-cycle-317-alias-desmuggle
  (testing "cycle-317-alias-desmuggle.cxc — hickey-cycle-317 (2026-12-07): `alias <name> :- <expr>` in a transition body names the result of an effect so the subsequent `:> emit(k: name)` references a binding rather than nesting the effect inside the emit payload. Pairs with `init -> end` to express the one-shot producer shape (compute, emit, die) in a single transition without a self-send roundtrip and without a retained field. Also verifies that alias bindings survive the cycle-314 D8 phase-chain fuse (construction + terminal transition fold into a single `-> end` body) without tripping the end-wildcard then-updates check (aliases are not field updates)."
    (expect-output "cycle-317-alias-desmuggle" "got-42\n")))

(deftest end-to-end-cycle-318-implicit-self-arm
  (testing "cycle-318-implicit-self-arm.cxc — hickey-cycle-318 (2026-12-07): receive-arm elision of `-> self`. `source <: msg` with no `->` stays in the source phase. Counter runs `running <: tick |: n < 3` (implicit self, loops) and `running <: tick -> end |: n >= 3` (explicit terminal) in the same atom. `parse-transition` now checks whether `->` appears after the receive before consuming newlines so that two-line headers (`source <: msg\\n    -> target`) still parse while a bare receive followed by an indented body opens the implicit-self body. Same rule applies to grouped `|: guard -> target` arms. Matches cycle-310/311 direction (drop redundant markers when context fixes meaning)."
    (expect-output "cycle-318-implicit-self-arm" "tick-0\ntick-1\ntick-2\ndone\ncounter-ended\n")))

(deftest end-to-end-cycle-318-implicit-init-stage
  (testing "cycle-318-implicit-init-stage.cxc — hickey-cycle-318 (2026-12-07): top-level `name : Type => <expr>` lifts into an implicit `-> init`. `parse-field` accepts `=>` after the type (rejected in ctor-param position), tagging the field as `:init-staged`. `fold-top-level-init-stages` runs before `fold-top-level-fields`, collects every init-staged field into a `:then-clause :updates` list, and either prepends the updates to an existing `-> init` transition's first then-clause or synthesizes a new `-> init` at the first init-staged field's position. The `:init-staged`/`:init-expr` markers strip after lifting so downstream reads plain schema. Composes with cycle-314 D8 phase-chain fuse: when the next-phase arm (`init -> running`) is unconditional, the fused transition carries [staged-updates] ++ [init-running-body]. Counter stages `n: Int => 0` + `m: String => \"hi\"` at atom body top level; init-running body reads both for its first write before dispatching the tick loop."
    (expect-output "cycle-318-implicit-init-stage"
                   "hi-0\ntick-0\ntick-1\ntick-2\ndone\ncounter-ended\n")))

(deftest end-to-end-cycle-319-typeless-init-stage
  (testing "cycle-319-typeless-init-stage.cxc — hickey-cycle-319 (2026-12-07): typeless top-level `name => <expr>` when the RHS has an inferable shape. `parse-def-atom` dispatches `looks-like-init-stage-shorthand?` (ident followed by `=>`) before the transition check; `parse-init-stage-shorthand` reads the RHS via `parse-expr` and runs `infer-type-from-expr-shape` — TitleCase ctor calls become `:type-nonnil` wrapping a `:type-ref`, non-empty list literals become `List of <inferred elem>`, scalar literals map to Int/Float/String/Char/Bool. The resulting `:field` node carries `:init-staged true` and threads through `fold-top-level-init-stages` identically to cycle-318's typed form. Empty collections (e.g. `[]`) still require the typed `name : Type => <expr>` form since there's no inferable shape. Counter uses `n => 0` and `m => \"hi\"` with no type annotations; main uses `c => Counter()`."
    (expect-output "cycle-319-typeless-init-stage"
                   "hi-0\ntick-0\ntick-1\ntick-2\ndone\ncounter-ended\n")))

(deftest end-to-end-cycle-315-stream-combinator-first
  (testing "stream-combinator-first.cxc — hickey-cycle-315: `.first()` at arm-head registers a transducer on the subscription that fires the dispatch once then returns NO to retire itself. Counter emits `:> finished` on terminal transition; main's `.first()` arm fires exactly once, prints `first-arrived`, and transitions to end. Verifies the _CxcXf transducer plumbing (xf map, deferred-removal fanout, subscribe-with-xf) end-to-end."
    (expect-output "stream-combinator-first" "0\n1\n2\ndone\nfirst-arrived\n")))

(deftest end-to-end-cycle-315-stream-combinator-take
  (testing "stream-combinator-take.cxc — hickey-cycle-315: `.take(n)` at arm-head registers a transducer that forwards n events then returns NO. Ticker emits 10 `:> tick_fired`s then `:> done_all`; main's `.take(3)` arm fires exactly three times, then the done_all arm reports the final count."
    (expect-output "stream-combinator-take"
                   "saw-0\nsaw-1\nsaw-2\nfinal-seen-3\n")))

(deftest end-to-end-cycle-315-stream-combinator-filter
  (testing "stream-combinator-filter.cxc — hickey-cycle-315: `.filter(p)` at arm-head. Per-stream typed transducer signature `BOOL (^)(id sender, <c-type> <name>, void (^)(id, <c-type>))` makes payload accessible to the predicate. Lambda body lowers against ctx extended with the payload binding. Source emits `:> value(v: n)` for n = 0..5; main's `.filter(x => x > 3)` arm receives only v=4 and v=5."
    (expect-output "stream-combinator-filter"
                   "got-4\ngot-5\nfinal-2\n")))

(deftest end-to-end-cycle-315-stream-combinator-map
  (testing "stream-combinator-map.cxc — hickey-cycle-315: `.map(f)` at arm-head. Transducer's continuation accepts a rewritten payload; the lambda body computes the new value and the fanout's dispatch block forwards the mapped value to the subscriber. Source emits v=0..2; main's `.map(x => x * 10)` arm receives 0, 10, 20."
    (expect-output "stream-combinator-map"
                   "got-0\ngot-10\ngot-20\ndone\n")))

(deftest end-to-end-cycle-315-filter-count-fused
  (testing "filter-count-fused.cxc — hickey-cycle-315 step 2a: `xs.filter(p).count()` on `List of Int` fuses into a single inline stmt-expression with `__block int64_t __cnt`, no intermediate list alloc. Lower pattern-matches the chain and emits an :ffi-call whose emit-c-fn renders `({__block int64_t __cnt = 0; for (id _cxc_e in [xs elements]) { int64_t <param> = ...; if (<body>) __cnt++; } __cnt;})`. For [1..6] with `x > 3` the count is 3."
    (expect-output "filter-count-fused" "3\n")))

(deftest end-to-end-cycle-315-filter-first-fused
  (testing "filter-first-fused.cxc — hickey-cycle-315 step 2b: `xs.first(p)` and `xs.filter(p).at(0)` on `List of Int` both fuse to a bounded single-pass fold with early exit on the first match. Returns `_Cxc_Optional_Int64` — nil envelope on no match, `{.present = 1, .value = <x>}` on hit. Previously `.first(p)` desugared to `xs.filter(p).at(0)` which allocated a filtered intermediate list. Answers the `.at()` design question: inside a chain `.at(0)` becomes a bounded fold terminator, same code path as `.first(p)`."
    (expect-output "filter-first-fused" "4\n3\n")))

(deftest end-to-end-atom-on-enter-self-field
  (testing "atom-on-enter-self-field.cxc — then: hp => max_hp reads sibling data field (unqualified → self ivar)"
    (expect-output "atom-on-enter-self-field" "30\n")))

(deftest end-to-end-observable-simple
  (testing "observable-simple.cxc — `doubled :- raw + raw` synthesizes a zero-arg getter; .doubled reads it"
    (expect-output "observable-simple" "42\n")))

(deftest end-to-end-observable-chain
  (testing "observable-chain.cxc — later observable references earlier one (declaration order enables chaining)"
    (expect-output "observable-chain" "7\n")))

(deftest end-to-end-observable-parametric
  (testing "F67 L2 — observable-parametric.cxc: `scaled_area(sx: Int, sy: Int) :- (w * sx) * (h * sy)` — parametric observable emits as ObjC method with declared params; caller invokes `r.scaled_area(2, 5)` and gets (3*2)*(4*5) = 120."
    (expect-output "observable-parametric" "120\n")))

(deftest end-to-end-invariant-pass
  (testing "invariant-pass.cxc — init satisfies invariants; program runs to completion"
    (expect-output "invariant-pass" "50\n")))

(deftest end-to-end-invariant-fail
  (testing "invariant-fail.cxc — data init violates `value <= max`; init aborts with a diagnostic on stderr"
    (let [{:keys [exit stderr]} (compile-and-run "invariant-fail")]
      (is (not (zero? exit))
          "expected non-zero exit from abort()")
      (is (re-find #"Gauge invariant #1 failed" (or stderr ""))
          "expected diagnostic naming the failing invariant index"))))

(deftest end-to-end-panic-halts
  (testing "panic-halts.cxc — F31/F35 L2. `panic(\"boom\")` writes `panic: <msg>` + backtrace to stderr, then traps. Uncatchable — bypasses `@try/@catch` wrappers (which stay for BEAM-style transition isolation). Exit is SIGTRAP (128 + 5 = 133 on darwin)."
    (let [{:keys [exit stderr]} (compile-and-run "panic-halts")]
      (is (not (zero? exit))
          "expected non-zero exit from __builtin_trap()")
      (is (re-find #"panic: boom" (or stderr ""))
          "expected `panic:` prefix + user-supplied message on stderr"))))

(deftest end-to-end-nil-dot-method
  (testing "nil-dot-method.cxc — F39 Landing 4 + L5b-ii-c. `.method()` on a nil atom returns the zero-value for its Optional return type, whose `present` bit is false. Locks in the nil-flow-through-`.` promise (spec §3.6.1 line 3690, §5.7 line 7448)."
    (let [{:keys [exit stdout]} (compile-and-run "nil-dot-method")]
      (is (zero? exit))
      (is (= "nil\n" stdout)
          "nil.get_n() returns Optional-nil via ObjC zero-value messaging"))))

(deftest end-to-end-use-cap
  (testing "use-cap.cxc — direct `use src: OffsetSource` sugars to required ctor-param + data-field; capability accessible via `src.offset` in observables. (Renamed away from the prelude `Clock` collision that F56 diagnostic now rejects — the example's intent is direct `use` sugar, not shadowing.)"
    (expect-output "use-cap" "1042\n")))

(deftest end-to-end-chained-comparison
  (testing "chained-comparison.cxc — `lo <= val <= hi` desugars to `(lo<=val) and (val<=hi)` at parse-time; passing case runs through"
    (expect-output "chained-comparison" "5\n")))

(deftest end-to-end-nested-slot
  (testing "nested-slot.cxc — `paddle: Paddle = Paddle()` self-constructs a sub-atom in parent init; observable reads through the slot"
    (expect-output "nested-slot" "7\n")))

(deftest end-to-end-nested-slot-ctor-args
  (testing "nested-slot-ctor-args.cxc — `cell: Cell = Cell(v: 99)` passes named args to the sub-atom's initWith selector"
    (expect-output "nested-slot-ctor-args" "99\n")))

(deftest end-to-end-self-sync-send-in-on-enter
  (testing "self-sync-send-in-on-enter.cxc — `self |> bump` in on-enter fires the transition twice; n = 2"
    (expect-output "self-sync-send-in-on-enter" "2\n")))

(deftest end-to-end-when-guard-saturation
  (testing "when-guard-saturation.cxc — 4 bumps, arm-head `|: n < max` blocks the 4th; n saturates at max=3"
    (expect-output "when-guard-saturation" "3\n")))

(deftest end-to-end-multi-phase-toggle
  (testing "multi-phase-toggle.cxc — same selector `flip` on two phases, first-match dispatch groups into one method; 3 flips = boot→on→off→on, state=1"
    (expect-output "multi-phase-toggle" "1\n")))

(deftest end-to-end-non-initial-wildcard
  (testing "non-initial-wildcard.cxc — `-> armed then: n => 100` fires when the `arm` transition enters `armed` (not at init); final n = 101 after `fire` adds 1"
    (expect-output "non-initial-wildcard" "101\n")))

(deftest end-to-end-message-payload
  (testing "message-payload.cxc — `add(by: Int)` payload binds `by` as local in the arm-head `|:` proposition and `then:`; three sends with 5/10/3 sum to 18"
    (expect-output "message-payload" "18\n")))

(deftest end-to-end-cross-atom-send
  (testing "cross-atom-send.cxc — Source constructs then sends `absorb(amount:)` to a Sink capability; sink.total = 12 after two sends"
    (expect-output "cross-atom-send" "12\n")))

(deftest end-to-end-invariant-post-transition-fail
  (testing "invariant-post-transition-fail.cxc — third bump makes value(=6) > max(=5); post-transition invariant check aborts mid-init"
    (let [{:keys [exit stderr]} (compile-and-run "invariant-post-transition-fail")]
      (is (not (zero? exit)) "expected non-zero exit from abort()")
      (is (re-find #"Gauge invariant #0 failed" (or stderr ""))
          "expected diagnostic naming the violated invariant"))))

(deftest unreachable-main-end-compiles-with-stderr-warning
  (let [warnings (java.io.StringWriter.)
        result (binding [*err* warnings]
                 (build/compile-source-to-file
                  (slurp "test/fixtures/unreachable-end.cxc")
                  "unreachable-end" (.getPath (tmp-dir))))]
    (is (zero? (:status result)) (:stderr result))
    (is (str/includes? (str warnings) "warning: `def main` declares phases boot, end"))
    (is (str/includes? (str warnings) "final phase `end` is unreachable from `boot`"))))

(deftest end-to-end-main-shutdown-on-end
  (testing "main-shutdown-on-end.cxc — `self :> stop` triggers `running <: stop -> end`; `-> end do:` prints 7; CxcMain's transitionToEnd invokes cxc_shutdown() to exit the dispatch_main loop cleanly (Steps 16/17)"
    (expect-output "main-shutdown-on-end" "7\n")))

(deftest end-to-end-stream-simple
  (testing "stream-simple.cxc — Emitter emits `:> beep` in `-> end do:` after self-firing; main subscribes to `source.beep` via CxcMain's cxc_runtimeBinding; Emitter fanout dispatches to CxcMain via cxc_send_async; CxcMain's transition prints 9 then shuts down (Step 13)"
    (expect-output "stream-simple" "9\n")))

(deftest end-to-end-stream-typed-payload
  (testing "stream-typed-payload.cxc — `:> value(n: 42)` on Emitter carries a typed payload; main subscribes with `source.value{n: Int}`, binds `n` locally, stashes it in `last_n` via `then:`, self-sends `done` to advance to `end`, and `-> end then: print(last_n)` prints 42. Exercises cross-emit-site type inference on Emitter, typed method signature on `-cxc_emit_value_Withn:`, block-capture of typed args on fan-out, and cross-atom type check at the subscribe site."
    (expect-output "stream-typed-payload" "42\n")))

(deftest end-to-end-stream-nullable-slot
  (testing "stream-nullable-slot.cxc — nullable slot `source: Emitter? = nil` filled dynamically via `then: source => Emitter()`; slot setter unsubs from old (nil→no-op), assigns, subs to new; subscription actually registers with Emitter at that point; Emitter fires beep → main receives → prints 9 → exits (Layer 4b nullable-slot dynamic subscription)"
    (expect-output "stream-nullable-slot" "9\n")))

(deftest end-to-end-prelude-duration
  (testing "prelude-duration.cxc — the prelude-shipped Duration + Instant records are visible without an import; construct + method-call chain (Instant + Duration = Instant with summed millis) prints 1500. Layer 5 Step 1 dropped the Cxc user-visible prefix; internal names are `_Cxc_Duration`/`_Cxc_Instant` via the rename table."
    (expect-output "prelude-duration" "1500\n")))

(deftest end-to-end-sync-receive
  (testing "sync-receive.cxc — `running <| bump(by: Int)` sync-receive under Layer 4 single-thread compiles identically to `<:` (serial-queue semantics already provide `<|`'s no-interleave guarantee); two `|>` sync-sends followed by `|> stop` cleanly walks main to end printing 15"
    (expect-output "sync-receive" "15\n")))

(deftest end-to-end-prelude-clock
  (testing "prelude-clock.cxc — prelude-shipped Clock capability atom fires 3 ticks then a `done` stream; main subscribes to both, increments count on each tick, and transitions to end on done, printing 3. Exercises prelude tree-shaking (Clock only included because referenced), main-atom-lifecycle with a nested-slot cap, and multi-stream subscription per source atom."
    (expect-output "prelude-clock" "3\n")))

(deftest end-to-end-list-count
  (testing "list-count.cxc — Layer 5 Step 3 lands `List of T` as a compiler-synth class per instantiation. main declares `xs: List of Int = [10,20,30,40]`; init constructs a `_Cxc_ListOfInt` instance backed by NSMutableArray; `xs.count` observable getter returns the element count via (int)[_elements count]. Prints 4."
    (expect-output "list-count" "4\n")))

;; 2026-09-16 — `end-to-end-list-add` / `end-to-end-list-remove` retired
;; alongside List's `.add(e)` / `.remove(e)` method-index entries.
;; Imperative container mutation bypassed the "state lives on an atom,
;; mutation via `=>` in a transition" rule. Replacement shape:
;; `xs => xs.append(e)` and `xs => xs.filter(x => x != e)`.

(deftest end-to-end-list-for-each
  (testing "list-for-each.cxc — Layer 5 Step 5. `xs.for_each(e => print(e))` lowers to `[xs cxc_for_each:^(id _cxc_e) { int e = [_cxc_e intValue]; ... }]` on a List container. Element unboxed per element-type (Int→intValue). Prints 7 11 13. (F20 REJECTED 2026-08-18 — the `for e in xs:` sugar retired; iteration is method dispatch.)"
    (expect-output "list-for-each" "7\n11\n13\n")))

(deftest end-to-end-import-only
  (testing "import-only.cxc — `from std.time import Duration, Instant` names resolve against the prelude at Layer 5 (all names still resolve globally; namespace-scoped resolution is Layer 6). Program computes 500 + 250 → 750. (Renamed from module-header 2026-08-20: F73 retired the user `module <name>` header — module identity is file path — so the file no longer carries or exercises that shape.)"
    (expect-output "import-only" "750\n")))

(deftest end-to-end-clock-now
  (testing "clock-now.cxc — Layer 5b Step A + Step 9. Clock gains a `now :- native_millis_now()` observable via the compiler-internal FFI hatch (native_* builtins lower to raw C expressions). Program takes `clock.now > 0` — always 1 on any system with a valid wall clock — as a liveness check on the observable and prints 1. Also exercises the fanout-selector NSObject category emitted at the top of the file: Clock's tick/done streams have no subscribers here, and Apple clang treats an unknown-selector send to an `id`-typed receiver as a hard error; the category makes every fanout selector declared program-wide."
    (expect-output "clock-now" "1\n")))

(deftest end-to-end-f16-l3-enum-first-class
  (testing "f16-l3-enum-first-class.cxc — F16 L3 verify: enum values flow as first-class expressions in ctor calls (`Box(d: Direction.down)`) and as field defaults (`d: Direction = Direction.up`). Two coupled fixes: (1) parser — `looks-like-msg-payload-parens?` now excludes `.` after the type ident (previously the heuristic misparsed `Box(d: Direction.down)` as a `:msg-shape` payload declaration because it only excluded `(`); (2) lower — `default-expr-const-shape?` now accepts `:dot` when target is a bare `:ident` naming an enum in enum-env AND field is a bare (no-payload) case, satisfying spec §3.8.5 rule 1 for enum-typed defaults. Payload-case defaults (`.ok(v: 1)`) remain rejected (compound-literal defaults deferred). Prints 0/1/2 on three lines."
    (expect-output "f16-l3-enum-first-class" "up\ndown\nleft\n")))

(deftest end-to-end-auto-nil-visible-to-next-parent-guard
  (testing "auto-nil-visible-to-next-parent-guard.cxc — F35 L7 pins spec §1.11 line 1284: sub-atom slot auto-nils atomically at the end of the sub-atom's `end`-transition, BEFORE any other transition on the parent evaluates its arm-head `|:` proposition. Child emits `:> finished` in its die-transition, then transitionToEnd runs sync (L5 cascade + L6 [home nilSlot:@\"child\"] direct call) → `home._child = nil`. Home's `alive <: child.finished` receive dispatches later, proposition `|: child is nil` MUST hold (proof of L7 guarantee). The matching path emits `:> ok` back to main. Main waits on `home.ok` before ending — so if the proposition were false, no ok emit fires, dispatch_main idles forever (test hangs, not prints 0). Prints 1."
    (expect-output "auto-nil-visible-to-next-parent-guard" "1\n")))

(deftest end-to-end-random-below
  (testing "random-below.cxc — Layer 5b Step 11. Prelude ships `Random` with `next_u32 :- native_random_u32()` observable and `below(n)` method wrapping `native_random_below(n)` — both hatched through the FFI-builtin registry to `arc4random`/`arc4random_uniform`. Deterministic assertion: `rng.below(1)` always returns 0."
    (expect-output "random-below" "0\n")))

(deftest end-to-end-test-keyboard
  (testing "test-keyboard.cxc — Layer 5b Step 12. Prelude ships `TestKeyboardInput(events: Int)` — an async self-send loop emitting `pressed(key: Int)` `events` times followed by `done`, mirroring the Clock stub shape. Main subscribes to both, counts presses in a `then:` update, transitions on `done`, prints 3. Also confirms the collect-message-shapes fix: dot-sourced receives (`<: input.pressed(key: Int)`) route through the subscription-map path, not the internal message-index (which would collide on nil msg-name for two dot-sourced streams). Prelude enum `Key` is emitted but unused by this program — game-toys is Step 14."
    (expect-output "test-keyboard" "3\n")))

(deftest end-to-end-game-loop
  (testing "game-loop.cxc — F62-migrated. Composes two prelude capabilities (Clock + TestKeyboardInput) in one main atom. Uses a two-transition arm-head `|:` proposition pattern on `clock.every(rate_ms: 5){t: Instant}` — one running proposition that increments through 4 ticks, one end proposition that holds when the count reaches 4. Also subscribes to input.pressed (adds 1) and input.done (no-op). Total = 2 presses + 4 ticks = 6. Deterministic across runs since 5ms is well under the input-fire deadline; both sources drain into main's own_queue and serialize."
    (expect-output "game-loop" "6\n")))

(deftest end-to-end-clock-every
  (testing "clock-every.cxc — F62-migrated. Method-returned Stream subscribe with receive-side counting bound (no external Ticker). Clock ships `every(rate_ms: Int) -> Stream of Instant` (spec §1913 signature) via `native_clock_every` FFI hatch — creates a CxcStream carrying a per-instance receiver-side selector plus a dispatch_source_t timer. Main subscribes via `<: clock.every(rate_ms: 5){t: Instant}` with a two-transition arm-head `|:` proposition pair (increment through 1 tick, then exit). `beats > 0` at end verifies the stream fired at least once."
    (expect-output "clock-every" "true\n")))

;; f8-l3d-ii-beta-walker-* + end-to-end-deprecation-warning retired
;; 2026-08-30 with the annotation-grammar-retirement wave. `@deprecated`
;; no longer parses; K3 walker deleted; deprecation is a comment/user
;; convention at v1.0. deprecation-warning.cxc example file retired
;; separately (see examples/ cleanup).

(deftest end-to-end-event-callback
  (testing "event-callback.cxc — Layer 6 Step 12 MVP. `data: cb: Block` on main (bare `Block` type = zero-arg void-return escaping block, `void (^)(void)` at C). `then: cb => () => print(42)` installs the block via a new zero-arg-lambda grammar path — parser recognizes `()` `=>` as `{:node :lambda :params [] :body <expr>}`, lowered to `{:node :objc-block-literal :params [] :stmts [<body-expr>]}` when the containing type context is Block. `then: cb()` invokes the stored block — bare-ident-callee resolution recognizes Block-typed self-fields and emits `_cb()`. Block field promotes `def main` to a real atom class so ivar storage + ctx-with-self are available. ARC-wise, block property is `nonatomic copy` so stack blocks migrate to heap on assignment (standard ObjC block-property pattern). Prints `42`."
    (expect-output "event-callback" "42\n")))

(deftest end-to-end-set-add-remove
  (testing "set-add-remove.cxc — Layer 6 Step 9. `Set of String` field on main; add alpha, add beta, add alpha (dup — no-op), remove beta. Then check `.count` (1), `.contains(\"alpha\")` (1), `.contains(\"beta\")` (0). Verifies: (1) grammar reuse of `Set of T` (existing `of` single-arg shape works — only base-type-name/cxc-type->c gained a `Set` branch); (2) mangled class name `_Cxc_SetOfString`; (3) NSMutableSet backing with value-equality dedup; (4) same K/V boxing helpers as Map cover Int/String; (5) parallel auto-init-to-empty for Set fields without an explicit default (no set-literal grammar at MVP)."
    (expect-output "set-add-remove" "1\ntrue\nfalse\n")))

(deftest end-to-end-map-basic
  (testing "map-basic.cxc — Layer 6 Step 8. `Map of (String, Int)` field on main, populated via `.add(k, v)`, mutated via `.remove(k)`, queried via `.count` observable and `.contains(k)`. Verifies: (1) grammar for `Map of (K, V)` (paren-tuple as `of` operand → :type-tuple :inner); (2) mangled class name `_Cxc_MapOfStringInt` from base-type-name; (3) auto-init to empty NSMutableDictionary when no field default (MVP has no map-literal grammar; explicit defaults fail-nyi); (4) K/V restricted to Int/String at MVP — String boxes via `[NSString stringWithUTF8String:]`, Int via `@(v)`; (5) synthesized container class ships with `count` observable and `addWithk:v:` / `removeWithk:` / `containsWithk:` methods on the atom method-dispatch path. Add apples=3, pears=7, remove apples → count=1, contains(apples)=0, contains(pears)=1. Prints `1`, `0`, `1`."
    (expect-output "map-basic" "1\nfalse\ntrue\n")))

;; 2026-09-16 — `end-to-end-map-get-or` / `-map-get-or-string` /
;; `-list-at-or` retired: `.get_or` and `.at_or` collapsed into the
;; nil-punned surfaces `m.get(k) ?? fallback` / `xs.at(i) ?? fallback`.
;; The example programs were deleted; the FP-shape usage stays covered
;; by `end-to-end-map-of-bool`, `end-to-end-map-int-key`, and
;; `end-to-end-list-append-filter` (each rewritten to `.get`/`.at` +
;; `??`).

(deftest end-to-end-map-of-bool
  (testing "map-of-bool.cxc — `Map of (String, Bool)` toggle-map. Post-2026-09-16: uses `.get(k) ?? fallback` (nil-punned) after `.get_or` retirement. Verifies Bool as V: BOOL c-type + NSNumber @(v) boxing (still on `.add`, deferred) + envelope-wrapped `.get` return via `_Cxc_Optional_Bool`. Present-key returns stored value regardless of fallback (verbose→true even with fallback=false); missing keys fall through."
    (expect-output "map-of-bool" "true\nfalse\ntrue\nfalse\n")))

(deftest end-to-end-map-int-key
  (testing "map-int-key.cxc — `Map of (Int, String)`. Verifies Int-as-key: `@(k)` NSNumber boxing on both add and get lookup, forKey: NSNumber equality resolves via -isEqual: on the numeric value. Post-2026-09-16: uses `m.get(k) ?? \"?\"` (nil-punned) after `.get_or` retirement. HTTP-status→reason lookup: 200/404 present, 418 falls through to fallback."
    (expect-output "map-int-key" "ok\nnot-found\n?\n")))

(deftest end-to-end-list-contains
  (testing "list-contains.cxc — `List of T .contains(e) -> Bool` membership for T ∈ {Int, String, Bool}. Delegates to NSArray's -containsObject: which uses -isEqual: on NSNumber (Int / Bool box path) and NSString (String direct passthrough). Six assertions: three types × present/missing."
    (expect-output "list-contains" "true\nfalse\ntrue\nfalse\ntrue\nfalse\n")))

(deftest end-to-end-int-abs-min-max
  (testing "int-abs-min-max.cxc — Int method intrinsics `abs()`, `min(other)`, `max(other)`. Compile-time ternary expansion (no helper call). Verifies (-7).abs()=7, 3.abs()=3, (-7).min(3)=-7, (-7).max(3)=3, 3.min(10)=3, 3.max(10)=10."
    (expect-output "int-abs-min-max" "7\n3\n-7\n3\n3\n10\n")))

(deftest end-to-end-trim-prefix-suffix
  (testing "trim-prefix-suffix.cxc — `String.trim_prefix(pre)` / `String.trim_suffix(suf)`. Removes the leading/trailing occurrence when present; passes the receiver through unchanged otherwise. Empty pattern also passes through (hasPrefix/hasSuffix on empty NSString returns YES → substringFromIndex:0 is the whole string). Six assertions: URL scheme strip, non-matching prefix, trailing-newline strip, no-newline pass-through, empty-prefix pass, empty-suffix pass."
    (expect-output "trim-prefix-suffix" "example.com\nplain\npath/to/file.txt\nnofinalnewline\naaabbb\naaabbb\n")))

(deftest end-to-end-string-repeat-pad
  (testing "string-repeat-pad.cxc — `String.repeat(n)`, `String.pad_left(n, ch)`, `String.pad_right(n, ch)`. Assertions on `.length()` (asserts pad-and-trim invariants without depending on visible trailing-space rendering) plus visible pad_left/right outputs for zero-padding a numeric string and pass-through when receiver already meets target width."
    (expect-output "string-repeat-pad" "5\n6\n0\n005\nhello\n5..\nhello\n6\n6\n")))

(deftest end-to-end-set-basic
  (testing "set-basic.cxc — `Set of T` end-to-end for T ∈ {String, Int}. Verifies (1) `xs: Set of T` field on main auto-inits to empty NSMutableSet; (2) synthesized -addWithe: / -removeWithe: / -containsWithe: use per-element C types (Int → int + NSNumber @(e) boxing; String → NSString * passthrough) so callers pass unboxed values; (3) duplicate-add is a no-op (2 adds of same key → count=1 delta, xs.add(\"a\") twice → count=2 after third distinct add); (4) contains reflects membership; (5) remove reduces count by 1. Pre-fix, Set of Int failed to compile — params were id-typed but body tried to `@(id)` box."
    (expect-output "set-basic" "2\n2\ntrue\nfalse\ntrue\nfalse\n1\n1\n")))

(deftest end-to-end-string-to-bool-or
  (testing "string-to-bool-or.cxc — `String.to_bool_or(fallback: Bool) -> Bool`. Recognizes true/false/yes/no/1/0/on/off case-insensitively (lowercase compare); returns fallback for unrecognized/empty. Verifies all-truthy, all-falsy, mixed-case, and fallback-both-directions."
    (expect-output "string-to-bool-or" "true\nfalse\ntrue\ntrue\nfalse\ntrue\nfalse\ntrue\nfalse\ntrue\nfalse\ntrue\n")))

(deftest end-to-end-json-string-or
  (testing "json-string-or.cxc — Json.field_string_or / field_string_or_path — fallback variants for nil String returns. Saves the caller a `||: v == nil : fallback ||: else : v` ladder. Six assertions: top-level hit, top-level miss, deep-path hit (tools.0.name), deeper-path hit (tools.0.input.cmd), out-of-range array index falls through, non-existent path falls through."
    (expect-output "json-string-or" "claude\nfallback\nbash\nls\nnot-there\nfallback\n")))

(deftest end-to-end-fs-is-dir-file
  (testing "fs-is-dir-file.cxc — FileSystem `.is_dir(path)` / `.is_file(path)`. Backed by NSFileManager -fileExistsAtPath:isDirectory: with the directory-out-param branch. Distinguishes dir vs file vs missing across all three probes. Nine-way matrix: {mkdirs'd dir, written file, missing path} × {exists, is_dir, is_file}."
    (let [{:keys [exit stdout]} (compile-and-run "fs-is-dir-file")]
      (is (zero? exit))
      (is (= (str "dir exists: 1\ndir is_dir: 1\ndir is_file: 0\n"
                  "file exists: 1\nfile is_dir: 0\nfile is_file: 1\n"
                  "missing exists: 0\nmissing is_dir: 0\nmissing is_file: 0\n")
             stdout)))))

(deftest end-to-end-env-typed-get
  (testing "env-typed-get.cxc — `EnvVars.get_or_int(name, fallback)` / `EnvVars.get_or_bool(name, fallback)` (post D1(i) 2026-09-09 split). Prelude compositions: `(plugin.get(\"getenv\")(name).to_string() ?? \"\").to_int_or(fallback)` / `.to_bool_or(fallback)` — routed through the `std.prelude` plugin's `foreign \"libc\"` getenv symbol. Setup uses `EnvMut.set` for the write side. Verifies parse-success, missing-key fallback, unparseable-value fallback across both Int and Bool."
    (expect-output "env-typed-get" "8080\n42\n99\ntrue\ntrue\nfalse\n")))

(deftest end-to-end-args-typed-get
  (testing "args-typed-get.cxc — `Args.get_or_int(i, fallback)` / `Args.get_or_bool(i, fallback)` — typed argv lookup composed prelude-side from `native_args_get_or(i, \"\").to_{int,bool}_or(fallback)`. Invokes the compiled binary with argv [\"7\", \"xyz\", \"true\"] so argv[1]=7 (parses → 7), argv[2]=\"xyz\" (unparseable → fallback 100), argv[3]=\"true\" (parses → true), argv[9] (missing → fallback true)."
    (let [src     (example "args-typed-get")
          out-dir (tmp-dir)
          {:keys [status stderr bin-path]}
          (build/compile-source-to-file src "args-typed-get" (.getPath out-dir))]
      (is (zero? status) (str "clang failed:\n" stderr))
      (when (zero? status)
        (let [{:keys [exit out]} (shell/sh bin-path "7" "xyz" "true")]
          (is (zero? exit))
          (is (= "7\n100\ntrue\ntrue\n" out)))))))

(deftest end-to-end-random-between
  (testing "random-between.cxc — `Random.between(low, high) -> Int` — uniform CSPRNG-backed integer sampling on the half-open interval [low, high). Prelude-composed as `low + native_random_below(high - low)`. Four in-range assertions (positive-only + negative-crossing ranges) plus the degenerate width-1 range where between(100, 101) always yields 100."
    (expect-output "random-between" "true\ntrue\ntrue\ntrue\n100\n")))

(deftest end-to-end-multiline-method-body
  (testing "multiline-method-body.cxc — A1 (2026-09-03) — observable/method with `sig(...) :- RetType` + indented body block. Body parses as `:do-block-expr` with last-expr-is-value semantics (let bindings then final expression). Verifies both no-ctor-arg (`Formatter().label(...)`) and named-ctor-arg (`Formatter(kind: \"debug\").label(...)`) invocations; prints two lines built via multi-statement body with string concat + field reference + Int.to_string."
    (expect-output "multiline-method-body" "[default] count 42\n[debug] n 7\n")))

(deftest end-to-end-list-append-filter
  (testing "list-append-filter.cxc — A5 (2026-09-03) — immutable List ops. `.append(e)` returns a fresh _Cxc_ListOfT with e added, original untouched; `.filter(x => pred)` returns a fresh list with only matching elements via ObjC block dispatch. Verifies: (1) xs.count stays 5 after xs.append(6), ys.count=6; (2) ys[5]=6, xs[5]=-1 (proves independence); (3) evens=[2,4] from filter x%2==0; (4) large=[4,5,6] from ys.filter x>3; (5) filter lambda body types as Bool (return-c-type on the ObjC block literal disambiguates BOOL vs int)."
    (let [{:keys [exit stdout]} (compile-and-run "list-append-filter")]
      (is (zero? exit))
      (is (= (str "xs.count:    5\nys.count:    6\nevens.count: 2\nlarge.count: 3\n"
                  "ys[5]:       6\nxs[5]:       -1\nevens[0]:    2\nevens[1]:    4\n"
                  "large[0]:    4\n")
             stdout)))))

(deftest end-to-end-lambda-emit
  (testing "lambda-emit.cxc — A6 (2026-09-03) — `|>` inside lambda body. Aspirational hello-agent uses `pending.for_each(tc => |> self.exec_tool(tc))` to fan-out tool dispatches. Parser previously rejected `|>` in expression position. Now: expression-position `|> receiver.method(args)` produces an `:emit` node (async?=false, no arms) usable as a lambda body. Fires `s.pulse()` once per element of xs; Sink's transition increments n and prints, giving 1/2/3."
    (expect-output "lambda-emit" "1\n2\n3\n")))

(deftest end-to-end-seq-count
  (testing "seq-count.cxc — hickey-cycle-307a — `.seq()` lifts `List of Int` into `Seq of Int`; `.count` on both matches."
    (expect-output "seq-count" "5\n5\n")))

(deftest end-to-end-seq-list-to-set
  (testing "seq-list-to-set.cxc — hickey-cycle-307a — `List of Int → .seq() → .to_set()` de-duplicates. `[1,2,3,2,1,4]` has 4 distinct elements; `.contains(1)` true, `.contains(99)` false."
    (expect-output "seq-list-to-set" "4\ntrue\nfalse\n")))

(deftest end-to-end-seq-set-to-list
  (testing "seq-set-to-list.cxc — hickey-cycle-307a — `Set of String → .seq() → .to_list()` + round-trip back through Seq to Set recovers the element set regardless of List ordering. Insert alpha/beta/alpha/gamma → 3 distinct elements on both sides of the round-trip."
    (expect-output "seq-set-to-list" "3\n3\ntrue\ntrue\ntrue\n")))

(deftest end-to-end-seq-map-same-type
  (testing "seq-map-same-type.cxc — hickey-cycle-307a — `list.seq().map(x => x*2).to_list()` for same-type Int→Int mapping. Count stays at 4; first element 2, last element 8."
    (expect-output "seq-map-same-type" "4\n2\n8\n")))

(deftest end-to-end-seq-filter
  (testing "seq-filter.cxc — hickey-cycle-307a — `list.seq().filter(x => x > 2).to_list()` keeps [3,4,5,6]. Count 4; first element 3, fourth element 6."
    (expect-output "seq-filter" "4\n3\n6\n")))

(deftest end-to-end-seq-for-each
  (testing "seq-for-each.cxc — hickey-cycle-307a — `xs.seq().for_each(e => print(e))` prints every element in order. Uses the same ObjC block / element-unbox pathway as List's for_each (shared selector `cxc_for_each:`)."
    (expect-output "seq-for-each" "7\n11\n13\n")))

(deftest end-to-end-seq-sum
  (testing "seq-sum.cxc — hickey-cycle-307a — `.sum() :- Int!` on `Seq of Int` is the 307a MVP substitute for the general `.reduce(init, combine)` (307b, awaits multi-param lambda support). 1+2+3+4+5=15; even-only sum 2+4=6."
    (expect-output "seq-sum" "15\n6\n")))

(deftest end-to-end-seq-fold
  (testing "seq-fold.cxc — hickey-cycle-312 Phase 1 — `.fold(init, (acc, elem) => body)` on `Seq of Int`. Sum-via-fold threads an Int accumulator: 1+2+3+4+5=15. Count-via-fold uses `_` for the elem and threads `acc + 1`: five elements → 5. Verifies accumulator read (`acc` in body) binds to the pre-iteration value, and the stmt-expr lowering yields the final accumulator as the method value."
    (expect-output "seq-fold" "15\n5\n")))

(deftest end-to-end-seq-record-fold
  (testing "seq-record-fold.cxc — hickey-cycle-307b — `.fold` with a primitive accumulator over a `Seq of <POD Record>`. The record element `c` unboxes from NSValue via the shared `unbox-prelude-for-element` path (cycle 297 Set / cycle 298 List reuse the same prelude), so `c.x` + `c.y` resolve as `int64_t` struct field reads inside the stmt-expr accumulator loop. (1+1)+(2+2)+(3+3)=12."
    (expect-output "seq-record-fold" "12\n")))

(deftest end-to-end-seq-record-map-filter
  (testing "seq-record-map-filter.cxc — hickey-cycle-307b — `.map(c => Cell(...))` on `Seq of Cell` same-type returns a Cell; the lambda body is NSValue-boxed at the block return (`seq-element-box-expr` emits `:objc-nsvalue-box`) so the backing NSMutableArray holds record-byte NSValues ready for `.to_list()`. `.filter(c => c.x > 1)` reuses List's filter-block shape, element unboxed to a typed Cell for the predicate. Doubled has 3 elements (first.x = 1*2 = 2), bigx has 2 (cells with x>1)."
    (expect-output "seq-record-map-filter" "3\n2\n2\n")))

(deftest end-to-end-seq-record-round-trip
  (testing "seq-record-round-trip.cxc — hickey-cycle-307b — `List of Cell → .seq() → .to_set() → .seq() → .to_list()` preserves the NSValue-boxed record bytes across all three container kinds. Input has 4 cells (two copies of Cell(1,1)); Set dedups via NSValue byte-equality to 3; round-tripping back out to List preserves the deduped count (3 → 3)."
    (expect-output "seq-record-round-trip" "4\n3\n3\n")))

(deftest end-to-end-seq-fold-empty
  (testing "seq-fold-empty.cxc — hickey-cycle-312 Phase 1 — `.fold(init, …)` on an empty Seq returns `init` unchanged (the for-loop body never fires, the accumulator never leaves its seed value). Sentinel `42` stays `42`."
    (expect-output "seq-fold-empty" "42\n")))

(deftest end-to-end-seq-fold-string
  (testing "seq-fold-string.cxc — hickey-cycle-312 Phase 1 — `.fold` where U (Int) differs from T (String). Counts elements of a `Seq of String` into an Int accumulator; the element arg `_` is ignored. Pins that accumulator-type inference reads `init`'s type, not the receiver's element type: `U = Int` even though the Seq carries String."
    (expect-output "seq-fold-string" "4\n")))

(deftest end-to-end-seq-fold-max
  (testing "seq-fold-max.cxc — hickey-cycle-312 Phase 1 — `.fold` with a `||:` guard chain in the body (max-via-fold). Exercises the body-ctx: the local `acc` and element `x` both flow into the arm guards as typed locals; the `:c-ternary` lowered from `||:` reads both. max of [3,1,4,1,5,9,2,6] is 9."
    (expect-output "seq-fold-max" "9\n")))

(deftest end-to-end-seq-min-by-max-by
  (testing "seq-min-by-max-by.cxc — hickey-cycle-312 Phase 2 — `.min_by(f)` and `.max_by(f)` lifted from List to `Seq of T` receivers. Lowering delegates through `.to_list()` so the 2026-10-01 List sugar (`xs.sort_by(f).at(0)`) fires on the recursive pass; single materialisation, exact same emit shape as today's List variant. Return type is `[:optional T]` (nil envelope on empty — pins hickey-cycle-309's nil-propagation discipline). Over cells [(3,1),(1,2),(2,3)]: min-x picks the Cell with x=1, max-x picks the Cell with x=3."
    (expect-output "seq-min-by-max-by" "1\n3\n")))

(deftest end-to-end-seq-first
  (testing "seq-first.cxc — hickey-cycle-312 Phase 2 — zero-arg `.first()` on `Seq of T` returns the first element (nil envelope on empty). New surface — List has no zero-arg `.first()` analogue (the 2026-10-01 List sugar is the predicate form `.first(p)` → `.filter(p).at(0)`). On Seq we rewrite straight to `.to_list().at(0)` so the List `.at`'s envelope-return machinery handles the propagation. Cells [(7,11),(3,4)] → first is (7,11)."
    (expect-output "seq-first" "7\n11\n")))

(deftest end-to-end-seq-min-by-empty
  (testing "seq-min-by-empty.cxc — hickey-cycle-312 Phase 2 — on an empty Seq, `.min_by(f)` / `.max_by(f)` / `.first()` all return a nil envelope (`.present = 0`). The `??` fallback at each site substitutes a distinct Cell so the stdout distinguishes which branch fired. Pins 309's nil-propagation: the envelope travels through the normal `.at(0)` out-of-bounds path on the rewritten form (empty List → `.at(0)` returns `{.present = 0}`), no special empty-Seq check needed in the sugar."
    (expect-output "seq-min-by-empty" "-1\n-2\n-3\n")))

(deftest end-to-end-seq-min-by-bounds
  (testing "seq-min-by-bounds.cxc — hickey-cycle-312 Phase 2 — the Phase 4 motivating use case: bounding-box over `Seq of Cell` via four single-pass aggregates. Over [(5,2),(1,7),(3,4)]: min_x=1, min_y=2, max_x=5, max_y=7. Exercises the record-element dispatch end-to-end on both min_by and max_by. Lambdas read `c.x` / `c.y` via the NSValue-unbox prelude from hickey-cycle-307b."
    (expect-output "seq-min-by-bounds" "1\n2\n5\n7\n")))

(deftest end-to-end-or-recovery-on-let
  (testing "or-recovery-on-let.cxc — A4 (2026-09-03) — `let x: T = expr or T(...): body` on a non-emit RHS. Extends the parser's `or` arm chain (previously restricted to `|>` sync sends) to arbitrary let RHS; lower routes into a new `:let-with-catch` emit node that wraps the RHS in @try/@catch and binds `x` from either the successful expression or the matching arm's terminal expression. Also: observables with explicit `:- T` return type now trust the declared type authoritatively (body inference returning `:any` for control-flow-terminating bodies like a bare `raise` no longer clobbers the ObjC method's return signature)."
    (expect-output "or-recovery-on-let" "boom-happened\n-1\n")))

(deftest end-to-end-or-recovery-in-value-method
  (testing "or-recovery-in-value-method.cxc — 2026-11-19 — `let x: T = expr or T(...): body` inside a multi-line value-method body (`name() :- T` with INDENT block). The method lowers to :do-block-expr, which wraps its stmts for emission inside a :c-stmt-expr GNU statement-expression. :let-with-catch was absent from the stmt-kinds set, so the wrapper tried to render it as :c-expr-stmt (emit-expr with no such branch). Add :let-with-catch to the stmt-kinds set so the existing emit-stmt :let-with-catch branch fires directly."
    (expect-output "or-recovery-in-value-method" "x=-1\n")))

(deftest end-to-end-or-recovery-inline-body
  (testing "or-recovery-inline-body.cxc — G (2026-11-20, hickey-cycle-270) — inline single-statement body on the same line as `or <Pattern>:`. parse-or-arms swaps to parse-stmt-block-or-inline (same helper that handles inline-vs-block for `if`/`while`/`if let` bodies). parse-binop guards against `or <TitleCase>(` consuming the arm header as a binary boolean — the lookahead stops binary-op consumption so parse-or-arms picks it up. Block form still parses; inline is additive sugar."
    (expect-output "or-recovery-inline-body" "x=-1\ny=42\n")))

(deftest end-to-end-grouped-transition-arms
  (testing "grouped-transition-arms.cxc — D (2026-11-20, hickey-cycle-271) — shared-source+receive arm group. `<source> <: <msg>(args):\\n    |: <guard> -> <target> then: <body>` factors out the repeated source+message prefix across N guarded arms. Pure parse-time sugar: parse-grouped-transition-arms returns a `:transition-group` node that `fold-transition-groups` expands into N individual `:transition` nodes (each carrying the shared source+receive and the arm-specific target+body with the guard prepended as a `:proposition`). `|: else` is the unguarded fall-through arm."
    (expect-output "grouped-transition-arms" "fire shot=5 -> firing\nfire shot=0 -> dry\nfire shot=-3 -> error\n")))

(deftest end-to-end-enum-string-payload
  (testing "enum-string-payload.cxc — A2 (2026-09-03) — tagged-variant payloads carrying reference-type fields (`NSString *`, `id`, class pointers). Prior emit put a `__strong NSString *` inside the tag union, which ARC rejects because it can't decide which case's payload to retain/release when the outer struct is copy-initialized. Fix: emit those slots as `__unsafe_unretained` so ARC skips lifetime management. MVP lifetime model: the reference must be backed by a strong ref in the enclosing scope (string literals are image-lifetime; other refs must be held elsewhere). Verifies both construction with a string-literal payload and `<:` dispatch binding the string field back out."
    (expect-output "enum-string-payload" "hello world\npong\n")))

(deftest end-to-end-is-variant-pattern
  (testing "is-variant-pattern.cxc — A3 (2026-09-03) — `x is .case[(let f, ...)]` at arm-head `|:` position. New parser branch (parse-variant-pattern-rhs) intercepts the RHS of `is` when it starts with `.<case>` (leading-dot) or `<Enum>.<case>` (explicit); binds via `parse-dispatch-payload-binding` (same shape as `<:` payload bindings). Lower produces an `:is-check` expression carrying (a) the tag-equality gate expression and (b) payload binding var-decls; `lower-transition-branch` splices the bindings into the arm body just before then:/do: stmts so subsequent stmts can reference them. Optional-lifted scrutinees (e.g. an atom's nullable field) get an implicit `.present &&` short-circuit around the tag check so a nil scrutinee produces false rather than dereferencing garbage. Verifies both bare `is .ping` guard and `is .text(let s)` positional-binding-auto-named-to-single-field."
    (expect-output "is-variant-pattern" "hi from A3\nwas ping\n")))

(deftest end-to-end-dns-reverse-plugin
  (testing "dns-reverse-plugin/ — A7 (2026-09-03) — hand-vendored (R1) plugin discovery via the file-based module system. Layout: `examples/dns-reverse-plugin/com/acme/http_claude/claude.cxc` declares `def Claude:`, and `main.cxc` at the src-dir root has `from com.acme.http_claude import Claude`. `compile-directory-to-file` walks the tree; `derive-module-name` maps `com/acme/http_claude/` → `:com.acme.http_claude` (dots-for-separators); `validate-imports` accepts because the walker registered the module in `user-modules`. Zero compiler code change from what F73+F51 L1 already shipped — A7 R1 is a documentation + convention landing, not a code landing."
    (let [{:keys [exit stdout]} (compile-dir-and-run "dns-reverse-plugin")]
      (is (zero? exit))
      (is (= "hello from sonnet\n" stdout)))))

(defn- git-shell
  "Run a `git` subprocess with the outer process's `GIT_*` env vars
   scrubbed. git sets `GIT_DIR` / `GIT_INDEX_FILE` / `GIT_WORK_TREE` /
   etc. when it invokes hooks; those leak into child git invocations
   and point them at the WRONG repo (the one running the hook, not
   the test's own init-ed temp repo), so `git init` / `git commit` /
   `git tag` land on the outer worktree and the A7 test's
   `git ls-remote <tempdir> v0.1` returns empty. Pre-push surfaces
   this; direct test runs don't."
  [args]
  (let [pb   (ProcessBuilder. ^java.util.List (vec args))
        env  (.environment pb)
        _    (doseq [^String k (vec (.keySet env))]
               (when (.startsWith k "GIT_")
                 (.remove env k)))
        proc (.start pb)
        _    (.waitFor proc)]
    (.exitValue proc)))

(defn- init-local-git-plugin!
  "Create a small git repo containing `com/acme/http_claude/claude.cxc`,
   commit it, tag `v0.1`. Returns the repo path. Used by the manifest-
   fetch test to keep CI offline — the manifest points at a file://
   URL that git can clone locally without network."
  [^java.io.File dir]
  (let [plugin-dir (java.io.File. dir "com/acme/http_claude")]
    (.mkdirs plugin-dir)
    (spit (java.io.File. plugin-dir "claude.cxc")
          (str "def Claude:\n"
               "    model: String :- \"fetched\"\n\n"
               "    hello() :- String\n"
               "        \"hello from \" + model\n\n"
               "    -> ready\n"))
    (git-shell ["git" "-C" (.getPath dir) "init" "-q"])
    (git-shell ["git" "-C" (.getPath dir) "-c" "commit.gpgsign=false"
                "-c" "user.email=t@t" "-c" "user.name=t"
                "add" "-A"])
    (git-shell ["git" "-C" (.getPath dir) "-c" "commit.gpgsign=false"
                "-c" "user.email=t@t" "-c" "user.name=t"
                "commit" "-q" "-m" "init"])
    (git-shell ["git" "-C" (.getPath dir) "-c" "commit.gpgsign=false"
                "-c" "user.email=t@t" "-c" "user.name=t"
                "tag" "v0.1"])
    (.getPath dir)))

(deftest end-to-end-a7-manifest-fetch
  (testing "A7 (2026-09-03) — `project.cxc` manifest at src-dir root drives dep fetch + cache + lockfile. Creates a local git repo containing `com/acme/http_claude/claude.cxc` tagged `v0.1`; user's src-dir has `project.cxc` declaring a `Dep(git: <local-repo>, tag: \"v0.1\")` and `main.cxc` importing `from com.acme.http_claude import Claude`. Verifies: (1) manifest extraction reads the Project record's field values via literal-only AST walk; (2) git ls-remote resolves the tag to a SHA; (3) git clone populates `~/.cxc/cache/<sha>/`; (4) walker mounts the cache dir as an extra src-dir root so `com.acme.http_claude` resolves; (5) program prints the plugin's message. Also verifies lockfile round-trip: second build reads `project.lock`, skips network, produces byte-identical binary."
    (let [work-dir      (tmp-dir)
          plugin-dir    (java.io.File. work-dir "plugin")
          user-src-dir  (java.io.File. work-dir "user-src")
          user-out-dir  (java.io.File. work-dir "user-out")]
      (.mkdirs user-src-dir)
      (init-local-git-plugin! plugin-dir)
      (spit (java.io.File. user-src-dir "project.cxc")
            (str "Project(\n"
                 "    name:  \"a7test\",\n"
                 "    entry: \"main\",\n"
                 "    deps: [\n"
                 "        Dep(name: \"com.acme.http_claude\",\n"
                 "            git:  \"" (.getPath plugin-dir) "\",\n"
                 "            tag:  \"v0.1\")\n"
                 "    ])\n"))
      (spit (java.io.File. user-src-dir "main.cxc")
            (str "from com.acme.http_claude import Claude\n\n"
                 "def main:\n"
                 "    -> init\n"
                 "        c : Claude => Claude()\n\n"
                 "    init -> running\n"
                 "        then:\n"
                 "            print(c.hello())\n"
                 "    -> end\n"))
      ;; First build — resolves tag → SHA, clones into cache, writes lockfile.
      (let [{:keys [status stderr bin-path]}
            (build/compile-directory-to-file user-src-dir "a7test"
                                             (.getPath user-out-dir) {})]
        (is (zero? status) (str "first build failed:\n" stderr))
        (when (zero? status)
          (let [{:keys [exit stdout]} (build/run-binary bin-path)]
            (is (zero? exit))
            (is (= "hello from fetched\n" stdout)))))
      ;; Lockfile got written.
      (is (.isFile (java.io.File. user-src-dir "project.lock")))
      ;; Second build — lockfile present + fresh → no network needed.
      (let [out2 (java.io.File. work-dir "user-out-2")
            {:keys [status stderr bin-path]}
            (build/compile-directory-to-file user-src-dir "a7test-2"
                                             (.getPath out2) {})]
        (is (zero? status) (str "second build failed:\n" stderr))
        (when (zero? status)
          (let [{:keys [exit stdout]} (build/run-binary bin-path)]
            (is (zero? exit))
            (is (= "hello from fetched\n" stdout))))))))

(defn- copy-tree!
  "Recursively copy every file under `src-dir` to `dst-dir`, preserving
   the relative subpath layout. Directories created as needed."
  [^java.io.File src-dir ^java.io.File dst-dir]
  (doseq [^java.io.File f (file-seq src-dir) :when (.isFile f)]
    (let [rel (.relativize (.toPath src-dir) (.toPath f))
          out (java.io.File. dst-dir (.toString rel))]
      (.mkdirs (.getParentFile out))
      (spit out (slurp f)))))

(defn- init-plugin-from-source!
  "Populate `dir` with the given plugin source dir, then git init + commit
   + tag v0.1. Returns the repo path. Used by both dogfood
   (`hello-agent-dogfood-plugin-source`) and full-aspirational
   (`hello-agent-full-plugin-source`) end-to-end tests — the plugin source
   lives under version control so it's reviewable, and the git repo itself
   is created at test time so we don't nest git repos in the outer
   checkout."
  [^java.io.File dir ^String source-rel]
  (.mkdirs dir)
  (copy-tree! (java.io.File. source-rel) dir)
  (git-shell ["git" "-C" (.getPath dir) "init" "-q"])
  (git-shell ["git" "-C" (.getPath dir) "-c" "commit.gpgsign=false"
              "-c" "user.email=t@t" "-c" "user.name=t"
              "add" "-A"])
  (git-shell ["git" "-C" (.getPath dir) "-c" "commit.gpgsign=false"
              "-c" "user.email=t@t" "-c" "user.name=t"
              "commit" "-q" "-m" "init"])
  (git-shell ["git" "-C" (.getPath dir) "-c" "commit.gpgsign=false"
              "-c" "user.email=t@t" "-c" "user.name=t"
              "tag" "v0.1"])
  (.getPath dir))

(deftest end-to-end-hello-agent-dogfood-via-r3
  (testing "D4 (2026-09-07) — validates A7 R3 end-to-end via a REAL external plugin (not the synthetic stub in `end-to-end-a7-manifest-fetch`). Plugin source under `examples/hello-agent-dogfood-plugin-source/com/acme/http_claude/claude.cxc` (the actual hello-agent Claude atom, not a stub); test copies it into a temp git repo, tags v0.1, and points a `project.cxc` at that repo via `file://`-shaped absolute path. User src-dir uses `examples/hello-agent-dogfood/main.cxc` which does `from com.acme.http_claude import Claude`. Compile-side assert only — running requires ANTHROPIC_API_KEY. This exercises the full R3 path: manifest extraction → git ls-remote (against a local repo) → git clone into `~/.cxc/cache/<sha>/` → walker mount of the cache dir → cross-repo module resolution → compile + link + emit binary."
    (let [work-dir     (tmp-dir)
          plugin-dir   (java.io.File. work-dir "plugin")
          user-src-dir (java.io.File. work-dir "user-src")
          user-out-dir (java.io.File. work-dir "user-out")]
      (.mkdirs user-src-dir)
      (init-plugin-from-source! plugin-dir "examples/hello-agent-dogfood-plugin-source")
      (spit (java.io.File. user-src-dir "project.cxc")
            (str "Project(\n"
                 "    name:  \"hello-agent-dogfood\",\n"
                 "    entry: \"main\",\n"
                 "    deps: [\n"
                 "        Dep(name: \"com.acme.http_claude\",\n"
                 "            git:  \"" (.getPath plugin-dir) "\",\n"
                 "            tag:  \"v0.1\")\n"
                 "    ])\n"))
      (spit (java.io.File. user-src-dir "main.cxc")
            (slurp "examples/hello-agent-dogfood/main.cxc"))
      (let [{:keys [status stderr]}
            (build/compile-directory-to-file user-src-dir "hello-agent-dogfood"
                                             (.getPath user-out-dir) {})]
        (is (zero? status) (str "dogfood compile failed:\n" stderr)))
      (is (.isFile (java.io.File. user-src-dir "project.lock"))))))

(deftest end-to-end-hello-agent-full-plugin-compiles
  (testing "Phase 5 + Phase 6 (2026-09-12) — validates the com.acme.http_claude aspirational plugin (`examples/hello-agent-full-plugin-source/com/acme/http_claude/claude.cxc`) parses, lowers, and links via the R3 dep pipeline; validates the aspirational hello-agent-full consumer (`examples/hello-agent-full/main.cxc`) compiles and runs. Plugin exports Role / Message / StopReason / ToolAction / ToolCall / ChatResponse + the `Claude.ask` synchronous method (the transition-based `chat` + response emission lands in a follow-on). Consumer defines an AgentTools atom bundling fs / shell / env_vars capability access and an Agent(user_task) atom with `use claude` + `use tools` — main constructs Claude + AgentTools + Agent explicitly (third-party plugin atoms don't auto-provision). Exercises: variant enum with payload cases, List-of-user-record inside a record field (`ChatResponse.tool_calls: List of ToolCall` — the emit-side fix that reorders forward-classes before struct typedefs), and cross-module import of six declarations in one `from ... import` clause. Run-side: bin compiles + launches; without ANTHROPIC_API_KEY the http.post_envelope path returns a non-2xx status and Claude.ask branches to the `[http <status>] <resp>` diagnostic — test asserts binary starts + prints the task line so anyone running with a real key gets a real reply."
    (let [work-dir     (tmp-dir)
          plugin-dir   (java.io.File. work-dir "plugin")
          user-src-dir (java.io.File. work-dir "user-src")
          user-out-dir (java.io.File. work-dir "user-out")]
      (.mkdirs user-src-dir)
      (init-plugin-from-source! plugin-dir "examples/hello-agent-full-plugin-source")
      (spit (java.io.File. user-src-dir "project.cxc")
            (str "Project(\n"
                 "    name:  \"hello-agent-full\",\n"
                 "    entry: \"main\",\n"
                 "    deps: [\n"
                 "        Dep(name: \"com.acme.http_claude\",\n"
                 "            git:  \"" (.getPath plugin-dir) "\",\n"
                 "            tag:  \"v0.1\")\n"
                 "    ])\n"))
      (spit (java.io.File. user-src-dir "main.cxc")
            (slurp "examples/hello-agent-full/main.cxc"))
      (let [{:keys [status stderr bin-path]}
            (build/compile-directory-to-file user-src-dir "hello-agent-full"
                                             (.getPath user-out-dir) {})]
        (is (zero? status) (str "hello-agent-full compile failed:\n" stderr))
        (is (.isFile (java.io.File. user-src-dir "project.lock")))
        (when (zero? status)
          ;; Run-side smoke: no API key → Claude.ask branches to the
          ;; `[http <status>]` diagnostic. Assertion only checks that the
          ;; binary starts + prints its task line — the http status /
          ;; body varies (401 unauthorized, 400 model-not-found, etc.),
          ;; so we don't pin to a specific error format. Env var is
          ;; DEEPSEEK_API_KEY because the plugin's endpoint is DeepSeek's
          ;; Anthropic-compatible surface (`api.deepseek.com/anthropic`,
          ;; Bearer auth) — same request/response shape as Anthropic
          ;; Messages API, different backend + auth header.
          (let [{:keys [exit out]}
                (shell/sh bin-path
                          :in "Say hello in one word\n"
                          :env {"DEEPSEEK_API_KEY" ""
                                "USER"             "cxctest"
                                "PATH"             (System/getenv "PATH")})]
            (is (zero? exit) (str "binary exit non-zero; out:\n" out))
            ;; Binary reaches the response-dispatch arms. Without a
            ;; real key the http.post_envelope path returns 401, the
            ;; Claude wrapper flattens to `[http 401] ...`, and the
            ;; agent's dispatch loop falls to the fallback arm.
            (is (str/includes? out "agent>")
                (str "no `agent>` line in output:\n" out))
            (is (str/includes? out "[http ")
                (str "no http-status diagnostic in output:\n" out))))))))

(deftest a7-std-namespace-reserved
  (testing "A7 (2026-09-03) — `<src-dir>/std/` at src-dir root is rejected at build start because it would produce user modules in the reserved `std.*` namespace (prelude/stdlib). Diagnostic points at the offending dir with the DNS-reverse / vendor / flat rename suggestions."
    (let [work-dir (tmp-dir)
          src-dir  (java.io.File. work-dir "src")
          std-dir  (java.io.File. src-dir "std/foo")
          out-dir  (java.io.File. work-dir "out")]
      (.mkdirs std-dir)
      (spit (java.io.File. std-dir "x.cxc") "def X:\n")
      (spit (java.io.File. src-dir "main.cxc")
            "def main:\n    -> running\n    -> end\n")
      (is-cxc-error #"reserved `std\.\*` namespace"
           (build/compile-directory-to-file src-dir "a7reserved"
                                            (.getPath out-dir) {})))))

(deftest end-to-end-console-hello
  (testing "console-hello.cxc — Layer 6 Step 5. Console prelude atom with `write(msg: String) -> Int` method wrapping the `native_console_write` FFI hatch (printf %s). Main is capability-provisioned (`def main(console: Console)`) and calls `console.write(\"hi\\n\")` in its `-> running do:`. Prints `hi` + newline."
    (expect-output "console-hello" "hi\n")))

(deftest end-to-end-multi-file-demo
  (testing "multi-file-demo/ — Layer 6 Steps 2+3 (module system minimum viable). Two-file program: `counter.cxc` declares a `Counter` record; `main.cxc` uses it via `Counter(seed: 41).bump()` and declares `from std.time import Duration` (advisory — unused). `compile-directory-to-file` reads both files, synthesizes per-file `module <derived>` headers internally for provenance (F73: user-facing `module <name>` retired, module identity is file path), validates the import against `stdlib-manifest`, strips the synthesized headers before lower, and processes as one program. Prints 42."
    (let [{:keys [exit stdout]} (compile-dir-and-run "multi-file-demo")]
      (is (zero? exit))
      (is (= "42\n" stdout)))))

(deftest end-to-end-hello-agent
  (testing "hello-agent/ — A7 (2026-09-03) closing example. Flat local-module project structure: `project.cxc` manifest at src-dir root (empty deps for MVP demonstrating the shape without pulling network), `main.cxc` entry, `claude.cxc` a user-authored `def Claude:` capability atom — all three in module `:main` at src-dir root, no imports needed. Claude composes prelude caps (`use http: Http`, `use json: Json`, `use env: Env`). Verifies the full end-to-end path: (1) manifest read + walker mount of extra roots skipped cleanly for empty deps; (2) multi-file `:main` module compile pulls both files into one program (F51 L1); (3) cross-atom cascading auto-provisioning — main constructs `Claude()` with zero args, and `runtime-auto-provisioned-cap?` now cascades http/json/env from main's scope into Claude's ctor at depth-2. Run-side asserts on the deterministic auth-error branch (`ANTHROPIC_API_KEY` explicitly empty) so the whole pipeline actually executes: args parsing, Claude construction, http.post_envelope firing, json.field_int_or extracting status 401, `|:` arm-dispatch selecting the http-error message."
    (let [src-dir (java.io.File. "examples/hello-agent")
          out-dir (tmp-dir)
          {:keys [status stderr bin-path]}
          (build/compile-directory-to-file src-dir "hello-agent" (.getPath out-dir))]
      (is (zero? status) (str "hello-agent compile failed:\n" stderr))
      (when (zero? status)
        (let [{:keys [exit out]}
              (shell/sh bin-path "one-word greeting"
                        :env {"ANTHROPIC_API_KEY" ""
                              "PATH" (or (System/getenv "PATH") "")})]
          (is (zero? exit))
          (is (str/includes? out "task: one-word greeting"))
          (is (str/includes? out "claude: [http 401]")))))))

(deftest end-to-end-hello-agent-interactive
  (testing "hello-agent-interactive/ — 2026-09-03. REPL-shaped variant of hello-agent: phase-decomposed state graph (`-> ready`), self-driven message loop (`self :> read_next()` in each turn's tail), Console.readln() reading one line at a time from stdin, guarded arm-dispatch for terminal conditions (line == nil → EOF exit; line == \"exit\" → user exit; else → API call + emit read_next). Discovery this landing proved: on-enter fires exactly ONCE per initial phase entry — self-transition (`ready <: read_next -> ready`) does NOT re-fire it. Therefore the correct loop shape drives continuation from the arm body itself (`self :> read_next()` at the tail), not from a re-entered on-enter. `|>` sync-emit is forbidden here — spec §1.11 cycle guard rejects self-sync while a prior sync-send to same atom is still awaiting reply; `:>` async-emit is required for self-recursion via the dispatch queue. Test pipes two lines (\"hi\", \"exit\") to stdin with `ANTHROPIC_API_KEY` explicitly empty; asserts the whole pipeline: banner, first-turn read+ask+deterministic 401 branch, second-turn read+exit, clean process termination."
    (let [src-dir (java.io.File. "examples/hello-agent-interactive")
          out-dir (tmp-dir)
          {:keys [status stderr bin-path]}
          (build/compile-directory-to-file src-dir "hello-agent-interactive" (.getPath out-dir))]
      (is (zero? status) (str "hello-agent-interactive compile failed:\n" stderr))
      (when (zero? status)
        (let [{:keys [exit out]}
              (shell/sh bin-path
                        :in "hi\nexit\n"
                        :env {"ANTHROPIC_API_KEY" ""
                              "PATH" (or (System/getenv "PATH") "")})]
          (is (zero? exit))
          (is (str/includes? out "chat with claude"))
          (is (str/includes? out "claude> [http 401]"))
          (is (str/includes? out "bye")))))))

(deftest end-to-end-hello-slice-b8-minimum
  (testing "hello-slice/ — B8 minimum viable (2026-09-02). Two-file program proving cross-module capability propagation for plugin-authored capability atoms end-to-end. `hello_slice/writer.cxc` declares `def plugin:` with a libc `puts` foreign symbol PLUS a peer `def Writer:` capability atom whose body carries `use plugin: Plugin` and a `write(msg) :- plugin.get(\"puts\")(msg)` observable. `main.cxc` at the src-dir root does `from hello_slice import Writer` + `use writer: Writer` and calls `writer.write(\"hello from B8 slice\")`. Verifies the F76-cousin auto-provisioning: main's F50 bootstrap constructs Writer via `Writer()`; Writer's ctor-params include a Plugin cap that main did NOT supply; `lower-atom-ctor` recognizes Plugin as a runtime-auto-provisioned capability and fills the slot inline via a recursive Plugin() construction. Before this landing the same fixture failed with `no value provided for param plugin`. Prints one line to stdout."
    (let [{:keys [exit stdout]} (compile-dir-and-run "hello-slice")]
      (is (zero? exit))
      (is (= "hello from B8 slice\n" stdout)))))

(deftest cross-file-runtime-shape-reaches-emit
  (testing "2026-09-28 correctness slice. A plugin declaring `runtime_shape: RuntimeShape.main_runloop` in one file must cause `emit-main` to end main() with `[NSApp run]` when the consumer imports it from another file. Previously verified only by running the appkit-viewer demo; now a fixture-free build test."
    (let [src-dir (tmp-dir)
          out-dir (tmp-dir)
          _       (write-file! src-dir "appkit_stub/window.cxc"
                               (str "def plugin:\n"
                                    "    name:          String!      :- \"appkit_stub\"\n"
                                    "    version:       SemVer!      :- SemVer(0, 1, 0)\n"
                                    "    compat:        VersionRange! :- VersionRange(min: SemVer(1, 0, 0), max: SemVer(2, 0, 0))\n"
                                    "    runtime_shape: RuntimeShape! :- RuntimeShape.main_runloop\n"
                                    "\n"
                                    "    foreign \"libc\":\n"
                                    "        symbol \"puts\" -> (CString) -> Int\n"
                                    "\n"
                                    "def Window:\n"
                                    "    use plugin: Plugin\n"
                                    "\n"
                                    "    ping(msg: String) :- plugin.get(\"puts\")(msg)\n"))
          _       (write-file! src-dir "main.cxc"
                               (str "from appkit_stub import Window\n"
                                    "\n"
                                    "def main:\n"
                                    "    use window: Window\n"
                                    "\n"
                                    "    -> ready\n"
                                    "        then: window.ping(\"hi\")\n"))
          {:keys [m-path stderr]}
          (build/compile-directory-to-file (.getPath src-dir) "prog"
                                           (.getPath out-dir))
          m (slurp m-path)]
      (is (str/includes? m "[NSApp run];")
          "imported plugin's :main-runloop reaches emit-main")
      (is (str/includes? m "#define CXC_MAIN_RUNLOOP 1")
          "the CXC_MAIN_RUNLOOP define is emitted so cxc_shutdown's exit(0) is gated")
      (is (not (str/includes? m "dispatch_main();"))
          ":main-runloop replaces dispatch_main entirely, even under cross-file import")
      (is (not (re-find #"type-ref .RuntimeShape. in module" (or stderr "")))
          "`RuntimeShape` doesn't surface as an unscoped-type warning (it's in the always-in-scope builtin set)")
      (is (not (re-find #"type-ref .CString. in module" (or stderr "")))
          "`CString` doesn't surface as an unscoped-type warning either"))))

(deftest cross-file-runtime-shape-default-preserves-dispatch-main
  (testing "2026-09-28. Consumer imports a plugin that does NOT declare `runtime_shape` — the program should stay on `dispatch_main()`. Guards against accidental main_runloop leakage from the extractor."
    (let [src-dir (tmp-dir)
          out-dir (tmp-dir)
          _       (write-file! src-dir "hello_slice/writer.cxc"
                               (str "def plugin:\n"
                                    "    name:    String!      :- \"hello_slice\"\n"
                                    "    version: SemVer!      :- SemVer(0, 1, 0)\n"
                                    "    compat:  VersionRange! :- VersionRange(min: SemVer(1, 0, 0), max: SemVer(2, 0, 0))\n"
                                    "\n"
                                    "    foreign \"libc\":\n"
                                    "        symbol \"puts\" -> (CString) -> Int\n"
                                    "\n"
                                    "def Writer:\n"
                                    "    use plugin: Plugin\n"
                                    "    write(msg: String) :- plugin.get(\"puts\")(msg)\n"))
          _       (write-file! src-dir "main.cxc"
                               (str "from hello_slice import Writer\n"
                                    "\n"
                                    "def main:\n"
                                    "    use writer: Writer\n"
                                    "\n"
                                    "    -> ready\n"
                                    "        then: writer.write(\"hi\")\n"))
          {:keys [m-path]}
          (build/compile-directory-to-file (.getPath src-dir) "prog"
                                           (.getPath out-dir))
          m (slurp m-path)]
      (is (not (str/includes? m "[NSApp run];"))
          "no plugin declared main_runloop → no NSApp run")
      (is (not (str/includes? m "#define CXC_MAIN_RUNLOOP"))
          "no CXC_MAIN_RUNLOOP define"))))

(deftest foreign-extern-emit-user-library-non-skip
  (testing "2026-09-28 correctness slice. Symbols declared under a non-libc `foreign \"libname\":` block must surface as `extern <ret> <sym>(<args>);` forward declarations at the top of the emitted .m so clang doesn't need `-Wno-implicit-function-declaration`. Positive case: appkit-style plugin with a made-up library name."
    (let [src-dir (tmp-dir)
          out-dir (tmp-dir)
          _       (write-file! src-dir "gfx/gfx.cxc"
                               (str "def plugin:\n"
                                    "    name:    String!      :- \"gfx\"\n"
                                    "    version: SemVer!      :- SemVer(0, 1, 0)\n"
                                    "    compat:  VersionRange! :- VersionRange(min: SemVer(1, 0, 0), max: SemVer(2, 0, 0))\n"
                                    "\n"
                                    "    foreign \"libgfx\":\n"
                                    "        symbol \"gfx_open\"  -> (Int32!, Int32!) -> Int32!\n"
                                    "        symbol \"gfx_close\" -> ()             -> Int32!\n"
                                    "\n"
                                    "def Gfx:\n"
                                    "    use plugin: Plugin\n"
                                    "    open(w: Int32!, h: Int32!) :- plugin.get(\"gfx_open\")(w, h)\n"
                                    "    close()                    :- plugin.get(\"gfx_close\")()\n"))
          _       (write-file! src-dir "main.cxc"
                               (str "from gfx import Gfx\n"
                                    "\n"
                                    "def main:\n"
                                    "    use gfx: Gfx\n"
                                    "\n"
                                    "    -> ready\n"
                                    "        then:\n"
                                    "            gfx.open(w: 640, h: 480)\n"
                                    "            gfx.close()\n"))
          {:keys [m-path]}
          (build/compile-directory-to-file (.getPath src-dir) "prog"
                                           (.getPath out-dir))
          m (slurp m-path)]
      (is (re-find #"^extern int32_t gfx_open\(int32_t, int32_t\);$"
                   (or (some #(when (re-find #"gfx_open" %) %) (str/split-lines m)) ""))
          "gfx_open extern surfaces with resolved arg + return C types")
      (is (re-find #"^extern int32_t gfx_close\(void\);$"
                   (or (some #(when (re-find #"gfx_close" %) %) (str/split-lines m)) ""))
          "gfx_close extern surfaces with void arg list for zero-arg signature"))))

(deftest foreign-extern-emit-skips-libc-family
  (testing "2026-09-28 correctness slice. Symbols under `foreign \"libc\":` (and \"libSystem\", \"libpthread\", \"libm\") already come from system headers we include; emitting our own `extern int puts(...)` risks colliding with the platform prototype. `collect-foreign-externs` filters the extern-skip-libraries set."
    (let [src-dir (tmp-dir)
          out-dir (tmp-dir)
          _       (write-file! src-dir "shell/shell.cxc"
                               (str "def plugin:\n"
                                    "    name:    String!      :- \"shell\"\n"
                                    "    version: SemVer!      :- SemVer(0, 1, 0)\n"
                                    "    compat:  VersionRange! :- VersionRange(min: SemVer(1, 0, 0), max: SemVer(2, 0, 0))\n"
                                    "\n"
                                    "    foreign \"libc\":\n"
                                    "        symbol \"puts\" -> (CString) -> Int\n"
                                    "\n"
                                    "def Shell:\n"
                                    "    use plugin: Plugin\n"
                                    "    say(msg: String) :- plugin.get(\"puts\")(msg)\n"))
          _       (write-file! src-dir "main.cxc"
                               (str "from shell import Shell\n"
                                    "\n"
                                    "def main:\n"
                                    "    use shell: Shell\n"
                                    "\n"
                                    "    -> ready\n"
                                    "        then: shell.say(\"hi\")\n"))
          {:keys [m-path]}
          (build/compile-directory-to-file (.getPath src-dir) "prog"
                                           (.getPath out-dir))
          m (slurp m-path)]
      (is (not (re-find #"(?m)^extern .* puts\(" m))
          "no user-emitted `extern` for `puts` (libc symbols come from system headers)"))))

(deftest end-to-end-list-atom-fan-in
  (testing "list-atom-fan-in.cxc — F62-migrated. `List of AtomType` fan-in with element identity. Container holds a `List of Emitter` populated by a literal `[Emitter(seed: 10), Emitter(seed: 20)]`. Each Emitter emits `beep(v: val)` on its `-> running do:`. Main subscribes via `<: xs.beep(e: Emitter, v: Int)` and accumulates `v` into total; a Clock.every(50) receive-side count bound (single tick) fires `-> end` after both beeps arrive. Verifies three landing pieces: (1) atom-typed elements accepted in list literals (previously fail-nyi as `not boxable`); (2) container auto-subscribes to each element's fan-in stream at `-initWithElements:` for literal-loaded elements (runtime `cxc_add:` path already did this; init-load path was silently unhooked); (3) untargeted `:>` in transition then: blocks defers via `cxc_send_async(self, ...)` so subscribers registered in later init phases (container init, main runtimeBinding) are hooked up when the fanout runs on dispatch_main. Total = 10 + 20 = 30."
    (expect-output "list-atom-fan-in" "30\n")))

(deftest end-to-end-list-atom-fan-in-dynamic-append
  (testing "list-atom-fan-in-dynamic-append.cxc — 2026-09-17 landing. `appendWithe:` now runs `[e cxc_addSubscriberFor_<stream>:__r]` for each fan-in stream so runtime-appended atoms wire into the container's stream table too. Prior to this landing, `initWithelements:` only iterated the initial literal elements — atoms appended later via `xs => xs.append(...)` were never subscribed, and their fan-in emits silently disappeared. Program appends two Bumper atoms into an initially-empty `List of Bumper` in main's on-enter, then fires each via `.for_each(b => |> b.fire(v: 5))` on the first clock tick. Each fire emits `:> beep(v: 5)`; main accumulates via `<: xs.beep(e: Bumper, v: Int)`. Second tick ends. Total = 5 + 5 = 10."
    (expect-output "list-atom-fan-in-dynamic-append" "10\n")))

(deftest end-to-end-clock-every-typed
  (testing "clock-every-typed.cxc — method-stream typed payload. Extends clock-every.cxc by reading `t.millis` in the subscriber body (`then: got_millis => t.millis`). Verifies the whole typed-payload chain: `method-stream-payload-shapes` registry entry for `[_Cxc_Clock every]` declaring `t: Instant`, receive-side validation matching the declared shape, selector `cxc_stream_every_from__Cxc_ClockWithsender:t:` synthesized on both fanout and receive sides, and native_clock_every's specialized event handler building a fresh `_Cxc_Instant` per fire and dispatching via `((void(*)(id,SEL,id,_Cxc_Instant))objc_msgSend)` cast. `got_millis > 0` at end because timeIntervalSince1970 is always positive on any live system. Prints 1."
    (expect-output "clock-every-typed" "true\n")))

(deftest end-to-end-duration-basics
  (testing "duration-basics.cxc — F5 retirement. Unit suffixes (`500ms`, `2s`, `16ms`) removed per spec §2.7.1 (\"suffix syntax is not part of v1\"). Users construct durations explicitly via `Duration(millis: N)`; suffix machinery in lex + prelude retired. Expression `Duration(millis: 500).millis + Duration(millis: 2000).millis` computes 500 + 2000 = 2500."
    (expect-output "duration-basics" "2500\n")))

(deftest end-to-end-invariant-chained
  (testing "invariant-chained.cxc — L2b / stale-check retirement. Own-line `|: -lim <= val <= lim` feeds the existing F49 machinery. Chained comparisons desugar to `(A <= B) and (B <= C)` at parse time (parser's `desugar-chained-comparisons` walks the entire AST); the stale fail-nyi in lower's invariant path was dead code and is retired. Unary minus (`-lim`) lands as `:neg` (parser) → `:unary` op `-` in emit — pairs cleanly with lower's new `:neg` inference (numeric-preserving). Program constructs Bounded(y: 3, limit: 7); passing invariant runs through; prints 3."
    (expect-output "invariant-chained" "3\n")))

(deftest end-to-end-picker-narrowing-with-f41-ctor-params
  (testing "picker-narrowing-f41.cxc — L2b × F41 × F36 Landing 2a × F49 Landing A end-to-end. Age has a direct `raw_value: Int` field plus own-line lower/upper-bound propositions (picker narrows storage to uint8_t). Program constructs `Age(value: 42)`, reads back the value, prints 42. In-range case runs to completion — storage narrowing is transparent to the user."
    (expect-output "picker-narrowing-f41" "42\n")))

(deftest end-to-end-picker-narrowing-out-of-range-aborts-on-pre-store-check
  (testing "picker-narrowing-oor.cxc — same shape but `Age(value: 300)` violates the invariant. Pre-store check (F49 Landing A) fires on the WIDE int64 ctor param BEFORE the narrowing uint8_t assignment. Without pre-store check, storage would silently truncate 300 → 44 (300 & 0xff) and the post-store check would pass on 44. With pre-store check, aborts with the source-value-violates diagnostic — 300 never reaches the narrowing store."
    (let [{:keys [exit stderr]} (compile-and-run "picker-narrowing-oor")]
      (is (not (zero? exit)) "expected non-zero exit from pre-store check abort")
      (is (re-find #"Age invariant #1 failed at construction \(source value violates\)"
                   (or stderr ""))
          "expected pre-store diagnostic naming construction site + source value violation"))))

(deftest end-to-end-stdlib-basics
  (testing "stdlib-basics.cxc — three stdlib additions in one program. (1) Prelude `Position` record with `x: Float, y: Float`; ctor + field access. (2) `clamp(x, lo, hi)` compiler builtin — polymorphic on first arg's numeric type (Int here), lowers to nested-ternary via a fresh :ffi-call with an inline emit-c-fn. (3) `Instant.epoch` desugars via `desugar-prelude-class-members` to `Instant(millis: 0)` — a small closed set of prelude class-member statics registered in `class-member-desugars`. Program: `clamp(15,0,10) + Instant.epoch.millis + Position(x:1.0, y:2.0).x` → 10 + 0 + 1.0 = 11.0."
    (expect-output "stdlib-basics" "11.000000\n")))

(deftest end-to-end-explicit-target-macos
  (testing "F55 Landing 3 — passing `:target :macos` through the opts arity produces byte-equivalent output to the default arity (backward compat + wiring proof). Uses hello.cxc which touches no target-specific caps so behavior is identical; the assertion here is 'no regression from opts arity'."
    (let [src     (example "hello")
          out-dir (tmp-dir)
          {:keys [status stderr bin-path]}
          (build/compile-source-to-file src "hello" (.getPath out-dir) {:target :macos})]
      (is (zero? status) (str "compile failed with explicit :macos target:\n" stderr))
      (when (zero? status)
        (let [{:keys [exit stdout]} (build/run-binary bin-path)]
          (is (zero? exit))
          (is (= "hello, world\n" stdout)))))))

(deftest end-to-end-let-binding
  (testing "let-binding.cxc — F18 L1 statement-form `let x = expr` inside a `then:` clause. Post F18 L1' Landing 2 (2026-08-24) the transition `let:` sub-block is retired; the example migrated to statement-form. Bindings emit as C var-decls at the point they appear; sequential bindings reference each other. Program: `let doubled = 10 * 2; let plus_one = doubled + 1; print(doubled); print(plus_one)` prints 20, then 21."
    (expect-output "let-binding" "20\n21\n")))

(deftest end-to-end-record-equality
  (testing "record-equality.cxc — F37 synthesized structural equality. Vec2(1,2)==Vec2(1,2) prints true; Vec2(1,2)==Vec2(1,3) prints false; nested Line equality with per-field record recursion prints true. Prior lowering emitted raw C `==` on struct values (illegal C); F37 reroutes through `<Record>_cxc_equals`. Bool renders via hickey-cycle-303 print→console.write(.to_string())."
    (expect-output "record-equality" "true\nfalse\ntrue\n")))

(deftest f32-l1b-concurrent-mode-main-transitions-and-shutdown-drain
  (testing "F32 L1b (integration) — a main-only program with explicit transitions (`self :> stop` → running-consumes-stop → `-> end`) runs to completion under concurrent mode (`:single-queue? false`). Exercises: L1's runtime class-name check keeps CxcMain on main-target; L2's shutdown drain fires under `!CXC_SINGLE_MAIN_QUEUE` before `exit(0)` (harmless here since main runs synchronously, but the barrier is emitted); L3's runtime cycle detector is active (no cycle to trip). Output must match single-queue mode."
    (let [r-conc (compile-and-run-concurrent "main-shutdown-on-end")]
      (is (zero? (:exit r-conc)))
      (is (= "7\n" (:stdout r-conc))
          "concurrent-mode stdout matches the expected sequence for main-shutdown-on-end"))))

(deftest f32-l1b-concurrent-mode-cross-atom-message-send
  (testing "F32 L1b (integration) — console-hello dispatches a method-send (`console.write(\"hi\\n\")`) to a non-main prelude atom. Under concurrent mode, `console`'s own_queue targets the global pool (L1's runtime class-name check picks non-main branch); message delivery goes via `cxc_send_async` onto that queue. The write must complete before the process drains via L2's barrier and `exit(0)`. Proves async cross-atom sends survive the concurrent runtime end-to-end."
    (let [r-conc (compile-and-run-concurrent "console-hello")]
      (is (zero? (:exit r-conc)))
      (is (= "hi\n" (:stdout r-conc))
          "cross-atom async send completes under concurrent mode"))))

(deftest f32-l6-single-queue-flag-default-preserves-layer4-behavior
  (testing "F32 L6 — default `:single-queue?` (unset) matches `:single-queue? true` and produces a working binary. Layer 4 backward-compat: existing callers that don't know about the flag see zero change."
    (let [src     (example "hello")
          out-dir (tmp-dir)
          r-default (build/compile-source-to-file
                     src "hello" (.getPath out-dir))
          r-explicit (build/compile-source-to-file
                      src "hello-sq" (.getPath out-dir) {:single-queue? true})]
      (is (zero? (:status r-default))
          (str "default-flag compile failed:\n" (:stderr r-default)))
      (is (zero? (:status r-explicit))
          (str "explicit :single-queue? true compile failed:\n" (:stderr r-explicit)))
      (let [{exit1 :exit out1 :stdout} (build/run-binary (:bin-path r-default))
            {exit2 :exit out2 :stdout} (build/run-binary (:bin-path r-explicit))]
        (is (zero? exit1))
        (is (zero? exit2))
        (is (= out1 out2) "single-queue default and explicit=true produce byte-identical stdout")
        (is (= "hello, world\n" out1))))))

(deftest f32-l6-concurrent-mode-flag-threads-to-clang
  (testing "F32 L6 — `:single-queue? false` opts into F32 concurrent mode. `-DCXC_SINGLE_MAIN_QUEUE=0` reaches clang, the L1 concurrent-mode branch selects the global pool for non-main atoms, L2's shutdown drain fires, L5 keeps the stream queue off main. A trivial `hello` program (no atoms beyond main, no observables) still prints correctly — its main atom stays main-targeted per L1's runtime class-name check."
    (let [src     (example "hello")
          out-dir (tmp-dir)
          r       (build/compile-source-to-file
                   src "hello-concurrent" (.getPath out-dir)
                   {:single-queue? false})]
      (is (zero? (:status r))
          (str "concurrent-mode compile failed:\n" (:stderr r)))
      (when (zero? (:status r))
        (let [{:keys [exit stdout]} (build/run-binary (:bin-path r))]
          (is (zero? exit))
          (is (= "hello, world\n" stdout)))))))

(deftest f32-l6-flag-participates-in-cache-key
  (testing "F32 L6 — the queue-mode flag is folded into the cache SHA so a single-queue build and a concurrent build of the same source don't collide. Emit itself is preprocessor-guarded (m-src is identical), but the clang command line and thus the binary differ; sharing the cache would silently return the wrong binary. Two compiles of the same source, one per flag value, must produce two distinct cache-bin entries. Confirmed by: first call with each flag is a miss (unique-per-test source ensures cache doesn't leak across test runs); a second call with the SAME flag is a hit (proves normal cache works); a call with the OTHER flag is a miss (proves the flag key participates)."
    ;; Unique-per-run source (nonce baked into a print) guarantees the
    ;; SHA input is fresh, so the repo-scoped `.cxc-cache` doesn't leak
    ;; from prior test runs.
    (let [nonce   (str (System/nanoTime))
          src     (str "def main:\n"
                       "    -> running\n"
                       "        then: print(\"f32-l6 " nonce "\")\n")
          out-dir (tmp-dir)
          ;; Prime with single-queue mode (miss — fresh SHA).
          r-sq-1  (build/compile-source-to-file
                   src "hello-cache-sq1" (.getPath out-dir) {:single-queue? true})
          ;; Re-run same mode → hit.
          r-sq-2  (build/compile-source-to-file
                   src "hello-cache-sq2" (.getPath out-dir) {:single-queue? true})
          ;; Switch mode → miss (flag folded into key).
          r-conc  (build/compile-source-to-file
                   src "hello-cache-cn" (.getPath out-dir) {:single-queue? false})]
      (is (false? (:cache-hit? r-sq-1))
          "first compile of fresh source is a miss")
      (is (true? (:cache-hit? r-sq-2))
          "second compile with same flag hits the cache")
      (is (false? (:cache-hit? r-conc))
          "flipping the flag misses the cache (proves the flag is part of the key)"))))

(deftest explicit-target-unknown-rejected
  (testing "F55 Landing 3 — an unknown target name raises a targeted diagnostic naming the missing resource path"
    (let [src     (example "hello")
          out-dir (tmp-dir)
          ex      (try (build/compile-source-to-file
                        src "hello" (.getPath out-dir) {:target :nowhere})
                       nil
                       (catch clojure.lang.ExceptionInfo e e))]
      (is (some? ex) "expected an exception for an unknown target")
      (is (re-find #"prelude module resource missing" (ex-message ex)))
      (is (= {:kind :prelude-resource-missing
              :module :random
              :module-kind :target
              :target :nowhere
              :path "prelude/target/nowhere/random.cxc"
              :node nil}
             (select-keys (ex-data ex) [:kind :module :module-kind :target :path :node])))
      (is (= "prelude-resource-missing" (:kind (diag/->json-diagnostic ex)))))))

;; ---------------------------------------------------------------------------
;; F51 L1 — module identity + provenance at compile-directory entry.
;; ---------------------------------------------------------------------------

(deftest f73-user-module-header-rejected-with-fix-it
  (testing "F73 (2026-08-20, supersedes F51 L1) — a `module <name>` header at the top of any source file is a hard error at parse time. Module identity is the file path relative to the source root; the resolver walks the tree. Diagnostic names the retirement and points at the fix (delete the line)."
    (let [src-dir (tmp-dir)
          out-dir (tmp-dir)
          _       (write-file! src-dir "hello.cxc"
                               "module com.example.hello\n\ndef main:\n    use console: Console\n    -> running\n        then: console.write(\"1\")\n")
          ex      (try
                    (build/compile-directory-to-file (.getPath src-dir)
                                                     "hello" (.getPath out-dir))
                    nil
                    (catch clojure.lang.ExceptionInfo e e))]
      (is (some? ex) "expected fail! on the retired header")
      (is (re-find #"`module <name>` declaration is retired" (ex-message ex)))
      (is (re-find #"file path relative to the source root" (ex-message ex))
          "diagnostic names the file-path-authoritative rule"))))

(deftest f51-l1-reserved-main-subdirectory-rejected
  (testing "F51 L1 — a `src-dir/main/` subdirectory collides with the reserved `:main` module (root of src-dir + single-file compile). Rejected at compile start with a rename fix-it."
    (let [src-dir (tmp-dir)
          out-dir (tmp-dir)
          _       (write-file! src-dir "root.cxc"
                               "def main:\n    use console: Console\n    -> running\n        then: console.write(\"1\")\n")
          _       (write-file! src-dir "main/other.cxc"
                               "def X:\n    n: Int\n")
          ex      (try
                    (build/compile-directory-to-file (.getPath src-dir)
                                                     "prog" (.getPath out-dir))
                    nil
                    (catch clojure.lang.ExceptionInfo e e))]
      (is (some? ex))
      (is (re-find #"F51 L1: subdirectory" (ex-message ex)))
      (is (re-find #"reserved `:main`" (ex-message ex))))))

(deftest f51-l1-duplicate-declaration-in-same-module-rejected
  (testing "F51 L1 — same declaration name in two files in the same directory (== same module) is a hard error naming the collision and both files."
    (let [src-dir (tmp-dir)
          out-dir (tmp-dir)
          _       (write-file! src-dir "a.cxc"
                               "def V:\n    n: Int\n")
          _       (write-file! src-dir "b.cxc"
                               "def V:\n    n: Int\n\ndef main:\n    use console: Console\n    -> running\n        then: console.write(\"1\")\n")
          ex      (try
                    (build/compile-directory-to-file (.getPath src-dir)
                                                     "prog" (.getPath out-dir))
                    nil
                    (catch clojure.lang.ExceptionInfo e e))]
      (is (some? ex))
      (is (re-find #"F51 L1: declaration `V` appears more than once"
                   (ex-message ex)))
      (is (re-find #"main" (ex-message ex))
          "names the module (root of src-dir → :main)"))))

(deftest f51-l1-multi-file-demo-migrates-cleanly
  (testing "F51 L1 — the migrated multi-file-demo (module headers removed) still compiles + runs. Uses the existing example on disk."
    (let [{:keys [exit stdout]} (compile-dir-and-run "multi-file-demo")]
      (is (zero? exit) "runs successfully after header removal")
      (is (= "42\n" stdout) "prints Counter(seed: 41).bump = 42"))))

;; ---------------------------------------------------------------------------
;; F51 L2 — module dep graph + cycle detection + topological order.
;; ---------------------------------------------------------------------------

(deftest f51-l2-topological-order-basic
  (testing "F51 L2 — a module that imports another user module compiles cleanly with dep-order concatenation (imported module's decls come first)."
    (let [src-dir (tmp-dir)
          out-dir (tmp-dir)
          _       (write-file! src-dir "lib/util.cxc"
                               "def Helper:\n    x: Int\n")
          _       (write-file! src-dir "app.cxc"
                               "from lib import Helper\n\ndef main:\n    use console: Console\n    -> running\n        then: console.write(\"1\")\n")
          {:keys [status stderr]}
          (build/compile-directory-to-file (.getPath src-dir)
                                           "prog" (.getPath out-dir))]
      (is (zero? status) (str "clang failed: " stderr)))))

(deftest f51-l2-cycle-two-modules-rejected
  (testing "F51 L2 — module `a` imports `b` and `b` imports `a` — cycle rejected with a diagnostic naming both modules in the cycle path."
    (let [src-dir (tmp-dir)
          out-dir (tmp-dir)
          _       (write-file! src-dir "a/x.cxc"
                               "from b import Y\n\ndef X:\n    n: Int\n")
          _       (write-file! src-dir "b/y.cxc"
                               "from a import X\n\ndef Y:\n    n: Int\n")
          _       (write-file! src-dir "main.cxc"
                               "from a import X\n\ndef main:\n    use console: Console\n    -> running\n        then: console.write(\"1\")\n")
          ex      (try
                    (build/compile-directory-to-file (.getPath src-dir)
                                                     "prog" (.getPath out-dir))
                    nil
                    (catch clojure.lang.ExceptionInfo e e))]
      (is (some? ex) "expected cycle rejection")
      (is (re-find #"F51 L2: module import cycle" (ex-message ex)))
      (is (re-find #"\ba\b" (ex-message ex)) "diagnostic names module `a`")
      (is (re-find #"\bb\b" (ex-message ex)) "diagnostic names module `b`")
      (is (= :cxc-f51-module-cycle (:kind (ex-data ex)))))))

(deftest f51-l2-cycle-three-modules-rejected
  (testing "F51 L2 — a 3-module cycle `a → b → c → a` is rejected and the full cycle path is in the diagnostic."
    (let [src-dir (tmp-dir)
          out-dir (tmp-dir)
          _       (write-file! src-dir "a/x.cxc"
                               "from b import B\n\ndef A:\n    n: Int\n")
          _       (write-file! src-dir "b/x.cxc"
                               "from c import C\n\ndef B:\n    n: Int\n")
          _       (write-file! src-dir "c/x.cxc"
                               "from a import A\n\ndef C:\n    n: Int\n")
          _       (write-file! src-dir "main.cxc"
                               "from a import A\n\ndef main:\n    use console: Console\n    -> running\n        then: console.write(\"1\")\n")
          ex      (try
                    (build/compile-directory-to-file (.getPath src-dir)
                                                     "prog" (.getPath out-dir))
                    nil
                    (catch clojure.lang.ExceptionInfo e e))]
      (is (some? ex))
      (is (re-find #"F51 L2: module import cycle" (ex-message ex)))
      (is (re-find #"\ba\b" (ex-message ex)))
      (is (re-find #"\bb\b" (ex-message ex)))
      (is (re-find #"\bc\b" (ex-message ex))))))

(deftest f51-l2-unknown-module-import-rejected
  (testing "F51 L2 — `from unknown_mod import X` in a user file is rejected: the module is not another user module in src-dir and not a prelude module."
    (let [src-dir (tmp-dir)
          out-dir (tmp-dir)
          _       (write-file! src-dir "main.cxc"
                               "from unknown_mod import X\n\ndef main:\n    use console: Console\n    -> running\n        then: console.write(\"1\")\n")
          ex      (try
                    (build/compile-directory-to-file (.getPath src-dir)
                                                     "prog" (.getPath out-dir))
                    nil
                    (catch clojure.lang.ExceptionInfo e e))]
      (is (some? ex) "expected unknown-module rejection")
      (is (re-find #"unknown module `unknown_mod`" (ex-message ex))
          "diagnostic names the unknown module"))))

(deftest f51-l2-self-import-rejected
  (testing "F51 L2 — a module importing itself (e.g. `from foo import X` inside a file in module `foo`) is trivially wrong; rejected explicitly with a per-module diagnostic."
    (let [src-dir (tmp-dir)
          out-dir (tmp-dir)
          _       (write-file! src-dir "foo/a.cxc"
                               "from foo import Y\n\ndef X:\n    n: Int\n")
          _       (write-file! src-dir "foo/b.cxc"
                               "def Y:\n    n: Int\n")
          _       (write-file! src-dir "main.cxc"
                               "from foo import X\n\ndef main:\n    use console: Console\n    -> running\n        then: console.write(\"1\")\n")
          ex      (try
                    (build/compile-directory-to-file (.getPath src-dir)
                                                     "prog" (.getPath out-dir))
                    nil
                    (catch clojure.lang.ExceptionInfo e e))]
      (is (some? ex))
      (is (re-find #"F51 L2: module `foo` imports itself" (ex-message ex)))
      (is (= :cxc-f51-self-import (:kind (ex-data ex)))))))

(deftest f52-l1-import-x-parses-and-adds-dep-edge
  (testing "F52 L1 — `import X` parses to a `:import` top node and contributes an edge to module `X` in the dep graph (same as `from X import ...`). The prog compiles cleanly because `lib` is a known user module and its decls concatenate before the consumer under topological order."
    (let [src-dir (tmp-dir)
          out-dir (tmp-dir)
          _       (write-file! src-dir "lib/util.cxc"
                               "def Helper:\n    x: Int\n")
          _       (write-file! src-dir "app.cxc"
                               "import lib\n\ndef main:\n    use console: Console\n    -> running\n        then: console.write(\"1\")\n")
          {:keys [status stderr]}
          (build/compile-directory-to-file (.getPath src-dir)
                                           "prog" (.getPath out-dir))]
      (is (zero? status) (str "clang failed: " stderr)))))

(deftest f52-l1-import-with-alias-parses
  (testing "F52 L1 — `import X as Y` parses cleanly; the `as` alias name is preserved on the AST node for downstream binding at F51 L3."
    (let [imp (first (cxc.parse/parse "import foo.bar as baz\n"))]
      (is (= :import (:node imp)))
      (is (= "foo.bar" (:from imp)))
      (is (= "baz" (:as imp))))))

(deftest f52-l1-import-unknown-module-rejected
  (testing "F52 L1 — `import unknown_mod` in a user file is rejected at build with the same diagnostic that `from unknown_mod import ...` would produce."
    (let [src-dir (tmp-dir)
          out-dir (tmp-dir)
          _       (write-file! src-dir "main.cxc"
                               "import nowhere\n\ndef main:\n    use console: Console\n    -> running\n        then: console.write(\"1\")\n")
          ex      (try
                    (build/compile-directory-to-file (.getPath src-dir)
                                                     "prog" (.getPath out-dir))
                    nil
                    (catch clojure.lang.ExceptionInfo e e))]
      (is (some? ex) "expected unknown-module rejection")
      (is (re-find #"unknown module `nowhere`" (ex-message ex))))))

(deftest f52-l2-from-import-with-alias-parses
  (testing "F52 L2 — `from X import a as b, c` produces `:names [{:name \"a\" :as \"b\"} {:name \"c\" :as nil}]`. Aliased and plain entries mix on one import line."
    (let [n (first (cxc.parse/parse "from std.time import Duration as D, Instant\n"))]
      (is (= :from-import (:node n)))
      (is (= "std.time" (:from n)))
      (is (= [{:name "Duration" :as "D"} {:name "Instant" :as nil}]
             (:names n))))))

(deftest f52-l2-from-import-alias-of-nonexistent-name-rejected
  (testing "F52 L2 — `from std.time import Nope as N` rejects because `Nope` is not exported by `std.time`. Alias doesn't change export-check semantics."
    (let [src-dir (tmp-dir)
          out-dir (tmp-dir)
          _       (write-file! src-dir "main.cxc"
                               "from std.time import Nope as N\n\ndef main:\n    use console: Console\n    -> running\n        then: console.write(\"1\")\n")
          ex      (try
                    (build/compile-directory-to-file (.getPath src-dir)
                                                     "prog" (.getPath out-dir))
                    nil
                    (catch clojure.lang.ExceptionInfo e e))]
      (is (some? ex) "expected unknown-import rejection")
      (is (re-find #"does not export `Nope`" (ex-message ex))))))

(deftest f52-l1-import-self-rejected
  (testing "F52 L1 — a module `import`ing itself (via a file in the same module directory) hits the same self-import rejection as `from foo import ...`."
    (let [src-dir (tmp-dir)
          out-dir (tmp-dir)
          _       (write-file! src-dir "foo/a.cxc"
                               "import foo\n\ndef X:\n    n: Int\n")
          _       (write-file! src-dir "foo/b.cxc"
                               "def Y:\n    n: Int\n")
          _       (write-file! src-dir "main.cxc"
                               "from foo import X\n\ndef main:\n    use console: Console\n    -> running\n        then: console.write(\"1\")\n")
          ex      (try
                    (build/compile-directory-to-file (.getPath src-dir)
                                                     "prog" (.getPath out-dir))
                    nil
                    (catch clojure.lang.ExceptionInfo e e))]
      (is (some? ex))
      (is (re-find #"F51 L2: module `foo` imports itself" (ex-message ex)))
      (is (= :cxc-f51-self-import (:kind (ex-data ex)))))))

;; ---------------------------------------------------------------------------
;; F51 L3a — user declaration + imported name collision (per-module).
;; ---------------------------------------------------------------------------

(deftest f51-l3a-from-import-name-collides-with-decl-rejected
  (testing "F51 L3a — `from lib import Helper` alongside `def Helper:` in the same module is a hard collision: the imported name and the declared name bind the same local identifier."
    (let [src-dir (tmp-dir)
          out-dir (tmp-dir)
          _       (write-file! src-dir "lib/util.cxc"
                               "def Helper:\n    x: Int\n")
          _       (write-file! src-dir "app.cxc"
                               "from lib import Helper\n\ndef Helper:\n    n: Int\n\ndef main:\n    use console: Console\n    -> running\n        then: console.write(\"1\")\n")
          ex      (try
                    (build/compile-directory-to-file (.getPath src-dir)
                                                     "prog" (.getPath out-dir))
                    nil
                    (catch clojure.lang.ExceptionInfo e e))]
      (is (some? ex) "expected collision rejection")
      (is (re-find #"F51 L3a: `Helper` in module `main`" (ex-message ex)))
      (is (re-find #"both declared" (ex-message ex)))
      (is (re-find #"and imported" (ex-message ex)))
      (is (re-find #"add `as <alias>`" (ex-message ex)))
      (is (= :cxc-f51-import-collides-with-decl (:kind (ex-data ex)))))))

(deftest f51-l3a-aliased-from-import-avoids-collision
  (testing "F51 L3a — `from lib import Helper as H` alongside `def Helper:` does NOT fire the L3a collision diagnostic: the alias makes the import's local binding `H`, disjoint from the declared `Helper`. Downstream flat-namespace concatenation collision is a separate concern that F51 L3b (full resolver) resolves."
    (let [src-dir (tmp-dir)
          out-dir (tmp-dir)
          _       (write-file! src-dir "lib/util.cxc"
                               "def Helper:\n    x: Int\n")
          _       (write-file! src-dir "app.cxc"
                               "from lib import Helper as H\n\ndef Helper:\n    n: Int\n\ndef main:\n    use console: Console\n    -> running\n        then: console.write(\"1\")\n")
          ex      (try
                    (build/compile-directory-to-file (.getPath src-dir)
                                                     "prog" (.getPath out-dir))
                    nil
                    (catch clojure.lang.ExceptionInfo e e))]
      (is (not= :cxc-f51-import-collides-with-decl
                (some-> ex ex-data :kind))
          "aliased import must not trip L3a collision"))))

(deftest f51-l3a-aliased-import-target-collides-with-decl-rejected
  (testing "F51 L3a — `from lib import Foo as Helper` alongside `def Helper:` collides: the alias binds to `Helper` locally, and the declaration also uses `Helper`. The alias'd name is the surface for collision, not the source-side name."
    (let [src-dir (tmp-dir)
          out-dir (tmp-dir)
          _       (write-file! src-dir "lib/util.cxc"
                               "def Foo:\n    x: Int\n")
          _       (write-file! src-dir "app.cxc"
                               "from lib import Foo as Helper\n\ndef Helper:\n    n: Int\n\ndef main:\n    use console: Console\n    -> running\n        then: console.write(\"1\")\n")
          ex      (try
                    (build/compile-directory-to-file (.getPath src-dir)
                                                     "prog" (.getPath out-dir))
                    nil
                    (catch clojure.lang.ExceptionInfo e e))]
      (is (some? ex) "expected collision on the aliased local binding")
      (is (re-find #"F51 L3a: `Helper` in module `main`" (ex-message ex)))
      (is (= :cxc-f51-import-collides-with-decl (:kind (ex-data ex)))))))

(deftest f51-l3a-import-x-collides-with-decl-rejected
  (testing "F51 L3a — `import lib` alongside `def lib:` collides: the whole-module import binds the module name `lib` into the current scope, and the user's declaration also names `lib`. Fix-it: `import lib as L`."
    (let [src-dir (tmp-dir)
          out-dir (tmp-dir)
          _       (write-file! src-dir "lib/util.cxc"
                               "def Helper:\n    x: Int\n")
          _       (write-file! src-dir "app.cxc"
                               "import lib\n\ndef lib:\n    n: Int\n\ndef main:\n    use console: Console\n    -> running\n        then: console.write(\"1\")\n")
          ex      (try
                    (build/compile-directory-to-file (.getPath src-dir)
                                                     "prog" (.getPath out-dir))
                    nil
                    (catch clojure.lang.ExceptionInfo e e))]
      (is (some? ex) "expected collision on the module-name binding")
      (is (re-find #"F51 L3a: `lib` in module `main`" (ex-message ex)))
      (is (= :cxc-f51-import-collides-with-decl (:kind (ex-data ex)))))))

(deftest f51-l3a-collision-across-files-in-same-module
  (testing "F51 L3a — the collision surface is the module, not the file: `def Helper:` in file a.cxc + `from lib import Helper` in file b.cxc (both under module `foo`) collides on `Helper`. The diagnostic names both files."
    (let [src-dir (tmp-dir)
          out-dir (tmp-dir)
          _       (write-file! src-dir "lib/util.cxc"
                               "def Helper:\n    x: Int\n")
          _       (write-file! src-dir "foo/a.cxc"
                               "def Helper:\n    n: Int\n")
          _       (write-file! src-dir "foo/b.cxc"
                               "from lib import Helper\n")
          _       (write-file! src-dir "main.cxc"
                               "from foo import Helper\n\ndef main:\n    use console: Console\n    -> running\n        then: console.write(\"1\")\n")
          ex      (try
                    (build/compile-directory-to-file (.getPath src-dir)
                                                     "prog" (.getPath out-dir))
                    nil
                    (catch clojure.lang.ExceptionInfo e e))]
      (is (some? ex) "expected cross-file collision within the module")
      (is (re-find #"F51 L3a: `Helper` in module `foo`" (ex-message ex)))
      (is (re-find #"a\.cxc" (ex-message ex))
          "diagnostic names the declaration file")
      (is (re-find #"b\.cxc" (ex-message ex))
          "diagnostic names the import file"))))

;; ---------------------------------------------------------------------------
;; F53 L1 — per-module cxc-manifest.json emission.
;; ---------------------------------------------------------------------------

(defn- manifest-path [^java.io.File out-dir module]
  (java.io.File. out-dir (str module ".cxc-manifest.json")))

(deftest f53-l1-manifest-emitted-for-single-file
  (testing "F53 L1 — a root file emits main.cxc-manifest.json listing its declarations. Post annotation-grammar-retirement (2026-08-30) the manifest carries compiler-derived facts only (name/kind/variant/members); user-metadata surface awaits a replacement (e.g. `meta = Meta(...)` module-let)."
    (let [src-dir (tmp-dir)
          out-dir (tmp-dir)
          _       (write-file! src-dir "app.cxc"
                               "def Foo:\n    n: Int\n\ndef main:\n    use console: Console\n    -> running\n        then: console.write(\"1\")\n")
          {:keys [status stderr]}
          (build/compile-directory-to-file (.getPath src-dir)
                                           "prog" (.getPath out-dir))
          m-file  (manifest-path out-dir "main")
          m-json  (slurp m-file)]
      (is (zero? status) (str "clang failed: " stderr))
      (is (.exists m-file) "main.cxc-manifest.json written to out-dir")
      (is (pos? (.length m-file)) "manifest is non-empty")
      (is (re-find #"\"name\": \"Foo\"" m-json) "Foo export present"))))

(deftest f53-l1-manifest-includes-all-declarations
  (testing "F53 L1 — every user declaration in the module (records, atoms, enums) appears in the manifest's exports array with its kind."
    (let [src-dir (tmp-dir)
          out-dir (tmp-dir)
          _       (write-file! src-dir "app.cxc"
                               (str "def Widget:\n    n: Int\n\n"
                                    "def Kind:\n    case red\n    case blue\n\n"
                                    "def main:\n    use console: Console\n    -> running\n        then: console.write(\"1\")\n"))
          {:keys [status]}
          (build/compile-directory-to-file (.getPath src-dir)
                                           "prog" (.getPath out-dir))
          m-json  (slurp (manifest-path out-dir "main"))]
      (is (zero? status))
      (is (re-find #"\"name\": \"Widget\"" m-json) "Widget export present")
      (is (re-find #"\"kind\": \"record\"" m-json) "record kind serialised")
      (is (re-find #"\"name\": \"Kind\"" m-json) "Kind export present")
      (is (re-find #"\"kind\": \"enum\"" m-json) "enum kind serialised")
      (is (re-find #"\"name\": \"main\"" m-json) "main atom export present")
      (is (re-find #"\"kind\": \"def-atom\"" m-json) "def-atom kind serialised"))))

(deftest f53-l1-manifest-shape-matches-schema
  (testing "F53 L1 — manifest schema keys stay intact. Post annotation-grammar-retirement the `:metadata` object no longer appears (no source annotations to fold); reinstated when a replacement user-metadata surface lands."
    (let [src-dir (tmp-dir)
          out-dir (tmp-dir)
          _       (write-file! src-dir "app.cxc"
                               "def main:\n    use console: Console\n    -> running\n        then: console.write(\"1\")\n")
          _       (build/compile-directory-to-file (.getPath src-dir)
                                                    "prog" (.getPath out-dir))
          m-json  (slurp (manifest-path out-dir "main"))]
      (is (re-find #"\"\$schema\": \"cxc-manifest/v1\"" m-json))
      (is (re-find #"\"module\": \"main\"" m-json))
      (is (re-find #"\"compiler-version\":" m-json))
      (is (re-find #"\"compiled-at\":" m-json))
      (is (re-find #"\"source-hash\":" m-json))
      (is (re-find #"\"source-files\":" m-json))
      (is (re-find #"\"exports\":" m-json))
      (is (re-find #"\"imports\":" m-json)))))

(deftest f53-l1-manifest-emitted-per-module-in-multi-file
  (testing "F53 L1 — in multi-file mode with modules `lib` and `main`, one manifest is written per user module and each manifest lists only that module's declarations."
    (let [src-dir (tmp-dir)
          out-dir (tmp-dir)
          _       (write-file! src-dir "lib/util.cxc"
                               "def Helper:\n    x: Int\n")
          _       (write-file! src-dir "app.cxc"
                               "from lib import Helper\n\ndef main:\n    use console: Console\n    -> running\n        then: console.write(\"1\")\n")
          _       (build/compile-directory-to-file (.getPath src-dir)
                                                    "prog" (.getPath out-dir))
          lib-json  (slurp (manifest-path out-dir "lib"))
          main-json (slurp (manifest-path out-dir "main"))
          main-exports (first (str/split main-json #"\"imports\":"))]
      (is (re-find #"\"module\": \"lib\"" lib-json) "lib manifest names lib")
      (is (re-find #"\"name\": \"Helper\"" lib-json) "lib manifest lists Helper")
      (is (not (re-find #"\"name\": \"Helper\"" main-exports))
          "main manifest's exports do NOT list Helper (that's lib's export)")
      (is (re-find #"\"module\": \"main\"" main-json) "main manifest names main")
      (is (re-find #"\"name\": \"main\"" main-exports) "main manifest exports the main atom")
      (is (re-find #"\"kind\": \"from-import\"" main-json)
          "main manifest records its from-import of Helper"))))

(deftest f53-l1-manifest-source-hash-changes-on-source-change
  (testing "F53 L1 — module source content participates in the source-hash. Distinct sources yield distinct hashes; identical sources yield identical hashes."
    (let [compile-once
          (fn [src-content]
            (let [src-dir (tmp-dir)
                  out-dir (tmp-dir)
                  _       (write-file! src-dir "app.cxc" src-content)
                  _       (build/compile-directory-to-file (.getPath src-dir)
                                                            "prog" (.getPath out-dir))
                  json    (slurp (manifest-path out-dir "main"))]
              [(second (re-find #"\"source-hash\": \"([^\"]+)\"" json))
               json]))
          [h1 _] (compile-once
                   "def Foo:\n    n: Int\n\ndef main:\n    use console: Console\n    -> running\n        then: console.write(\"1\")\n")
          [h2 _] (compile-once
                   "def Foo:\n    n: Int :- 1\n\ndef main:\n    use console: Console\n    -> running\n        then: console.write(\"1\")\n")]
      (is (some? h1) "hash extractable from first manifest")
      (is (some? h2) "hash extractable from second manifest")
      (is (not= h1 h2) "source change → different source-hash"))))

;; ---------------------------------------------------------------------------
;; F53 L2 — program-wide cxc-deps.json emission.
;; ---------------------------------------------------------------------------

(defn- deps-path [^java.io.File out-dir]
  (java.io.File. out-dir "cxc-deps.json"))

(deftest f53-l2-dep-graph-basic
  (testing "F53 L2 — a user module `app` importing user module `lib` produces `cxc-deps.json` at out-dir root, with `lib` declared and `app` listing lib in its depends-on."
    (let [src-dir (tmp-dir)
          out-dir (tmp-dir)
          _       (write-file! src-dir "lib/util.cxc"
                               "def Helper:\n    x: Int\n")
          _       (write-file! src-dir "app.cxc"
                               "from lib import Helper\n\ndef main:\n    use console: Console\n    -> running\n        then: console.write(\"1\")\n")
          _       (build/compile-directory-to-file (.getPath src-dir)
                                                    "prog" (.getPath out-dir))
          deps-file (deps-path out-dir)
          deps-json (slurp deps-file)]
      (is (.exists deps-file) "cxc-deps.json written at out-dir root")
      (is (re-find #"\"\$schema\": \"cxc-deps/v1\"" deps-json))
      (is (re-find #"\"topological-order\":" deps-json))
      (is (re-find #"\"modules\":" deps-json))
      (is (re-find #"\"lib\":" deps-json) "lib module present in graph")
      (is (re-find #"\"main\":" deps-json) "main module present in graph")
      (is (re-find #"\"depends-on\":\s*\[\s*\"lib\"\s*\]" deps-json)
          "main's depends-on lists lib"))))

(deftest f53-l2-dep-graph-includes-prelude-deps
  (testing "F53 L2 — when a user module imports a prelude module (e.g. std.time), the prelude module appears in the graph with reverse depended-by pointing at the user."
    (let [src-dir (tmp-dir)
          out-dir (tmp-dir)
          _       (write-file! src-dir "app.cxc"
                               "from std.time import Duration\n\ndef main:\n    use console: Console\n    -> running\n        then: console.write(\"1\")\n")
          _       (build/compile-directory-to-file (.getPath src-dir)
                                                    "prog" (.getPath out-dir))
          deps-json (slurp (deps-path out-dir))]
      (is (re-find #"\"std\.time\":" deps-json) "prelude module appears")
      (is (re-find #"\"main\":" deps-json))
      (is (re-find #"\"depends-on\":\s*\[\s*\"std\.time\"\s*\]" deps-json)
          "main depends on std.time"))))

(deftest f53-l2-dep-graph-reverse-edges-correct
  (testing "F53 L2 — the depended-by list is the correct reverse of depends-on: when app imports lib, lib.depended-by contains app."
    (let [src-dir (tmp-dir)
          out-dir (tmp-dir)
          _       (write-file! src-dir "lib/util.cxc"
                               "def Helper:\n    x: Int\n")
          _       (write-file! src-dir "app.cxc"
                               "from lib import Helper\n\ndef main:\n    use console: Console\n    -> running\n        then: console.write(\"1\")\n")
          _       (build/compile-directory-to-file (.getPath src-dir)
                                                    "prog" (.getPath out-dir))
          deps-json (slurp (deps-path out-dir))
          ;; Extract lib's block so we can assert on its depended-by
          lib-block (re-find #"\"lib\":\s*\{[^}]*\}" deps-json)]
      (is (some? lib-block) "lib module block present")
      (is (re-find #"\"depended-by\":\s*\[\s*\"main\"\s*\]" lib-block)
          "lib is depended-by main"))))

;; ---------------------------------------------------------------------------
;; F52 L3 — source overrides (`:source-overrides {module → path}`).
;; ---------------------------------------------------------------------------

(deftest f52-l3-source-override-replaces-module-contents
  (testing "F52 L3 — `:source-overrides {\"lib\" path}` substitutes the on-disk source for module `lib` with the contents of `path`. The original file's path + derived module stay intact; only the source string swaps. Verifies the swap took effect by having the on-disk `lib` fail-nyi (references an unknown ident) while the override provides a real declaration — a successful compile proves the override won."
    (let [src-dir      (tmp-dir)
          out-dir      (tmp-dir)
          override-dir (tmp-dir)
          _            (write-file! src-dir "lib/util.cxc"
                                    "def Helper:\n    x: PRODUCTION_MISSING_TYPE\n")
          override-f   (write-file! override-dir "override.cxc"
                                    "def Helper:\n    x: Int\n")
          _            (write-file! src-dir "app.cxc"
                                    "from lib import Helper\n\ndef main:\n    use console: Console\n    -> running\n        then: console.write(\"1\")\n")
          result       (build/compile-directory-to-file
                        (.getPath src-dir) "prog" (.getPath out-dir)
                        {:source-overrides {"lib" (.getPath override-f)}})]
      (is (zero? (:status result))
          (str "override should let compile succeed even though on-disk lib is broken; stderr: "
               (:stderr result))))))

(deftest f52-l3-source-override-unknown-module-warns
  (testing "F52 L3 — an override targeting a module not discovered under `src-dir` is silently ignored with a stderr warning. Prevents footguns from typoed override keys silently succeeding while producing the on-disk source."
    (let [src-dir (tmp-dir)
          out-dir (tmp-dir)
          err     (java.io.StringWriter.)
          _       (write-file! src-dir "app.cxc"
                               "def main:\n    use console: Console\n    -> running\n        then: console.write(\"1\")\n")
          result  (binding [*err* err]
                    (build/compile-directory-to-file
                     (.getPath src-dir) "prog" (.getPath out-dir)
                     {:source-overrides {"nonexistent" "/tmp/does-not-matter.cxc"}}))]
      (is (zero? (:status result)) "compile still succeeds despite unused override")
      (is (re-find #"source override for `nonexistent`" (str err))
          "stderr warning fires for the unmatched override")
      (is (re-find #"F52 L3" (str err))
          "diagnostic cites the responsible landing"))))

(deftest end-to-end-q2-bounded-mailbox-sync-block
  (testing "Q2 (2026-08-26) — end-to-end sync `|>` to a `queue: bounded(2)` target. Sender fires three sequential `|>` calls; per spec §1.11 the sync-block discipline blocks the sender until the receiver drains — so all three complete in order, then print(1) runs. Zero output would indicate deadlock (bounded blocking mishandled); output `1` confirms the sem was correctly signaled by each dispatched block on the target's queue, allowing subsequent enqueues to proceed."
    (expect-output "bounded-mailbox-sync-block" "1\n")))

(deftest end-to-end-q1-or-recovery-typed-arm
  (testing "Q1 (2026-08-26) — end-to-end runtime routing for sync-send `or:` recovery. Target R declares `\\|: n < 3 as MyError(msg: \"boom\")` (class-level invariant). Sender fires three pulses; third pulse violates the invariant (n reaches 3), F48 boxes MyError + re-throws (Q1 change), sync helper captures on sender's frame, arm chain dispatches on isKindOfClass, destructures msg into m, prints `boom`. Pre-Q1 this test would print nothing — F48 swallowed the exception before the sender's arm chain saw it."
    (expect-output "or-recovery-typed-arm" "boom\n")))

(deftest end-to-end-raise-caught-by-or-arm-2d-iii
  (testing "2d-iii (2026-09-02) — statement-position `raise MyError(msg: \"boom\")` inside a target's `then:` body throws a `_Cxc_R_MyError` boxed reason via `@throw [NSException ... userInfo:@{@\"reason\": box}]` — identical wire shape to `|: cond as MyError(...)` (Track A/4). The transition's L12c end-catch-wrap catches it; the sender's `or MyError(msg: let m):` arm on the sync `|>` send dispatches through the existing Track B/3 `isKindOfClass:` chain, destructures msg into m, and prints `boom`. Verifies the raise mechanism plugs into the existing typed-recovery pipeline with no new runtime machinery."
    (expect-output "raise-caught-by-or-arm" "boom\n")))

(deftest end-to-end-fs-write-then-read-2d
  (testing "2d (2026-09-02) — `FileSystem` prelude capability, Foundation-backed text I/O. `fs.write_text(path, content)` calls `-[NSString writeToFile:atomically:encoding:error:]` and returns 0/-1; `fs.read_text(path)` calls `+[NSString stringWithContentsOfFile:encoding:error:]` and returns String (nil on failure). Test writes a fixed string to /tmp, reads it back, prints via Console. Verifies the three native intrinsics (`native_fs_write_text`, `native_fs_read_text`, `native_fs_exists`) wire correctly and the FileSystem atom auto-loads from the prelude registry. Cleans /tmp/cxc-fs-test.txt before the run so the write path is exercised even on a re-run."
    (let [test-path "/tmp/cxc-fs-test.txt"]
      (try
        (.delete (java.io.File. test-path))
        (let [{:keys [exit stdout]} (compile-and-run "fs-write-then-read")]
          (is (zero? exit))
          (is (= "hello from cxc\n" stdout))
          (is (= "hello from cxc" (slurp test-path))
              "the file on disk should contain what write_text wrote"))
        (finally (.delete (java.io.File. test-path)))))))

(deftest end-to-end-subprocess-echo-2e
  (testing "2e (2026-09-02) — `Subprocess` prelude capability. `shell.run(cmd)` runs the command via libc `popen(cmd + \" 2>&1\", \"r\")` and returns combined stdout+stderr as a String (nil on popen failure). Test runs `echo hi from subprocess` and pipes the output through Console. Verifies the `native_subprocess_run` intrinsic emits a valid GNU stmt-expr, popen/pclose lifecycle is clean, and the Subprocess atom auto-loads from the prelude registry. MVP shape does NOT expose exit code — that migration waits on a composite-return FFI marshal."
    (let [{:keys [exit stdout]} (compile-and-run "subprocess-echo")]
      (is (zero? exit))
      ;; Double newline: echo emits `hi from subprocess\n` into popen's pipe,
      ;; then Console.write (puts) appends another `\n`. Not a bug — just
      ;; the interaction between echo's default trailing newline and puts.
      (is (= "hi from subprocess\n\n" stdout)))))

(deftest end-to-end-string-concat
  (testing "2026-09-02 — `String + String` binop lowers to `-[NSString stringByAppendingString:]`. `+` on two String operands returns a fresh String (nil-safe via ObjC nil-messaging). Predicate lives in `infer-binop-type` above the arithmetic-widening branch, so numeric `+` is unchanged; the lower-side sits above the eq/arith dispatch. Exercised inline via mini-agent (see below); this test verifies the simplest shape."
    (let [src "def main:\n    use console: Console\n    -> running\n        then: console.write(\"hello\" + \" \" + \"world\")\n    -> end\n"
          out-dir (tmp-dir)
          {:keys [status stderr bin-path]}
          (build/compile-source-to-file src "concat-test" (.getPath out-dir))]
      (is (zero? status) (str "clang failed:\n" stderr))
      (let [{:keys [exit stdout]} (build/run-binary bin-path)]
        (is (zero? exit))
        (is (= "hello world\n" stdout))))))

(deftest end-to-end-string-helpers
  (testing "2026-09-03 — String content-equality + Foundation-backed helpers + Bool.to_string(). `String == String` reroutes through `-isEqualToString:` (with a leading pointer-eq short-circuit for the nil-nil case) so equal-content Strings from different sources compare true; raw C `==` before this landed only worked for pooled literals. Adds `s.length() -> Int`, `s.contains(sub) -> Bool`, `s.starts_with(pre) -> Bool`, `s.ends_with(suf) -> Bool` (all NSString direct methods) and `Bool.to_string() -> String` (literal \"true\"/\"false\") to round out the log-message interpolation surface."
    (let [{:keys [exit stdout]} (compile-and-run "string-helpers")]
      (is (zero? exit))
      (is (clojure.string/includes? stdout "a==b: same"))
      (is (clojure.string/includes? stdout "a==c: diff"))
      (is (clojure.string/includes? stdout "contains world: yes"))
      (is (clojure.string/includes? stdout "starts_with hello: yes"))
      (is (clojure.string/includes? stdout "ends_with world: yes"))
      (is (clojure.string/includes? stdout "length: 11"))
      (is (clojure.string/includes? stdout "true.to_string: true"))
      (is (clojure.string/includes? stdout "false.to_string: false"))
      (is (clojure.string/includes? stdout "to_int_or 42: 42"))
      (is (clojure.string/includes? stdout "to_int_or abc: -1"))
      (is (clojure.string/includes? stdout "to_int_or ws17: 17"))
      (is (clojure.string/includes? stdout "to_int_or 42abc: -1"))
      (is (clojure.string/includes? stdout "upper: HELLO WORLD"))
      (is (clojure.string/includes? stdout "lower: hello world"))
      (is (clojure.string/includes? stdout "path_join: /tmp/cxc/data/config.json"))
      (is (clojure.string/includes? stdout "basename: config.json"))
      (is (clojure.string/includes? stdout "dirname: /tmp/cxc/data"))
      (is (clojure.string/includes? stdout "extension: json")))))

(deftest end-to-end-console-write-err
  (testing "2026-09-03 — `console.write_err(msg)` writes to stderr with a trailing newline (mirrors puts-to-stdout used by console.write). Verified by running the program with stdout redirected to /dev/null and asserting the message shows up on stderr — a stdout-only capture wouldn't see it. This gives programs a diagnostic channel that won't intermix with pipeable output."
    (let [src     "def main:\n    use console: Console\n    -> running\n        then:\n            console.write(\"to stdout\")\n            let _: Int = console.write_err(\"to stderr\")\n    -> end\n"
          out-dir (tmp-dir)
          {:keys [status stderr bin-path]}
          (build/compile-source-to-file src "write-err-smoke" (.getPath out-dir))]
      (is (zero? status) (str "clang failed:\n" stderr))
      (when (zero? status)
        (let [{:keys [exit out err]} (shell/sh bin-path)]
          (is (zero? exit))
          (is (str/includes? out "to stdout"))
          (is (str/includes? err "to stderr"))
          (is (not (str/includes? out "to stderr")))
          (is (not (str/includes? err "to stdout"))))))))

(deftest end-to-end-args-all-after
  (testing "2026-09-03 — `args.all_after(index)` joins argv[index..argc] with single spaces. Returns \"\" if index >= argc or negative. Common shape for CLI programs where a free-form trailing query is easier for the user than a single quoted argument. Verified by invoking the compiled binary twice — once with no args (only argv[0]), once with several — and checking the joined output plus the guard cases."
    (let [src     (example "args-all-after")
          out-dir (tmp-dir)
          {:keys [status stderr bin-path]}
          (build/compile-source-to-file src "args-all-after" (.getPath out-dir))]
      (is (zero? status) (str "clang failed:\n" stderr))
      (when (zero? status)
        (let [{:keys [exit out]} (shell/sh bin-path)]
          (is (zero? exit))
          (is (str/includes? out "count: 1"))
          (is (str/includes? out "joined: []")))
        (let [{:keys [exit out]}
              (shell/sh bin-path "list" "all" "md" "files")]
          (is (zero? exit))
          (is (str/includes? out "count: 5"))
          (is (str/includes? out "joined: [list all md files]"))
          (is (str/includes? out "past_end: []"))
          (is (str/includes? out "neg: []")))))))

(deftest end-to-end-json-bool-array
  (testing "2026-09-03 — `json.field_bool_or(json, key, fallback)` reads a strictly-typed JSON Bool (RFC 8259: only literal true/false accepted — numeric 1/0 falls through to the fallback). `json.array_length_at(json, path)` walks a dot-path (supports numeric indices for array walks) and returns the terminal array's count, or -1 on invalid JSON / missing path / non-array terminus. Covers positive-Bool, negative-Bool, null-as-Bool, absent-Bool, numeric-as-Bool, top-level array, nested-array, non-array-terminus, and missing-path cases."
    (let [{:keys [exit stdout]} (compile-and-run "json-bool-array")]
      (is (zero? exit))
      (is (str/includes? stdout "ok: true"))
      (is (str/includes? stdout "cancelled: false"))
      (is (str/includes? stdout "absent: true"))
      (is (str/includes? stdout "numeric_as_bool: false"))
      (is (str/includes? stdout "null_as_bool: true"))
      (is (str/includes? stdout "items_len: 3"))
      (is (str/includes? stdout "nested_list_len: 2"))
      (is (str/includes? stdout "non_array: -1"))
      (is (str/includes? stdout "missing_path: -1")))))

(deftest end-to-end-random-uuid
  (testing "2026-09-03 — `random.uuid()` returns a lowercased canonical RFC 4122 v4 UUID (36 chars, hyphens at positions 8/13/18/23, version nibble '4' at position 14). Wraps `[NSUUID UUID].UUIDString`. Two consecutive calls produce different UUIDs — same-value implies broken CSPRNG and would fail loudly."
    (let [{:keys [exit stdout]} (compile-and-run "random-uuid")]
      (is (zero? exit))
      (is (str/includes? stdout "u1_len: 36"))
      (is (str/includes? stdout "u1_v4: 4"))
      (is (str/includes? stdout "u1_hyphen_pos_8: -"))
      (is (str/includes? stdout "u1_hyphen_pos_13: -"))
      (is (str/includes? stdout "u1_hyphen_pos_18: -"))
      (is (str/includes? stdout "u1_hyphen_pos_23: -"))
      (is (str/includes? stdout "u1_ne_u2: false")))))

(deftest end-to-end-random-hex
  (testing "2026-09-03 — `random.hex(nybbles)` returns a hex String of exactly `nybbles` characters (odd counts truncated from the last byte). Backed by libc `arc4random_buf` (CSPRNG per Corvid's Random guarantee — see corvid-random-cryptographic memory). Bounds: non-positive → empty; > 4096 clamped to 4096 (to keep the stack byte buffer bounded). Test asserts length invariants across zero / one / even / odd / negative — the sampled value is non-deterministic so we don't assert content."
    (let [{:keys [exit stdout]} (compile-and-run "random-hex")]
      (is (zero? exit))
      (is (str/includes? stdout "len0: 0"))
      (is (str/includes? stdout "len1: 1"))
      (is (str/includes? stdout "len8: 8"))
      (is (str/includes? stdout "len32: 32"))
      (is (str/includes? stdout "len_neg: 0")))))

(deftest end-to-end-env-has
  (testing "2026-09-03 — `env.has(name)` distinguishes set-to-empty from unset. `get_or(name, X)` returns X on both absent and empty-string cases; `has` returns true for the second and false for the first, using libc `getenv(name) != NULL` directly. Also asserts `PATH` is set (universal on Unix) as a positive-control anchor that doesn't depend on test-mutable state."
    (let [{:keys [exit stdout]} (compile-and-run "env-has")]
      (is (zero? exit))
      (is (str/includes? stdout "has_after_remove: false"))
      (is (str/includes? stdout "has_after_set_empty: true"))
      (is (str/includes? stdout "get_after_set_empty: []"))
      (is (str/includes? stdout "has_after_second_remove: false"))
      (is (str/includes? stdout "has_path: true")))))

(deftest end-to-end-env-remove-fs-append
  (testing "2026-09-03 — `env.remove(name)` (libc unsetenv wrapper; verified by round-trip set→get→remove→get returning fallback) + `fs.append_text(path, content)` (fopen `a` mode; verified by appending two lines then reading back). Together these round out Env (get_or / set / remove) and FileSystem (read_text / write_text / append_text / exists / mkdirs / remove). Cleans its own scratch file before + after so residue doesn't skew assertions."
    (shell/sh "rm" "-f" "/tmp/cxc-append-example.log")
    (let [{:keys [exit stdout]} (compile-and-run "env-remove-fs-append")]
      (is (zero? exit))
      (is (str/includes? stdout "before_rm: temp"))
      (is (str/includes? stdout "after_rm: GONE"))
      (is (str/includes? stdout "append_rc1: 9"))
      (is (str/includes? stdout "append_rc2: 9"))
      (is (str/includes? stdout "read_back: line one\nline two")))))

(deftest end-to-end-bytes-string-roundtrip
  (testing "2026-09-03 — `String.to_bytes()` (UTF-8 encode → NSMutableData) + `Bytes.to_string()` (UTF-8 decode → NSString) round-trip cleanly. Verifies both the in-memory conversion and a disk round-trip (String → Bytes → file → Bytes → String). Byte count uses the ASCII-only string \"hello utf-8 bytes\" (17 chars = 17 bytes UTF-8)."
    (shell/sh "rm" "-f" "/tmp/cxc-bytes-utf8-example.bin")
    (let [{:keys [exit stdout]} (compile-and-run "bytes-string-roundtrip")]
      (is (zero? exit))
      (is (str/includes? stdout "bytes_len: 17"))
      (is (str/includes? stdout "roundtrip_eq: true"))
      (is (str/includes? stdout "disk_roundtrip_eq: true")))))

(deftest end-to-end-fs-bytes-io
  (testing "2026-09-03 — `fs.write_bytes(path, data)` (NSData writeToFile:atomically) + `fs.read_bytes(path)` (returns NSMutableData or nil). Bytes value produced via F37 `.as() -> Bytes` on a primitive-field record. Round-trip: encode a 2-Int record (16 bytes big-endian), write to disk, read back, confirm both in-memory `.length` and on-disk `fs.size` match. Missing-file read returns nil (Bytes == nil comparison works). Test pre-cleans + post-cleans its scratch path."
    (shell/sh "rm" "-f" "/tmp/cxc-blob-example.bin")
    (let [{:keys [exit stdout]} (compile-and-run "fs-bytes-io")]
      (is (zero? exit))
      (is (str/includes? stdout "wr: 16"))
      (is (str/includes? stdout "read_len: 16"))
      (is (str/includes? stdout "disk_size: 16"))
      (is (str/includes? stdout "miss_nil: true")))))

(deftest end-to-end-list-of-bytes
  (testing "2026-09-03 — `List of Bytes` literal + for_each. Bytes elements (NSMutableData *) drop into the array literal directly (id-compatible, no NSNumber wrapping); the for_each unbox prelude casts back to `NSMutableData *` so `.length` / `.slice(...)` / `.to_string()` resolve at the right static type. Field-declaration only for now (List-container synthesis walks fields + ctor-params, not let-bindings)."
    (let [{:keys [exit stdout]} (compile-and-run "list-of-bytes")]
      (is (zero? exit))
      (is (str/includes? stdout "2\n3\n4")))))

(deftest end-to-end-list-of-string-bool
  (testing "2026-09-03 — `List of String` + `List of Bool` literals + for_each closure. Previously only Int and atom-typed elements were boxable in list literals; String and Bool were rejected as 'not boxable at Layer 5 Step 3'. Extended: String elements pass through directly (NSString is id-compatible), Bool elements box via `@YES`/`@NO`, and both types have unbox preludes in the for_each block body so downstream String / Bool operations see the right static type (avoids the truthy-id bug where every Bool read true)."
    (let [{:keys [exit stdout]} (compile-and-run "list-of-string-bool")]
      (is (zero? exit))
      (is (str/includes? stdout "ALPHA"))
      (is (str/includes? stdout "BETA"))
      (is (str/includes? stdout "GAMMA"))
      (is (str/includes? stdout "true\nfalse\ntrue")))))

(deftest end-to-end-fs-list-dir
  (testing "2026-09-03 — `fs.list_dir(path)` returns a newline-separated String of names in the directory (no `.` / `..`, no path prefix). Empty String on error (missing / not-a-directory / permission). Interim shape until List of T lands — callers parse via `.contains` / `.split` / string surgery. Test creates a temp dir with three named files, asserts each name appears in the joined output, and verifies missing path returns empty."
    (let [{:keys [exit stdout]} (compile-and-run "fs-list-dir")]
      (is (zero? exit))
      (is (str/includes? stdout "has_alpha: true"))
      (is (str/includes? stdout "has_beta: true"))
      (is (str/includes? stdout "has_gamma: true"))
      (is (str/includes? stdout "missing_empty: true")))))

(deftest http-download-compiles-cleanly
  (testing "2026-09-03 — `http.download_to_file(url, dest)` saves the raw response bytes to a destination path, bypassing String marshaling (so binary payloads round-trip cleanly). Compile-only in CI (would hit the network); manual verification via examples/http-download.cxc."
    (let [src     (example "http-download")
          out-dir (tmp-dir)
          {:keys [status stderr]}
          (build/compile-source-to-file src "http-download" (.getPath out-dir))]
      (is (zero? status) (str "clang failed:\n" stderr)))))

(deftest end-to-end-fs-tmp-path
  (testing "2026-09-03 — `fs.tmp_path(prefix)` returns a unique scratch path under NSTemporaryDirectory. Two calls with the same prefix return different paths (CSPRNG-strong 16-hex-char suffix via arc4random_buf). Empty prefix omits the leading dash. Does NOT create the file — writing is the caller's job (verified by writing/reading/removing in one flow)."
    (let [{:keys [exit stdout]} (compile-and-run "fs-tmp-path")]
      (is (zero? exit))
      (is (str/includes? stdout "a_ne_b: false"))
      (is (str/includes? stdout "a_has_agent: true"))
      (is (str/includes? stdout "c_no_dash: false"))
      (is (str/includes? stdout "ex_a: 1"))
      (is (str/includes? stdout "sz_a: 10")))))

(deftest end-to-end-fs-copy-rename-size
  (testing "2026-09-03 — `fs.copy(from, to)`, `fs.rename(from, to)`, `fs.size(path)` via NSFileManager. Verified end-to-end by writing a 10-byte file, copying it (size preserved), renaming the copy (source disappears, target appears with same size), and checking `size` on missing path (→ -1) and on a directory (→ -1; Foundation only returns file size for regular files). Test pre-cleans + post-cleans its scratch paths."
    (doseq [p ["/tmp/cxc-copy-src.txt"
               "/tmp/cxc-copy-dst.txt"
               "/tmp/cxc-copy-renamed.txt"]]
      (shell/sh "rm" "-f" p))
    (let [{:keys [exit stdout]} (compile-and-run "fs-copy-rename-size")]
      (is (zero? exit))
      (is (str/includes? stdout "size_src: 10"))
      (is (str/includes? stdout "copy_rc: 0"))
      (is (str/includes? stdout "size_dst: 10"))
      (is (str/includes? stdout "rename_rc: 0"))
      (is (str/includes? stdout "dst_gone: 0"))
      (is (str/includes? stdout "renamed_exists: 1"))
      (is (str/includes? stdout "size_renamed: 10"))
      (is (str/includes? stdout "missing_size: -1"))
      (is (str/includes? stdout "dir_size: -1")))))

(deftest end-to-end-subprocess-run-full
  (testing "2026-09-03 (hickey pass 2026-09-14) — `subprocess.run_full(cmd, env:)` returns a typed `ProcResult` record (`.stdout` / `.stderr` / `.exit_code`) — the raw JSON envelope from `native_subprocess_run_full` is parsed inside the capability so consumers never see it. Backed by NSTask + separate NSPipes so stdout / stderr are physically separated (unlike `.run(cmd)` which combines via popen 2>&1) and the real exit code is surfaced. Verified across three scenarios: normal command with both stdout+stderr output, explicit non-zero exit (42), and command-not-found (127 per sh convention)."
    (let [{:keys [exit stdout]} (compile-and-run "subprocess-run-full")]
      (is (zero? exit))
      (is (str/includes? stdout "ec1: 0"))
      (is (str/includes? stdout "so1: hello"))
      (is (str/includes? stdout "se1: err"))
      (is (str/includes? stdout "ec2: 42"))
      (is (str/includes? stdout "ec3: 127")))))

(deftest end-to-end-fs-mkdirs-remove
  (testing "2026-09-03 — `FileSystem.mkdirs(path)` (mkdir -p: NSFileManager createDirectoryAtPath withIntermediateDirectories:YES) and `FileSystem.remove(path)` (recursive delete). Round-trip: create a nested dir tree, write a file inside, remove the whole tree, verify absence afterwards. Test cleans its own scratch path (`/tmp/cxc-mkdirs-example`) before running so residue from earlier iterations doesn't spuriously fail the mkdirs return code."
    ;; Best-effort pre-clean so a residual dir from a previous failed
    ;; run doesn't skew the assertion — the program itself is what's
    ;; under test, not the harness.
    (shell/sh "rm" "-rf" "/tmp/cxc-mkdirs-example")
    (let [{:keys [exit stdout]} (compile-and-run "fs-mkdirs-remove")]
      (is (zero? exit))
      (is (str/includes? stdout "mk_rc: 0"))
      (is (str/includes? stdout "ex_after_mk: 1"))
      (is (str/includes? stdout "wr_rc: 2"))
      (is (str/includes? stdout "rm_rc: true"))
      (is (str/includes? stdout "ex_after_rm: 0")))))

(deftest end-to-end-env-set-time-since-sleep
  (testing "2026-09-03 (D1(i) 2026-09-09) — three landings verified together. `env_mut.set(name, value)` wraps libc `setenv(...,overwrite=1)` and raises `EnvError` on non-zero return (verified by round-tripping through `env_vars.get_or` — a raise here would abort the test). `time.since(t)` returns a Duration for wall-clock elapsed since an Instant (uses Int subtraction via `native_millis_now`). `time.sleep_ms(ms)` wraps libc `usleep(ms*1000)` — verified by measuring the elapsed time after a 50ms sleep (lower bound 40ms accommodates coarse scheduler quanta; upper bound 500ms guards against runaway waits)."
    (let [{:keys [exit stdout]} (compile-and-run "env-set-time-since-sleep")]
      (is (zero? exit))
      (is (str/includes? stdout "env_roundtrip: hello-from-cxc"))
      (is (str/includes? stdout "slept_ms_lower: true"))
      (is (str/includes? stdout "slept_ms_upper: true")))))

(deftest end-to-end-console-readln
  (testing "2026-09-03 — `console.readln()` reads one line from stdin, strips the trailing newline, returns nil on EOF. Backed by libc `fgets` on a 4 KiB stack buffer, wrapped in a stmt-expr that yields an NSString*. Round-trip: pipe a known line into stdin, assert the program echoes it back verbatim through `console.write`."
    (let [src     (example "console-readln")
          out-dir (tmp-dir)
          {:keys [status stderr bin-path]}
          (build/compile-source-to-file src "console-readln" (.getPath out-dir))]
      (is (zero? status) (str "clang failed:\n" stderr))
      (when (zero? status)
        (let [{:keys [exit out]} (shell/sh bin-path :in "hello from stdin\n")]
          (is (zero? exit))
          (is (str/includes? out "got: hello from stdin")))))))

(deftest end-to-end-hash-sha256
  (testing "2026-09-03 — `hasher.sha256_hex(bytes)` via CommonCrypto's `CC_SHA256`. Asserted against known-answer vectors: SHA-256(\"hello\") = 2cf24dba... and the well-known SHA-256(\"\") = e3b0c442.... Header `<CommonCrypto/CommonDigest.h>` added to base-includes (Foundation doesn't transitively pull it in). NOTE: user-side name `hasher` avoids NSObject's built-in `-hash` selector collision on Objective-C ivars synthesized for `use hash:` bindings; the atom TYPE `Hash` is fine."
    (let [{:keys [exit stdout]} (compile-and-run "hash-sha256")]
      (is (zero? exit))
      (is (str/includes? stdout "sha_hello: 2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824"))
      (is (str/includes? stdout "sha_empty: e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855")))))

(deftest end-to-end-time-iso
  (testing "2026-09-03 — `time.now_iso()` returns a human-readable ISO 8601 UTC timestamp with fractional-second precision (`YYYY-MM-DDTHH:MM:SS.fffZ`, length 24). Uses `NSISO8601DateFormatter` cached under dispatch_once so repeated calls don't reallocate. Shape assertions only (value depends on wall clock)."
    (let [{:keys [exit stdout]} (compile-and-run "time-iso")]
      (is (zero? exit))
      (is (str/includes? stdout "len: 24"))
      (is (str/includes? stdout "has_T: true"))
      (is (str/includes? stdout "has_Z: true"))
      (is (str/includes? stdout "starts_20: true")))))

(deftest end-to-end-time-wall-clock
  (testing "2026-09-03 — `Time` wall-clock capability. `time.now()` returns an `Instant` whose `.millis` field is Unix epoch milliseconds. Backed by `[[NSDate date] timeIntervalSince1970] * 1000` (int64_t; the prior `int` cast in `native_millis_now` silently truncated for any modern timestamp). Verified by asserting the returned millis exceeds 1.7 trillion (Nov 2023 boundary) — proves both non-zero and beyond-int32 range. Kept distinct from `Clock` (periodic-tick stream source); `Time` is a one-shot wall-clock read."
    (let [{:keys [exit stdout]} (compile-and-run "time-wall-clock")]
      (is (zero? exit))
      (is (clojure.string/includes? stdout "wall_positive: true"))
      (is (clojure.string/includes? stdout "wall_recent: true")))))

(deftest hello-agent-mini-compiles-6
  (testing "6 (2026-09-03) — MVP hello-agent shape. Composes Args + Env + Http + Json + Console + String concat into a direct Claude Messages API POST. Assembles headers as a JSON String (x-api-key from env, anthropic-version, content-type) and body as a JSON String (model from env, single user message from argv[1] or default) using Json.encode_str for every String-typed value so escaping is correct. Sends via http.post, reads top-level `stop_reason` + `type` fields from the response with Json.field_string, prints everything via Console. This is the maximum agent-shape currently expressible without closures, `List of T`, variant destructuring, or or-recovery on non-emit expressions. Manual network verification only (needs ANTHROPIC_API_KEY); CI-side asserts the compile path clears cleanly."
    (let [out-dir (tmp-dir)
          {:keys [status stderr]}
          (build/compile-source-to-file (slurp "examples/hello-agent-mini.cxc")
                                         "hello-agent-mini" (.getPath out-dir))]
      (is (zero? status) (str "clang failed:\n" stderr)))))

(deftest logged-fetch-compiles-cleanly
  (testing "2026-09-03 — six-capability composition (Http + Time + Random + Json + FileSystem + Console). Fetches a URL via `http.get_envelope`, brackets the call with `time.now`/`time.since` for latency, formats a single log line with a `random.hex(16)` correlation ID + epoch timestamp + status + body byte count, appends it via `fs.append_text`, reads it back, cleans up. Compile-only (would hit the network at runtime); manual verification path documented in the example. Validates that the newer prelude capabilities compose cleanly at the type / lowering / clang level."
    (let [src     (example "logged-fetch")
          out-dir (tmp-dir)
          {:keys [status stderr]}
          (build/compile-source-to-file src "logged-fetch" (.getPath out-dir))]
      (is (zero? status) (str "clang failed:\n" stderr)))))

(deftest http-head-status-compiles-cleanly
  (testing "2026-09-03 — `http.head_status(url)` sends HEAD via NSURLSession, returns the HTTP status Int (or -1 on network/URL error). Body isn't retrieved — useful for connectivity checks + feed validation. Compile-only test to keep CI network-free; manual verification via examples/http-head-status.cxc."
    (let [src     (example "http-head-status")
          out-dir (tmp-dir)
          {:keys [status stderr]}
          (build/compile-source-to-file src "http-head-status" (.getPath out-dir))]
      (is (zero? status) (str "clang failed:\n" stderr)))))

(deftest http-compiles-cleanly-5
  (testing "5 (2026-09-03) — `Http` prelude capability compiles cleanly. Does NOT hit the network (would flake in CI); this only asserts a program that uses `use http: Http` + `http.get` + `http.post` clears parse, lower, and clang. Network round-trip verification is manual (examples/http-example-com.cxc)."
    (let [src "def main:\n    use http: Http\n    use console: Console\n    -> running\n        then:\n            let body: HttpResponse = http.get(\"https://example.com\", \"{}\")\n            let post: HttpResponse = http.post(\"https://example.com\", \"{}\", \"{}\")\n            console.write(\"compiled ok\")\n    -> end\n"
          out-dir (tmp-dir)
          {:keys [status stderr]}
          (build/compile-source-to-file src "http-smoke" (.getPath out-dir))]
      (is (zero? status) (str "clang failed:\n" stderr)))))

(deftest end-to-end-json-roundtrip
  (testing "4 (2026-09-03) — `Json` prelude capability. `json.encode_str(s)` wraps s in a JSON array via NSJSONSerialization, then strips the `[...]` to leave the quoted-and-escaped String literal. `json.field_string(json, key)` parses the JSON as a top-level dict and returns the String at key (nil on invalid JSON / missing key / non-String value). Round-trip test: encode a bare name into a JSON string literal, embed it in a hand-rolled payload with an escaped quote in another field, extract both fields back — verifies escape output and unescape roundtrip through NSJSONSerialization."
    (let [{:keys [exit stdout]} (compile-and-run "json-roundtrip")]
      (is (zero? exit))
      (is (clojure.string/includes? stdout "encoded: \"cxc\""))
      (is (clojure.string/includes? stdout "tool: cxc"))
      (is (clojure.string/includes? stdout "detail: quotes \" and newlines")))))

(deftest end-to-end-list-at
  (testing "2026-09-16 — `.at(i) :- T` on List containers. Nullable-T return per nil-punning: OOB → nil envelope, in-range → present envelope. Works uniformly across primitives (List of Int) and records (List of Pair) via NSNumber unbox / NSValue getValue:size:. Downstream `??` folds envelope back to raw T with the caller's fallback."
    (let [{:keys [exit stdout]} (compile-and-run "list-at")]
      (is (zero? exit))
      (is (= (str "10\n"          ; xs.at(0) → 10
                  "30\n"          ; xs.at(2) → 30
                  "11\n"          ; ps.at(0).x + .y → 1 + 10
                  "-1\n"          ; xs.at(99) OOB → fallback -1
                  "-1\n")         ; ps.at(99) OOB → fallback Pair(-1,-1).x
             stdout)))))

(deftest end-to-end-seeded-prng
  (testing "2026-09-16 — `SeededPrng` prelude cap. Park-Miller LCG (a=16807, m=2^31-1) with C-level state table indexed by handle. Verifies same seed produces identical output across runs (determinism); values are the fixed Park-Miller sequence for seed=42→state=43. `below(n)` returns `next_u31() % n`; here mod 10 lands on 1 for the fourth draw."
    (let [{:keys [exit stdout]} (compile-and-run "seeded-prng")
          {stdout2 :stdout} (compile-and-run "seeded-prng")]
      (is (zero? exit))
      (is (= stdout stdout2) "same seed → identical output across runs")
      (is (= (str "722701\n"
                  "1409017472\n"
                  "1054476435\n"
                  "1\n")
             stdout)))))

(deftest end-to-end-list-of-record
  (testing "2026-09-16 — `List of T` where T is a record. Box side wraps each struct value in an NSValue via `[NSValue valueWithBytes:&((T){...}) objCType:@encode(T)]`; for_each unbox declares a stack-local T and copies bytes back via `-getValue:size:`. Verifies record field access on the unpacked local works (`.x + .y`)."
    (let [{:keys [exit stdout]} (compile-and-run "list-of-record")]
      (is (zero? exit))
      (is (= (str "3\n"
                  "11\n"
                  "22\n"
                  "33\n")
             stdout)))))

(deftest end-to-end-list-append-record
  (testing "2026-09-17 — `.append(<record>)` on `List of <Record>`. The append selector param is `(id)e`; caller-side must NSValue-box the struct-typed record arg so it flows into the id slot. Extends the primitive-boxing path at the container arg-wrap site. Also exercises the return path (each `.append` returns a fresh `_Cxc_ListOfPair *`, chainable). Regression guard for the 'sending Card to parameter of incompatible type id' error surfaced during the pocket-moba port."
    (let [{:keys [exit stdout]} (compile-and-run "list-append-record")]
      (is (zero? exit))
      (is (= (str "3\n"
                  "11\n"
                  "22\n"
                  "33\n")
             stdout)))))

(deftest end-to-end-list-sort-by
  (testing "2026-09-17 — `.sort_by(f: T -> Int)` on `List of T`. Python-shape key-fn sort matching `sorted(xs, key=fn)`. Wraps user key-fn in NSComparator computing keys per pair, uses NSMutableArray sortUsingComparator (stable). Verifies with a `List of Card` (records) sorted by `.coin` ascending — element-unbox prelude declares the stack-local Card, key-fn reads `.coin`, sort orders."
    (let [{:keys [exit stdout]} (compile-and-run "list-sort-by")]
      (is (zero? exit))
      (is (= (str "Tiny\n"
                  "Small\n"
                  "Medium\n"
                  "Large\n"
                  "Big\n")
             stdout)))))

(deftest end-to-end-mini-agent
  (testing "2026-09-03 — cross-capability composition proof. `mini-agent.cxc` uses Args + FileSystem + Subprocess + Console + Env + Int.to_string + String concat in a single `then:` block: reads argv[1] via `args.get_or(1, fallback)`, otherwise consults `MINI_AGENT_CMD` env var (default `date`); runs the resolved shell command via popen, writes captured output to a file via NSString `writeToFile:`, prints a summary (including argc + write status via `Int.to_string()`). Verifies the six MVP capabilities compose without conflicting on runtime, prelude autoloading, or emit shape. run-binary calls shell/sh with no args, so argc=1 (just the program name) and the env-var fallback wins."
    (let [{:keys [exit stdout]} (compile-and-run "mini-agent")]
      (is (zero? exit))
      (is (clojure.string/includes? stdout "argc: 1"))
      (is (clojure.string/includes? stdout "cmd: date"))
      (is (clojure.string/includes? stdout "log: "))
      (is (re-find #"write status: [1-9]\d*" stdout))
      (is (clojure.string/includes? stdout "output:")))))

(deftest f52-l3-source-override-defaults-to-none-when-opts-omit
  (testing "F52 L3 — opts without :source-overrides is a no-op (default `{}`); on-disk sources are used as before. Regression guard for the 3-arity + 4-arity dispatch: existing callers pass no opts (line 613 pattern) or opts without the key (line 615 pattern)."
    (let [src-dir (tmp-dir)
          out-dir (tmp-dir)
          _       (write-file! src-dir "app.cxc"
                               "def main:\n    use console: Console\n    -> running\n        then: console.write(\"9\")\n")
          result  (build/compile-directory-to-file
                   (.getPath src-dir) "prog" (.getPath out-dir))
          {:keys [exit stdout]} (build/run-binary (:bin-path result))]
      (is (zero? (:status result)))
      (is (zero? exit))
      (is (= "9\n" stdout) "on-disk source used when no override provided"))))

;; ---------------------------------------------------------------------------
;; 2026-09-04 — primitive nil-lifting via sentinel values. Covers `let x: T
;; = nil`, `x == nil`, arithmetic nil-propagation, atom-method sentinel
;; fallback, Int8/16/32 + Float/Double coverage, Bool nil-punning at
;; control-flow. Regression guard for the sentinel machinery.
;; ---------------------------------------------------------------------------

(deftest end-to-end-nil-lifting-int
  (testing "nil-lifting-int.cxc — Int primitives accept nil, arithmetic propagates nil, `== nil` distinguishes from `== 0`. 2026-09-06 Post-Path-1: dropped the `0 == nil` line — raw-primitive `== nil` is now a compile-time type error, since a raw `Int` literal cannot be nil at the type level; the check is a category mismatch, not a runtime question. Nullable-primitive `== nil` on envelope-typed locals still works via the `:c-optional-nil-check` branch."
    (let [{:keys [exit stdout]} (compile-and-run "nil-lifting-int")]
      (is (zero? exit))
      (is (= (str "nil == nil: true\n"
                  "nil + 1 == nil: true\n"
                  "1 + nil == nil: true\n"
                  "nil + nil == nil: true\n"
                  "3 + 4 == 7: true\n"
                  "3 + 4 == nil: false\n")
             stdout)))))

;; Post-Path-1 #1 regression (raw-primitive `x == nil` static error)
;; lives at [../cxc/lower_test.clj](lower_test.clj)
;; `raw-primitive-eq-nil-rejected` — lower-time diagnostic, no C
;; compile needed.

(deftest end-to-end-nil-lifting-widths
  (testing "nil-lifting-widths.cxc — sentinel coverage across Int8/Int16/Int32 (INT*_MIN) and Float/Double (NaN via __builtin_isnan). Sentinel is distinguishable from zero; Double arithmetic propagates nil."
    (let [{:keys [exit stdout]} (compile-and-run "nil-lifting-widths")]
      (is (zero? exit))
      (is (= (str "i8  nil == nil: true\n"
                  "i16 nil == nil: true\n"
                  "i32 nil == nil: true\n"
                  "f   nil == nil: true\n"
                  "d   nil == nil: true\n"
                  "z8  0 == nil: false\n"
                  "zd  0.0 == nil: false\n"
                  "d + 1.0 == nil: true\n"
                  "zd + 1.0 == 1.0: true\n")
             stdout)))))

(deftest end-to-end-nil-lifting-atom-method
  (testing "nil-lifting-atom-method.cxc — method call on a nullable atom receiver returning a primitive nil-carries via the envelope. 2026-09-04 Path 1: `n: Int = 42` gives Counter a nullable-Int field with envelope storage; `get_n() :- n` inherits envelope return type. `dead.get_n()` on a nil receiver: ObjC nil-messaging returns zero-initialized struct — for `_Cxc_Optional_Int64` that's `{present=0, value=0}` (envelope-nil), so `dead.get_n() == nil` is true naturally without any sentinel fallback."
    (let [{:keys [exit stdout]} (compile-and-run "nil-lifting-atom-method")]
      (is (zero? exit))
      (is (= (str "alive.get_n() == 42: true\n"
                  "dead.get_n() == nil: true\n"
                  "dead.get_n() == 0: false\n")
             stdout)))))

(deftest end-to-end-nil-lifting-method-arg
  (testing "nil-lifting-method-arg.cxc — 2026-09-04 Path 1 slice 8-B: envelope-typed local arg passed to a method whose param compiles raw. Pre-slice-8-B, `let n: Int = 21; d.scale(n)` failed at C compile with `sending _Cxc_Optional_Int64 to parameter of incompatible type int64_t`. Post-slice-8-B: envelope arg is auto-unwrapped via `:c-value-nonnil-unwrap` (existing L5b-ii-d shape — warning-grade `cxc_nonnil_violation` on absent, `.value` taken either way, no abort). Method runs with the unwrapped value; the caller's arithmetic gets envelope-typed result via `:c-optional-binop`."
    (expect-output "nil-lifting-method-arg" "21 * 2 == 42: true\n")))

(deftest end-to-end-nil-lifting-uint
  (testing "nil-lifting-uint.cxc — 2026-09-04 Path 1 slice 12: `UInt` widths (UInt8 / UInt32 / UInt64) all get envelope storage. UInt has no natural sentinel value (the full unsigned range is meaningful data), so pre-Path-1 nullable UInt locals were silently unsupported. Under Path 1 envelope: `let n: UInt<N> = 42` lifts to `_Cxc_Optional_UInt<N> {.present = 1, .value = 42}`; `let n: UInt<N> = nil` produces `{.present = 0}`. Comparisons against nil check `.present`; comparisons against 0 unwrap `.value`."
    (let [{:keys [exit stdout]} (compile-and-run "nil-lifting-uint")]
      (is (zero? exit))
      (is (= (str "42 == nil: false\n"
                  "nil == nil: true\n"
                  "42 == 0: false\n"
                  "u8 7 == nil: false\n"
                  "u64 nil == nil: true\n")
             stdout)))))

(deftest end-to-end-nil-lifting-bool-truthy
  (testing "nil-lifting-bool-truthy.cxc — Bool sentinel is -1; control-flow (`while (b)`) treats nil as false via emit-side `(cond > 0)` rewrite. Consistent with sentinel-primitive nil-punning stance for arithmetic."
    (let [{:keys [exit stdout]} (compile-and-run "nil-lifting-bool-truthy")]
      (is (zero? exit))
      (is (= (str "n == nil: true\n"
                  "t == nil: false\n"
                  "f == nil: false\n"
                  "while(true) fired once\n"
                  "post-while OK\n")
             stdout)))))

;; ---------------------------------------------------------------------------
;; hickey-cycle-309 Phase 2 — guard nil-as-false (2026-11-25). Pins the
;; user-facing payoff of operator lifting at the arm-head `|:` and
;; multi-arm `||:` dispatch surfaces. A guard whose predicate evaluates
;; to envelope-Bool with .present=0 (nil) must NOT fire the arm; the
;; next arm gets dispatched instead. See
;; docs/decisions/hickey-cycle-309-nil-propagation-plan.md.
;;
;; Guard-nil-as-false was already live via the 2026-09-27 arm-head /
;; 2026-09-04 control-flow envelope-Bool unwrap landing: when a guard
;; infers as [:optional :bool], lower stamps :guard-cond-envelope?
;; true on the :transition-branch (arm-head) or :cond-envelope? true
;; on the :c-ternary (||: multi-arm), and emit expands the guard to
;; `.present && .value` so nil (.present=0) degrades to false. These
;; executable tests pin the end-to-end payoff after Phase 1 operator
;; lifting (5d24acd) made envelope-Bool a routine outcome of chained
;; comparisons like `c.gen >= self.gens`.
;; ---------------------------------------------------------------------------

(deftest end-to-end-hc309-phase2-arm-head-guard-nil-skips
  (testing "nil-lifting-guard-skip.cxc — hickey-cycle-309 Phase 2. An arm-head `|:` guard whose predicate evaluates to envelope-Bool nil (`dead.get_n() >= 5` with `dead = nil`) does NOT fire the arm; dispatch falls through to the next arm. Pins the user-facing payoff memo §Phase 2."
    (let [{:keys [exit stdout]} (compile-and-run "nil-lifting-guard-skip")]
      (is (zero? exit))
      (is (= "live-guard fired\n" stdout)
          "nil-propagated guard skipped; live arm fired"))))

(deftest end-to-end-hc309-phase2-multi-arm-guard-nil-skips
  (testing "nil-lifting-multi-arm-skip.cxc — hickey-cycle-309 Phase 2. A `||:` arm whose guard evaluates to envelope-Bool nil (nullable `>=` chain with a nil operand) does NOT fire; the chain falls through to the else arm. Also pins the present-false and present-true cases for the same chain shape."
    (let [{:keys [exit stdout]} (compile-and-run "nil-lifting-multi-arm-skip")]
      (is (zero? exit))
      (is (= (str "nil=fallback\n"
                  "small=small\n"
                  "huge=huge\n")
             stdout)
          "nil guards fall through; present-true wins at its arm; present-false skips"))))

(deftest end-to-end-string-code-at
  (testing "string-code-at.cxc — 2026-10-04. `.code_at(i) -> Int` returns the UTF-16 code unit at index i widened to Int, ASCII-safe (coincides with the byte for 0 to 127). Returns -1 for a nil receiver or an out-of-range index. Covers each byte of a 7-char ASCII string, a boundary out-of-range read, a negative index, and an empty-string read."
    (let [{:keys [exit stdout]} (compile-and-run "string-code-at")]
      (is (zero? exit))
      (is (= (str "65\n66\n67\n95\n49\n50\n51\n"
                  "-1\n-1\n-1\n")
             stdout)))))

(deftest end-to-end-string-compare-to
  (testing "string-compare-to.cxc — 2026-10-04. `.compare_to(other) -> Int` returns a strcmp-shape ordering on UTF-8 byte order (negative when self sorts before other, 0 when equal, positive when after). ASCII-sort-safe. Covers equal, less-than, greater-than, prefix cases on both sides, both-empty, empty-vs-non-empty on both sides, and byte-wise ordering between upper-case Latin and lower-case Latin (`Z`=90 < `a`=97)."
    (let [{:keys [exit stdout]} (compile-and-run "string-compare-to")]
      (is (zero? exit))
      (is (= (str "0\n-1\n1\n"
                  "-1\n1\n"
                  "0\n-1\n1\n"
                  "-1\n1\n")
             stdout)))))

(deftest end-to-end-fs-read-lines
  (testing "fs-read-lines.cxc — 2026-10-04. `fs.read_lines(path)` returns the file content transformed through `.split(\"\\n\")`. Interim surface mirroring native_fs_list_dir and String.split, becomes a real List of String when native-List returns land. Writes a three-line payload, reads it back via read_lines, asserts the pass-through."
    (let [{:keys [exit stdout]} (compile-and-run "fs-read-lines")]
      (is (zero? exit))
      (is (= (str "wrote: 16\n"
                  "alpha\nbeta\ngamma\n")
             stdout)))))

(deftest end-to-end-string-split
  (testing "string-split.cxc — 2026-10-04. `.split(sep)` on String returns a newline-joined String of the components. Interim surface that mirrors native_fs_list_dir's shape until List-of-T from native lands. Covers five cases, separator present with three components, separator absent (receiver returned verbatim), two consecutive separators producing an empty middle component, empty separator short-circuit returning the receiver verbatim, and a multi-character separator."
    (let [{:keys [exit stdout]} (compile-and-run "string-split")]
      (is (zero? exit))
      (is (= (str "a\nb\nc\n"
                  "solo\n"
                  "x\n\ny\n"
                  "abc\n"
                  "foo\nbar\nbaz\n")
             stdout)))))

(deftest end-to-end-reflection-slice1
  (testing "reflection-slice1.cxc — §4.18.3 slices 1 + 2. Reflection cap in the prelude reads compile-emitted tables that enumerate user-authored classes + records plus prelude records. field_names_of returns newline-joined field names, empty for unknown classes; class_names is a newline-joined listing. method_names_of (slice 2) returns user-declared observation / method selector-heads deduped, with compiler-internal selectors (transitionToEnd, checkInvariants, nilSlot, etc.) filtered out. Garden fields come back in declaration order; SemVer (prelude record) yields its major/minor/patch triple; Counter's methods yield doubled + label; Garden (record, no methods) yields empty."
    (let [{:keys [exit stdout]} (compile-and-run "reflection-slice1")]
      (is (zero? exit))
      (is (= (str "plot_count\nseed\nname\n"
                  "---\n"
                  "major\nminor\npatch\n"
                  "---\n"
                  "[]\n"
                  "---\n"
                  ;; hickey-cycle-303 (2026-11-24): `print(bool)` routes
                  ;; through `.to_string()` and renders `true`/`false`
                  ;; (was `1`/`0` under the pre-cycle-303 printf intrinsic).
                  "true\ntrue\nfalse\n"
                  "---\n"
                  "doubled\nlabel\n"
                  "---\n"
                  "[]\n")
             stdout)))))

(deftest end-to-end-opaque-handle
  (testing "opaque-handle.cxc — `opaque_handle \"NSImage\" as Image` under a plugin's foreign block promotes Image into user field positions in the same file. Holder declares `img: Image = nil` which emits as `id _img;` under ARC. The example does not dlopen anything; the alias participates in the type system even when no foreign symbol references it."
    (let [{:keys [exit stdout]} (compile-and-run "opaque-handle")]
      (is (zero? exit))
      (is (= "42\nbefore\n" stdout)))))

(deftest end-to-end-cross-atom-obs-chain
  (testing "cross-atom-obs-chain.cxc — regression for lower.clj field-type-for-owner: a Viewer observation reads Player.count_in_grid, whose own body chains an observation-of-observation with a cross-atom call inside a filter lambda. Pre-fix, Viewer's :c-type was nil from a stale observable-index entry and emit produced `__cxc_ov` without a type declaration, failing clang. Both sides must print 2 (m1 and m2 fit the 10x10 grid; m3 at 99,99 does not)."
    (expect-output "cross-atom-obs-chain" "2\n2\n")))

(deftest f51-l3b-b-ii-5c-single-file-threads-resolve-references
  (testing "F51 L3b(b.ii)-5c — `compile-source-to-file` runs `resolve/resolve-references` on the parsed user AST before feeding lower. Prevents regression to the pre-71c46c9 shim (reparse of concatenated prelude + user source, which stripped `:resolves-to` metadata). Spy on the resolver call — if a future refactor drops it, this test flags the drop before behavior diverges silently."
    (let [call-count  (atom 0)
          orig-fn     @#'resolve/resolve-references
          spy-fn      (fn [& args]
                        (swap! call-count inc)
                        (apply orig-fn args))
          out-dir     (tmp-dir)]
      (with-redefs [resolve/resolve-references spy-fn]
        (build/compile-source-to-file
         "def main:\n    use console: Console\n    -> running\n        then: console.write(\"1\")\n"
         "resolve-thread-probe" (.getPath out-dir)))
      (is (>= @call-count 1)
          "compile-source-to-file must invoke resolve-references (single-file path enriches user AST before feeding lower)"))))

(deftest hickey-cycle-293-string-not-empty
  (testing "hickey-cycle-293 (2026-11-23) — `.not_empty()` on String returns the receiver when length > 0, else nil. Names the empty→absent conversion explicitly so the caller composes with `??` for the fallback (Clojure's `(or (not-empty coll) default)` idiom). Preserves envelope-over-sentinel: `\"\"` stays a valid String value; only this method maps empty→nil, at the call site where the author declared the semantics."

    (testing "non-empty string → self; empty string → nil (via ?? fallback)"
      (let [out-dir (tmp-dir)
            src     (str "def main:\n"
                         "    use console: Console\n"
                         "    -> running\n"
                         "        then:\n"
                         "            console.write(\"foo\".not_empty() ?? \"<nil>\")\n"
                         "            console.write(\"\".not_empty() ?? \"<nil>\")\n"
                         "            console.write(\"bar\".not_empty() ?? \"<nil>\")\n")
            {:keys [status stderr bin-path]}
            (build/compile-source-to-file src "not-empty" (.getPath out-dir))]
        (is (zero? status) (str "clang failed:\n" stderr))
        (when (zero? status)
          (let [{:keys [stdout]} (build/run-binary bin-path)]
            (is (= "foo\n<nil>\nbar\n" stdout)
                "empty routes through the ?? fence to the fallback; non-empty returns self")))))

    (testing "compose shape used in fizzbuzz: pre-concatenated string falls through"
      (let [out-dir (tmp-dir)
            src     (str "def main:\n"
                         "    use console: Console\n"
                         "    -> running\n"
                         "        then:\n"
                         ;; Simulate the fizzbuzz pattern where two
                         ;; empty-or-value components concat; empty
                         ;; result falls through to the fallback.
                         "            console.write((\"\" + \"\").not_empty() ?? \"zero-case\")\n"
                         "            console.write((\"Fizz\" + \"\").not_empty() ?? \"zero-case\")\n"
                         "            console.write((\"\" + \"Buzz\").not_empty() ?? \"zero-case\")\n"
                         "            console.write((\"Fizz\" + \"Buzz\").not_empty() ?? \"zero-case\")\n")
            {:keys [status stderr bin-path]}
            (build/compile-source-to-file src "compose-not-empty" (.getPath out-dir))]
        (is (zero? status) (str "clang failed:\n" stderr))
        (when (zero? status)
          (let [{:keys [stdout]} (build/run-binary bin-path)]
            (is (= "zero-case\nFizz\nBuzz\nFizzBuzz\n" stdout)
                "the fizzbuzz pattern: empty concat falls through, any non-empty composition returns self")))))))

(deftest hickey-cycle-294-list-map-and-map-indexed
  (testing "hickey-cycle-294 (2026-11-23) — `.map(x => body)` and `.map_indexed((v, i) => body)` on `List of Int`. Closes spec drift at §5.6.1 line 7578 where `array.map(x => x + 1)` was listed as a working example of arrow-lambda literals. Also lands multi-param lambda parsing `(a, b, ...) => body` (spec §5.6.1 line 7585), required by the two-arg form of map_indexed and unblocking .sorted((a, b) => ...) when that lands. Scope at this cycle: Int element type only; other element types fall through to the standard method-missing diagnostic and land in follow-on cycles."

    (testing "`.map(x => body)` transforms each element"
      (let [out-dir (tmp-dir)
            src     (str "def main:\n"
                         "    -> init\n"
                         "        xs : List of Int => [1, 2, 3, 4, 5]\n"
                         "    init -> running\n"
                         "        then:\n"
                         "            xs.map(x => x * 2).for_each(v => print(v))\n")
            {:keys [status stderr bin-path]}
            (build/compile-source-to-file src "list-map" (.getPath out-dir))]
        (is (zero? status) (str "clang failed:\n" stderr))
        (when (zero? status)
          (let [{:keys [stdout]} (build/run-binary bin-path)]
            (is (= "2\n4\n6\n8\n10\n" stdout)
                "doubled elements printed in order")))))

    (testing "`.map_indexed((v, i) => body)` passes both value and index"
      (let [out-dir (tmp-dir)
            src     (str "def main:\n"
                         "    -> init\n"
                         "        xs : List of Int => [10, 20, 30, 40, 50]\n"
                         "    init -> running\n"
                         "        then:\n"
                         "            xs.map_indexed((v, i) => v + i).for_each(v => print(v))\n")
            {:keys [status stderr bin-path]}
            (build/compile-source-to-file src "list-map-indexed" (.getPath out-dir))]
        (is (zero? status) (str "clang failed:\n" stderr))
        (when (zero? status)
          (let [{:keys [stdout]} (build/run-binary bin-path)]
            (is (= "10\n21\n32\n43\n54\n" stdout)
                "value plus index for each element")))))

    (testing "multi-param lambda `(a, b) => body` parses in expression position"
      (let [out-dir (tmp-dir)
            ;; Minimal exercise of the parser extension beyond the
            ;; map_indexed use site: a two-param lambda sitting as a
            ;; call arg. Confirms the `(ident, ident) =>` scan commits
            ;; and does not interfere with plain `(expr)` grouping.
            src     (str "def main:\n"
                         "    -> init\n"
                         "        xs : List of Int => [100, 200, 300]\n"
                         "    init -> running\n"
                         "        then:\n"
                         "            xs.map_indexed((val, idx) => val + idx * 1000)"
                         ".for_each(v => print(v))\n")
            {:keys [status stderr bin-path]}
            (build/compile-source-to-file src "multi-param-lambda" (.getPath out-dir))]
        (is (zero? status) (str "clang failed:\n" stderr))
        (when (zero? status)
          (let [{:keys [stdout]} (build/run-binary bin-path)]
            (is (= "100\n1200\n2300\n" stdout)
                "two-param lambda binds both names, body sees both locals")))))

    (testing "plain `(expr)` grouping still parses after the multi-param scan"
      (let [out-dir (tmp-dir)
            ;; Ensures the lambda scan rejects non-ident tokens cleanly
            ;; and falls through to the grouping branch. `(2 + 3)` must
            ;; parse as a grouped expression, not a lambda attempt.
            src     (str "def main:\n"
                         "    -> init\n"
                         "        xs : List of Int => [(2 + 3)]\n"
                         "    init -> running\n"
                         "        then:\n"
                         "            xs.for_each(v => print(v))\n")
            {:keys [status stderr bin-path]}
            (build/compile-source-to-file src "grouping-still-works" (.getPath out-dir))]
        (is (zero? status) (str "clang failed:\n" stderr))
        (when (zero? status)
          (let [{:keys [stdout]} (build/run-binary bin-path)]
            (is (= "5\n" stdout)
                "`(2 + 3)` is a grouped expression that evaluates to 5")))))))

(deftest hickey-cycle-295-list-map-int-to-string
  (testing "hickey-cycle-295 (2026-11-23) — cross-type `.map` on `List of Int` whose lambda returns a String. Enables `row_at`-shape rewrites where an Int-cells grid renders to a joined String row without the usual per-column alias stack. `_Cxc_ListOfString` is eagerly co-synthesized whenever `_Cxc_ListOfInt` is reachable so the intermediate map result has a live class to dispatch `.join` through. Scope at this cycle: Int → String only; other return-type pairs stay on the same-container Int → Int path until follow-on cycles extend the matrix."

    (testing "`.map(v => <string-expr>)` produces a `List of String` that `.join` resolves on"
      (let [out-dir (tmp-dir)
            src     (str "def main:\n"
                         "    -> init\n"
                         "        xs : List of Int => [0, 1, 0, 1, 0]\n"
                         "    init -> running\n"
                         "        then:\n"
                         "            print(xs.map(v => ||: v == 1 : \"#\" |?: \".\").join(sep: \"\"))\n")
            {:keys [status stderr bin-path]}
            (build/compile-source-to-file src "list-map-int-to-string" (.getPath out-dir))]
        (is (zero? status) (str "clang failed:\n" stderr))
        (when (zero? status)
          (let [{:keys [stdout]} (build/run-binary bin-path)]
            (is (= ".#.#.\n" stdout)
                "each Int element maps to # (alive) or . (dead) and joins to one row")))))

    (testing "`.slice(start:, end:).map(v => <string-expr>).join(sep: \"\")` is the row-at idiom"
      (let [out-dir (tmp-dir)
            ;; Mirrors the game-of-life row_at shape: slice a row out of
            ;; a flat grid, render each cell as "#" / ".", join. The
            ;; intermediate `List of String` is transient — no field
            ;; declaration anywhere — which exercises the co-synth
            ;; trigger that lives alongside `_Cxc_ListOfInt` reach.
            src     (str "def main:\n"
                         "    -> init\n"
                         "        cells : List of Int => [0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1, 1, 1, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0]\n"
                         "    init -> running\n"
                         "        then:\n"
                         "            print(cells.slice(start: 10, end: 15).map(v => ||: v == 1 : \"#\" |?: \".\").join(sep: \"\"))\n")
            {:keys [status stderr bin-path]}
            (build/compile-source-to-file src "list-row-at-idiom" (.getPath out-dir))]
        (is (zero? status) (str "clang failed:\n" stderr))
        (when (zero? status)
          (let [{:keys [stdout]} (build/run-binary bin-path)]
            (is (= ".###.\n" stdout)
                "middle row of a 5x5 blinker renders as .###. via slice+map+join")))))

    (testing "same-type `.map` (Int → Int) still routes through the int64_t block"
      ;; Regression gate for cycle 294: cross-type dispatch must not
      ;; swallow the same-type path. A doubling lambda body still
      ;; infers to :int and keeps the `-mapWithfn:` selector.
      (let [out-dir (tmp-dir)
            src     (str "def main:\n"
                         "    -> init\n"
                         "        xs : List of Int => [1, 2, 3]\n"
                         "    init -> running\n"
                         "        then:\n"
                         "            xs.map(x => x * 10).for_each(v => print(v))\n")
            {:keys [status stderr bin-path]}
            (build/compile-source-to-file src "list-map-same-type-regression" (.getPath out-dir))]
        (is (zero? status) (str "clang failed:\n" stderr))
        (when (zero? status)
          (let [{:keys [stdout]} (build/run-binary bin-path)]
            (is (= "10\n20\n30\n" stdout)
                "Int → Int map still produces Int elements")))))))

(deftest hickey-cycle-296-list-map-on-bool-and-to-int
  (testing "hickey-cycle-296 (2026-11-23) — `.map` / `.map_indexed` on `List of Bool` (same-type Bool → Bool and cross-type Bool → String), plus `Bool.to_int()` primitive method. Unlocks game-of-life's structural flip from `List of Int` (0/1 encoding) to `List of Bool` (alive/dead as the actual data). `_Cxc_ListOfString` co-synth trigger extends from `_Cxc_ListOfBool` the same way it does from `_Cxc_ListOfInt` so cross-type rendering keeps a live output class."

    (testing "`.map(v => <bool-expr>)` on List of Bool preserves same-type semantics"
      (let [out-dir (tmp-dir)
            src     (str "def main:\n"
                         "    -> init\n"
                         "        bs : List of Bool => [false, true, false, true]\n"
                         "    init -> running\n"
                         "        then:\n"
                         "            bs.map(b => b or false).for_each(v => print(v.to_string()))\n")
            {:keys [status stderr bin-path]}
            (build/compile-source-to-file src "list-map-bool-same" (.getPath out-dir))]
        (is (zero? status) (str "clang failed:\n" stderr))
        (when (zero? status)
          (let [{:keys [stdout]} (build/run-binary bin-path)]
            (is (= "false\ntrue\nfalse\ntrue\n" stdout)
                "each Bool maps through identity-like `b or false` and prints")))))

    (testing "`.map(v => <string-expr>)` on List of Bool crosses to List of String"
      (let [out-dir (tmp-dir)
            src     (str "def main:\n"
                         "    -> init\n"
                         "        bs : List of Bool => [false, true, true, false, true]\n"
                         "    init -> running\n"
                         "        then:\n"
                         "            print(bs.map(v => ||: v : \"#\" |?: \".\").join(sep: \"\"))\n")
            {:keys [status stderr bin-path]}
            (build/compile-source-to-file src "list-map-bool-to-string" (.getPath out-dir))]
        (is (zero? status) (str "clang failed:\n" stderr))
        (when (zero? status)
          (let [{:keys [stdout]} (build/run-binary bin-path)]
            (is (= ".##.#\n" stdout)
                "Bool elements render to '#' / '.' and join into one row")))))

    (testing "`.map_indexed((v, i) => <bool-expr>)` on List of Bool"
      (let [out-dir (tmp-dir)
            src     (str "def main:\n"
                         "    -> init\n"
                         "        bs : List of Bool => [false, false, false, false]\n"
                         "    init -> running\n"
                         "        then:\n"
                         "            bs.map_indexed((v, i) => i == 2).for_each(v => print(v.to_string()))\n")
            {:keys [status stderr bin-path]}
            (build/compile-source-to-file src "list-map-indexed-bool" (.getPath out-dir))]
        (is (zero? status) (str "clang failed:\n" stderr))
        (when (zero? status)
          (let [{:keys [stdout]} (build/run-binary bin-path)]
            (is (= "false\nfalse\ntrue\nfalse\n" stdout)
                "index-aware Bool rewrite flips only position 2")))))

    (testing "`Bool.to_int()` on non-envelope Bool gives 0 / 1"
      (let [out-dir (tmp-dir)
            src     (str "def main:\n"
                         "    -> running\n"
                         "        then:\n"
                         "            print(true.to_int())\n"
                         "            print(false.to_int())\n")
            {:keys [status stderr bin-path]}
            (build/compile-source-to-file src "bool-to-int" (.getPath out-dir))]
        (is (zero? status) (str "clang failed:\n" stderr))
        (when (zero? status)
          (let [{:keys [stdout]} (build/run-binary bin-path)]
            (is (= "1\n0\n" stdout)
                "true.to_int() == 1, false.to_int() == 0")))))))

(deftest hickey-cycle-297-set-of-record-pod
  (testing "hickey-cycle-297 (2026-11-23) — POD records as Set elements. Records whose fields are all primitive (numeric / Bool) box via `[NSValue valueWithBytes:&v objCType:@encode(<Record>)]`; NSValue's documented byte-equality + content-hash give correct NSMutableSet semantics. Unblocks sparse-state representations where the state IS a set of records (e.g., alive cells in a Life board as `Set of Cell` rather than a dense `List of Bool`). Scope at this cycle: all-primitive-field records only; records containing String or nested records land in a follow-on cycle alongside a synthesized `<Record>_isEqual:`/-hash wrapper class."

    (testing "`Set of Cell` with chained `.insert` holds the inserted records"
      (let [out-dir (tmp-dir)
            src     (str "def Cell:\n"
                         "    x: Int!\n"
                         "    y: Int!\n"
                         "\n"
                         "def Grid:\n"
                         "    alive_cells: Set of Cell\n"
                         "\n"
                         "    -> seeding\n"
                         "        then:\n"
                         "            alive_cells => self.alive_cells.insert(Cell(x: 1, y: 1)).insert(Cell(x: 2, y: 2)).insert(Cell(x: 3, y: 3))\n"
                         "            self :> start\n"
                         "\n"
                         "    seeding <: start -> running\n"
                         "\n"
                         "def main:\n    -> init\n        g : Grid => Grid()\n    init -> running\n"
                         "        then:\n"
                         "            print(g.alive_cells.count.to_string())\n"
                         "            print(g.alive_cells.contains(Cell(x: 2, y: 2)).to_string())\n"
                         "            print(g.alive_cells.contains(Cell(x: 5, y: 5)).to_string())\n"
                         "            self :> done\n"
                         "    running <: done -> end\n")
            {:keys [status stderr bin-path]}
            (build/compile-source-to-file src "set-of-cell-basic" (.getPath out-dir))]
        (is (zero? status) (str "clang failed:\n" stderr))
        (when (zero? status)
          (let [{:keys [stdout]} (build/run-binary bin-path)]
            (is (= "3\ntrue\nfalse\n" stdout)
                "3 inserted cells counted; membership checked by record identity, not pointer")))))

    (testing "`.without(record)` removes by byte-equality, not pointer identity"
      (let [out-dir (tmp-dir)
            ;; Construct the Cell fresh at the `.without` call site —
            ;; different Point-as-struct-allocation than the inserted
            ;; one — to confirm the Set hashes on the wrapped bytes.
            src     (str "def Cell:\n"
                         "    x: Int!\n"
                         "    y: Int!\n"
                         "\n"
                         "def Grid:\n"
                         "    alive_cells: Set of Cell\n"
                         "\n"
                         "    -> seeding\n"
                         "        then:\n"
                         "            alive_cells => self.alive_cells.insert(Cell(x: 7, y: 8)).without(Cell(x: 7, y: 8))\n"
                         "            self :> start\n"
                         "    seeding <: start -> running\n"
                         "\n"
                         "def main:\n    -> init\n        g : Grid => Grid()\n    init -> running\n"
                         "        then:\n"
                         "            print(g.alive_cells.count.to_string())\n"
                         "            self :> done\n"
                         "    running <: done -> end\n")
            {:keys [status stderr bin-path]}
            (build/compile-source-to-file src "set-of-cell-without" (.getPath out-dir))]
        (is (zero? status) (str "clang failed:\n" stderr))
        (when (zero? status)
          (let [{:keys [stdout]} (build/run-binary bin-path)]
            (is (= "0\n" stdout)
                "insert then without the same-value record leaves empty set — byte-equality works")))))

    (testing "list-literal field default initializes a non-empty Set"
      ;; hickey-cycle-297b — `Set of T` fields accept `[e1, e2, e3]`
      ;; list-literal defaults, mirroring List's syntax. The compiler
      ;; routes the literal through the Set's `initWithelements:` init
      ;; so no seeding-phase shim is needed. Records-as-elements
      ;; participate per 297a's NSValue boxing.
      (let [out-dir (tmp-dir)
            src     (str "def Cell:\n"
                         "    x: Int!\n"
                         "    y: Int!\n"
                         "\n"
                         "def Grid:\n    -> init\n        alive_cells : Set of Cell => [Cell(x: 1, y: 2), Cell(x: 2, y: 2), Cell(x: 3, y: 2)]\n    init -> running\n"
                         "    running <: ping -> end\n"
                         "\n"
                         "def main:\n    -> init\n        g : Grid => Grid()\n    init -> running\n"
                         "        then:\n"
                         "            print(g.alive_cells.count.to_string())\n"
                         "            print(g.alive_cells.contains(Cell(x: 2, y: 2)).to_string())\n"
                         "            print(g.alive_cells.contains(Cell(x: 4, y: 4)).to_string())\n"
                         "            self :> done\n"
                         "    running <: done -> end\n")
            {:keys [status stderr bin-path]}
            (build/compile-source-to-file src "set-record-literal-default" (.getPath out-dir))]
        (is (zero? status) (str "clang failed:\n" stderr))
        (when (zero? status)
          (let [{:keys [stdout]} (build/run-binary bin-path)]
            (is (= "3\ntrue\nfalse\n" stdout)
                "3 inserted cells counted at init; membership checked by record identity")))))

    (testing "`.filter(pred)` on `Set of Cell` returns a new Set matching the predicate"
      (let [out-dir (tmp-dir)
            src     (str "def Cell:\n"
                         "    x: Int!\n"
                         "    y: Int!\n"
                         "\n"
                         "def Grid:\n    -> init\n        alive_cells : Set of Cell => [Cell(x: 1, y: 1), Cell(x: 2, y: 2), Cell(x: 3, y: 3), Cell(x: 4, y: 4)]\n    init -> running\n"
                         "    running <: filter_odd -> running\n"
                         "        then:\n"
                         "            alive_cells => self.alive_cells.filter(c => c.x % 2 == 1)\n"
                         "\n"
                         "def main:\n    -> init\n        g : Grid => Grid()\n    init -> running\n"
                         "        then:\n"
                         "            |> g.filter_odd()\n"
                         "            print(g.alive_cells.count.to_string())\n"
                         "            print(g.alive_cells.contains(Cell(x: 1, y: 1)).to_string())\n"
                         "            print(g.alive_cells.contains(Cell(x: 2, y: 2)).to_string())\n"
                         "            print(g.alive_cells.contains(Cell(x: 3, y: 3)).to_string())\n"
                         "            self :> done\n"
                         "    running <: done -> end\n")
            {:keys [status stderr bin-path]}
            (build/compile-source-to-file src "set-filter-records" (.getPath out-dir))]
        (is (zero? status) (str "clang failed:\n" stderr))
        (when (zero? status)
          (let [{:keys [stdout]} (build/run-binary bin-path)]
            (is (= "2\ntrue\nfalse\ntrue\n" stdout)
                ".filter with odd-x predicate keeps 2 of 4 Cells, membership preserved")))))

    (testing "non-POD record (String field) is rejected with a targeted diagnostic"
      ;; Records containing reference fields can't be NSValue-boxed
      ;; safely — the bytes include a pointer that varies between
      ;; semantically-equal values. Fail at class-synth with a clear
      ;; message instead of emitting broken code.
      (let [out-dir (tmp-dir)
            src     (str "def Tag:\n"
                         "    name: String!\n"
                         "\n"
                         "def Store:\n"
                         "    tags: Set of Tag\n"
                         "\n"
                         "    -> running\n"
                         "        then:\n"
                         "            tags => self.tags.insert(Tag(name: \"x\"))\n"
                         "\n"
                         "def main:\n    -> init\n        s : Store => Store()\n    init -> running\n"
                         "        then: print(\"unreachable\")\n"
                         "    running <: done -> end\n")]
        (is-cxc-error #"Set element type `Tag`"
                      (build/compile-source-to-file src "set-of-non-pod" (.getPath out-dir)))))))

(deftest hickey-cycle-299-then-keyword-optional
  (testing "hickey-cycle-299 (2026-11-24) — `then:` is no longer required to introduce a transition body. A bare indented block after `-> target` is parsed as a transition body: consecutive same-kind entries (stmts-with-stmts, updates-with-updates) merge into one implicit `:then-clause`; a kind-change (stmt → update or vice versa) opens a new clause. This source-order preservation is the key semantic improvement — with the keyword `then:` form a single clause emits all stmts BEFORE all updates, which reverses programs like install-then-invoke (`cb => () => print(42); cb()` — nil-dispatch crash). `then:` stays parseable (soft-deprecated) so existing code keeps building; prelude files and docs/rosetta examples migrated to the keyword-less form in this cycle."

    (testing "bare indented block after `-> target` is the transition body"
      (let [out-dir (tmp-dir)
            src     (str "def main:\n    -> init\n        x : Int! => 0\n    init -> running\n"
                         "        x => 42\n"
                         "        print(self.x.to_string())\n"
                         "    running <: ping -> end\n")
            {:keys [status stderr bin-path]}
            (build/compile-source-to-file src "then-drop-basic" (.getPath out-dir))]
        (is (zero? status) (str "clang failed:\n" stderr))
        (when (zero? status)
          (let [{:keys [stdout]} (build/run-binary bin-path)]
            (is (= "42\n" stdout)
                "`x => 42` precedes the print in source order, so the print reads the newly-assigned value — the keyword-less form preserves write-then-read-after-write ordering")))))

    (testing "install-then-invoke (Block field) works in source order"
      ;; hickey-cycle-299 regression: migrating the original two-`then:`-
      ;; clause install-then-invoke example to one keyword-less block
      ;; must still install the block BEFORE calling it. With the pre-
      ;; cycle single-clause stmts-before-updates ordering, this
      ;; segfaulted (nil block dispatch); kind-grouping preserves the
      ;; write-then-read-after-write order.
      (let [out-dir (tmp-dir)
            src     (str "def main:\n"
                         "    cb: Block\n"
                         "\n"
                         "    -> running\n"
                         "        cb => () => print(42)\n"
                         "        cb()\n"
                         "\n"
                         "    -> end\n")
            {:keys [status stderr bin-path]}
            (build/compile-source-to-file src "then-drop-install-invoke" (.getPath out-dir))]
        (is (zero? status) (str "clang failed:\n" stderr))
        (when (zero? status)
          (let [{:keys [stdout]} (build/run-binary bin-path)]
            (is (= "42\n" stdout)
                "update then stmt: block installed first, then called")))))

    (testing "guarded `|:` arms in a receive block take implicit-then bodies"
      (let [out-dir (tmp-dir)
            src     (str "def main:\n    -> init\n        x : Int! => 0\n    init -> running\n"
                         "        self :> step\n"
                         "    running <: step:\n"
                         "        |: self.x >= 2 -> end\n"
                         "        |: else -> running\n"
                         "            x => self.x + 1\n"
                         "            print(self.x.to_string())\n"
                         "            self :> step\n")
            {:keys [status stderr bin-path]}
            (build/compile-source-to-file src "then-drop-arms" (.getPath out-dir))]
        (is (zero? status) (str "clang failed:\n" stderr))
        (when (zero? status)
          (let [{:keys [stdout]} (build/run-binary bin-path)]
            (is (= "0\n1\n" stdout)
                "two iterations; transition-body snapshot semantics route `self.x` reads through `__cxc_snap`, so the print sees the pre-commit value even with update-before-stmt ordering")))))

    (testing "`then:` keyword form still parses (deprecated, not removed)"
      (let [out-dir (tmp-dir)
            src     (str "def main:\n    -> init\n        x : Int! => 0\n    init -> running\n"
                         "        then:\n"
                         "            x => 7\n"
                         "            print(self.x.to_string())\n"
                         "    running <: ping -> end\n")
            {:keys [status stderr bin-path]}
            (build/compile-source-to-file src "then-keyword-still-works" (.getPath out-dir))]
        (is (zero? status) (str "clang failed:\n" stderr))
        (when (zero? status)
          (let [{:keys [stdout]} (build/run-binary bin-path)]
            (is (= "0\n" stdout)
                "deprecated single-clause keyword form preserves historic stmts-before-updates ordering — the keyword-less form opts into source order")))))))

(deftest hickey-cycle-298-range-sum-record-map
  (testing "hickey-cycle-298 (2026-11-24) — numeric iteration primitives for cxc. Adds (a) `range(start: Int, end: Int) :- List of Int` and 1-arg `range(end: Int)` ≡ `range(0, end)` as a bare-ident intrinsic, (b) `.sum() :- Int` on `List of Int` via NSArray's `@sum.self` KVC operator, (c) `.map(fn)` on `List of <Record>` with cross-type lambda return to `Int` dispatching to a new `-mapIntWithfn:` selector that unboxes each NSValue-wrapped record via the shared `unbox-prelude-for-element` path. Together they collapse the five-aliased `row_at` and five-print `render` patterns in docs/rosetta/game-of-life.cxc, and reduce the eight-term `.to_int()` sum in `neighbors` to a one-line `.map(... .to_int()).sum()` over an `offsets: List of Cell` stencil."

    (testing "`range(start, end)` produces a `List of Int` covering [start, end)"
      (let [out-dir (tmp-dir)
            src     (str "def main:\n"
                         "    -> running\n"
                         "        then:\n"
                         "            print(range(start: 0, end: 5).count.to_string())\n"
                         "            print(range(start: 2, end: 6).sum().to_string())\n")
            {:keys [status stderr bin-path]}
            (build/compile-source-to-file src "range-two-arg" (.getPath out-dir))]
        (is (zero? status) (str "clang failed:\n" stderr))
        (when (zero? status)
          (let [{:keys [stdout]} (build/run-binary bin-path)]
            (is (= "5\n14\n" stdout)
                "range(0, 5) has 5 elements; range(2, 6) sums 2+3+4+5 = 14")))))

    (testing "`range(end)` is sugar for `range(0, end)`"
      (let [out-dir (tmp-dir)
            src     (str "def main:\n"
                         "    -> running\n"
                         "        then:\n"
                         "            print(range(end: 4).sum().to_string())\n"
                         "            print(range(end: 10).count.to_string())\n")
            {:keys [status stderr bin-path]}
            (build/compile-source-to-file src "range-one-arg" (.getPath out-dir))]
        (is (zero? status) (str "clang failed:\n" stderr))
        (when (zero? status)
          (let [{:keys [stdout]} (build/run-binary bin-path)]
            (is (= "6\n10\n" stdout)
                "range(4) sums 0+1+2+3 = 6; range(10) has 10 elements")))))

    (testing "`.sum()` on `List of Int` folds to an Int"
      (let [out-dir (tmp-dir)
            src     (str "def main:\n"
                         "    -> init\n"
                         "        xs : List of Int => [1, 2, 3, 4, 5]\n"
                         "    init -> running\n"
                         "        then:\n"
                         "            print(xs.sum().to_string())\n")
            {:keys [status stderr bin-path]}
            (build/compile-source-to-file src "list-sum" (.getPath out-dir))]
        (is (zero? status) (str "clang failed:\n" stderr))
        (when (zero? status)
          (let [{:keys [stdout]} (build/run-binary bin-path)]
            (is (= "15\n" stdout)
                "1+2+3+4+5 = 15")))))

    (testing "`.map` on `List of <Record>` with Int-returning lambda yields `List of Int`"
      (let [out-dir (tmp-dir)
            src     (str "def Cell:\n"
                         "    x: Int!\n"
                         "    y: Int!\n"
                         "\n"
                         "def main:\n"
                         "    -> init\n"
                         "        cells : List of Cell => [Cell(x: 1, y: 10), Cell(x: 2, y: 20), Cell(x: 3, y: 30)]\n"
                         "    init -> running\n"
                         "        then:\n"
                         "            print(cells.map(c => c.x + c.y).sum().to_string())\n")
            {:keys [status stderr bin-path]}
            (build/compile-source-to-file src "record-list-map-int" (.getPath out-dir))]
        (is (zero? status) (str "clang failed:\n" stderr))
        (when (zero? status)
          (let [{:keys [stdout]} (build/run-binary bin-path)]
            (is (= "66\n" stdout)
                "(1+10)+(2+20)+(3+30) = 66 — record element unboxes via NSValue and .map return routes to List of Int")))))

    (testing "`range(n).map(x => <string-expr>).join(sep:)` is the row-render idiom"
      ;; The game-of-life row_at shape: range the column index, map
      ;; each index to a character via `||: ... : "#" |?: "."`,
      ;; join. Alive-at-even-x stub lets us sanity-check the pipeline
      ;; without wiring a full Grid here.
      (let [out-dir (tmp-dir)
            src     (str "def main:\n"
                         "    -> running\n"
                         "        then:\n"
                         "            alias w :- range(end: 5)\n"
                         "            print(w.map(x => ||: x % 2 == 0 : \"#\" |?: \".\").join(sep: \"\"))\n")
            {:keys [status stderr bin-path]}
            (build/compile-source-to-file src "range-map-join" (.getPath out-dir))]
        (is (zero? status) (str "clang failed:\n" stderr))
        (when (zero? status)
          (let [{:keys [stdout]} (build/run-binary bin-path)]
            (is (= "#.#.#\n" stdout)
                "columns 0, 2, 4 render as '#' and 1, 3 as '.'")))))))

(deftest hickey-cycle-302-foreign-in-atom-body
  (testing "hickey-cycle-302 (2026-11-24) — inline `foreign \"libname\":` blocks in a regular `def Atom:` body compile end-to-end. Cycle-301 relaxed the grammar (R1) so the shape parses; this cycle makes it work operationally. The `absorb-atom-foreign-blocks` pre-pass extracts the atom's foreign blocks, lifts them into a module-level `:def-plugin` (synthesizes one with placeholder manifest fields if none exists), injects `use plugin: Plugin` into the atom body, and synthesizes `plugin.get`-call wrappers from `symbol \"...\" as <method>` entries. Downstream pipeline sees the familiar plugin+peer-atom shape and lowers as today. Manifest/plugin.get indirection remains an implementation detail — the unified cosmetic surface (one def per capability) is the deliverable."

    (testing "def-atom with inline foreign + as-renamed symbol + non-foreign wrapper method compiles and runs the foreign call"
      (let [out-dir (tmp-dir)
            src     (str "def MyPrinter:\n"
                         "    foreign \"libc\":\n"
                         "        symbol \"puts\" as _puts(line: String!) -> Int\n"
                         "\n"
                         "    emit(text: String!) :- self._puts(text)\n"
                         "\n"
                         "    -> running\n"
                         "    -> end\n"
                         "\n"
                         "def main:\n"
                         "    p: MyPrinter :- MyPrinter()\n"
                         "\n"
                         "    -> ready\n"
                         "        p.emit(\"inline foreign ok\")\n")
            {:keys [status stderr bin-path]}
            (build/compile-source-to-file src "cycle302-inline-foreign" (.getPath out-dir))]
        (is (zero? status) (str "clang failed:\n" stderr))
        (when (zero? status)
          (let [{:keys [stdout]} (build/run-binary bin-path)]
            (is (= "inline foreign ok\n" stdout)
                "inline foreign block's puts call fires through the synthesized plugin.get wrapper")))))

    (testing "non-foreign def-atom still compiles unchanged (regression: absorb pass is no-op when no foreign blocks)"
      (let [out-dir (tmp-dir)
            src     (str "def main:\n"
                         "    -> running\n"
                         "        print(\"plain atom no foreign\")\n")
            {:keys [status stderr bin-path]}
            (build/compile-source-to-file src "cycle302-no-foreign" (.getPath out-dir))]
        (is (zero? status) (str "clang failed:\n" stderr))
        (when (zero? status)
          (let [{:keys [stdout]} (build/run-binary bin-path)]
            (is (= "plain atom no foreign\n" stdout)
                "plain-atom program compiles unchanged — absorb pass is no-op when nothing to lift")))))))

