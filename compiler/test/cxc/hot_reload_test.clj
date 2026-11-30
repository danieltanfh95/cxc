(ns cxc.hot-reload-test
  "S2a-v2 2026-11-30 — hot-reload CLI unit tests.
   Shape tests on delta-emit outputs and lower-source integration.
   End-to-end swap + dylib compile is not in this suite (needs a
   live process, socket, and clang on PATH); the roadmap gates that
   as a smoke test under `compiler/tools/`."
  (:require [clojure.test :refer [deftest testing is]]
            [clojure.string :as str]
            [cxc.build :as build]
            [cxc.delta-emit :as de]))

(set! *warn-on-reflection* true)

(def counter-src
  "def Counter:
    n: Int = 0
    -> idle
    idle <: bump -> idle
    -> end

def main:
    use c: Counter
    -> running
    running <: finish -> end
    -> end
")

(deftest sanitize-sel-preserves-identifier-chars
  (is (= "bump" (de/sanitize-sel "bump")))
  (is (= "foo_bar_" (de/sanitize-sel "foo:bar:")))
  (is (= "x_y_z" (de/sanitize-sel "x_y_z"))))

(deftest hotreload-symbol-matches-abi
  (is (= "cxc_hotreload_Counter_bump"
         (de/hotreload-symbol "Counter" "bump")))
  (is (= "cxc_hotreload_Foo_doThingWithx_y_"
         (de/hotreload-symbol "Foo" "doThingWithx:y:"))))

(deftest delta-module-raw-shape
  (let [m (de/delta-module-raw "Counter" "bump"
                               "    NSLog(@\"test\");")]
    (is (str/includes? m "#import <Foundation/Foundation.h>"))
    (is (str/includes? m "@class Counter;"))
    (is (str/includes? m "void cxc_hotreload_Counter_bump(id self, SEL _cmd)"))
    (is (str/includes? m "NSLog(@\"test\");"))))

(deftest lower-source-roundtrip
  (testing "lower-source returns a program with the user class present"
    (let [prog (build/lower-source counter-src)
          cls-names (set (mapv (comp str :name) (:classes prog)))]
      (is (contains? cls-names "Counter"))
      (is (contains? cls-names "CxcMain")))))

(deftest delta-module-from-ast-shape
  (testing "delta-module from lowered class references the right symbols"
    (let [prog (build/lower-source counter-src)
          cls  (first (filter #(= "Counter" (str (:name %))) (:classes prog)))
          m    (de/delta-module cls "bump")]
      (is (str/includes? m "cxc_hotreload_Counter_bump"))
      (is (str/includes? m "extern NSString * const kCounter_phase_idle;"))
      (is (str/includes? m "@interface Counter"))
      ;; Body extraction references the host's phase constants + ivars.
      ;; The TU doesn't compile standalone yet (S2a-v3); shape only.
      (is (str/includes? m "_phase == kCounter_phase_idle")))))

(deftest delta-module-rejects-missing-selector
  (let [prog (build/lower-source counter-src)
        cls  (first (filter #(= "Counter" (str (:name %))) (:classes prog)))]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no such method"
                          (de/delta-module cls "nonexistent")))))
