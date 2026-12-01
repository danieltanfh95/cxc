(ns cxc.emit-test
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.string :as str]
            [cxc.emit :as emit]))

(defn- hello-program-ast []
  {:node     :objc-program
   :includes ["<stdio.h>"]
   :structs  []
   :classes  []
   :main     {:body [{:node :call :fn "printf"
                      :args [{:node :str :value "%s\n"}
                             {:node :str :value "hello, world"}]}
                     {:node :return :value {:node :int :value 0}}]}})

(defn- objc-program
  "Shared test fixture — build an :objc-program ast with sensible
   defaults (empty :includes/:structs, empty :classes, empty :main.body).
   Pass :classes / :body as kwargs to override, plus any extra top-level
   fields (:needs-runtime? / :named-tuple-typedefs / etc.)."
  [& {:keys [classes body] :or {classes [] body []} :as opts}]
  (merge {:node     :objc-program
          :includes []
          :structs  []
          :classes  classes
          :main     {:body body}}
         (dissoc opts :classes :body)))

(deftest hello-emit-shape
  (let [s (emit/emit (hello-program-ast))]
    (is (str/includes? s "#import <stdio.h>"))
    (is (str/includes? s "int main(int argc, char *argv[]) {"))
    (is (str/includes? s "printf(\"%s\\n\", \"hello, world\");"))
    (is (str/includes? s "return 0LL;"))
    (is (str/ends-with? s "}"))))

(deftest c-string-escaping
  (testing "backslash, quotes, newline are C-escaped"
    (let [ast (assoc-in (hello-program-ast)
                        [:main :body 0 :args 1 :value]
                        "line1\nline2\t\"quoted\\slash")
          s   (emit/emit ast)]
      (is (str/includes? s "\"line1\\nline2\\t\\\"quoted\\\\slash\"")))))

(deftest binop-emits-parenthesized
  (testing "binops always emit with parens around the whole expression + operands"
    (let [ast (assoc-in (hello-program-ast) [:main :body 0]
                        {:node :call :fn "printf"
                         :args [{:node :str :value "%d\n"}
                                {:node :binop :op "+"
                                 :left {:node :int :value 3}
                                 :right {:node :binop :op "*"
                                         :left {:node :int :value 4}
                                         :right {:node :int :value 2}}}]})
          s   (emit/emit ast)]
      (is (str/includes? s "(3LL + (4LL * 2LL))")))))

(deftest field-access-emits-dot
  (let [ast (assoc-in (hello-program-ast) [:main :body 0]
                      {:node :call :fn "printf"
                       :args [{:node :str :value "%d\n"}
                              {:node :field
                               :target {:node :name :sym "v"}
                               :field  "x"}]})
        s   (emit/emit ast)]
    (is (str/includes? s "v.x"))))

(deftest struct-lit-emits-designated-initializer
  (let [ast (assoc-in (hello-program-ast) [:main :body 0]
                      {:node :call :fn "printf"
                       :args [{:node :str :value "%d\n"}
                              {:node :field
                               :target {:node :struct-lit :type "V"
                                        :fields [{:name "x" :value {:node :int :value 3}}
                                                 {:name "y" :value {:node :int :value 4}}]}
                               :field  "x"}]})
        s   (emit/emit ast)]
    (is (str/includes? s "((V){.x = 3LL, .y = 4LL}).x"))))

(deftest struct-typedef-emits
  (let [ast (assoc (hello-program-ast)
                   :structs
                   [{:node :c-struct :name "V"
                     :fields [{:name "x" :c-type "int"}
                              {:name "y" :c-type "int"}]}])
        s   (emit/emit ast)]
    (is (str/includes? s "typedef struct {\n    int x;\n    int y;\n} V;"))))

(deftest objc-alloc-init-emits
  (let [ast (assoc-in (hello-program-ast) [:main :body 0]
                      {:node :call :fn "printf"
                       :args [{:node :str :value "%d\n"}
                              {:node :field
                               :target {:node :objc-alloc-init :class "Counter"}
                               :field  "n"}]})
        s   (emit/emit ast)]
    (is (str/includes? s "[[Counter alloc] init].n"))))

(deftest objc-class-emits
  (let [ast (-> (hello-program-ast)
                (assoc :classes
                       [{:node :objc-class :name "Counter" :superclass "NSObject"
                         :properties [{:name "n" :c-type "int" :attrs ["assign"]}]
                         :init-body [{:node :assign
                                      :lhs  {:node :name :sym "_n"}
                                      :rhs  {:node :int :value 42}}]}]))
        s   (emit/emit ast)]
    (is (str/includes? s "@interface Counter : NSObject"))
    (is (str/includes? s "@property (assign) int n;"))
    (is (str/includes? s "@implementation Counter"))
    (is (str/includes? s "self = [super init];"))
    (is (str/includes? s "_n = 42LL;"))
    (is (str/includes? s "return self;"))
    (is (str/includes? s "@end"))))

(deftest autoreleasepool-wraps-main-when-flagged
  (let [ast (assoc-in (hello-program-ast) [:main :autorelease?] true)
        s   (emit/emit ast)]
    (is (str/includes? s "@autoreleasepool {"))))

(deftest c-function-emits
  (let [ast (assoc (hello-program-ast) :functions
                   [{:node :c-function :name "V_plus" :return-type "V"
                     :params [{:name "self" :c-type "V"}
                              {:name "other" :c-type "V"}]
                     :body [{:node :return
                             :value {:node :struct-lit :type "V"
                                     :fields [{:name "x" :value {:node :int :value 1}}
                                              {:name "y" :value {:node :int :value 2}}]}}]}])
        s   (emit/emit ast)]
    (is (str/includes? s "V V_plus(V self, V other) {"))
    (is (str/includes? s "return ((V){.x = 1LL, .y = 2LL});"))))

;; ---------------------------------------------------------------------------
;; F35 L5 — synchronous end-cascade-child emission.
;; ---------------------------------------------------------------------------

(deftest f35-l5-end-cascade-child-emits-sync-direct-call
  (testing "F35 L5 — `:end-cascade-child` emits a synchronous direct call to the child's `-transitionToEnd`, not `cxc_send_async`. Post-order sync teardown per spec §1.11 line 1283. hickey-cycle-283 (2026-11-21) wrapped the direct call in an individual @try/@catch so a child's teardown-throw no longer skips subsequent cleanup ops."
    (let [ast (objc-program :body [{:node :end-cascade-child :slot-name "helper"}])
          s   (emit/emit ast)]
      (is (str/includes? s "if (_helper != nil) {")
          "nil-guard around the per-slot cleanup")
      (is (str/includes? s "[(id<CXCAtom>)_helper transitionToEnd]")
          "sync direct call reaches the child's transitionToEnd")
      (is (str/includes? s "child slot helper transitionToEnd threw")
          "individual catch logs the specific slot that failed")
      (is (not (str/includes? s "cxc_send_async(_helper"))
          "no async cascade dispatch"))))

(deftest f35-l6-end-cascade-parent-emits-sync-direct-call
  (testing "F35 L6 — `:end-cascade-parent` emits a synchronous direct call to the parent's `-nilSlot:`, not `cxc_send_async(p, ...)`. Teardown path no longer has any 'cleanup runs later' primitive; L7's spec §1.11 line 1284 auto-nil-visible-before-next-parent-guard guarantee falls out of the sync call."
    (let [ast (objc-program :body [{:node :end-cascade-parent}])
          s   (emit/emit ast)]
      (is (str/includes? s "[(id<CXCAtom>)p nilSlot:sn];")
          "sync direct call to parent's nilSlot:")
      (is (not (str/includes? s "cxc_send_async(p"))
          "no async parent-notify dispatch")
      (is (str/includes? s "__strong id p = _parent;")
          "parent still snapshotted to a strong local (weak race)"))))

;; ---------------------------------------------------------------------------
;; F33 L2.a — `<Atom>_State` typedef emission (dead-code phase).
;; ---------------------------------------------------------------------------

(deftest f33-l2a-atom-state-typedef-emitted-for-data-fields
  (testing "F33 L2.a — every atom with user `data:` fields gets a companion `typedef struct <Atom>_State { <c-type> _<name>; ... } <Atom>_State;` alongside its @interface. Dead-code phase: nothing reads through it yet, but downstream sub-landings (L2.b snapshot init, L2.c read reroute) need the type to exist. Includes ONLY user data fields — never compiler-injected slots (`_phase`, `_own_queue`, `_parent`, stream subscribers, owned-resources array)."
    (let [ast (objc-program :classes [{:node :objc-class
                                       :name "Counter"
                                       :superclass "NSObject"
                                       :phase-constants []
                                       :data-fields [{:name "n" :c-type "long long"}
                                                     {:name "max" :c-type "long long"}]
                                       :properties [{:name "phase" :c-type "NSString *" :attrs []}
                                                    {:name "n" :c-type "long long" :attrs []}
                                                    {:name "max" :c-type "long long" :attrs []}]
                                       :init-params []
                                       :init-body []
                                       :methods []}])
          s   (emit/emit ast)]
      (is (str/includes? s "typedef struct {")
          "state-struct typedef opens")
      (is (str/includes? s "long long _n;")
          "field n present with underscore prefix")
      (is (str/includes? s "long long _max;")
          "field max present")
      (is (str/includes? s "} Counter_State;")
          "typedef closes with <Atom>_State name")
      (is (not (str/includes? s "NSString * _phase"))
          "phase (compiler-injected) is NOT in the state struct")
      (is (not (str/includes? s "dispatch_queue_t _own_queue"))
          "own_queue is NOT in the state struct"))))

(deftest f33-l2a-atom-state-typedef-omitted-when-no-data-fields
  (testing "F33 L2.a — an atom with zero user `data:` fields gets no `<Atom>_State` typedef (empty struct would still be legal C but is pointless). Guards against noise in the emitted output for trivial atoms."
    (let [ast (objc-program :classes [{:node :objc-class
                                       :name "Trivial"
                                       :superclass "NSObject"
                                       :phase-constants []
                                       :data-fields []
                                       :properties [{:name "phase" :c-type "NSString *" :attrs []}]
                                       :init-params []
                                       :init-body []
                                       :methods []}])
          s   (emit/emit ast)]
      (is (not (str/includes? s "Trivial_State"))
          "no state typedef for a data-less atom"))))

(deftest f33-l2a-atom-state-typedef-splices-block-name-inside-carat
  (testing "F33 L2.a — ObjC block-typed data fields (`Block` in cxc source lowers to `void (^)(void)` c-type) need the field name spliced INSIDE the `(^…)`, mirroring `@property`'s handling. Otherwise the struct field would be malformed: `void (^)(void) _cb;` is a C syntax error, `void (^_cb)(void);` is legal."
    (let [ast (objc-program :classes [{:node :objc-class
                                       :name "CxcMain"
                                       :superclass "NSObject"
                                       :phase-constants []
                                       :data-fields [{:name "cb" :c-type "void (^)(void)"}]
                                       :properties [{:name "cb" :c-type "void (^)(void)" :attrs []}]
                                       :init-params []
                                       :init-body []
                                       :methods []}])
          s   (emit/emit ast)]
      (is (str/includes? s "void (^_cb)(void);")
          "block-typed field: name spliced inside (^…), semicolon at end")
      (is (not (str/includes? s "void (^)(void) _cb"))
          "malformed C shape (name after the closing paren) NOT emitted"))))

;; ---------------------------------------------------------------------------
;; F32 L2 — shutdown drain. Under future concurrent mode (F32 L1 flips
;; atom queues to the global pool), exit(0) can race with pool blocks
;; that a departing atom's `-> end do:` fired via cxc_send_async. The
;; barrier drain fires only when !CXC_SINGLE_MAIN_QUEUE; under Layer 4
;; single-queue mode (default) it's guarded out — the sync-cascade F31/
;; F35 L5-L7 already covers the ordering, and no blocks live on the
;; global pool to drain.
;; ---------------------------------------------------------------------------

(deftest f32-l2-shutdown-drain-emits-guarded-barrier
  (testing "F32 L2 — cxc_shutdown carries a dispatch_barrier_sync on the global concurrent queue, guarded on !CXC_SINGLE_MAIN_QUEUE so it's a no-op under Layer 4 single-queue mode but fires the drain when F32 L1 flips atom queues to global."
    (let [ast (objc-program :needs-runtime? true)
          s   (emit/emit ast)]
      (is (str/includes? s "static inline void cxc_shutdown(void) {")
          "cxc_shutdown fn emitted from runtime helpers block")
      (is (str/includes? s "#if !CXC_SINGLE_MAIN_QUEUE")
          "guard opens before the barrier drain")
      (is (str/includes? s "dispatch_barrier_sync(dispatch_get_global_queue(QOS_CLASS_DEFAULT, 0), ^{});")
          "barrier drain on the global concurrent queue"))))

;; ---------------------------------------------------------------------------
;; F32 L3 — runtime `|>` cycle detector. Per-thread NSMutableSet tracks
;; atoms currently in the sync-send path on this thread. Re-entry (a
;; nested `|> A.foo()` while A is already awaiting) panics with a
;; targeted message before the underlying dispatch_sync would deadlock
;; (concurrent mode) or the recursion would blow the stack (single-
;; queue mode). Fires on BOTH modes for uniform behavior; complements
;; the F31 L3 compile-time cycle warning.
;; ---------------------------------------------------------------------------

(deftest f32-l3-runtime-cycle-detector-emits-in-cxc-wait-for-processing
  (testing "F32 L3 — cxc_wait_for_processing carries the per-thread sending-set push/pop with re-entry panic. Detector is unguarded (fires under both single-queue and concurrent modes)."
    (let [ast (objc-program :needs-runtime? true)
          s   (emit/emit ast)]
      (is (str/includes? s "static inline NSException *cxc_wait_for_processing(id target, const char *msg_name, void (^block)(void))")
          "cxc_wait_for_processing signature returns NSException* (Q1 2026-08-26: F48 re-throws; sync helper captures on sender's frame and returns to caller for `or:` arm dispatch)")
      (is (str/includes? s "NSMutableSet *__sending = __td[@\"_cxc_sending_to\"];")
          "per-thread sending set stored in -threadDictionary under `_cxc_sending_to` key")
      (is (str/includes? s "if ([__sending containsObject:__key])")
          "cycle check via containsObject on NSValue-wrapped target pointer")
      (is (str/includes? s "cxc: `|>` cycle:")
          "panic diagnostic mentions `|>` cycle")
      (is (str/includes? s "[__sending addObject:__key];")
          "push on entry")
      (is (str/includes? s "[__sending removeObject:__key];")
          "pop on exit (@finally)")
      (is (str/includes? s "@try {")
          "push/pop wrapped in try/finally so panic paths still pop"))))

(deftest f32-l3-runtime-cycle-detector-preserves-mode-dispatch
  (testing "F32 L3 — the underlying single-queue vs concurrent dispatch is preserved inside the try block. Detector wraps but doesn't replace the mode-dispatch."
    (let [ast (objc-program :needs-runtime? true)
          s   (emit/emit ast)]
      (is (str/includes? s "#if CXC_SINGLE_MAIN_QUEUE")
          "single-queue guard still emitted")
      (is (str/includes? s "__wrapped();")
          "single-queue direct block invocation preserved (Q1: block wrapped in @try/@catch to capture on sender's frame; `__wrapped` is the capturing wrapper)")
      (is (str/includes? s "dispatch_sync([(id<CXCAtom>)target own_queue], __wrapped);")
          "concurrent-mode dispatch_sync preserved (Q1: dispatched wrapper captures across queue boundary — no bare exception ballistics under F32)"))))

;; ---------------------------------------------------------------------------
;; F32 L1 — atom own_queue target selection. Under CXC_SINGLE_MAIN_QUEUE=1
;; (Layer 4 default) every atom's queue targets main — deterministic single-
;; threaded behavior, unchanged from Layer 4. Under CXC_SINGLE_MAIN_QUEUE=0
;; (F32 concurrent mode) non-main atoms target the global concurrent pool at
;; QOS_CLASS_DEFAULT; the CxcMain atom stays main-targeted so dispatch_main()
;; still drives its blocks. Landing is forward-compatible; concurrent target
;; selection activates only when the runtime flag is redefined.
;; ---------------------------------------------------------------------------

(deftest f32-l1-queue-init-emits-guarded-target-selection
  (testing "F32 L1 — :queue-init emits the queue creation + preprocessor-guarded target selection. Single-queue branch keeps the existing main retarget; concurrent branch runtime-checks the class name and picks main-queue for CxcMain vs global concurrent pool for everyone else."
    (let [ast (objc-program :classes [{:node :objc-class
                                       :name "Counter"
                                       :superclass "NSObject"
                                       :phase-constants []
                                       :data-fields []
                                       :properties [{:name "own_queue" :c-type "dispatch_queue_t" :attrs ["strong"]}]
                                       :init-params []
                                       :init-body [{:node :queue-init :ivar "_own_queue"}]
                                       :methods []}])
          s   (emit/emit ast)]
      (is (str/includes? s "_own_queue = dispatch_queue_create([cxc_qlabel UTF8String], DISPATCH_QUEUE_SERIAL);")
          "queue is always created serial (spec §1.11 per-atom serial invariant)")
      (is (str/includes? s "#if CXC_SINGLE_MAIN_QUEUE")
          "single-queue guard opens the target-selection block")
      (is (str/includes? s "dispatch_set_target_queue(_own_queue, dispatch_get_main_queue());")
          "single-queue branch retargets to main — Layer 4 behavior preserved")
      (is (str/includes? s "#else")
          "concurrent branch present")
      (is (str/includes? s "[NSStringFromClass([self class]) isEqualToString:@\"CxcMain\"]")
          "concurrent branch runtime-checks whether this atom is the main atom")
      (is (str/includes? s "dispatch_get_global_queue(QOS_CLASS_DEFAULT, 0)")
          "non-main atoms target the global concurrent pool at default QoS")
      (is (str/includes? s "dispatch_set_target_queue(_own_queue, __cxc_qtarget);")
          "concurrent branch retargets to the runtime-selected queue")
      (is (str/includes? s "#endif")
          "guard closes"))))

(deftest f15-l2c-iii-a-named-tuple-typedef-block-placement
  (testing "F15 L2.c.iii.a — the emit renders the program's `:named-tuple-typedefs` string between structs and function prototypes. Programs that don't set the field (today: all programs — L2.c.iii.b wires it up later) leave the block absent, so the emit is byte-identical to pre-L2.c.iii.a. Programs that DO set it see the typedef block inserted at the correct C-level position (after structs, before functions that might reference them)."
    (let [ast (objc-program
               :named-tuple-typedefs (str "typedef struct {\n"
                                          "    int64_t x;\n"
                                          "    int64_t y;\n"
                                          "} _Cxc_NT_x_Int_y_Int;"))
          s   (emit/emit ast)]
      (is (str/includes? s "typedef struct {\n    int64_t x;\n    int64_t y;\n} _Cxc_NT_x_Int_y_Int;")
          "the typedef block appears in the emit"))))

(deftest f15-l2c-iii-a-absent-field-emits-no-block
  (testing "F15 L2.c.iii.a — when the program AST doesn't set `:named-tuple-typedefs`, the emit produces zero named-tuple output. Backward-compat guarantee: existing programs (which never set the field) see byte-identical emit."
    (let [ast (objc-program)
          s   (emit/emit ast)]
      (is (not (str/includes? s "_Cxc_NT_"))
          "no named-tuple typedef surfaces when the field is absent"))))

(deftest f32-l4a-cxcatomstate-wrapper-emits-guarded
  (testing "F32 L4.a — the `_CxcAtomState` ARC wrapper class is emitted in the runtime helpers under a `#if !CXC_SINGLE_MAIN_QUEUE` guard. Under Layer 4 default the whole block preprocessor-guards out (zero cost); under concurrent mode the class is available for L4.b's per-atom `_state` ivar to reference. Wrapper carries a raw `void *state` pointer and a `size_t size`; `-dealloc` frees the underlying malloc'd struct so ARC handles cross-reader lifetime (old wrapper releases when no in-flight reader retains). Dead code today: nothing references `_CxcAtomState` yet."
    (let [ast (objc-program :needs-runtime? true)
          s   (emit/emit ast)
          ;; Scope the block to the wrapper class alone — the trailing
          ;; L4.b.α helpers (`_cxc_state_load` / `_cxc_state_commit`)
          ;; extend the same guarded region; L4.b's own test covers
          ;; that half.
          i   (str/index-of s "@interface _CxcAtomState")
          end (str/index-of s "@end" (str/index-of s "@implementation _CxcAtomState" i))
          block (subs s i (+ end (count "@end")))]
      (is (str/includes? s "#if !CXC_SINGLE_MAIN_QUEUE")
          "wrapper region opens under !CXC_SINGLE_MAIN_QUEUE guard")
      (is (str/includes? block "@property (nonatomic, assign) void *state;")
          "wrapper carries the raw state pointer")
      (is (str/includes? block "@property (nonatomic, assign) size_t size;")
          "wrapper carries the struct size (for L4.c commit memcpy)")
      (is (str/includes? block "- (void)dealloc {")
          "dealloc is implemented so ARC frees the malloc'd buffer")
      (is (str/includes? block "if (_state) { free(_state); _state = NULL; }")
          "dealloc frees underlying buffer and nils the pointer"))))

(deftest f32-l4d-beta-beta-cross-atom-field-read-routes-through-state
  (testing "F32 L4.d.β.β — a `:field` node carrying `:cross-atom-cls-name` emits guarded C: under `!CXC_SINGLE_MAIN_QUEUE` it routes through `_cxc_atom_state_ptr` for an acquire-ordered atomic load + pointer projection; under the default preprocessor flag it stays on the ObjC property access path (byte-identical to pre-L4.d.β.β). L4.d.β.α's initial-state-commit guarantees `_state` is populated on the first read."
    (let [node {:node :field
                :target {:node :name :sym "counter"}
                :field "n"
                :cross-atom-cls-name "Counter"}
          s (#'cxc.emit/emit-expr node)]
      (is (str/includes? s "#if !CXC_SINGLE_MAIN_QUEUE")
          "guarded region opens")
      (is (str/includes? s "((Counter_State *)_cxc_atom_state_ptr(&counter->_state))->_n")
          "under concurrent mode routes through _cxc_atom_state_ptr")
      (is (str/includes? s "#else\ncounter.n")
          "under default flag stays on ObjC property access path")
      (is (str/includes? s "#endif")
          "guarded region closes"))))

(deftest f32-l4d-beta-beta-self-field-read-stays-on-ivar-path
  (testing "F32 L4.d.β.β — `self.field` reads (source `:self` node) do NOT get the `:cross-atom-cls-name` marker; they stay on the ObjC property access path even at emit time. Rationale: F33 L2 snapshot discipline handles intra-transition consistency for self, and self writes go directly to ivars during commit."
    (let [node {:node :field
                :target {:node :name :sym "self"}
                :field "n"}
          s (#'cxc.emit/emit-expr node)]
      (is (= "self.n" s)
          "self-field access emits as plain ObjC property syntax")
      (is (not (str/includes? s "CXC_SINGLE_MAIN_QUEUE"))
          "no guarded routing for self-reads"))))

(deftest f32-l4d-beta-alpha-initial-state-commit-emits-guarded
  (testing "F32 L4.d.β.α — `:initial-state-commit` emits a `!CXC_SINGLE_MAIN_QUEUE`-guarded compound-literal + `_cxc_state_commit` to seed the concurrent-mode `_state` slot from freshly-populated ivars at the end of `cxc_stateInit`. Under the default preprocessor flag the whole block guards out (byte-identical modulo the `#if …#endif` markers). Under concurrent mode this seed guarantees the first cross-atom reader sees a populated `_state` — L4.d.β.β's guarded read path depends on this."
    (let [node {:node :initial-state-commit
                :class-name "Counter"
                :data-fields [{:name "n"} {:name "phase"}]}
          s (#'cxc.emit/emit-stmt node)]
      (is (str/includes? s "#if !CXC_SINGLE_MAIN_QUEUE")
          "commit is preprocessor-guarded to concurrent mode")
      (is (str/includes? s "Counter_State __cxc_init = { ._n = _n, ._phase = _phase };")
          "compound literal populates every data-field from its ivar")
      (is (str/includes? s "_cxc_state_commit(&_state, &__cxc_init, sizeof(Counter_State));")
          "commit references the atom's `<Cls>_State` typedef")
      (is (str/includes? s "#endif")
          "guard closes"))))

(deftest f32-l4d-beta-alpha-initial-state-commit-uses-class-name-not-atom-name
  (testing "F32 L4.d.β.α + L4.c fix — the state-struct typedef name is the ObjC class name (`CxcMain` for `def main`), not the raw atom name. Both `:initial-state-commit` and `:commit-next-state` prefer `:class-name` on the node, falling back to `:atom-name` for older shapes. Verifies the fix for `sizeof(main_State)` bug that would surface only under concurrent mode."
    (let [initial-node {:node :initial-state-commit
                        :atom-name "main"
                        :class-name "CxcMain"
                        :data-fields [{:name "console"}]}
          commit-node  {:node :commit-next-state
                        :atom-name "main"
                        :class-name "CxcMain"
                        :data-fields [{:name "console"}]}]
      (is (str/includes? (#'cxc.emit/emit-stmt initial-node)
                         "CxcMain_State __cxc_init")
          "initial-state-commit uses class name for main atom")
      (is (str/includes? (#'cxc.emit/emit-stmt initial-node)
                         "sizeof(CxcMain_State)")
          "initial-state-commit sizes against class-name state struct")
      (is (str/includes? (#'cxc.emit/emit-stmt commit-node)
                         "sizeof(CxcMain_State)")
          "commit-next-state sizes against class-name state struct too"))))

(deftest f32-l4d-alpha-atom-state-ptr-helper-emits-guarded
  (testing "F32 L4.d.α — `_cxc_atom_state_ptr(_Atomic id *slot)` runtime helper is emitted inside the same `!CXC_SINGLE_MAIN_QUEUE` region as the L4.a wrapper + L4.b.α helpers. It projects the ARC wrapper returned by `_cxc_state_load` down to the underlying `<Atom>_State *` buffer with a nil-safe guard: pre-first-commit reads return NULL rather than dereferencing a nil-messaged wrapper. Callers cast the `void *` result to the atom's own `<Atom>_State *`. Dead code today — L4.d.β wires cross-atom `.field` reads to route through this helper."
    (let [ast (objc-program :needs-runtime? true)
          s   (emit/emit ast)]
      (is (str/includes? s "static inline void *_cxc_atom_state_ptr(_Atomic id *slot)")
          "helper is declared with the expected signature")
      (is (str/includes? s "_CxcAtomState *w = _cxc_state_load(slot);")
          "delegates to _cxc_state_load for the atomic-load step")
      (is (str/includes? s "return w ? w.state : NULL;")
          "nil-safe projection so pre-first-commit reads yield NULL")
      ;; Guard check — helper sits between the L4.b.α helpers and the
      ;; matching #endif (same guarded region).
      (let [guard-start (str/index-of s "#if !CXC_SINGLE_MAIN_QUEUE\n#include <stdatomic.h>")
            helper-idx  (str/index-of s "_cxc_atom_state_ptr" guard-start)
            endif-idx   (str/index-of s "#endif" helper-idx)]
        (is (some? guard-start))
        (is (< guard-start helper-idx endif-idx)
            "helper sits between the opening guard and its #endif")))))

(deftest f32-l4e-beta-commit-next-state-partitions-ivar-and-state-commit
  (testing "F32 L4.e.β terminal shape — `:commit-next-state` emits per-field ivar writes and the `_cxc_state_commit` call as MUTUALLY-EXCLUSIVE branches on `CXC_SINGLE_MAIN_QUEUE` (was dual-write under L4.c). Under the default preprocessor flag (`CXC_SINGLE_MAIN_QUEUE=1`) only the per-field ivar writes fire — byte-identical to F33 L3.b modulo the `#if …#endif` markers. Under concurrent mode (`CXC_SINGLE_MAIN_QUEUE=0`) only `_cxc_state_commit(&_state, &__cxc_next, sizeof(<Cls>_State))` fires; the ivars go stale but no reader touches them (L4.d.β.β + L4.e.β.1/.2.α/.3 flipped every read path to route via `_state` snapshots). Slot-setter fields (subscription lifecycle) are excluded upstream by the lower site's `field-needs-slot-setter?` filter."
    (let [commit-node {:node :commit-next-state
                       :atom-name "Counter"
                       :data-fields [{:name "n"}]}
          s (#'cxc.emit/emit-stmt commit-node)]
      (is (str/includes? s "#if CXC_SINGLE_MAIN_QUEUE\n")
          "single-queue branch opens the emit")
      (is (str/includes? s "_n = __cxc_next._n;")
          "per-field ivar assignment fires in the single-queue path (may be preceded by a CXC_TRACE_ENABLED field_write emit)")
      (is (str/includes? s "#else\n_cxc_state_commit(&_state, &__cxc_next, sizeof(Counter_State));\n#endif")
          "state-commit fires in the #else branch under concurrent mode with the atom's state-struct size")
      (is (< (str/index-of s "_n = __cxc_next._n;")
             (str/index-of s "_cxc_state_commit"))
          "ivar assignments precede the state-commit textually (guard branches are mutually exclusive at preprocess time)")
      (is (not (str/includes? s "#if !CXC_SINGLE_MAIN_QUEUE\n_cxc_state_commit"))
          "L4.c dual-write shape (state-commit under !CXC_SINGLE_MAIN_QUEUE AFTER unguarded ivar writes) is retired"))))

(deftest f32-l4b-beta-atom-class-emits-guarded-state-ivar
  (testing "F32 L4.b.β — every class emitted through `emit-interface` carries a `_Atomic id _state` ivar in an ivars block guarded on `!CXC_SINGLE_MAIN_QUEUE`. Under the default preprocessor flag the block resolves to `{ }` (empty ivars — identical shape to pre-L4.b.β classes, since ObjC auto-synthesizes ivars for @properties). Under concurrent mode, the ivar is present so L4.c can `_cxc_state_commit(&_state, ...)` and L4.d can `_cxc_state_load(&_state)`. The block is dead code today — no reader or writer references it."
    (let [ast (objc-program :needs-runtime? true
                            :classes [{:name "Foo"
                                       :superclass "NSObject <CXCAtom>"
                                       :properties []
                                       :init-params []
                                       :methods []}])
          s   (emit/emit ast)
          i   (str/index-of s "@interface Foo")
          e   (str/index-of s "@end" i)
          block (subs s i e)]
      (is (str/includes? block "{\n#if !CXC_SINGLE_MAIN_QUEUE\n    _Atomic id _state;\n#endif\n}")
          "ivars block declares _state under the concurrent-mode guard")
      (is (str/includes? block "@interface Foo : NSObject <CXCAtom>\n{")
          "the ivars block appears immediately after the class declaration"))))

(deftest f32-l4b-alpha-state-load-commit-helpers-emit-guarded
  (testing "F32 L4.b.α — `_cxc_state_load` and `_cxc_state_commit` runtime helpers ship in the same `!CXC_SINGLE_MAIN_QUEUE` region as the L4.a wrapper. Load does an acquire-ordered atomic load; commit wraps a fresh copy of the caller-owned bag (memcpy'd into a malloc'd buffer so ARC's dealloc reclaims it) and release-ordered atomic-exchanges it into the slot, so the previous wrapper's refcount drops when no reader retains. `stdatomic.h` pulls in under the same guard so default builds don't need the C11 atomic header. Dead code today — L4.c wires the commit and L4.d wires the load."
    (let [ast (objc-program :needs-runtime? true)
          s   (emit/emit ast)]
      (is (str/includes? s "#include <stdatomic.h>")
          "stdatomic.h is pulled in for the atomic primitives")
      (is (str/includes? s "static inline _CxcAtomState *_cxc_state_load(_Atomic id *slot)")
          "state-load helper is declared with the expected signature")
      (is (str/includes? s "atomic_load_explicit(")
          "load uses acquire-ordered atomic_load_explicit")
      (is (str/includes? s "memory_order_acquire")
          "load is acquire-ordered")
      (is (str/includes? s "static inline void _cxc_state_commit(_Atomic id *slot, const void *src, size_t size)")
          "state-commit helper is declared with the expected signature")
      (is (str/includes? s "memcpy(buf, src, size);")
          "commit memcpy's the caller-owned bag into a heap buffer")
      (is (str/includes? s "atomic_exchange_explicit(")
          "commit atomically swaps in the fresh wrapper and returns the previous")
      (is (str/includes? s "memory_order_release")
          "commit is release-ordered")
      (is (str/includes? s "__bridge_transfer")
          "the exchanged-out previous wrapper is transferred into ARC for release")
      ;; Guard scope check: helpers appear between #if !CXC_SINGLE_MAIN_QUEUE
      ;; and its matching #endif — verified by proximity to _CxcAtomState
      ;; (which the L4.a test already confirms is guard-scoped).
      (let [guard-start (str/index-of s "#if !CXC_SINGLE_MAIN_QUEUE\n#include <stdatomic.h>")
            load-idx    (str/index-of s "_cxc_state_load" guard-start)
            commit-idx  (str/index-of s "_cxc_state_commit" guard-start)
            endif-idx   (str/index-of s "#endif" commit-idx)]
        (is (some? guard-start)
            "the guarded region opens with the stdatomic.h include")
        (is (< guard-start load-idx endif-idx)
            "the load helper sits between the opening guard and its #endif")
        (is (< guard-start commit-idx endif-idx)
            "the commit helper sits between the opening guard and its #endif")))))

(deftest f32-l5-cxcstream-init-emits-guarded-main-target
  (testing "F32 L5 — CxcStream's -init retargets its own_queue to main only under CXC_SINGLE_MAIN_QUEUE. Under concurrent mode the stream inherits libdispatch's default target (default-QoS global pool) so fan-out doesn't bottleneck through main. Queue stays SERIAL either way; subscriber delivery via cxc_send_async still respects each subscriber's own_queue."
    (let [ast (objc-program :needs-runtime? true)
          s   (emit/emit ast)
          i   (str/index-of s "@implementation CxcStream")
          end (str/index-of s "@end" i)
          impl (subs s i end)]
      (is (str/includes? impl "_own_queue = dispatch_queue_create(\"cxc.stream\", DISPATCH_QUEUE_SERIAL);")
          "stream queue is always created serial")
      (is (str/includes? impl "#if CXC_SINGLE_MAIN_QUEUE")
          "main-target retarget is guarded")
      (is (str/includes? impl "dispatch_set_target_queue(_own_queue, dispatch_get_main_queue());")
          "single-queue branch keeps Layer 4 main-target behavior")
      (is (str/includes? impl "#endif")
          "guard closes"))))

;; ---------------------------------------------------------------------------
;; runtime_shape emit — 2026-09-27 landing.
;; emit-main dispatches on the :runtime-shape key of the program AST.
;; :dispatch-main (default) preserves the today shape; :main-runloop
;; substitutes [NSApp run] and pulls in Cocoa (added by lower, not
;; asserted here since the include list is upstream of emit).
;; ---------------------------------------------------------------------------

(deftest runtime-shape-dispatch-main-emits-dispatch-main
  (let [ast (assoc (hello-program-ast)
                   :needs-dispatch-loop? true
                   :runtime-shape        :dispatch-main)
        s   (emit/emit ast)]
    (is (str/includes? s "dispatch_main();")
        "default shape emits dispatch_main()")
    (is (not (str/includes? s "[NSApp run]"))
        "default shape does NOT emit NSApp run")))

(deftest runtime-shape-main-runloop-emits-nsapp-run
  (let [ast (assoc (hello-program-ast)
                   :needs-dispatch-loop? true
                   :runtime-shape        :main-runloop)
        s   (emit/emit ast)]
    (is (str/includes? s "[NSApplication sharedApplication];")
        "main-runloop primes NSApplication before running")
    (is (str/includes? s "[NSApp run];")
        "main-runloop tail is [NSApp run]")
    (is (not (str/includes? s "dispatch_main();"))
        "main-runloop replaces dispatch_main entirely")))

(deftest runtime-shape-default-preserves-today-behavior
  ;; Regression: an AST with no :runtime-shape key at all must emit
  ;; the today shape. This is what all existing tests + all existing
  ;; programs rely on.
  (let [ast (assoc (hello-program-ast) :needs-dispatch-loop? true)
        s   (emit/emit ast)]
    (is (str/includes? s "dispatch_main();"))
    (is (not (str/includes? s "[NSApp run]")))))

(deftest runtime-shape-main-runloop-with-no-async-still-runs-nsapp
  ;; :main-runloop overrides the "no async sends → no dispatch loop"
  ;; optimization. A window-owning program has no async sends until
  ;; user input arrives, but the run loop still has to be there for
  ;; the window to exist at all.
  (let [ast (assoc (hello-program-ast)
                   :needs-dispatch-loop? false
                   :runtime-shape        :main-runloop)
        s   (emit/emit ast)]
    (is (str/includes? s "[NSApp run];")
        ":main-runloop emits [NSApp run] even when :needs-dispatch-loop? is false")))

;; Shutdown gating under :main-runloop.
;;
;; cxc_shutdown() traditionally calls exit(0) via dispatch_group_notify
;; once the send group drains. Under [NSApp run] that race-terminates
;; AppKit before the window's delegate can drive the process lifecycle.
;; The fix: preprocessor-gate the exit(0) branch behind CXC_MAIN_RUNLOOP,
;; and emit the define at the top of the source when runtime shape is
;; :main-runloop. Under dispatch_main() nothing changes.
(deftest runtime-shape-main-runloop-defines-cxc-main-runloop
  (let [ast (objc-program :needs-runtime? true :runtime-shape :main-runloop)
        s   (emit/emit ast)]
    (is (str/includes? s "#define CXC_MAIN_RUNLOOP 1")
        ":main-runloop emits the CXC_MAIN_RUNLOOP define at file top")
    (is (str/includes? s "#if CXC_MAIN_RUNLOOP")
        "shutdown emit gates its exit path on CXC_MAIN_RUNLOOP")))

(deftest runtime-shape-dispatch-main-omits-cxc-main-runloop-define
  ;; Under :dispatch-main (default) the exit(0) branch is the intended
  ;; termination path — no define, so preprocessor picks the #else
  ;; branch of the gate.
  (let [ast (objc-program :needs-runtime? true)
        s   (emit/emit ast)]
    (is (not (str/includes? s "#define CXC_MAIN_RUNLOOP"))
        "default runtime shape does NOT emit CXC_MAIN_RUNLOOP define")
    (is (str/includes? s "exit(0);")
        "default runtime shape still emits the exit(0) shutdown body")))

(deftest hickey-cycle-283-teardown-ops-isolate-failures
  (testing "hickey-cycle-283 (2026-11-21) — round 2 finding #9 part B. Pre-cycle, `-transitionToEnd`'s body wrapped child-cascade, owned-resources-clear and parent-notify in a single outer @try/@catch (:end-catch-log-only). The first op to throw skipped every subsequent op — a crashing child teardown orphaned the parent-nil step, leaving a dangling slot reference on the parent. Fix: each of the three cleanup node types now carries its own @try/@catch that logs and continues. The outer catch stays as a defense-in-depth backstop."
    (let [ast (objc-program :body [{:node :end-cascade-child :slot-name "a"}
                                   {:node :end-cascade-child :slot-name "b"}
                                   {:node :owned-resources-clear}
                                   {:node :end-cascade-parent}])
          s   (emit/emit ast)]
      (is (str/includes? s "child slot a transitionToEnd threw")
          "slot `a` has its own catch")
      (is (str/includes? s "child slot b transitionToEnd threw")
          "slot `b` has its own catch — sibling faults don't share")
      (is (str/includes? s "owned-resources removeAllObjects threw")
          "owned-resources clear has its own catch")
      (is (str/includes? s "parent nilSlot:%@ threw")
          "parent nilSlot:sn has its own catch")
      ;; The outer :end-catch-log-only is NOT the containment for these ops;
      ;; it stays as a defense-in-depth backstop. The three inner catches
      ;; are what guarantee "continue cleanup after individual failures".
      (let [catches (count (re-seq #"@catch \(NSException \*e\)" s))]
        (is (>= catches 4)
            "four distinct per-op catches present in teardown emit")))))

(deftest hickey-cycle-282-phase-inspection-hops-onto-main-queue
  (testing "hickey-cycle-282 (2026-11-21) — round 2 finding #8 part B. Phase inspection ran KVC on the socket thread while holding `_cxc_atoms_lock`. Same partial-state hazard as cycle 281; additionally, routing the phase read through main required releasing the registry lock first — otherwise the dispatch_sync hits a deadlock cycle with atom register/unregister on main. Fix: `_cxc_repl_atom_phase` hops onto main via dispatch_sync; `_cxc_repl_op_atoms` splits into snapshot-under-lock + phase-fetch-after-release so the caller invariant holds."
    (let [ast (objc-program :needs-runtime? true)
          s   (emit/emit ast)
          phase-start (str/index-of s "_cxc_repl_atom_phase(id self)")
          phase-fn (subs s phase-start (+ phase-start 800))
          atoms-start (str/index-of s "_cxc_repl_op_atoms(void)")
          atoms-fn (subs s atoms-start (+ atoms-start 2000))]
      (is (str/includes? phase-fn "dispatch_sync(dispatch_get_main_queue()")
          "phase inspection hops onto main queue")
      (is (str/includes? phase-fn "__block NSString *result")
          "__block carries phase string back to the socket thread")
      (is (str/includes? atoms-fn "NSMutableArray *snapshot")
          "atoms-list walk snapshots entries under the lock")
      (let [snap-end (str/index-of atoms-fn "[_cxc_atoms_lock unlock];")
            after-unlock (subs atoms-fn snap-end)]
        (is (str/includes? after-unlock "_cxc_repl_atom_phase(live)")
            "phase fetch happens AFTER the registry lock is released (deadlock-free)")))))

(deftest hickey-cycle-281-repl-read-hops-onto-main-queue
  (testing "hickey-cycle-281 (2026-11-21) — round 2 finding #8 part A. Pre-cycle, `_cxc_repl_op_read` called `-valueForKey:` on the socket thread directly. Under CXC_SINGLE_MAIN_QUEUE the atom's work runs on main; a socket-thread KVC read could land mid-transition and observe partially-applied state. The registry lock protects liveness, not coherence. Fix: wrap the read in `dispatch_sync(dispatch_get_main_queue(), ^{ … })` so the KVC call lands on the owner's queue. Lookup already releases `_cxc_atoms_lock` before we hop, so no lock-ordering deadlock. Phase inspection (reads under the registry lock) is still raw and deferred to a follow-on cycle."
    (let [ast (objc-program :needs-runtime? true)
          s   (emit/emit ast)]
      (is (str/includes? s "_cxc_repl_op_read")
          "runtime emit still surfaces the REPL read op")
      (let [read-fn (subs s
                          (str/index-of s "_cxc_repl_op_read(NSArray")
                          (+ (str/index-of s "_cxc_repl_op_read(NSArray") 1200))]
        (is (str/includes? read-fn "dispatch_sync(dispatch_get_main_queue()")
            "KVC read hops onto main queue (the atom's own queue under single-queue mode)")
        (is (str/includes? read-fn "__block NSString *result")
            "__block capture carries the serialized value back to the socket thread")
        (is (not (re-find #"NSString \*_cxc_repl_op_read[^}]*valueForKey:parts\[1\]" read-fn))
            "old socket-thread-direct KVC call is gone")))))

(deftest hickey-cycle-280-runtime-helpers-resolve-at-emit-time
  (testing "hickey-cycle-280 (2026-11-21) — round 2 finding #3. Pre-cycle, `cxc-runtime-helpers` was a top-level `def` whose string body contained six `(if (linux?) …)` branches; the other two `linux?` sites (emit.clj:420, 934) ran during emission. Two lifetimes for one backend decision. Fix: converted the `def` → `defn` so every `linux?` resolves per-compile. Lock the fix by redef'ing `linux?` and checking the helper text flips its ownership qualifier. Under the old `def` form this assertion would fail because the string was frozen at ns-load."
    (let [mac-out   (with-redefs [cxc.emit/linux? (constantly false)]
                      (#'cxc.emit/cxc-runtime-helpers))
          linux-out (with-redefs [cxc.emit/linux? (constantly true)]
                      (#'cxc.emit/cxc-runtime-helpers))]
      (is (str/includes? mac-out "(nonatomic, strong) dispatch_queue_t own_queue")
          "macOS form keeps the strong ARC dispatch_queue_t ownership")
      (is (str/includes? linux-out "(nonatomic, assign) dispatch_queue_t own_queue")
          "Linux form flips to assign (manual dispatch_retain/release)")
      (is (not= mac-out linux-out)
          "helpers must differ between hosts — if they match the backend seam is dead"))))

(deftest no-repl-flag-drops-repl-substrate
  (testing "`:no-repl? true` on the program map elides the REPL stub,
            the reflection + restart-menu tables, the per-atom register
            / unregister calls, and the `_cxc_repl_start()` bootstrap
            in main. The chaos-rate symbol flips from extern to a
            file-static zero so `cxc_send_async` still compiles."
    (let [cls  {:node :class :name "Counter"
                :selector-type :atom
                :fields []
                :methods [{:node :method :selector "init" :body []}
                          {:node :method :selector "transitionToEnd" :body []}]}
          prog {:node     :objc-program
                :includes []
                :structs  []
                :classes  [cls]
                :needs-runtime? true
                :main     {:body []}}
          with-repl    (emit/emit prog)
          without-repl (emit/emit (assoc prog :no-repl? true))]
      (is (str/includes? with-repl "_cxc_repl_start();")
          "default build calls _cxc_repl_start in main")
      (is (not (str/includes? without-repl "_cxc_repl_start();"))
          "no-repl build drops the _cxc_repl_start call-site")
      (is (str/includes? with-repl "_cxc_atom_register(self,")
          "default build registers atoms with the REPL registry")
      (is (not (str/includes? without-repl "_cxc_atom_register(self,"))
          "no-repl build drops the per-atom register call")
      (is (not (str/includes? without-repl "_cxc_atom_unregister(self)"))
          "no-repl build drops the per-atom unregister call")
      (is (str/includes? with-repl "static NSString *_cxc_repl_op_atoms")
          "default build emits the REPL op functions")
      (is (not (str/includes? without-repl "_cxc_repl_op_atoms"))
          "no-repl build elides the REPL op table")
      (is (not (str/includes? without-repl "_cxc_reflection_class_names"))
          "no-repl build elides the reflection lookup functions")
      (is (str/includes? without-repl "static _Atomic(double) _cxc_chaos_drop_rate = 0.0;")
          "no-repl build defines chaos-rate locally so cxc_send_async still links"))))

(deftest effect-confinement-tls-and-check-wiring
  (testing "the default build defines the _cxc_originating_atom TLS,
            the _cxc_restore_orig cleanup, and the _cxc_effect_check
            helper. Every ObjC method body opens with the save +
            conditional-set prologue so the TLS unwinds on scope exit
            (including @throw)."
    (let [cls  {:node :class :name "Counter"
                :selector-type :atom
                :fields []
                :methods [{:node :method :selector "init" :body []}
                          {:node :method :selector "transitionToEnd" :body []}]}
          prog {:node     :objc-program
                :includes []
                :structs  []
                :classes  [cls]
                :needs-runtime? true
                :main     {:body []}}
          out  (emit/emit prog)]
      (is (str/includes? out "_Thread_local void *_cxc_originating_atom = NULL;")
          "runtime helpers declare the thread-local originating-atom pointer")
      (is (str/includes? out "static inline void _cxc_restore_orig(void **saved)")
          "cleanup helper restores on scope exit")
      (is (str/includes? out "static inline void _cxc_effect_check(const char *sym)")
          "effect-check helper warns + traces on capability calls")
      (is (str/includes? out "CXC_TRACE(\"cap_call\"")
          "effect check emits a cap_call trace event")
      (is (str/includes? out "getenv(\"CXC_EFFECT_STRICT\")")
          "effect check honours the strict-mode gate")
      (is (str/includes? out "__cxc_orig_prev __attribute__((cleanup(_cxc_restore_orig)))")
          "method bodies open with the cleanup-attribute save")
      (is (str/includes? out "if (_cxc_originating_atom == NULL) _cxc_originating_atom = (__bridge void *)self;")
          "method bodies conditionally write self as the originating atom"))))

(deftest pause-on-raise-trace-control-wiring
  (testing "default build defines the pause-on-raise substrate: the
            global flag, the paused-atom set, the F48 pause helper,
            and the three REPL ops. --no-repl drops the whole surface."
    (let [cls  {:node :class :name "Counter"
                :selector-type :atom
                :fields []
                :methods [{:node :method :selector "init" :body []}
                          {:node :method :selector "transitionToEnd" :body []}]}
          prog {:node     :objc-program
                :includes []
                :structs  []
                :classes  [cls]
                :needs-runtime? true
                :main     {:body []}}
          with-repl    (emit/emit prog)
          without-repl (emit/emit (assoc prog :no-repl? true))]
      (is (str/includes? with-repl "_Atomic int _cxc_pause_on_raise")
          "default build declares the pause-on-raise flag")
      (is (str/includes? with-repl "static NSMutableSet *_cxc_atoms_paused")
          "default build declares the paused-atom set")
      (is (str/includes? with-repl "static int _cxc_atom_pause_from_catch")
          "default build defines the F48 pause helper")
      (is (str/includes? with-repl "_cxc_repl_op_set_pause_on_raise")
          "default build defines the set_pause_on_raise op")
      (is (str/includes? with-repl "_cxc_repl_op_pause")
          "default build defines the pause op")
      (is (str/includes? with-repl "_cxc_repl_op_resume")
          "default build defines the resume op")
      (is (not (str/includes? without-repl "_cxc_atom_pause_from_catch"))
          "no-repl build drops the F48 pause helper")
      (is (not (str/includes? without-repl "_cxc_pause_on_raise"))
          "no-repl build drops the pause-on-raise flag")
      (is (not (str/includes? without-repl "_cxc_atoms_paused"))
          "no-repl build drops the paused-atom set"))))
