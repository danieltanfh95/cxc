(ns cxc.emit
  "Emit ObjC/C source from the ObjC AST produced by cxc.lower.

   Output is a single `.m` string per :objc-program. Grown feature by
   feature alongside the lower pass."
  (:require [clojure.string :as str]
            [clojure.walk :as walk]
            [cxc.diagnostics :as diag]
            [cxc.mangle :refer [c-safe-id]]))

(set! *warn-on-reflection* true)

(declare emit-stmt indent-lines emit-body)

(def ^:dynamic *no-repl?*
  "When true, emit skips the REPL substrate (reflection table, restart
   table, repl-stub block, _cxc_repl_start() call-site) and the per-
   atom _cxc_atom_register / _cxc_atom_unregister calls. Bound by the
   top-level `emit` fn from `(:no-repl? prog)`."
  false)

;; ---------------------------------------------------------------------------
;; Host OS detection for conditional emit
;; ---------------------------------------------------------------------------
;; 2026-10-04 — Linux cloud port. `OS_OBJECT_USE_OBJC=1` makes
;; `dispatch_queue_t`/`dispatch_source_t` Objective-C objects under GNUstep's
;; libobjc2 + swift-corelibs-libdispatch, but libdispatch does NOT register
;; dispatch classes with `objc_class_flag_fast_arc`, so libobjc2's `retain()`
;; falls through to `ManualRetainReleaseMessage(obj, retain, ...)` which
;; msgSends on a dtable that was never laid out for the retain selector and
;; segfaults on garbage memory. The fix is to mark dispatch-typed properties
;; `(nonatomic, assign)` and manage lifetime via explicit `dispatch_retain` /
;; `dispatch_release` instead of letting ARC do it. This flag gates those
;; substitutions so cards.m on macOS stays byte-identical. build.clj also
;; sets -DOS_OBJECT_USE_OBJC=0 on Linux so the plain-C fallback kicks in and
;; dispatch_release expands to a C function rather than [obj release].
(defn- linux? []
  (let [os-name (System/getProperty "os.name")]
    (and os-name (.startsWith (.toLowerCase os-name) "linux"))))

;; ---------------------------------------------------------------------------
;; Expression emission
;; ---------------------------------------------------------------------------

(defn- recovery-arm-chain
  "Compile a vector of `or:`-style recovery arms into a
   `[chain fallthrough]` pair for emission inside the outer
   `__cxc_reason`-dispatch block used by `:let-with-catch` and
   `:sync-send-with-recovery`. Arms with a nil pattern or a `:bind`
   pattern are catchalls (`{...}` at head, `else {...}` elsewhere);
   typed arms gate on `[__cxc_reason isKindOfClass:[<box> class]]`.
   `fallthrough` re-throws `__cxc_or_e` iff no arm is a catchall."
  [arms]
  (let [catchall? (some #(let [p (:pattern %)]
                           (or (nil? p) (= :bind (:kind p))))
                        arms)
        arm-blocks
        (map-indexed
         (fn [i arm]
           (let [pat  (:pattern arm)
                 body (str/join "\n" (map emit-stmt (:body arm)))
                 blk  (indent-lines 4 (if (str/blank? body) "(void)0;" body))
                 head (if (zero? i) "if " "else if ")]
             (cond
               (or (nil? pat) (= :bind (:kind pat)))
               (if (zero? i)
                 (str "{\n" blk "\n}")
                 (str "else {\n" blk "\n}"))

               :else
               (str head "([__cxc_reason isKindOfClass:["
                    (:box-name arm) " class]]) {\n"
                    blk "\n}"))))
         arms)
        chain       (str/join " " arm-blocks)
        fallthrough (if catchall? "" " else { @throw __cxc_or_e; }")]
    [chain fallthrough]))

(defn- rebind-send-recv-for-single-eval
  "Point a send-node's receiver slot at the `__cxc_recv` single-eval
   temp used by :c-on-nil-dispatch and :c-nonnil-return-guard.
   `:objc-msg` (arg-form call) carries `:recv`; `:field` (bare
   observable read) carries `:target`. Other shapes pass through."
  [send-node]
  (case (:node send-node)
    :objc-msg (assoc send-node :recv   {:node :name :sym "__cxc_recv"})
    :field    (assoc send-node :target {:node :name :sym "__cxc_recv"})
    send-node))

(defn- cond-envelope-guard-c
  "Lower a condition to its boolean-position C text. When `envelope?`
   the operand is `_Cxc_Optional_Bool` and the guard yields
   `.present && .value` via a single-eval stmt-expr bound to
   `local-name`; else the guard is the raw cond cast to `> 0`, which
   maps the nil sentinel (-1) to false for bool-mode conds while
   leaving 0/1-valued conds unchanged. Shared by :c-ternary /
   :c-while / :c-if-chain."
  [cond-c envelope? local-name]
  (if envelope?
    (str "({ __auto_type " local-name " = (" cond-c "); "
         local-name ".present && " local-name ".value; })")
    (str "((" cond-c ")) > 0")))

(defn- escape-c-string [s]
  ;; Minimal escaping: backslash, double-quote, newline, tab, return.
  ;; Enough for the current subset; extend as needed.
  (-> s
      (str/replace "\\" "\\\\")
      (str/replace "\"" "\\\"")
      (str/replace "\n" "\\n")
      (str/replace "\t" "\\t")
      (str/replace "\r" "\\r")))

(def ^:private int-c-types
  #{"int64_t" "int32_t" "int16_t" "int8_t"
    "uint64_t" "uint32_t" "uint16_t" "uint8_t"
    "int" "long" "short" "char" "_Bool" "BOOL"
    "long long" "unsigned int" "unsigned long"})

(defn- objc-pointer-c-type?
  "True when a C-type string refers to an ObjC object pointer:
   literal `id`, or any `*`-suffixed type. Used by trace helpers,
   tagged-enum forward decls, and the fanout pointer-shape check."
  [ct]
  (or (= "id" ct)
      (and (string? ct) (str/includes? ct "*"))))

(def ^:private cxc-reason-exception-name
  "NSException `name` carried by every `|:` raise. Three producer
   sites (`:raise-emit` expr/stmt and `:invariant-check` typed) and
   three consumer sites (`:let-with-catch`, `:sync-send-with-recovery`,
   `:end-catch-wrap`) share this literal; the def is the ABI contract."
  "CxcReason")

(def ^:private cxc-reason-userinfo-key
  "`userInfo` dictionary key for the reason-box payload carried by
   a `CxcReason` exception. Pairs with `cxc-reason-exception-name`."
  "reason")

(defn- boxed-reason-throw-body-c
  "Four-line C body that stderr-logs the failure label, boxes the
   constructed record into a `_Cxc_R_<T>` instance, then `@throw`s an
   NSException carrying the box on `userInfo[@\"reason\"]`. Shared
   by `:raise-emit` (expr + stmt forms) and `:invariant-check` (typed
   `|: cond as T(...)` failure arm). Always returns 4-space-indented
   lines; callers that need deeper nesting wrap with `indent-lines`."
  [box ctor-c label]
  (str "    fprintf(stderr, \"" (escape-c-string label) "\\n\");\n"
       "    " box " *__cxc_r = [[" box " alloc] init];\n"
       "    __cxc_r->value = " ctor-c ";\n"
       "    @throw [NSException exceptionWithName:@\""
       cxc-reason-exception-name "\" reason:@\""
       (escape-c-string label)
       "\" userInfo:@{@\"" cxc-reason-userinfo-key "\": __cxc_r}];\n"))

(defn- extract-and-synth-uncaught-reason-c
  "Extract `__cxc_reason` from `<exc-var>.userInfo[@\"reason\"]`;
   when the slot is nil, synthesize a fresh `_Cxc_R__Cxc_Uncaught`
   box whose `.msg` is `<exc-var>.reason ?: <exc-var>.name ?:
   \"unknown\"` so companion-reason dispatch on `<: Uncaught(msg:
   let m):` sees a uniform, always-present object instead of nil.
   Shared by `:let-with-catch`, `:sync-send-with-recovery`, and
   `:end-catch-wrap`. Caller supplies the leading indent via
   `indent-lines`; this helper returns the un-indented block."
  [exc-var]
  (str "id __cxc_reason = " exc-var ".userInfo[@\"" cxc-reason-userinfo-key "\"];\n"
       "if (__cxc_reason == nil) {\n"
       "    _Cxc_R__Cxc_Uncaught *__cxc_u = [[_Cxc_R__Cxc_Uncaught alloc] init];\n"
       "    __cxc_u->value = (_Cxc_Uncaught){.msg = (" exc-var ".reason ?: ("
       exc-var ".name ?: @\"unknown\"))};\n"
       "    __cxc_reason = __cxc_u;\n"
       "}"))

(def app-delegate-class-name
  "ObjC class name passed to `UIApplicationMain` and consumed by
   the plist via `plugin_manifest.clj`. Shared with the emitted
   `@interface`/`@implementation` so the three sites never drift."
  "CxcAppDelegate")

(def scene-delegate-class-name
  "ObjC class name shared by Info.plist's UIApplicationSceneManifest
   and the @implementation emitted below. One source of truth so the
   plist and the ObjC never drift."
  "CxcSceneDelegate")

(defn- fmt-value-expr
  "Return [printf-fmt-fragment argument-exprs] for one field of type ct
   read from an lvalue like `__cxc_snap._foo`. Fragments concatenate
   into a single snprintf format string; args become the tail arguments.
   Returned args are a vector so struct types can produce multiple."
  [ct lvalue]
  (cond
    (objc-pointer-c-type? ct)
    ["%p" [(str "(__bridge void *)(" lvalue ")")]]

    (contains? int-c-types ct)
    ["%lld" [(str "(long long)(" lvalue ")")]]

    (= ct "_Cxc_Optional_Int64")
    ["{p=%d,v=%lld}"
     [(str "(int)(" lvalue ".present)") (str "(long long)(" lvalue ".value)")]]

    (= ct "_Cxc_Optional_Bool")
    ["{p=%d,v=%d}"
     [(str "(int)(" lvalue ".present)") (str "(int)(" lvalue ".value)")]]

    :else
    ["?" []]))

(defn- objc-send-str
  "Build an ObjC message-send `[recv part1:a1 part2:a2 ...]`. Zero-arg
   selectors emit as `[recv sel]`; multi-arg selectors split on `:` and
   zip parts with args formatted by `fmt-arg`. Shared by `:objc-msg`
   expr emit, `:raw-stream-subscribe`, and `:stream-fanout` stmt emits."
  [recv-c sel args fmt-arg]
  (if (empty? args)
    (str "[" recv-c " " sel "]")
    (let [parts (str/split sel #":")]
      (str "[" recv-c " "
           (str/join " "
                     (map (fn [p a] (str p ":" (fmt-arg a)))
                          parts args))
           "]"))))

(defn- init-with-parts-str
  "Format `initWith<Name1>:<fmt1> <name2>:<fmt2> ...` or `init` when args
   is empty. Shared by `:objc-init-with` + `:main-bootstrap` call sites
   and `init-signature`'s @interface decl."
  [args name-fn fmt-part]
  (if (empty? args)
    "init"
    (let [first-arg  (first args)
          first-part (str "initWith" (name-fn first-arg) ":" (fmt-part first-arg))
          rest-parts (str/join " "
                               (map (fn [a] (str (name-fn a) ":" (fmt-part a)))
                                    (rest args)))]
      (str first-part
           (when-not (str/blank? rest-parts) (str " " rest-parts))))))

(defn- field-write-trace
  "Emit a CXC_TRACE_ENABLED-guarded field_write event for one data-field
   commit at :commit-next-state. Fires only when the ivar's current
   value differs from __cxc_next's value, so no-op commits stay silent.

   Dispatch on c-type:
   - integer/bool                 → old=N,new=N
   - pointer (`id`, `X *`)        → old=%p,new=%p (ARC-bridged)
   - `_Cxc_Optional_Int64/Bool`   → present+value pair
   - other struct                 → memcmp, log `type=X,changed`

   All comparisons use `!=` for scalars/pointers and `memcmp` for
   structs so block-typed fields (whose type name splices in the field
   name) stay well-formed without a saved old-local."
  [f]
  (let [ct   (:c-type f)
        nm   (:name f)
        ivar (str "_" nm)
        nxt  (str "__cxc_next._" nm)
        opt-int?  (= ct "_Cxc_Optional_Int64")
        opt-bool? (= ct "_Cxc_Optional_Bool")
        [cmp fmt-args]
        (cond
          (objc-pointer-c-type? ct)
          [(str ivar " != " nxt)
           (str "\"old=%p,new=%p\", (__bridge void *)(" ivar "), (__bridge void *)(" nxt ")")]

          (contains? int-c-types ct)
          [(str ivar " != " nxt)
           (str "\"old=%lld,new=%lld\", (long long)(" ivar "), (long long)(" nxt ")")]

          opt-int?
          [(str "memcmp(&" ivar ", &" nxt ", sizeof(" ivar ")) != 0")
           (str "\"old={p=%d,v=%lld},new={p=%d,v=%lld}\", "
                "(int)(" ivar ".present), (long long)(" ivar ".value), "
                "(int)(" nxt ".present), (long long)(" nxt ".value)")]

          opt-bool?
          [(str "memcmp(&" ivar ", &" nxt ", sizeof(" ivar ")) != 0")
           (str "\"old={p=%d,v=%d},new={p=%d,v=%d}\", "
                "(int)(" ivar ".present), (int)(" ivar ".value), "
                "(int)(" nxt ".present), (int)(" nxt ".value)")]

          :else
          [(str "memcmp(&" ivar ", &" nxt ", sizeof(" ivar ")) != 0")
           (str "\"type=" (escape-c-string (or ct "?")) ",changed\"")])]
    (str "#ifdef CXC_TRACE_ENABLED\n"
         "if (" cmp ") {\n"
         "    char __cxc_fw[192];\n"
         "    snprintf(__cxc_fw, sizeof(__cxc_fw), " fmt-args ");\n"
         "    CXC_TRACE_EX(\"field_write\", nil, self, \"" nm "\", __cxc_fw);\n"
         "}\n"
         "#endif\n")))

(defn- emit-expr [node]
  (case (:node node)
    :str             (str "\"" (escape-c-string (:value node)) "\"")
    :objc-str        (str "@\"" (escape-c-string (:value node)) "\"")
    ;; 2026-10-02 — emit integer literals as 64-bit (`LL` suffix) so
    ;; expressions like `(1).shl(40)` operate on int64_t instead of C's
    ;; default int32. Prevents silent overflow on bit ops with large
    ;; shift amounts.
    :int             (str (:value node) "LL")
    :float           (str (:value node))
    :nil             "nil"
    :name            (:sym node)
    ;; Track A/2.b (2026-08-26) — expression-position raw-C escape
    ;; hatch used by lower for shapes that don't fit an existing
    ;; structured node (e.g. `((_Cxc_R_T *)tmp)->value.field` for
    ;; reason-box payload bindings). Cousin of the statement-form
    ;; `:raw-c`; kept narrow — prefer structured nodes wherever the
    ;; ergonomics allow.
    :raw-c-expr      (:text node)
    ;; A3 (2026-09-03) — tagged-variant helpers for `is` patterns.
    ;; `:c-tag-access` reads the discriminator: `(<inner>).tag`.
    ;; `:c-payload-access` reads a payload field via the tagged-union
    ;; storage: `(<inner>).data.<case>.<field>`. Only the arm-head
    ;; lowerer produces these; wrapping the inner in parens keeps
    ;; grouping safe when `<inner>` is a compound expression.
    :c-tag-access
    (if (:optional? node)
      (str "(" (emit-expr (:inner node)) ").value.tag")
      (str "(" (emit-expr (:inner node)) ").tag"))
    :c-payload-access
    (if (:optional? node)
      (str "(" (emit-expr (:inner node)) ").value.data."
           (:case-name node) "." (:field-name node))
      (str "(" (emit-expr (:inner node)) ").data."
           (:case-name node) "." (:field-name node)))
    :c-optional-present
    (str "(" (emit-expr (:inner node)) ").present")

    ;; 2026-09-04 Path 1 slice 1 — bare unwrap `env.value`. Used at
    ;; method-dispatch sites where the receiver type-kw is envelope
    ;; but the callee's body expects the raw inner value. No presence
    ;; check — nil-propagation for method returns is Slice 7's
    ;; concern; slice 1 just makes the unwrap path exist. Under the
    ;; current invariant that no local produces envelope, this branch
    ;; is dead code today; slice 2 flips locals and starts firing it.
    :c-optional-unwrap-value
    (str "(" (emit-expr (:inner node)) ").value")
    ;; 2026-09-04 Path 1 slice 5c — envelope-Bool as raw truthy:
    ;; `.present && .value` in a raw-int position. Used at dispatch-
    ;; arm guard combine sites where an envelope guard is `&&`'d with
    ;; a pattern-cond (raw int); the wrapper produces 0 for
    ;; present-false / absent, 1 for present-true.
    :c-optional-truthy
    (let [inner-c (emit-expr (:inner node))]
      (str "({ __auto_type __cxc_ot = (" inner-c "); "
           "__cxc_ot.present && __cxc_ot.value; })"))
    ;; 2026-09-04 Path 1 slice 2 — envelope construction shapes. Nil
    ;; literal → `(T){.present = 0}`; value literal → `(T){.present =
    ;; 1, .value = <inner>}`. Used by `lower-let-stmt` when the LHS is
    ;; a bare nullable primitive and the RHS is nil or a raw scalar.
    :c-envelope-nil
    (str "(" (:c-type node) "){.present = 0}")
    :c-envelope-lit
    (str "(" (:c-type node) "){.present = 1, .value = "
         (emit-expr (:value node)) "}")
    ;; A3 — `:is-check` at expression position emits only the gate.
    ;; Binding decls are surfaced separately by the transition-branch
    ;; lowerer (which prepends them to the arm body); nothing at emit
    ;; time needs them.
    :is-check
    (emit-expr (:gate node))
    :binop           (str "(" (emit-expr (:left node))
                          " " (:op node) " "
                          (emit-expr (:right node)) ")")
    ;; F39 L6 (2026-08-21) — C ternary. Emitted only by the `??`
    ;; coalesce lowering today; a general-purpose expression form
    ;; also usable by any future landing needing conditional-value
    ;; semantics without a full `:c-if-chain` block.
    ;; 2026-09-04 Gap 6 — bool nil-punning at ternary cond, same
    ;; discipline as :c-if-chain / :c-while. `-1` (sentinel nil)
    ;; degrades to false in boolean context; standard 0/1 producers
    ;; unaffected by the `> 0` wrap. `||:` multi-arm dispatch lowers
    ;; into a right-fold of :c-ternary chains, so this reaches every
    ;; guard in the chain.
    :c-ternary       (let [cond-c (emit-expr (:cond node))
                           guard  (cond-envelope-guard-c cond-c (:cond-envelope? node) "__cxc_tg")]
                       (str "(" guard
                            " ? " (emit-expr (:then node))
                            " : " (emit-expr (:else node)) ")"))

    ;; F39 L6 (2026-08-21) — `??` coalesce. Emits a GNU
    ;; statement-expression that binds the LHS to a temporary
    ;; (`__auto_type t = (x)`) so a side-effecting LHS fires
    ;; exactly once, then ternaries on presence.
    ;;
    ;; 2026-10-21 — switched from `__typeof__(x) t = (x)` to
    ;; `__auto_type t = (x)` across all stmt-expr temp binding
    ;; sites in this file. The old form duplicated `x` as source
    ;; text (once inside `__typeof__`, once as init). Nested
    ;; coalesces (e.g. `a + b + c + d + ...` for String concat,
    ;; each `+` wrapping with `??`) produced O(2^N) text and OOM-ed
    ;; the JVM during emit for N ~ 20. `__auto_type` lets the
    ;; compiler infer the type from the init expression, so x
    ;; appears once. Semantics unchanged. Found via mapgen.cxc
    ;; project (see design/plans/visitor-serialisation.md).
    ;;
    ;; :mode :reference — LHS is a nullable pointer / id / class
    ;; instance / container. Check is `t != nil`.
    ;;
    ;; :mode :optional (L5b-ii-b onward) — LHS is `_Cxc_Optional_<T>`.
    ;; Check is `t.present`; unwrapped value is `t.value`.
    ;;
    ;; :mode :identity (2026-09-14) — LHS is a bare primitive
    ;; (int64_t / bool / double / sized variants). Can't be nil at
    ;; the C level, so `??` collapses to the LHS. RHS lowered for
    ;; type-check but not emitted. Nil-punning discipline: a value
    ;; that can't be nil passes through `??` untouched.
    :c-coalesce
    (let [left-c  (emit-expr (:left node))
          right-c (emit-expr (:right node))]
      (case (:mode node)
        :reference
        (str "({ __auto_type __cxc_coal = (" left-c "); "
             "(__cxc_coal != nil) ? __cxc_coal : (" right-c "); })")
        ;; 2026-10-05 — Linux cloud port (chapter 32 follow-up). Clang 18
        ;; on Linux miscompiles a member read straight off a statement
        ;; expression whose result is a conditional (or compound literal)
        ;; of a struct with ARC strong fields, so the inline record read
        ;; `(xs.at(k) ?? R(...)).f` returned nil for a String field on
        ;; both arms. Binding the conditional to a named local and
        ;; yielding that local reads correctly. Gated so macOS emit is
        ;; byte-identical.
        :optional
        (if (linux?)
          (str "({ __auto_type __cxc_coal = (" left-c "); "
               "__typeof__(__cxc_coal.value) __cxc_coal_r = "
               "(__cxc_coal.present) ? __cxc_coal.value : (" right-c "); "
               "__cxc_coal_r; })")
          (str "({ __auto_type __cxc_coal = (" left-c "); "
               "(__cxc_coal.present) ? __cxc_coal.value : (" right-c "); })"))
        :identity
        left-c))

    ;; F39 L8 (spec §4.10.9) — nil-receiver dispatch fallback. When the
    ;; callee atom declares an `on_nil:` entry for the selector, the
    ;; method call site is wrapped in a guarded ternary: on non-nil
    ;; receiver the ObjC message fires, on nil the declared constant
    ;; falls through. GNU stmt-expr binds `recv` once (side-effecting
    ;; receivers like `Counter().other.method()` fire exactly once —
    ;; matches L6-ref `??` and L5b-ii-d unwrap patterns).
    ;;
    ;; The `:send` sub-node is a `:objc-msg` whose `:recv` is `target-lo`
    ;; (the raw receiver expression); we override to reference the
    ;; single-eval temp so the wire read of `_other` fires once, not
    ;; twice.
    :c-on-nil-dispatch
    (let [recv-c     (emit-expr (:recv node))
          send-node  (:send node)
          rebound    (rebind-send-recv-for-single-eval send-node)
          send-c     (emit-expr rebound)
          fallback-c (emit-expr (:fallback node))]
      (str "({ __auto_type __cxc_recv = (" recv-c "); "
           "(__cxc_recv != nil) ? " send-c " : (" fallback-c "); })"))

    ;; 2026-09-04 Gap 6 — Kleene 3-valued `and` / `or` for nullable
    ;; Bool operands. Preserves short-circuit on the dominant value
    ;; (AND short-circuits on false, OR on true) so `x != nil and
    ;; x.method()` doesn't fire the method on nil. When neither side
    ;; short-circuits, either operand being nil (-1) yields nil,
    ;; else both are true/false and the arithmetic C result stands.
    :c-kleene-bool-op
    (let [left-c  (emit-expr (:left  node))
          right-c (emit-expr (:right node))
          op      (:op node)
          ;; AND short-circuits on 0 (false), yielding 0.
          ;; OR  short-circuits on 1 (true),  yielding 1.
          [sc-val fallback-val]
          (case op
            "and" ["0" "1"]
            "or"  ["1" "0"])]
      (str "({ __auto_type __cxc_kl = (" left-c "); "
           "(__cxc_kl == " sc-val ") ? " sc-val
           " : ({ __auto_type __cxc_kr = (" right-c "); "
           "(__cxc_kr == " sc-val ") ? " sc-val
           " : ((__cxc_kl == -1 || __cxc_kr == -1) ? -1 : " fallback-val "); }); })"))

    ;; 2026-09-04 Path 1 slice 6 — envelope Kleene AND/OR. Semantics:
    ;;   L=false → present false (AND short-circuit)
    ;;   R=false → present false (AND short-circuit)
    ;;   L present, R present → present true (AND)
    ;;   otherwise → nil
    ;; Mirror for OR: short-circuit on present-true, else nil.
    ;;
    ;; Mixed operand support (`:left-opt?` / `:right-opt?`): raw side
    ;; treated as always-present with its literal value; envelope side
    ;; consults `.present` / `.value`. Result is always envelope-Bool
    ;; (`_Cxc_Optional_Bool`) — Kleene's third state exists only in
    ;; the envelope shape.
    :c-envelope-kleene-op
    (let [left-c   (emit-expr (:left  node))
          right-c  (emit-expr (:right node))
          l-opt?   (:left-opt?  node)
          r-opt?   (:right-opt? node)
          opt-c    (:result-opt-c-type node)
          l-pres   (if l-opt? "__cxc_kl.present" "1")
          r-pres   (if r-opt? "__cxc_kr.present" "1")
          l-val    (if l-opt? "__cxc_kl.value"   "__cxc_kl")
          r-val    (if r-opt? "__cxc_kr.value"   "__cxc_kr")
          op       (:op node)
          [dom-val recessive-val]
          (case op
            "and" ["0" "1"]  ; false dominates AND
            "or"  ["1" "0"]) ; true  dominates OR
          nil-lit    (str "(" opt-c "){.present = 0}")
          present-t  (str "(" opt-c "){.present = 1, .value = "
                          recessive-val "}")
          present-d  (str "(" opt-c "){.present = 1, .value = "
                          dom-val "}")]
      (str "({ __auto_type __cxc_kl = (" left-c "); "
           "__auto_type __cxc_kr = (" right-c "); "
           "(" l-pres " && " l-val " == " dom-val ") ? " present-d " : "
           "(" r-pres " && " r-val " == " dom-val ") ? " present-d " : "
           "(" l-pres " && " r-pres ") ? " present-t " : "
           nil-lit "; })"))

    ;; 2026-09-04 Gap 2 — method returning `T!` primitive invoked on
    ;; a nullable atom receiver. Spec §3.6.1 says the `!` contract
    ;; MUST hold; ObjC's nil-messaging silently returns 0/false/0.0
    ;; for primitive returns on nil receivers, which would violate
    ;; the contract undetected. Fire the warning-grade
    ;; `cxc_nonnil_violation` diagnostic (same helper as L3 T!
    ;; enforcement — stderr write, no abort) so the violation is
    ;; loud, then let the ObjC nil-messaging produce its zero-value
    ;; (matches L3's non-abort discipline).
    :c-nonnil-return-guard
    (let [recv-c    (emit-expr (:recv node))
          send-node (:send node)
          rebound   (rebind-send-recv-for-single-eval send-node)
          send-c    (emit-expr rebound)
          label     (:site-label node)]
      (str "({ __auto_type __cxc_recv = (" recv-c "); "
           "if (__cxc_recv == nil) cxc_nonnil_violation("
           "\"" (escape-c-string label) "\", "
           "\"" (escape-c-string "receiver") "\"); "
           send-c "; })"))

    ;; F39 L5b-ii-d — Optional operand feeding a `T!` value-typed
    ;; observation point (field write, ctor bind, method return). GNU
    ;; stmt-expr binds once, fires cxc_nonnil_violation on absent (same
    ;; warning-grade helper L3 uses for reference `T!` sites — writes to
    ;; stderr, returns), then yields `.value`. Warning-grade: on absent
    ;; the assign proceeds with the zero-inited `.value` (matches L3's
    ;; non-abort discipline; caller sees garbage rather than panic).
    :c-value-nonnil-unwrap
    (let [inner-c (emit-expr (:inner node))]
      (str "({ __auto_type __cxc_uv = (" inner-c "); "
           "if (!__cxc_uv.present) cxc_nonnil_violation("
           "\"" (escape-c-string (:site node)) "\", "
           "\"" (escape-c-string (:name node)) "\"); "
           "__cxc_uv.value; })"))

    ;; F39 L5b-ii-c — invariant-position Optional<Bool>. Emits as
    ;; `(present && value)` with single-eval binding, so `if (!cond)`
    ;; in the enclosing invariant-check fires iff the Optional yielded
    ;; a *present false*. Nil operands skip the invariant (nil-punning
    ;; makes the whole predicate nil; skipping matches the "if data is
    ;; present, invariant must hold" reading).
    :c-optional-cond
    (let [inner-c (emit-expr (:inner node))]
      (str "({ __auto_type __cxc_oc = (" inner-c "); "
           "(__cxc_oc.present && __cxc_oc.value); })"))

    ;; F39 L5b-ii-c (2026-08-21) — presence check on Optional.
    ;; `x is nil` / `x == nil` / `x != nil` lower here when x is Optional.
    ;; Single-eval binding so a side-effecting operand fires once.
    :c-optional-nil-check
    (let [inner-c (emit-expr (:inner node))
          op      (if (:negate? node) "!=" "==")]
      (str "({ __auto_type __cxc_pc = (" inner-c "); "
           "(__cxc_pc.present " op " 0); })"))

    ;; F39 L5b-ii-c (2026-08-21) — nil-punning binop. Arithmetic /
    ;; ordering propagate (return Optional); equality reduces to Bool.
    :c-optional-binop
    (let [left-c  (emit-expr (:left  node))
          right-c (emit-expr (:right node))
          op      (:op node)
          l-opt?  (:left-opt?  node)
          r-opt?  (:right-opt? node)
          l-val   (if l-opt? "__cxc_ol.value"   "__cxc_ol")
          r-val   (if r-opt? "__cxc_or.value"   "__cxc_or")
          l-pres  (if l-opt? "__cxc_ol.present" "1")
          r-pres  (if r-opt? "__cxc_or.present" "1")
          opt-c   (:result-opt-c-type node)]
      (case (:result-kind node)
        :arith
        (str "({ __auto_type __cxc_ol = (" left-c "); "
             "__auto_type __cxc_or = (" right-c "); "
             "(" l-pres " && " r-pres ") "
             "? (" opt-c "){.present = 1, .value = " l-val " " op " " r-val "} "
             ": (" opt-c "){0}; })")
        :ord
        (str "({ __auto_type __cxc_ol = (" left-c "); "
             "__auto_type __cxc_or = (" right-c "); "
             "(" l-pres " && " r-pres ") "
             "? (" opt-c "){.present = 1, .value = (" l-val " " op " " r-val ")} "
             ": (" opt-c "){0}; })")
        :eq
        (str "({ __auto_type __cxc_ol = (" left-c "); "
             "__auto_type __cxc_or = (" right-c "); "
             "((" l-pres " == " r-pres ") "
             "&& (!" l-pres " || " l-val " == " r-val ")); })")
        :neq
        (str "({ __auto_type __cxc_ol = (" left-c "); "
             "__auto_type __cxc_or = (" right-c "); "
             "(!((" l-pres " == " r-pres ") "
             "&& (!" l-pres " || " l-val " == " r-val "))); })")))

    ;; F39 L5b-ii-c — Optional-propagating unary op (`-`, `!`).
    :c-optional-unary
    (let [inner-c (emit-expr (:inner node))
          opt-c   (:result-opt-c-type node)
          op      (:op node)]
      (str "({ __auto_type __cxc_ou = (" inner-c "); "
           "__cxc_ou.present "
           "? (" opt-c "){.present = 1, .value = " op "__cxc_ou.value} "
           ": (" opt-c "){0}; })"))

    ;; F39 L5b-ii-c — Optional-propagating dot access: `x.field` where
    ;; x is Optional-Record. Two shapes:
    ;;   inner-scalar   → wrap `.value.field` into an Optional
    ;;   inner-Optional → the inner `.value.field` IS the Optional; pass
    ;;                    through when outer present, else nil-of-inner
    :c-optional-dot
    (let [target-c (emit-expr (:target node))
          fname    (:field node)
          opt-c    (:result-opt-c-type node)]
      (if (:inner-already-opt? node)
        (str "({ __auto_type __cxc_od = (" target-c "); "
             "__cxc_od.present "
             "? __cxc_od.value." fname " "
             ": (" opt-c "){0}; })")
        (str "({ __auto_type __cxc_od = (" target-c "); "
             "__cxc_od.present "
             "? (" opt-c "){.present = 1, .value = __cxc_od.value." fname "} "
             ": (" opt-c "){0}; })")))

    ;; 2026-09-27 — observation on Optional-record. `x.n` where
    ;; x: Record? and `n :- ...` is an observation returning T. Lowers
    ;; to `if x.present then Optional{Record_n(x.value)} else Optional{0}`.
    ;; Distinct from :c-optional-dot because the RHS is a C function
    ;; call (`Record_n(x.value)`) not a struct-field read.
    ;;
    ;; BOARD-11 (2026-11-13) — `:inner-already-opt?` branch for
    ;; observations whose body already returns `Optional<T>`. Without
    ;; this, the outer wrap double-boxes (`.value = Optional<T>` into
    ;; an `Optional<T>.value` slot of type `T`) and clang rejects.
    ;; Mirrors the :c-optional-dot shape for inner-opt fields.
    :c-optional-obs-call
    (let [target-c (emit-expr (:target node))
          method-c (:method-c-name node)
          opt-c    (:result-opt-c-type node)]
      (if (:inner-already-opt? node)
        (str "({ __auto_type __cxc_od = (" target-c "); "
             "__cxc_od.present "
             "? " method-c "(__cxc_od.value) "
             ": (" opt-c "){0}; })")
        (str "({ __auto_type __cxc_od = (" target-c "); "
             "__cxc_od.present "
             "? (" opt-c "){.present = 1, .value = " method-c "(__cxc_od.value)} "
             ": (" opt-c "){0}; })")))

    ;; F39 L5b-ii-c — print of Optional arg. Present → format inner;
    ;; nil → "nil\n". Matches ObjC's reference-nil `print(nil)` convention.
    :c-print-optional
    (let [arg-c    (emit-expr (:arg node))
          inner-tk (:inner-arg-type node)
          inner-fmt (:inner-fmt node)
          fmt-esc  (escape-c-string inner-fmt)
          family (cond
                   (= :int inner-tk)   :int
                   (= :float inner-tk) :float
                   (= :bool inner-tk)  :int
                   (vector? inner-tk)  (first inner-tk)
                   :else               :int)
          cast     (case family
                     :int   "(long long)"
                     :uint  "(unsigned long long)"
                     :float "(double)"
                     "")]
      (str "({ __auto_type __cxc_po = (" arg-c "); "
           "__cxc_po.present "
           "? printf(\"" fmt-esc "\", " cast "(__cxc_po.value)) "
           ": printf(\"nil\\n\"); })"))

    :unary           (str "(" (:op node) (emit-expr (:expr node)) ")")

    ;; F39 L5b-ii-c — Optional-aware chained-cmp. Single-eval each
    ;; operand into a `__typeof__` local, compute all-present flag
    ;; from operand-Optional markers, then either return
    ;; Optional<Bool>{present:1, value:chain-of-`.value`-comparisons}
    ;; or Optional<Bool>{0}. Dead until Sub-P flips storage.
    :c-optional-chained-cmp
    (let [operands   (:operands node)
          opts?      (:operand-opts? node)
          ops        (:ops node)
          n          (count operands)
          rendered   (mapv emit-expr operands)
          binding-of (fn [i] (str "__cxc_occ_" i))
          prelude    (->> (range n)
                          (map (fn [i]
                                 (str "__auto_type "
                                      (binding-of i) " = ("
                                      (nth rendered i) "); ")))
                          (apply str))
          present-parts (->> (range n)
                             (map (fn [i]
                                    (if (nth opts? i)
                                      (str (binding-of i) ".present")
                                      "1")))
                             (str/join " && "))
          value-of  (fn [i]
                      (if (nth opts? i)
                        (str (binding-of i) ".value")
                        (binding-of i)))
          chain     (->> (range (dec n))
                         (map (fn [i]
                                (str (value-of i) " " (nth ops i) " " (value-of (inc i)))))
                         (str/join " && "))
          opt-c     (:result-opt-c-type node)]
      (str "({ " prelude
           "(" present-parts ") "
           "? (" opt-c "){.present = 1, .value = (" chain ")} "
           ": (" opt-c "){0}; })"))

    ;; F18 L2 — `do:` at expression position lowers to :c-stmt-expr. Emit
    ;; as GNU statement-expression `({ stmts; })`. Each lowered stmt is
    ;; either a stmt-node (:var-decl, :c-while, …) that emit-stmt renders
    ;; with a trailing `;` or an expression node from lower-expr on an
    ;; :expr-stmt (emit-stmt appends `;` in the :call / :objc-msg / …
    ;; branches). GNU stmt-expr yields the value of the last expression-
    ;; statement it contains (else void). Empty body renders `((void)0)`
    ;; per open-Q3 ratified decision (decisions-frozen §F18).
    :c-stmt-expr
    (let [lines (mapv emit-stmt (:stmts node))]
      (if (empty? lines)
        "((void)0)"
        (str "({ " (str/join " " lines) " })")))

    :chained-cmp
    ;; F27 semantic once-only: render `-max <= counter.next() <= max`
    ;; as a GNU statement-expression that binds each *interior*
    ;; operand (operands[1..len-2]) to a `__typeof__` local, then
    ;; ANDs the chained comparisons using the bound locals. Head +
    ;; tail operands appear once each; interior operands appear once
    ;; at the binding site and once per adjacent comparison against
    ;; the bound local. `__typeof__` is compile-time and doesn't
    ;; evaluate its operand.
    (let [operands   (:operands node)
          ops        (:ops node)
          n          (count operands)
          rendered   (mapv emit-expr operands)
          interior?  (fn [i] (and (pos? i) (< i (dec n))))
          binding-of (fn [i] (str "__cxc_cc_" i))
          prelude    (->> (range n)
                          (filter interior?)
                          (map (fn [i]
                                 (str "__auto_type "
                                      (binding-of i) " = ("
                                      (nth rendered i) "); ")))
                          (apply str))
          eff        (fn [i]
                       (if (interior? i)
                         (binding-of i)
                         (nth rendered i)))
          chain      (->> (range (dec n))
                          (map (fn [i]
                                 (str (eff i) " " (nth ops i) " " (eff (inc i)))))
                          (str/join " && "))]
      (str "({ " prelude chain "; })"))
    :field
    ;; F32 L4.d.β.β (2026-08-24) — cross-atom `.field` reads carrying
    ;; `:cross-atom-cls-name` route through the atom's committed state
    ;; buffer under `!CXC_SINGLE_MAIN_QUEUE` (acquire-ordered atomic
    ;; load + pointer projection via `_cxc_atom_state_ptr`). Under
    ;; the default preprocessor flag the ObjC property access path
    ;; stays — byte-identical to pre-L4.d.β.β for the emitted binary.
    ;; L4.d.β.α's initial-state-commit guarantees `_state` is
    ;; populated before any observer can reach it, so the acquire
    ;; load is well-defined on the first read.
    (let [target (emit-expr (:target node))
          field  (:field node)
          cls    (:cross-atom-cls-name node)]
      (if cls
        (str "("
             "\n#if !CXC_SINGLE_MAIN_QUEUE\n"
             "((" cls "_State *)_cxc_atom_state_ptr(&" target "->_state))->_" field
             "\n#else\n"
             target "." field
             "\n#endif\n"
             ")")
        (str target "." field)))
    :struct-lit      (str "((" (:type node) "){"
                          (str/join ", "
                                    (map (fn [f]
                                           (str "." (:name f) " = "
                                                (emit-expr (:value f))))
                                         (:fields node)))
                          "})")
    :c-tagged-init   (let [en   (:enum-name node)
                           cs   (:case-name node)
                           fs   (:fields node)
                           data (when (seq fs)
                                  (str ", .data." cs " = {"
                                       (str/join ", "
                                                 (map (fn [f]
                                                        (str "." (:name f) " = "
                                                             (emit-expr (:value f))))
                                                      fs))
                                       "}"))]
                       ;; F16 L1 — designated-initializer compound literal
                       ;; for a tagged-union enum value. Bare cases in a
                       ;; tagged enum omit the `.data.<case>` part.
                       (str "((" en "){.tag = " en "_Tag_" cs
                            (or data "") "})"))
    :objc-alloc-init (str "[[" (:class node) " alloc] init]")
    :objc-init-with  (str "[[" (:class node) " alloc] "
                           (init-with-parts-str (:args node) :name
                                                #(emit-expr (:value %)))
                           "]")
    :call            (let [args (:args node)
                           ;; Phase D F36a Landing 1a — printf varargs
                           ;; need explicit width matching. lower-print
                           ;; tags the call with :printf-arg-type so we
                           ;; can wrap arg[1] (the value; arg[0] is the
                           ;; format string) in a cast to the format
                           ;; specifier's expected width. Prevents UB
                           ;; when a narrower sized-int flows into
                           ;; `%lld` or when Double flows into `%f`.
                           printf-tk (:printf-arg-type node)
                           ;; Phase D F36a Landing 1b — printf-arg-type
                           ;; is either `:int`/`:float` (defaults) or a
                           ;; width variant `[:int N]`/`[:uint N]`/
                           ;; `[:float N]`. Signed ints cast to long
                           ;; long; unsigned ints to unsigned long
                           ;; long; floats to double.
                           ;;
                           ;; F65: for :string, extract UTF8 bytes at
                           ;; the print site — String is NSString *
                           ;; (§3.10.5), but `%s` printf takes const
                           ;; char *. `[str UTF8String]` bridges.
                           printf-family (cond
                                           (= :int printf-tk)    :int
                                           (= :float printf-tk)  :float
                                           (= :string printf-tk) :string
                                           (vector? printf-tk)   (first printf-tk))
                           wrap-arg  (case printf-family
                                       :int    (fn [s] (str "(long long)(" s ")"))
                                       :uint   (fn [s] (str "(unsigned long long)(" s ")"))
                                       :float  (fn [s] (str "(double)(" s ")"))
                                       :string (fn [s] (str "[" s " UTF8String]"))
                                       nil)
                           ;; hickey-cycle-279 (2026-11-21) — the async-
                           ;; send arg snapshot ran here via a shape-
                           ;; match (block has exactly one :objc-msg
                           ;; stmt). Now lives explicitly in the AST:
                           ;; lower-side wraps the :call in a :c-stmt-
                           ;; expr with snap :var-decls when args exist.
                           ;; Emit no longer special-cases async-send
                           ;; here — shape independence by construction.
                           arg-strs  (map-indexed
                                       (fn [i a]
                                         (let [s (emit-expr a)]
                                           (if (and wrap-arg (= i 1))
                                             (wrap-arg s)
                                             s)))
                                       args)]
                       (str (:fn node)
                            "("
                            (str/join ", " arg-strs)
                            ")"))
    :objc-block-literal
    ;; `^{ stmt; stmt; }` (or `^(T1 a, T2 b) { ... }` when :params
    ;; present) — an ObjC block literal. Used both to wrap message-
    ;; send bodies for cxc_send_async / cxc_send_sync (void^(void))
    ;; and to pass callbacks into container methods like
    ;; `-cxc_for_each:` (void^(id) — Layer 5 Step 5). Blocks capture
    ;; surrounding variables by copy — atom pointers via ARC-strong
    ;; retain, primitives by value; safe by construction because
    ;; the block's target lifetime is the outer expression.
    (let [indented (emit-body 4 (:stmts node))
          params   (:params node)
          ret      (:return-c-type node)
          ;; A5 (2026-09-03) — optional explicit return type
          ;; (`^BOOL(id x){...}`) for blocks whose call-site
          ;; parameter type requires a specific block return type
          ;; that clang won't infer from the last stmt (BOOL vs int
          ;; is the common case). Absent → inferred.
          sig      (if (seq params)
                     (str "^" (or ret "") "("
                          (str/join ", "
                                    (map (fn [p] (str (:c-type p) " " (:name p)))
                                         params))
                          ")")
                     (str "^" (or ret "")))]
      (str sig "{\n" indented "\n}"))
    :objc-cast       (str "(" (:c-type node) ")" (emit-expr (:expr node)))
    :objc-num-lit    (if (:expr node)
                       ;; 2026-10-22 — `:expr` form wins for any kind.
                       ;; The box-element fast path for integer / float
                       ;; literals carries `:value`; a lowered sub-
                       ;; expression (unary minus, binop, ident, call)
                       ;; carries `:expr`, which must render through the
                       ;; boxing-expression form `@(...)` so the operand
                       ;; is a full expression, not a bare token.
                       (str "@(" (emit-expr (:expr node)) ")")
                       (case (:kind node)
                         :int   (str "@" (:value node))
                         :float (str "@(" (:value node) ")")
                         :bool  (if (:value node) "@YES" "@NO")))
    :objc-array-literal
    ;; ObjC boxed-array literal `@[<items>]`. Items are already emitted
    ;; in their boxed form (NSNumber for primitives, id for references).
    ;; Used by List of T initializers to feed the container class'
    ;; -initWithElements:(NSArray *) constructor.
    (str "@[" (str/join ", " (map emit-expr (:items node))) "]")
    :objc-nsvalue-box
    ;; NSValue wrap around a C struct value (List-of-record boxing).
    ;; `:inner` is the struct expression. Materialize to a named local
    ;; via GCC statement-expression so `&__cxc_nv` is always an lvalue
    ;; — the address form works whether inner is a compound literal
    ;; (lvalue) or a nested stmt-expr / ternary / call (rvalue, e.g.
    ;; the `??`-coalesced record produced by `remaining.at(i) ?? sentinel`).
    ;; NSValue copies the bytes at call time so lifetime is safe.
    ;; Downstream unbox uses -getValue:size: (see unbox-prelude-for-element).
    ;;
    ;; 2026-10-04 — Linux cloud port. NSValue copies the struct bytes but
    ;; does NOT retain object pointers embedded in them, so once
    ;; `__cxc_nv`'s strong fields are released at the end of the
    ;; statement expression, a heap NSString field (e.g. a Token value
    ;; built by concat) can be freed while the list still holds the
    ;; box. macOS leaves the freed memory readable, GNUstep reuses the
    ;; slot at once (`GSAutoreleasedMemory does not recognize
    ;; isEqualToString:`). On Linux route through the shim's
    ;; `cxc_linux_box_struct`, which walks the @encode string and ties
    ;; every embedded object's lifetime to the NSValue via an associated
    ;; object. macOS emit stays byte-identical.
    (if (linux?)
      (str "({ " (:c-type node) " __cxc_nv = " (emit-expr (:inner node))
           "; cxc_linux_box_struct(&__cxc_nv, @encode("
           (:c-type node) ")); })")
      (str "({ " (:c-type node) " __cxc_nv = " (emit-expr (:inner node))
           "; [NSValue valueWithBytes:&__cxc_nv objCType:@encode("
           (:c-type node) ")]; })"))
    :ffi-call
    ;; Compiler-recognized native call (Layer 5b Step A). The lower
    ;; pass attached `:emit-c-fn`, a fn taking rendered arg strings
    ;; and returning the raw C expression. Keeps emit registry-free
    ;; while letting one place (lower's ffi-builtins map) own the
    ;; native surface.
    ;;
    ;; Effect confinement B+C (2026-12-01) — `:capability? true` on
    ;; this ffi-call (set by lower's `:foreign-ref` path for
    ;; plugin.get-sourced calls) wraps the raw expression in a
    ;; comma-operator with `_cxc_effect_check`, which warns on a
    ;; nil originating-atom and emits a `cap_call` trace event.
    ;; Comma-op preserves the raw call's return type for both void
    ;; and value-returning calls.
    (let [raw ((:emit-c-fn node) (mapv emit-expr (:args node)))]
      (if (:capability? node)
        (str "(_cxc_effect_check(\"" (:name node) "\"), " raw ")")
        raw))
    :objc-msg        (objc-send-str (emit-expr (:recv node))
                                     (:selector node) (:args node) emit-expr)
    ;; D1(ii) 2026-09-09 — `raise T(...)` in expression position
    ;; (e.g. inside a `||:` arm body of an observation shim like
    ;; `read_text(path) :- String! ||: r == nil : raise IOError(...) ||: else : r`).
    ;; The statement handler at emit-stmt renders the same shape.
    ;; Wrapping here in a GNU stmt-expr (`({ ... ; nil; })`) lets the
    ;; block sit at expression position; @throw is control-flow
    ;; terminating, so the trailing value expression never executes.
    ;; The trailing slot uses `((__typeof__(peer))nil)` when
    ;; `:peer-typeof-expr` is present (multi-arm-dispatch lowering
    ;; attaches the peer arm's lowered expression) so ARC's
    ;; conditional-arm type-compatibility check passes for object /
    ;; primitive returns alike. Bare `nil` fallback for callers that
    ;; don't attach a peer (statement-form raise sits at emit-stmt,
    ;; not here).
    :raise-emit
    (let [;; Zero-init compound literal: `(__typeof__(peer)){0}` gives
          ;; NULL for pointer types, 0 for scalars, and all-fields-zero
          ;; for structs (envelope types like `_Cxc_Optional_Int64`).
          ;; `((type)nil)` doesn't work for struct types — nil is
          ;; `(void*)0` which isn't castable to a struct in C. `0` also
          ;; loses on struct casts, so the compound-literal shape is
          ;; the only form that satisfies every peer C-type this shim
          ;; pattern produces.
          trail (if-let [peer (:peer-typeof-expr node)]
                  (str "(__typeof__(" (emit-expr peer) ")){0};")
                  "nil;")]
      (str "({\n"
           (boxed-reason-throw-body-c (:box-name node)
                                      (emit-expr (:record-ctor node))
                                      (:label node))
           "    " trail "\n"
           "})"))
    (diag/fail-compile!
     :emit-expr-unknown-node
     (str "emit-expr: unknown node " (:node node))
     node)))

;; ---------------------------------------------------------------------------
;; Statement emission
;; ---------------------------------------------------------------------------

(defn- emit-stmt [node]
  (case (:node node)
    ;; CB-3 — pre-formatted C stmt passthrough. `:source` carries the
    ;; trailing semicolon. Produced by cxc.lower.callback-shims for
    ;; singleton-register + ak_subscribe calls in atom init.
    :raw-c-stmt (:source node)
    ;; Statement-position expressions that discard their value: the
    ;; expression emits as-is with a trailing `;`.
    ;; :call/:objc-msg/:ffi-call — ordinary call sites.
    ;; :c-print-optional — F39 L5b-ii-c Optional-aware print.
    ;; :c-on-nil-dispatch/:c-nonnil-return-guard — F39 L8 nil-receiver
    ;;   dispatch (ternary value discarded; fallback still evaluated,
    ;;   matching ObjC nil-message-return semantics).
    ;; Enumerated here as the canonical void-returning call shapes;
    ;; any other expression node also falls through to the default
    ;; branch below, which emits as `expr;`. Keeping the enumeration
    ;; as a comment anchor without special-casing them.
    (:call :objc-msg :ffi-call :c-print-optional
     :c-on-nil-dispatch :c-nonnil-return-guard)
    (str (emit-expr node) ";")

    ;; `||:` multi-arm dispatch with side-effect-only arm bodies
    ;; lowers to a right-fold of :c-ternary nodes in statement
    ;; position (e.g. `||: cond : console.write(…)` sits inside a
    ;; `then:` block). Emit as a plain if / else chain so void or
    ;; mismatched-type branches are legal — the inline expression
    ;; form rejects them. Recursive dispatch on the branch nodes
    ;; keeps nested `||:` chains (ternary inside ternary) working.
    :c-ternary
    (let [cond-c (emit-expr (:cond node))
          guard  (cond-envelope-guard-c cond-c (:cond-envelope? node) "__cxc_tg")
          branch (fn [n]
                   ;; Statement-kind branches route back through
                   ;; emit-stmt; other expr nodes get the standard
                   ;; stmt-position wrap (expr + `;`).
                   (case (:node n)
                     (:call :objc-msg :ffi-call :c-print-optional
                      :c-on-nil-dispatch :c-nonnil-return-guard
                      :c-ternary :return)
                     (emit-stmt n)
                     (str (emit-expr n) ";")))]
      (str "if (" guard ") { " (branch (:then node))
           " } else { " (branch (:else node)) " }"))
    :return   (str "return " (emit-expr (:value node)) ";")
    :observable-return
    ;; obs_return trace at observable-method exit. Evaluate the body
    ;; into a temp so the trace call sees the same value as the
    ;; return. Format follows the same int/ptr/other dispatch as
    ;; field_write. Zero-cost under !CXC_TRACE_ENABLED.
    (let [ct     (:c-type node)
          nm     (:observable-name node)
          v-expr (emit-expr (:value node))
          [fmt-args]
          (cond
            (objc-pointer-c-type? ct)
            [(str "\"obs=" nm ",ret=%p\", (__bridge void *)(__cxc_ov)")]
            (contains? int-c-types ct)
            [(str "\"obs=" nm ",ret=%lld\", (long long)(__cxc_ov)")]
            :else
            [(str "\"obs=" nm ",ret=?\"")])]
      (str "{ " ct " __cxc_ov = (" v-expr ");\n"
           "#ifdef CXC_TRACE_ENABLED\n"
           "  char __cxc_or[192];\n"
           "  snprintf(__cxc_or, sizeof(__cxc_or), " fmt-args ");\n"
           "  CXC_TRACE_EX(\"obs_return\", nil, self, "
           "[NSStringFromSelector(_cmd) UTF8String], __cxc_or);\n"
           "#endif\n"
           "return __cxc_ov; }"))
    :assign   (str (emit-expr (:lhs node)) " = " (emit-expr (:rhs node)) ";")
    :var-decl (str (:c-type node) " " (:name node) " = " (emit-expr (:rhs node)) ";")
    ;; A4 (2026-09-03) — `let x: T = expr or T(...): body` statement.
    ;; Emits an uninitialized decl followed by `@try/@catch` that
    ;; assigns `x` from either the successful RHS or the matching arm's
    ;; body-terminal expression. Arm dispatch mirrors
    ;; `:sync-send-with-recovery` (isKindOfClass chain, Uncaught synth,
    ;; @throw on fallthrough when no catchall). Lower has already
    ;; rewritten each arm body's terminal `:expr-stmt` as `:assign` of
    ;; the target name (see `rewrite-arm-body-last-as-assign`) so the
    ;; body stmts emit as ordinary C statements here.
    :let-with-catch
    (let [nm        (:name node)
          ct        (:c-type node)
          rhs-c     (emit-expr (:rhs node))
          [chain fallthrough] (recovery-arm-chain (:arms node))]
      (str ct " " nm ";\n"
           "@try {\n"
           "    " nm " = " rhs-c ";\n"
           "} @catch (NSException *__cxc_or_e) {\n"
           (indent-lines 4 (extract-and-synth-uncaught-reason-c "__cxc_or_e")) "\n"
           (indent-lines 4 (str chain fallthrough))
           "\n}"))
    ;; F18 L2 — expression-position value wrapped as statement inside a
    ;; :c-stmt-expr (GNU `({ … })`). Rendered as `<expr>;`; when it's
    ;; the last stmt in the wrapper, its value is the block value.
    :c-expr-stmt (str (emit-expr (:expr node)) ";")

    ;; 2d-iii (2026-09-02) — `raise T(args)` statement form. Constructs
    ;; a `_Cxc_R_<T>` box, sets its `->value` to the compiled record
    ;; ctor struct-lit, then @throws NSException with
    ;; `userInfo[@"reason"]` pointing at the box. Mirrors the Track A/4
    ;; `|:` proposition-throw shape exactly (see emit.clj:597) so the
    ;; existing L12c end-catch-wrap and `sync-send-with-recovery` chain
    ;; can catch these raises with no new machinery. The label is
    ;; printed to stderr for post-mortem; @throw is control-flow
    ;; terminating so subsequent stmts in the enclosing block are dead.
    :raise-emit
    (str "{\n"
         (boxed-reason-throw-body-c (:box-name node)
                                    (emit-expr (:record-ctor node))
                                    (:label node))
         "}")

    ;; F17 L1 — statement-position while / break / continue. Loop body
    ;; is a flat vector of already-lowered stmts; each terminates itself
    ;; with `;` via emit-stmt so we just newline-join and brace.
    :c-while
    ;; 2026-09-04 — bool nil-punning at control-flow. Bool sentinel is
    ;; -1; C's `while (-1)` would loop forever. `((cond) > 0)` maps
    ;; true(1)→1, false(0)→0, nil(-1)→0 — nil degrades to false in
    ;; boolean context. Semantic no-op for the many 0/1-producing
    ;; conds (ptr-null, int compare) already emitted here.
    ;;
    ;; Path 1 slice 5 — `:cond-envelope?` flag switches to envelope
    ;; unwrap: absent → false, present → the wrapped value. GNU
    ;; stmt-expr binds cond once so side-effecting cond fires once.
    (let [cond-expr (emit-expr (:cond node))
          guard     (cond-envelope-guard-c cond-expr (:cond-envelope? node) "__cxc_wg")]
      (str "while (" guard ") {\n"
           (emit-body 4 (:body node))
           "\n}"))
    :c-break    "break;"
    :c-continue "continue;"

    ;; F69 L4 — nested scope emit `{ stmt; stmt; }`. Used by `:dispatch`
    ;; lowering to bind the scrutinee to a temporary local without leaking
    ;; the name into the enclosing scope. Flat vector of already-lowered
    ;; stmts, one per line, brace-wrapped.
    :c-scope
    (str "{\n" (emit-body 4 (:stmts node)) "\n}")

    ;; F69 L4 — chained if / else-if / else. Branches whose `:cond` is
    ;; nil emit as bare `else` (the wildcard tail). Non-nil `:cond` is
    ;; an already-lowered expression. `:body` is a flat vector of stmts.
    ;; Local uses `:cond-expr` to avoid shadowing the `cond` special
    ;; form inside `render-branch`.
    :c-if-chain
    ;; 2026-09-04 — bool nil-punning at control-flow. See :c-while
    ;; comment: `((cond) > 0)` degrades sentinel-nil (-1) to false,
    ;; leaves standard 0/1-producing conds (ptr-null, int compare,
    ;; already-Bool!) unchanged in effect.
    (let [render-branch (fn [branch first?]
                          (let [cond-expr  (:cond branch)
                                brace-body (str "{\n" (emit-body 4 (:body branch)) "\n}")
                                cond-raw   (when cond-expr (emit-expr cond-expr))
                                cond-c     (when cond-expr
                                             (cond-envelope-guard-c cond-raw
                                                                    (:cond-envelope? branch)
                                                                    "__cxc_bg"))]
                            (cond
                              (and first? cond-expr)
                              (str "if (" cond-c ") " brace-body)

                              cond-expr
                              (str " else if (" cond-c ") " brace-body)

                              :else
                              (str " else " brace-body))))
          branches (:branches node)]
      (apply str
             (map-indexed (fn [i b] (render-branch b (zero? i)))
                          branches)))

    :raw-c    (:text node)
    :raw-xf-stream-subscribe
    ;; hickey-cycle-315 — arm-head combinator chain registers via the
    ;; `-cxc_addSubscriberFor_<n>:withXf:` variant. The chain is emitted
    ;; outer-first so `.filter(p).first()` reaches .filter first, then
    ;; .first. Each combinator becomes a block that holds its own
    ;; `__block` state (counter for take, flag for first); composition
    ;; threads them with `_cxc_xf_compose`. For single-combinator chains
    ;; the compose helper is skipped and the single block is passed
    ;; directly.
    (let [field           (:field node)
          stream-name     (:stream-name node)
          chain           (:chain node)
          payload-c-types (:payload-c-types node)
          payload-names   (:payload-names node)
          ;; Per-stream block signature. Sender is always id; each
          ;; payload arg carries its c-type. Continuation `_k`
          ;; reaches the next stage with (possibly rewritten) values.
          params-str
          (if (empty? payload-c-types)
            "id _s"
            (str "id _s"
                 (apply str (map (fn [ct nm] (str ", " ct " " nm))
                                 payload-c-types payload-names))))
          k-param-types-str
          (if (empty? payload-c-types)
            "id"
            (str "id"
                 (apply str (map #(str ", " %) payload-c-types))))
          k-forward-args
          (if (empty? payload-c-types)
            "_s"
            (str "_s, " (str/join ", " payload-names)))
          ;; For map-rewrite: the continuation gets the mapped value
          ;; as its single payload slot. (Scope guard in lower keeps
          ;; this at exactly one non-sender payload arg.)
          map-rewrite-forward
          (fn [mapped-local] (str "_s, " mapped-local))
          combinator-block
          (fn [entry]
            (case (:name entry)
              "first"
              (str "({\n"
                   "    __block BOOL __cxc_fired_first = NO;\n"
                   "    ^BOOL(" params-str
                   ", void (^_k)(" k-param-types-str ")) {\n"
                   "        if (__cxc_fired_first) return NO;\n"
                   "        __cxc_fired_first = YES;\n"
                   "        _k(" k-forward-args ");\n"
                   "        return NO;\n"
                   "    };\n"
                   "})")
              "take"
              (let [n-text (emit-expr (first (:args entry)))]
                (str "({\n"
                     "    __block int64_t __cxc_take_left = (int64_t)("
                     n-text ");\n"
                     "    ^BOOL(" params-str
                     ", void (^_k)(" k-param-types-str ")) {\n"
                     "        if (__cxc_take_left <= 0) return NO;\n"
                     "        __cxc_take_left--;\n"
                     "        _k(" k-forward-args ");\n"
                     "        return __cxc_take_left > 0;\n"
                     "    };\n"
                     "})"))
              "filter"
              (let [param  (:lambda-param entry)
                    pl-nm  (:payload-name entry)
                    pl-ct  (:payload-c-type entry)
                    body   (emit-expr (:lambda-body entry))]
                (str "(^BOOL(" params-str
                     ", void (^_k)(" k-param-types-str ")) {\n"
                     "    " pl-ct " " param " = " pl-nm ";\n"
                     "    BOOL __cxc_keep = (" body ");\n"
                     "    if (!__cxc_keep) return YES;\n"
                     "    _k(" k-forward-args ");\n"
                     "    return YES;\n"
                     "})"))
              "map"
              (let [param  (:lambda-param entry)
                    pl-nm  (:payload-name entry)
                    pl-ct  (:payload-c-type entry)
                    body   (emit-expr (:lambda-body entry))]
                (str "(^BOOL(" params-str
                     ", void (^_k)(" k-param-types-str ")) {\n"
                     "    " pl-ct " " param " = " pl-nm ";\n"
                     "    " pl-ct " __cxc_mapped = (" body ");\n"
                     "    _k(" (map-rewrite-forward "__cxc_mapped") ");\n"
                     "    return YES;\n"
                     "})"))
              (throw (ex-info
                      (str "hickey-cycle-315 emit: unknown combinator `"
                           (:name entry) "`")
                      {:combinator (:name entry)}))))
          xf-expr
          (if (= 1 (count chain))
            (combinator-block (first chain))
            ;; General compose: fold right-to-left using
            ;; `_cxc_xf_compose_fused` inline. To keep the emit simple
            ;; while still correct, we materialize a single composed
            ;; block via nested invocation: outer(payload, ^{ inner(payload, final_k) }).
            ;; Each successive wrap creates a fresh outer block whose
            ;; _k dispatches into the next xf with the user-forwarded
            ;; args. Implementation below assembles this bottom-up.
            (let [reversed (reverse chain)
                  seed     (combinator-block (first reversed))]
              (reduce
               (fn [inner-expr outer-entry]
                 (let [outer (combinator-block outer-entry)]
                   ;; Wrap the outer block so its _k is wired to call
                   ;; `inner` with the user payload. Uses a dedicated
                   ;; stmt-expression that returns a composed block.
                   (str "({\n"
                        "    __block BOOL (^__cxc_inner)(" params-str
                        ", " "void (^)(" k-param-types-str ")) = "
                        inner-expr ";\n"
                        "    __block BOOL (^__cxc_outer)(" params-str
                        ", " "void (^)(" k-param-types-str ")) = "
                        outer ";\n"
                        "    (BOOL (^)(" params-str ", void (^)("
                        k-param-types-str ")))\n"
                        "    ^BOOL(" params-str
                        ", void (^_final_k)(" k-param-types-str ")) {\n"
                        "        __block BOOL _inner_alive = YES;\n"
                        "        BOOL _outer_alive = __cxc_outer("
                        k-forward-args ", ^(" params-str ") {\n"
                        "            _inner_alive = __cxc_inner("
                        k-forward-args ", _final_k);\n"
                        "        });\n"
                        "        return _outer_alive && _inner_alive;\n"
                        "    };\n"
                        "})")))
               seed
               (rest reversed))))]
      (str "[_" field " cxc_addSubscriberFor_" stream-name
           ":self withXf:" xf-expr "];"))
    :raw-stream-subscribe
    ;; Layer 5c Step 8: method-returned Stream subscribe. Emits as a
    ;; scoped block so the temporary CxcStream reference doesn't
    ;; leak into surrounding stmt namespace. The method call returns
    ;; a CxcStream *; -cxc_addSubscriber:self hooks the enclosing
    ;; atom to the returned stream. Layer 5c lifecycle: subscriber
    ;; owns the stream via cxc_own_resource, so the stream (and its
    ;; underlying timer, wired via the stream's teardown block)
    ;; lives exactly as long as the subscribing atom. When the
    ;; subscriber's -transitionToEnd fires, cxc_owned_resources
    ;; drops the stream → ARC dealloc → cxc_end → teardown cancels
    ;; the timer. No cross-atom retain of the source (Clock) needed
    ;; — it's a factory, not a lifetime anchor.
    (let [field    (:field node)
          selector (:selector node)
          args     (:args node)
          method-send (objc-send-str (str "_" field) selector args emit-expr)]
      (str "{ CxcStream *__cxc_ms = " method-send "; "
           "cxc_own_resource(self, __cxc_ms); "
           "[__cxc_ms cxc_addSubscriber:self]; }"))
    :invariant-check
    ;; Direct if/(box+throw|abort) — NSAssert is compiled out by
    ;; NS_BLOCK_ASSERTIONS in release builds; invariants must always
    ;; fire.
    ;;
    ;; Track A/4 (2026-08-26) — for typed propositions
    ;; (`|: cond as T(...)`), box the constructed record into
    ;; `_Cxc_R_<T>` and `@throw` NSException with
    ;; `userInfo[@\"reason\"]` set to the box. The L12c end-catch-wrap
    ;; catches this and (Track A/5) will fan the box out through the
    ;; companion dispatch instead of the current nil-reason placeholder.
    ;;
    ;; Bare `|:` (no `as T`) still calls abort() — Track A/6 will
    ;; convert bare failures to throw an Uncaught reason so the L12c
    ;; catch reaches them too. Init-time invariants still hard-abort
    ;; even under A/4 because there's no companion catch above them in
    ;; init (the throw would escape past main); if this matters, a
    ;; follow-on can add an init-time @try around cxc_runtimeBinding.
    (str "if (!(" (emit-expr (:cond node)) ")) {\n"
         (if (and (:failure-value node) (:reason-box-name node))
           (boxed-reason-throw-body-c (:reason-box-name node)
                                      (emit-expr (:failure-value node))
                                      (:label node))
           (str (when-let [failure-value (:failure-value node)]
                  (str "    (void)(" (emit-expr failure-value) ");\n"))
                "    fprintf(stderr, \""
                (escape-c-string (:label node)) "\\n\");\n"
                "    abort();\n"))
         "}")
    :phase-guard
    ;; Early-exit if the atom isn't in the transition's source phase.
    ;; Pointer-equality against a canonicalized `k<Atom>_phase_<name>`
    ;; constant — O(1), no string compare.
    (str "if (_phase != " (:phase-const node) ") return;")
    :phase-guard-eq
    ;; Idempotency guard — early return if already at the target phase.
    ;; Used by -transitionToEnd to make the cascade one-shot.
    (str "if (_phase == " (:phase-const node) ") " (:ret node))
    :end-cascade-child
    ;; F35 L5 (2026-08-23) — synchronous, post-order teardown per
    ;; spec §1.11 line 1283. Each child fully tears down (recursively
    ;; through its own children) before the next child begins.
    ;; Direct call under Layer 4 single-main-queue; F32 upgrades to
    ;; `cxc_wait_for_processing` (dispatch_sync onto child's queue).
    ;; Pre-L5 this was `cxc_send_async(slot, ^{ ...transitionToEnd... })`,
    ;; which returned before the child finished — programs racing on
    ;; child-finish-before-parent-continues were undefined. Nil-guard
    ;; is explicit because ObjC nil-messaging swallows the send
    ;; silently on nil, but the cast + protocol conformance check
    ;; would still touch `slot`.
    ;; hickey-cycle-283 (2026-11-21) — round 2 finding #9 part B. Each
    ;; teardown op now carries its own @try/@catch so a fault in one
    ;; child's transitionToEnd no longer skips the remaining siblings,
    ;; the owned-resources cleanup, or the parent-nil notification.
    ;; The outer :end-catch-log-only stays as a backstop.
    (let [slot (str "_" (:slot-name node))
          sn   (:slot-name node)]
      (str "if (" slot " != nil) {\n"
           "    @try { [(id<CXCAtom>)" slot " transitionToEnd]; }\n"
           "    @catch (NSException *e) {\n"
           "        NSLog(@\"[cxc teardown] child slot " sn
           " transitionToEnd threw: %@ (%@) — continuing teardown\","
           " e.name, e.reason ?: @\"\");\n"
           "    }\n"
           "}"))
    :owned-resources-clear
    ;; Layer 5c lifecycle: at -transitionToEnd, release everything the
    ;; atom acquired via cxc_own_resource (dispatch timers, method-
    ;; returned CxcStreams, etc). removeAllObjects triggers ARC dealloc
    ;; on each entry — CxcTimerHandle cancels its source, CxcStream
    ;; routes to cxc_end (fires teardown block, drops subscribers).
    ;; Nil-guarded: atoms that never spawned anything have a nil array
    ;; and skip the message entirely (removeAllObjects on nil is a
    ;; no-op under Cocoa nil-messaging).
    ;;
    ;; hickey-cycle-283 — own try/catch so a resource's dealloc throw
    ;; doesn't skip the parent-nil step that follows.
    (str "@try { [_cxc_owned_resources removeAllObjects]; }\n"
         "@catch (NSException *e) {\n"
         "    NSLog(@\"[cxc teardown] owned-resources removeAllObjects threw:"
         " %@ (%@) — continuing teardown\", e.name, e.reason ?: @\"\");\n"
         "}")
    :end-cascade-parent
    ;; Notify parent (weak back-ref) to nil the slot holding self.
    ;; Snapshot _parent to a strong local so `weak _parent` doesn't
    ;; race between the nil-check and the message send.
    ;;
    ;; F35 L6 (2026-08-23) — direct call, was `cxc_send_async(p, ^{
    ;; [(id<CXCAtom>)p nilSlot:sn]; })`. Teardown path no longer has
    ;; any "cleanup runs later" primitive: cleanup is on the caller's
    ;; stack. Under Layer 4 parent + self both live on main, so the
    ;; direct call is safe; F32 upgrades to `cxc_wait_for_processing
    ;; (p, ^{ [(id<CXCAtom>)p nilSlot:sn]; })`. L7's spec §1.11 line
    ;; 1284 auto-nil-visible-before-next-parent-guard guarantee falls
    ;; out: the direct call completes before `-transitionToEnd`
    ;; returns, so any queued-but-not-yet-dispatched message on
    ;; parent's queue sees the nil ivar when its arm-head `|:` proposition
    ;; evaluates.
    ;;
    ;; hickey-cycle-283 — own try/catch around the parent-nil send.
    ;; An exception here is logged but does NOT propagate out of
    ;; -transitionToEnd; teardown promises completion.
    (str "{\n"
         "    __strong id p = _parent;\n"
         "    NSString *sn = _parent_slot_name;\n"
         "    if (p != nil && sn != nil) {\n"
         "        @try { [(id<CXCAtom>)p nilSlot:sn]; }\n"
         "        @catch (NSException *e) {\n"
         "            NSLog(@\"[cxc teardown] parent nilSlot:%@ threw:"
         " %@ (%@) — teardown complete regardless\","
         " sn, e.name, e.reason ?: @\"\");\n"
         "        }\n"
         "    }\n"
         "}")
    :main-bootstrap
    ;; Construct the Main atom into the file-scope static that survives
    ;; across the autoreleasepool boundary into dispatch_main(). The
    ;; static declaration is emitted by the top-level emit function
    ;; before main(); here we just do the assignment.
    ;;
    ;; F50 — when main has ctor-params (capabilities), each is
    ;; auto-constructed via lower-atom-ctor (already lowered into
    ;; `:cap-init` ObjC expressions) and passed as `initWith<name>:...`
    ;; parts. Zero-cap-args form falls back to plain `-init`.
    (str "cxc_main_atom = [[" (:class-name node) " alloc] "
         (init-with-parts-str (:cap-args node) :name
                              #(emit-expr (:cap-init %)))
         "];")
    :nil-slot-branch
    ;; One arm of parent's -nilSlot: switch — sets the named slot ivar
    ;; to nil when the incoming slotName matches. isEqualToString: is
    ;; used because the caller (child) copied the slot name; not
    ;; necessarily pointer-equal to any literal here.
    (str "if ([slotName isEqualToString:@\""
         (escape-c-string (:slot-name node)) "\"]) { _"
         (:slot-name node) " = nil; return; }")
    :sync-send-checked
    ;; Q1 (2026-08-26) — bare sync `|>` capture-and-rethrow. The
    ;; sync-send helper now returns the target's re-raised NSException
    ;; (nil on success). Discarding the return would silently swallow
    ;; the failure — sender's own F48 wrap would never see it. Emit
    ;; captures the return, and if non-nil re-throws so the sender's
    ;; F48 catches (preserving pre-Q1 behavior: bare `|>` failure
    ;; kills the sender's atom too). Sync sends with `or:` arms go
    ;; through `:sync-send-with-recovery` (different emit — dispatches
    ;; arms instead of re-throwing).
    (let [send-c (emit-expr (:send-call node))]
      (str "{\n"
           "    NSException *__cxc_bs = " send-c ";\n"
           "    if (__cxc_bs) @throw __cxc_bs;\n"
           "}"))
    :sync-send-with-recovery
    ;; L9 (2026-08-26) — sync `|>` send with an `or:` recovery chain.
    ;; Wraps the send-call in an @try; the @catch runs the first
    ;; matching arm body if the target's transition threw (F48
    ;; rollback path).
    ;;
    ;; Under Layer 4 single-main-queue, `cxc_wait_for_processing` runs
    ;; the block synchronously on the caller's frame; exceptions
    ;; propagate through and land here. F32 concurrent queues will
    ;; need a dedicated helper (`cxc_wait_for_processing_or_fail`) that
    ;; captures the failure across the dispatch_sync boundary; MVP
    ;; assumes Layer 4 semantics.
    ;;
    ;; Q1 (2026-08-26) — runtime routing complete: F48 re-raises after
    ;; cleanup; `cxc_wait_for_processing` captures on the sender's
    ;; frame and returns the NSException; this emit reads the return
    ;; value directly (no outer @try — the exception never crosses
    ;; a queue boundary under F32 which would be UB).
    ;;
    ;; Track B/3 arm dispatch shape:
    ;;   1. Extract `__cxc_reason` from `e.userInfo[@"reason"]` (Track
    ;;      A/4 boxed reasons travel there).
    ;;   2. Synthesize `_Cxc_R__Cxc_Uncaught` for non-typed catches so
    ;;      `or Uncaught(msg: let m):` arms see a uniform reason object
    ;;      (mirrors L12c catch-side behavior).
    ;;   3. For each arm:
    ;;        typed  →  if ([__cxc_reason isKindOfClass:[<box-name> class]]) { <body> }
    ;;        bind   →  { <var-decl> <body> }   (catchall)
    ;;        bare   →  { <body> }              (catchall)
    ;;      Emitted as an if / else-if chain in source order.
    ;;   4. Fallthrough: `@throw;` re-raises the caught NSException so
    ;;      unmatched failures propagate up to the enclosing F48 catch.
    ;;      Skipped when the chain contains a catchall (bare / bind).
    (let [send-c              (emit-expr (:send-call node))
          [chain fallthrough] (recovery-arm-chain (:arms node))]
      (str "{\n"
           "    NSException *__cxc_or_e = " send-c ";\n"
           "    if (__cxc_or_e) {\n"
           (indent-lines 8 (extract-and-synth-uncaught-reason-c "__cxc_or_e")) "\n"
           (indent-lines 8 (str chain fallthrough))
           "\n    }\n"
           "}"))
    :end-catch-wrap
    ;; BEAM-style error containment (design §20). Wraps a transition-
    ;; branch body: any exception thrown by then:/do:/invariants
    ;; routes the atom to -transitionToEnd (parent sees slot nil, can
    ;; react). Selector `_cmd` is auto-provided by ObjC — names the
    ;; failing message in the log. Atom-local failure; the process
    ;; stays alive.
    ;;
    ;; L12c (2026-08-26) — before teardown, fire the companion
    ;; `<msg>_failed(reason:)` emit method if present. Runtime uses
    ;; `respondsToSelector:` so the dispatch is silent-by-default:
    ;; atoms whose companion has no subscribers never had that emit
    ;; method synthesized (per L12b's demand-driven augmentation), so
    ;; the branch is a no-op.
    ;;
    ;; Track A/5 (2026-08-26) — the reason payload is now the boxed
    ;; reason record carried on `e.userInfo[@\"reason\"]` (Track A/4
    ;; boxes typed `|:` failures into `_Cxc_R_<T>` and throws with
    ;; userInfo). Non-`|:` exceptions (Cocoa exceptions bubbling up
    ;; from then:/do: bodies) don't carry a reason box yet — Track
    ;; A/6 will land the Uncaught prelude record and box those on
    ;; the catch side. Until then, non-typed catches pass nil, which
    ;; subscribers see as a nil arm scrutinee (id-typed dispatch is
    ;; nil-safe: every `isKindOfClass:` on nil returns NO, so wildcard
    ;; fires or the arm chain no-ops).
    ;; hickey-cycle-276 (2026-11-21) — round 2 finding #9. Inner @try
    ;; around the companion call so a notification throw is logged
    ;; and swallowed while teardown + @throw always fire. Bare @throw
    ;; inside the outer catch rethrows the original `e`, not the
    ;; inner notification exception.
    ;;
    ;; hickey-cycle-278 (2026-11-21) — round 2 finding #4. The
    ;; companion selector is lowered as `:companion-selector` data
    ;; now, not reconstructed from `_cmd` by splitting at "With" at
    ;; runtime. For dot-sourced receives (stream subscriptions)
    ;; there's no companion convention, so the field is nil and we
    ;; skip the dispatch entirely — making explicit what the old
    ;; code did accidentally via a `respondsToSelector:` miss on a
    ;; garbage reconstructed selector.
    (let [block         (emit-body 4 (:body node))
          companion-sel (:companion-selector node)
          companion-dispatch
          (if companion-sel
            (str "        SEL __cxc_comp = @selector(" companion-sel ");\n"
                 "        if ([self respondsToSelector:__cxc_comp]) {\n"
                 "            @try {\n"
                 "                ((void (*)(id, SEL, id))objc_msgSend)(self, __cxc_comp, __cxc_reason);\n"
                 "            } @catch (NSException *__cxc_notify_e) {\n"
                 "                NSLog(@\"[cxc atom fail] companion %s threw during failure notification: %@ (%@) — teardown continues\", "
                 "\"" companion-sel "\", __cxc_notify_e.name, __cxc_notify_e.reason);\n"
                 "            }\n"
                 "        }\n")
            ;; Dot-sourced receive (field.event stream handler) —
            ;; no companion selector; skip the dispatch.
            "")]
      (str "@try {\n"
           block
           "\n} @catch (NSException *e) {\n"
           "    NSLog(@\"[cxc atom fail] %@[%p] caught %@ during -%@ (phase=%@)\", "
           "NSStringFromClass([self class]), self, e.name, "
           "NSStringFromSelector(_cmd), _phase);\n"
           ;; REPL #3 (2026-11-30) — stash the exception on the atom
           ;; BEFORE companion-dispatch + transitionToEnd + re-throw, so
           ;; `last_error <atom>` surfaces it even if the atom ends.
           (when-not *no-repl?*
             "    _cxc_atom_record_error(self, e, sel_getName(_cmd), _phase);\n")
           ;; Pause-on-raise (2026-11-30) — if the Trace cap has the flag
           ;; on, suspend the atom's own_queue and return before any
           ;; cleanup runs. The pre-raise state snapshot is coherent (the
           ;; raising body didn't commit), companion-dispatch doesn't
           ;; fire (atom isn't ending), transitionToEnd doesn't fire
           ;; (atom isn't ending), rethrow doesn't fire (async catches
           ;; are unaware the atom raised; sync sends are undefined
           ;; against a paused atom under single-queue). REPL can then
           ;; inspect, redef, resume. See
           ;; docs/design/trace-as-runtime-artifact.md.
           (when-not *no-repl?*
             "    if (_cxc_atom_pause_from_catch(self)) { return; }\n")
           "    {\n"
           (indent-lines 8 (extract-and-synth-uncaught-reason-c "e")) "\n"
           companion-dispatch
           "    }\n"
           "    [self transitionToEnd];\n"
           ;; Q1 (2026-08-26) — re-throw after cleanup so sync-send
           ;; callers see the failure. Cleanup (log + companion emit +
           ;; transitionToEnd) already fired; the re-raise gives the
           ;; sender's `cxc_wait_for_processing` a chance to capture
           ;; and dispatch its `or:` arms. Async senders' cxc_send_async
           ;; wrapper swallows-with-log so the process doesn't crash;
           ;; sync senders without `or:` re-raise into their own F48.
           "    @throw;\n"
           "}"))
    :end-catch-log-only
    ;; Same shape but for -transitionToEnd's own body: an exception
    ;; here MUST NOT re-invoke transitionToEnd (design §20 loop guard).
    ;; The idempotency check would swallow re-entry anyway, but keeping
    ;; the catch a pure log avoids ambiguity.
    (let [block (emit-body 4 (:body node))]
      (str "@try {\n"
           block
           "\n} @catch (NSException *e) {\n"
           "    NSLog(@\"[cxc atom fail during -> end] %@[%p] caught %@ during -%@\", "
           "NSStringFromClass([self class]), self, e.name, "
           "NSStringFromSelector(_cmd));\n"
           "}"))
    :transition-branch
    ;; One arm of a first-match dispatch for a message-selector method.
    ;; Guard = `_phase == kA_phase_source` && arm-head `|:` propositions
    ;; (already AND-folded by lower). Body runs then:/phase-update/do:,
    ;; then early-returns so subsequent branches don't fire.
    ;;
    ;; L10.b (2026-08-25) — when `:source-phase-const` is nil, this is
    ;; a wildcard-source arm (`* <: msg -> *` reclassified because a
    ;; concrete arm on the same message exists). Emit without the
    ;; phase-eq guard; the arm fires in any phase not caught by an
    ;; earlier (concrete) branch. Branches are ordered concrete-first
    ;; per L10.b sort, so first-match dispatch honors the ratified
    ;; concrete-over-* precedence.
    (let [phase-const (:source-phase-const node)
          phase-eq    (when phase-const (str "_phase == " phase-const))
          ;; 2026-09-27 — arm-head guards whose inferred type is
          ;; Optional<Bool> (e.g. `|: x < limit` on nullable numeric
          ;; fields) wrap as `.present && .value` so a nil operand
          ;; degrades to `false` in guard position rather than leaking
          ;; a _Cxc_Optional_Bool into a BOOL context.
          arm-guard-c (when (:guard node)
                        (if (:guard-cond-envelope? node)
                          (str "({ _Cxc_Optional_Bool __cxc_ag = ("
                               (emit-expr (:guard node))
                               "); __cxc_ag.present && __cxc_ag.value; })")
                          (emit-expr (:guard node))))
          guard       (cond
                        (and phase-eq arm-guard-c)
                        (str "(" phase-eq ") && (" arm-guard-c ")")
                        phase-eq                phase-eq
                        arm-guard-c             arm-guard-c
                        :else                   "1")
          body        (str/join "\n" (map emit-stmt (:body node)))
          arm-idx     (or (:arm-index node) 0)
          src-line    (:src-line node)
          extra       (str "arm=" arm-idx
                           (when src-line (str ",line=" src-line)))
          trace-line  (str "CXC_TRACE_EX(\"arm\", nil, self, "
                           "[NSStringFromSelector(_cmd) UTF8String], \""
                           extra "\");\n")
          ;; Evaluate guard into a temp so trace + `if` share one
          ;; evaluation and short-circuit ordering across arms is
          ;; preserved. Guard exprs are pure per spec, so the temp
          ;; is behavior-equivalent. Trace fires unconditionally
          ;; (regardless of result) so we can tell "guard evaluated
          ;; to false" from "an earlier arm returned first" in the
          ;; log.
          guard-eval-trace
          (str "CXC_TRACE_EX(\"guard_eval\", nil, self, "
               "[NSStringFromSelector(_cmd) UTF8String], "
               "__cxc_g ? \"" extra ",result=1\" : \""
               extra ",result=0\");")]
      (str "{ BOOL __cxc_g = (" guard ");\n"
           "#ifdef CXC_TRACE_ENABLED\n"
           "  " guard-eval-trace "\n"
           "#endif\n"
           "if (__cxc_g) {\n" (indent-lines 4 (if (str/blank? body)
                                                (str trace-line "return;")
                                                (str trace-line body "\nreturn;")))
           "\n} }"))
    :coverage-abort
    ;; L13 (2026-08-25) — runtime fallback for the transition-arm
    ;; coverage requirement (Option B). Fires when the receiver's
    ;; phase matches this dispatch group but no arm's `|:` guard held.
    ;; Diagnostic names the message + phase so ops can locate the
    ;; missing arm without instrumentation.
    (let [sel   (:msg-selector node)
          phase (:phase-const node)]
      (str "CXC_TRACE_EX(\"no_arm\", nil, self, \"" (escape-c-string sel)
           "\", \"phase=" (escape-c-string phase) "\");\n"
           "fprintf(stderr, \"cxc coverage: no arm's `|:` held for `"
           (escape-c-string sel) "` in phase " (escape-c-string phase)
           " on %s\\n\", "
           "[NSStringFromClass([self class]) UTF8String]);\n"
           "abort();"))
    :state-snapshot-init
    ;; F33 L2.b — atomic snapshot of `data:` fields at method entry.
    ;; Emits `<Atom>_State __cxc_snap = { ._f1 = _f1, ._f2 = _f2, ... };`.
    ;; L2.c toggles the `:ident` sf-branch to read through `__cxc_snap._<f>`
    ;; via a ctx `:snapshot-name` entry.
    ;;
    ;; F32 L4.e.α (2026-08-24) — under `!CXC_SINGLE_MAIN_QUEUE` the
    ;; snapshot sources from the committed `_state` slot instead of
    ;; ivars. `_cxc_atom_state_ptr` is nil-safe (returns NULL pre-
    ;; first-commit); the ternary falls back to a zero-init struct so
    ;; the first observation on a not-yet-seeded atom sees a well-
    ;; defined snapshot rather than dereferencing NULL. In practice
    ;; L4.d.β.α's initial-state-commit seed guarantees `_state` is
    ;; populated by the end of `cxc_stateInit`, so the NULL fallback
    ;; is defense-in-depth. Under the default flag the ivar-sourced
    ;; init stays (byte-identical). Substrate for L4.e.β retiring
    ;; per-field ivar writes at `:commit-next-state` (self-reads via
    ;; snapshot no longer depend on ivars).
    (let [cn     (:class-name node)
          fields (:data-fields node)
          inits  (->> fields
                      (map (fn [f]
                             (str "._" (:name f) " = _" (:name f))))
                      (str/join ", "))
          ;; state_snap trace, gated at runtime by cxc_trace_full (set
          ;; from CXC_TRACE_LEVEL=full env var) so default trace stays
          ;; lean. Per-field format follows the int/ptr dispatch used
          ;; by field_write / obs_return; unknown types render as `?`.
          per-field (->> fields
                         (map (fn [f]
                                (let [lv (str "__cxc_snap._" (:name f))
                                      [frag arg-vec] (fmt-value-expr (:c-type f) lv)]
                                  {:pair (str (:name f) "=" frag)
                                   :args arg-vec})))
                         (into []))
          fmt-str (str/join "," (map :pair per-field))
          args    (->> per-field (mapcat :args) (str/join ", "))
          snap-trace
          (str "#ifdef CXC_TRACE_ENABLED\n"
               "cxc_trace_init();\n"
               "if (cxc_trace_full) {\n"
               "    char __cxc_sn[1024];\n"
               "    snprintf(__cxc_sn, sizeof(__cxc_sn), \"" fmt-str "\""
               (when (seq args) (str ", " args))
               ");\n"
               "    CXC_TRACE_EX(\"state_snap\", nil, self, "
               "[NSStringFromSelector(_cmd) UTF8String], __cxc_sn);\n"
               "}\n"
               "#endif")]
      (str "#if !CXC_SINGLE_MAIN_QUEUE\n"
           cn "_State *__cxc_snap_src = ("
           cn "_State *)_cxc_atom_state_ptr(&_state);\n"
           cn "_State __cxc_snap = __cxc_snap_src ? *__cxc_snap_src : ("
           cn "_State){0};\n"
           "#else\n"
           cn "_State __cxc_snap = { " inits " };\n"
           "#endif\n"
           snap-trace))
    :next-state-init
    ;; F33 L3.a — next-state bag init as copy of the entry snapshot.
    ;; Emits `<Atom>_State __cxc_next = __cxc_snap;`. L3.b redirects
    ;; `then:` writes to `__cxc_next._<f>` and inserts a commit
    ;; sequence; L3.c reads invariants against the bag pre-commit.
    (let [cn (:class-name node)]
      (str cn "_State __cxc_next = __cxc_snap;"))
    :initial-state-commit
    ;; F32 L4.d.β.α (2026-08-24) — post-init seed of the concurrent-
    ;; mode `_state` slot from the freshly-populated ivars. Runs at
    ;; the end of `cxc_stateInit` after all defaults + on-enter
    ;; effects have landed on the raw ivars. Without this seed, the
    ;; first cross-atom reader under concurrent mode would see a nil
    ;; `_state` (never committed) and `_cxc_atom_state_ptr` would
    ;; return NULL — L4.d.β's guarded read path needs a populated
    ;; slot to be safe on the first observation. Redundant when a
    ;; transition fires during init (L4.c's dual-write already
    ;; committed `_state`); the reseed is idempotent and only
    ;; allocates one extra wrapper. Under the default preprocessor
    ;; flag the whole block guards out; zero cost.
    (let [cls-name (or (:class-name node) (:atom-name node))
          fields    (:data-fields node)
          inits     (->> fields
                         (map (fn [f]
                                (str "._" (:name f) " = _" (:name f))))
                         (str/join ", "))]
      (str "#if !CXC_SINGLE_MAIN_QUEUE\n"
           "{\n"
           "    " cls-name "_State __cxc_init = { " inits " };\n"
           "    _cxc_state_commit(&_state, &__cxc_init, sizeof("
           cls-name "_State));\n"
           "}\n"
           "#endif"))
    :commit-next-state
    ;; F33 L3.b — atomic commit of the next-state bag.
    ;;
    ;; F32 L4.e.β (2026-08-24) — terminal shape. Per-field ivar
    ;; writes (`_<f> = __cxc_next._<f>;`) and the state-slot commit
    ;; (`_cxc_state_commit(&_state, &__cxc_next, ...)`) are now
    ;; mutually-exclusive branches on `CXC_SINGLE_MAIN_QUEUE`.
    ;; Under the default preprocessor flag (`CXC_SINGLE_MAIN_QUEUE=1`)
    ;; only the per-field ivar writes fire — behavior is byte-
    ;; identical to F33 L3.b modulo the `#if …#endif` markers.
    ;; Under concurrent mode (`CXC_SINGLE_MAIN_QUEUE=0`) only the
    ;; state-commit fires; the ivars go stale but no reader touches
    ;; them (L4.d.β.β retired cross-atom ivar reads; L4.e.β.1/.2.α/.3
    ;; retired self, observable, and -checkInvariants ivar reads —
    ;; all now route via `_state` snapshots). Slot-setter fields
    ;; (subscription lifecycle) are excluded upstream by the lower
    ;; site's `field-needs-slot-setter?` filter — their writes go
    ;; through the setter directly and don't participate in the
    ;; state-bag commit.
    (let [fields (:data-fields node)
          ;; F32 L4.c originally read :atom-name here; that emits
          ;; `sizeof(main_State)` for the main atom's transitions —
          ;; wrong, since main's state struct is `CxcMain_State`.
          ;; Prefer :class-name (added by the lower site alongside
          ;; :atom-name), fall back to :atom-name for programs whose
          ;; transitions still surface only the atom name (all
          ;; non-main atoms have class-name == atom-name).
          cls-name  (or (:class-name node) (:atom-name node))
          ivar-commits (->> fields
                            (map (fn [f]
                                   (str (field-write-trace f)
                                        "_" (:name f) " = __cxc_next._" (:name f) ";")))
                            (str/join "\n"))]
      (str "#if CXC_SINGLE_MAIN_QUEUE\n"
           ivar-commits "\n"
           "#else\n"
           "_cxc_state_commit(&_state, &__cxc_next, sizeof("
           cls-name "_State));\n"
           "#endif"))
    :queue-init
    ;; F32 L1 (2026-08-24) — per-atom serial queue. Target selection is
    ;; preprocessor-guarded on CXC_SINGLE_MAIN_QUEUE (default 1, defined
    ;; in cxc-runtime-helpers). Under single-queue mode every atom's
    ;; queue targets main — Layer 4 behavior, deterministic single-
    ;; threaded execution. Under concurrent mode the CxcMain atom stays
    ;; main-targeted (dispatch_main() drives its blocks) while every
    ;; other atom targets the global concurrent pool at QOS_CLASS_DEFAULT.
    ;; Uses NSStringFromClass rather than referencing CxcMain directly
    ;; because CxcMain is only emitted when the program declares a main
    ;; atom; string compare is safe for programs that don't. The queue
    ;; itself is always DISPATCH_QUEUE_SERIAL — target changes affect
    ;; *where* blocks run, not whether they serialize (spec §1.11
    ;; per-atom serial invariant).
    (str "{\n"
         "    NSString *cxc_qlabel = [NSString stringWithFormat:@\"cxc.%@.%p\","
         " NSStringFromClass([self class]), self];\n"
         "    " (:ivar node)
         " = dispatch_queue_create([cxc_qlabel UTF8String], DISPATCH_QUEUE_SERIAL);\n"
         "#if CXC_SINGLE_MAIN_QUEUE\n"
         "    dispatch_set_target_queue(" (:ivar node)
         ", dispatch_get_main_queue());\n"
         "#else\n"
         "    dispatch_queue_t __cxc_qtarget = [NSStringFromClass([self class]) isEqualToString:@\"CxcMain\"]\n"
         "        ? dispatch_get_main_queue()\n"
         "        : dispatch_get_global_queue(QOS_CLASS_DEFAULT, 0);\n"
         "    dispatch_set_target_queue(" (:ivar node)
         ", __cxc_qtarget);\n"
         "#endif\n"
         "}")
    :mailbox-sem-init
    ;; Q2 (2026-08-26) — bounded(N) mailbox semaphore. Allocated once
    ;; per atom instance at capacity N in structuralSetup; consumed by
    ;; the bounded runtime helpers (cxc_send_async_bounded /
    ;; cxc_wait_for_processing_bounded). Only emitted when the def-atom
    ;; carries `:queue-config {:kind :bounded :capacity N}`; unbounded
    ;; atoms never allocate one.
    (str (:ivar node) " = dispatch_semaphore_create("
         (:capacity node) ");")
    :hashtable-init
    ;; NSHashTable with weak-object membership: subscribers can dealloc
    ;; freely, entries auto-disappear (design §18). Zero-cost when no
    ;; subscribers ever register.
    (str (:ivar node) " = [NSHashTable weakObjectsHashTable];")
    :maptable-weak-strong-init
    ;; hickey-cycle-315 — NSMapTable keyed on subscriber (weak) with
    ;; strong _CxcXf block values. Weak keys so a subscriber dealloc
    ;; drops the transducer alongside it; strong values so the block
    ;; survives past the caller's scope.
    (str (:ivar node)
         " = [NSMapTable mapTableWithKeyOptions:NSMapTableWeakMemory"
         " valueOptions:NSMapTableStrongMemory];")
    :stream-fanout
    ;; Emit-method body for a compiler-synthesized stream. Iterates the
    ;; subscriber hashtable and cxc_send_async's each with a block that
    ;; dispatches the compile-time-known subscriber-side selector
    ;; (`cxc_stream_<name>_from_<Source>[With<k>:]`).
    ;;
    ;; hickey-cycle-315 — events route through the subscriber's
    ;; transducer (if any) before dispatch. The transducer block
    ;; returns NO to signal end-of-subscription; we defer removal to
    ;; after the enumeration to avoid mutation during iteration. For
    ;; streams with a typed payload arg, the transducer signature is
    ;; `BOOL (^)(id sender, <c-type> <name>, void (^)(id, <c-type>))`
    ;; and `.map(f)` may rewrite the payload via the continuation.
    (let [ivar           (:ivar node)
          xf-ivar        (:xf-ivar node)
          sel            (:selector node)
          keys           (:arg-names node)
          payload-c-types (:payload-c-types node)
          payload-names   (:payload-names node)
          arg-value (fn [k] (if (= "sender" k) "self" k))
          ;; Direct dispatch (no xf): same send call as always, args
          ;; read straight from the method-param locals.
          send-expr-direct (objc-send-str "sub" sel keys arg-value)
          dispatch-direct  (str "cxc_send_async(sub, \""
                                (escape-c-string sel)
                                "\", ^{ " send-expr-direct "; });")
          ;; Typed-xf dispatch: build `_dispatch` as a block that
          ;; captures `sub` + the (possibly rewritten) payload, and
          ;; have the transducer call it via its `_k` continuation.
          xf-signature-cast
          (if (empty? payload-c-types)
            "BOOL (^)(id, void (^)(id))"
            (str "BOOL (^)(id"
                 (apply str (map #(str ", " %) payload-c-types))
                 ", void (^)(id"
                 (apply str (map #(str ", " %) payload-c-types))
                 "))"))
          xf-decl-for-name
          (fn [nm]
            (if (empty? payload-c-types)
              (str "BOOL (^" nm ")(id, void (^)(id))")
              (str "BOOL (^" nm ")(id"
                   (apply str (map #(str ", " %) payload-c-types))
                   ", void (^)(id"
                   (apply str (map #(str ", " %) payload-c-types))
                   "))")))
          dispatch-params
          (if (empty? payload-c-types)
            "id _s"
            (str "id _s"
                 (apply str (map-indexed (fn [i ct]
                                           (str ", " ct " _p" i))
                                         payload-c-types))))
          ;; dispatch block's body reads _s + _p0 .. _pn into the
          ;; existing stream-selector call, substituting _s for sender
          ;; and _pi for each payload name.
          dispatch-arg-value
          (fn [k]
            (cond
              (= "sender" k) "_s"
              :else
              (let [idx (.indexOf ^java.util.List payload-names k)]
                (if (neg? idx) k (str "_p" idx)))))
          send-expr-dispatch (objc-send-str "sub" sel keys dispatch-arg-value)
          dispatch-block-body (str "cxc_send_async(sub, \""
                                   (escape-c-string sel)
                                   "\", ^{ " send-expr-dispatch "; });")
          xf-call-args
          (if (empty? payload-c-types)
            "self, _dispatch"
            (str "self, "
                 (str/join ", " payload-names)
                 ", _dispatch"))]
      (if xf-ivar
        (str "NSMutableArray *_dead = nil;\n"
             "for (id sub in " ivar ") {\n"
             "    id _xf_id = [" xf-ivar " objectForKey:sub];\n"
             "    if (_xf_id == nil) {\n"
             "        " dispatch-direct "\n"
             "    } else {\n"
             "        void (^_dispatch)(" (if (empty? payload-c-types)
                                             "id"
                                             (str "id"
                                                  (apply str (map #(str ", " %) payload-c-types))))
                                       ") = ^(" dispatch-params ") {\n"
             "            " dispatch-block-body "\n"
             "        };\n"
             "        " (xf-decl-for-name "_xf") " = (" xf-signature-cast ")_xf_id;\n"
             "        BOOL _alive = _xf(" xf-call-args ");\n"
             "        if (!_alive) {\n"
             "            if (_dead == nil) _dead = [NSMutableArray array];\n"
             "            [_dead addObject:sub];\n"
             "        }\n"
             "    }\n"
             "}\n"
             "if (_dead != nil) {\n"
             "    for (id sub in _dead) {\n"
             "        [" ivar " removeObject:sub];\n"
             "        [" xf-ivar " removeObjectForKey:sub];\n"
             "    }\n"
             "}")
        (str "for (id sub in " ivar ") {\n"
             "    " dispatch-direct "\n"
             "}")))
    :stream-add-sub
    ;; Per-stream `-cxc_addSubscriberFor_<name>:` body. Direct
    ;; addObject under Layer 4 single-thread — all init runs on main
    ;; before dispatch_main() starts, so no concurrent mutation is
    ;; possible. The earlier design analysis suggested wrapping in
    ;; dispatch_sync(_own_queue, ^{...}) for Layer 4c multi-thread
    ;; future-proofing, but under Layer 4's queues-target-main model
    ;; that's a deadlock (main thread → dispatch_sync → queue targeting
    ;; main → waits for main thread). Layer 4c will re-add the sync
    ;; wrap once queues target concurrent globals.
    (str "[" (:ivar node) " addObject:sub];")
    :stream-add-sub-with-xf
    ;; hickey-cycle-315 — Per-stream `-cxc_addSubscriberFor_<n>:withXf:`
    ;; body. Adds the subscriber to the hashtable and records the
    ;; transducer block under that subscriber key. A nil xf registers a
    ;; subscriber without a transducer (same as the plain add path).
    (let [ivar    (:ivar node)
          xf-ivar (:xf-ivar node)]
      (str "[" ivar " addObject:sub];\n"
           "if (xf != nil) {\n"
           "    [" xf-ivar " setObject:xf forKey:sub];\n"
           "}"))
    :stream-remove-sub
    ;; Mirror of :stream-add-sub for slot-setter unsubscribe path
    ;; (Layer 4b nullable-slot dynamic subscription). NSHashTable's
    ;; removeObject: no-ops when the object isn't present, which
    ;; happens naturally at first assignment (nothing to remove yet).
    ;; hickey-cycle-315 — also drops any registered transducer so a
    ;; later re-subscribe without a combinator chain gets fresh state.
    (let [ivar    (:ivar node)
          xf-ivar (:xf-ivar node)]
      (if xf-ivar
        (str "[" ivar " removeObject:sub];\n"
             "[" xf-ivar " removeObjectForKey:sub];")
        (str "[" ivar " removeObject:sub];")))
    :slot-setter-body
    ;; Layer 4b slot setter for a nullable atom field that is a
    ;; subscription root. Sequence: early-return on identity match,
    ;; clear parent-linkage on the OLD value so its teardown won't
    ;; nilSlot: our fresh slot, unsubscribe self from each stream on
    ;; the OLD value (nil-message-safe), assign the ivar, install
    ;; parent-linkage on the NEW value so its `:>` emits route back
    ;; to us, subscribe self to each stream on the NEW value (also
    ;; nil-message-safe). No explicit nil check needed because Cocoa
    ;; nil-messaging returns 0/nil.
    ;;
    ;; 2026-10-03 — the parent-clear/install pair was missing before;
    ;; `c => Child(...)` rebinds left the new child orphaned so its
    ;; `:> encounter_done` style emits never reached the owning atom
    ;; (BOARD 2026-10-02 rebind-drops-routing item). Clearing the old
    ;; child's parent/slot linkage also prevents its later teardown
    ;; from calling `nilSlot:` on us against the fresh slot.
    (let [ivar      (:ivar node)
          streams   (:streams node)
          slot-name (:slot-name node)
          unsub-lines (->> streams
                           (map (fn [s]
                                  (str "[" ivar " cxc_removeSubscriberFor_" s ":self];")))
                           (str/join "\n    "))
          sub-lines   (->> streams
                           (map (fn [s]
                                  (str "[newValue cxc_addSubscriberFor_" s ":self];")))
                           (str/join "\n    "))
          clear-parent-line  (when slot-name
                               (str "[" ivar " cxc_installParent:nil inSlot:nil];"))
          install-parent-line (when slot-name
                                (str "[newValue cxc_installParent:self inSlot:@\""
                                     (escape-c-string slot-name) "\"];"))]
      (str "if (" ivar " == newValue) return;\n"
           (when clear-parent-line
             (str "    " clear-parent-line "\n"))
           "    " unsub-lines "\n"
           "    " ivar " = newValue;\n"
           (when install-parent-line
             (str "    " install-parent-line "\n"))
           "    " sub-lines))
    :stream-add-sub-dispatch
    ;; Generic `-cxc_addSubscriberToStream:sub:` body. If-chain over the
    ;; source atom's declared streams; unknown names log for debug
    ;; visibility rather than silently drop. Matches design §18's
    ;; serialization/restore path (subscriber-atom-ID + stream-name +
    ;; selector-name tuples on restore).
    (let [branches
          (->> (:branches node)
               (map (fn [b]
                      (str "if ([streamName isEqualToString:@\""
                           (escape-c-string (:stream-name b))
                           "\"]) { [self " (:selector b) "sub]; return; }")))
               (str/join "\n"))]
      (str branches
           "\nNSLog(@\"cxc: unknown stream `%@` on %@\", "
           "streamName, [self class]);"))
    ;; BOARD-26 follow-on: any other expression kind in statement
    ;; position emits as `expr;` so the value is evaluated and
    ;; discarded, matching C/ObjC stmt-position semantics. This makes
    ;; emit-expr the single source of truth for which expression kinds
    ;; are valid; stmt-side no longer has to enumerate value nodes in
    ;; parallel. Statement-only shapes (`:return`, `:assign`, ...) stay
    ;; in the explicit branches above.
    (str (emit-expr node) ";")))

(defn- indent-lines [n s]
  (let [pad (str/join (repeat n " "))]
    (->> (str/split-lines s)
         (map #(str pad %))
         (str/join "\n"))))

(defn- emit-body [n-spaces stmts]
  (indent-lines n-spaces (str/join "\n" (map emit-stmt stmts))))

;; ---------------------------------------------------------------------------
;; C struct emission (records → value-typed structs, no methods yet)
;; ---------------------------------------------------------------------------

(defn- emit-reason-box
  "Track A/2.a (2026-08-26) — one reason-box wrapper class per user
   record. Layout: `@interface _Cxc_R_<T> : NSObject { @public <T> value; }
   @end / @implementation _Cxc_R_<T> @end`. The `@public` ivar exposes
   the wrapped struct so receiver-side `<:` dispatch can destructure
   fields via `((_Cxc_R_<T> *)tmp)->value.<field>` without needing a
   custom accessor per field.

   The wrapper carries no methods and no init customization; alloc/init
   yields a zero-initialized `value`, which callers overwrite before
   throwing. Emitted after `:structs` so the wrapped `<T>` struct type
   is in scope."
  [rb]
  (str "@interface " (:name rb) " : NSObject { @public "
       (:struct-c-type rb) " value; } @end\n"
       "@implementation " (:name rb) " @end"))

(defn- emit-struct [s]
  ;; F37 L6 (2026-08-27) — a `:raw-c-decl` shape (used for the per-record
  ;; `_Cxc_DecodeOutcome_<R>` synthesis) carries the full typedef text
  ;; in `:text` so nested-struct / union / #define shapes we don't
  ;; generalize yet emit verbatim. Regular `:c-struct` fields still
  ;; render via the field-list path unchanged.
  (if (= :raw-c-decl (:node s))
    (:text s)
    (let [decls (->> (:fields s)
                     (map (fn [f] (str "    " (:c-type f) " " (:name f) ";")))
                     (str/join "\n"))]
      (str "typedef struct {\n" decls "\n} " (:name s) ";"))))

(defn- emit-c-enum
  "Value-only enum → C typedef enum. Pre-F16: bare `typedef enum { E_a,
   E_b } E;` with declaration-order integer tags. F16 L2: raw-value
   enums render `typedef enum : <raw-c-type> { E_a = <v>, E_b = <v> } E;`
   using the clang typed-enum extension. Underlying type is the
   smallest fitting unsigned integer from the parsed raw values."
  [e]
  (let [raw-vals   (:raw-values e)
        raw-c-type (:raw-c-type e)
        members    (if raw-vals
                     (->> (map vector (:cases e) raw-vals)
                          (map (fn [[c v]] (str "    " (:name e) "_" c " = " v)))
                          (str/join ",\n"))
                     (->> (:cases e)
                          (map (fn [c] (str "    " (:name e) "_" c)))
                          (str/join ",\n")))
        header     (if raw-vals
                     (str "typedef enum : " raw-c-type " {\n")
                     "typedef enum {\n")]
    (str header members "\n} " (:name e) ";")))

(defn- emit-c-tagged-enum
  "F16 L1 — tagged-union representation for an enum with payload cases.

   Emits three coupled declarations:
     1. `<Enum>_Tag` enum for the discriminator (one member per case
        named `<Enum>_Tag_<case>`; index-order tag values match the
        pre-F16 `<Enum>_<case>` scheme so cross-enum diagnostics stay
        stable).
     2. Per payload-carrying case, an inner struct
        `<Enum>_Payload_<case>` naming the payload fields. Named-only
        per §3.7.1 — the field names come from the parsed payload
        param list.
     3. The outer `<Enum>` struct: tag field + anonymous union
        containing one member per case (bare cases contribute nothing;
        payload cases contribute their `<Enum>_Payload_<case>` inner
        struct at member name `<case>`).

   Empty-union-member sanity: an enum with only bare cases wouldn't
   reach this path — `lower-enum` picks the plain `:c-enum` rep for
   value-only enums. When a mixed enum has at least one payload case,
   bare cases occupy the union without members (no data to store);
   they exist only as tag values."
  [e]
  (let [ename    (:name e)
        entries  (:entries e)
        tag-name (str ename "_Tag")
        tag-members (->> entries
                         (map (fn [ce] (str "    " tag-name "_" (:name ce))))
                         (str/join ",\n"))
        tag-typedef (str "typedef enum {\n" tag-members "\n} " tag-name ";")
        ;; A2 (2026-09-03) — ARC forbids `__strong` ObjC references
        ;; inside union members because the runtime can't decide which
        ;; tag's payload to retain/release when the outer struct is
        ;; copy-initialized. Reference-typed payload fields
        ;; (`NSString *`, `id`, `<Class> *`, `<Class> **`, etc.) get
        ;; `__unsafe_unretained` so ARC skips lifetime management on
        ;; those slots. MVP lifetime model: payloads must be backed by
        ;; a strong reference in the enclosing scope (string literals
        ;; are image-lifetime; other refs must be held elsewhere).
        annotate-c-type
        (fn [ct]
          (if (objc-pointer-c-type? ct)
            (str "__unsafe_unretained " ct)
            ct))
        inner-structs
        (->> entries
             (filter #(seq (:payload %)))
             (map (fn [ce]
                    (let [fields (->> (:payload ce)
                                      (map (fn [f]
                                             (str "    " (annotate-c-type (:c-type f)) " "
                                                  (:name f) ";")))
                                      (str/join "\n"))]
                      (str "typedef struct {\n" fields "\n} "
                           ename "_Payload_" (:name ce) ";"))))
             (str/join "\n\n"))
        union-members
        (->> entries
             (filter #(seq (:payload %)))
             (map (fn [ce]
                    (str "        " ename "_Payload_" (:name ce)
                         " " (:name ce) ";")))
             (str/join "\n"))
        outer (str "typedef struct {\n"
                   "    " tag-name " tag;\n"
                   "    union {\n" union-members "\n    } data;\n"
                   "} " ename ";")]
    (str/join "\n\n"
              (remove str/blank? [tag-typedef inner-structs outer]))))

(defn- emit-any-enum
  "Dispatch on the enum node kind (value-only `:c-enum` vs tagged
   `:c-tagged-enum`, F16 L1)."
  [e]
  (case (:node e)
    :c-enum        (emit-c-enum e)
    :c-tagged-enum (emit-c-tagged-enum e)))

;; ---------------------------------------------------------------------------
;; C function emission (record methods → free functions)
;; ---------------------------------------------------------------------------

(defn- emit-param [p]
  (str (:c-type p) " " (:name p)))

(defn- emit-function-prototype
  "Emit a C prototype `<ret> <name>(<params>);` — no body. Used to
   forward-declare synthesized functions so nested-record encoding
   in F37 Landing 4 (and any future mutually-recursive synthesized
   fns) can dispatch across declaration order."
  [f]
  (let [params (str/join ", " (map emit-param (:params f)))]
    (str (:return-type f) " " (:name f) "(" params ");")))

(defn- emit-function [f]
  (let [params (str/join ", " (map emit-param (:params f)))
        body   (emit-body 4 (:body f))]
    (str (:return-type f) " " (:name f) "(" params ") {\n"
         body
         "\n}")))

;; ---------------------------------------------------------------------------
;; ObjC class emission — @interface + @implementation for a def-atom
;; ---------------------------------------------------------------------------

(defn- prop-attrs-string [attrs]
  (if (seq attrs)
    (str "(" (str/join ", " attrs) ")")
    ""))

(defn- emit-property [p]
  (let [attrs (prop-attrs-string (:attrs p))
        space (if (str/blank? attrs) "" " ")
        c-type (:c-type p)
        nm     (:name p)]
    (if (and (string? c-type) (.contains ^String c-type "(^)"))
      ;; Layer 6 Step 12 — ObjC block-typed property. Name goes INSIDE
      ;; the `^()`: `void (^cb)(void)`, not `void (^)(void) cb`. Same
      ;; goes for the ivar signature generated by @synthesize.
      (str "@property " attrs space
           (.replace ^String c-type "(^)" (str "(^" nm ")"))
           ";")
      (str "@property " attrs space c-type " " nm ";"))))

(defn- method-signature
  "ObjC instance-method signature. Zero-arg → `- (T)selector`; with args
   → `- (T)part1:(T1)name1 part2:(T2)name2`. Uses the selector-with-
   colons convention from cxc.lower/objc-method-selector."
  [m]
  (let [sel (:selector m)
        ps  (:params m)]
    (if (empty? ps)
      (str "- (" (:return-type m) ")" sel)
      (let [parts (str/split sel #":")             ; strips trailing empties
            body  (str/join " "
                            (map (fn [part p]
                                   (str part ":(" (:c-type p) ")" (:name p)))
                                 parts ps))]
        (str "- (" (:return-type m) ")" body)))))

(declare init-signature)

(defn emit-interface
  "Emit the ObjC `@interface <Atom> : <Super> { ... } ... @end` block
   for an atom class. Includes @property decls, custom init signature,
   and all message handler signatures.

   Public because hot-reload delta modules need the class @interface
   visible in the delta TU so ivar access + selector dispatch
   type-check against the host's class."
  [cls]
  (let [props     (->> (:properties cls)
                       (map emit-property)
                       (map #(str "  " %))
                       (str/join "\n"))
        ;; Custom -initWith... needs an @interface declaration too, else
        ;; call sites using the class through a bare `id` can't type-check
        ;; the selector. Bare `-init` inherits from NSObject and needs no
        ;; extra declaration; only emit when init-params are non-empty.
        init-decl (when (seq (:init-params cls))
                    (str "  " (init-signature (:init-params cls)) ";"))
        method-decls (->> (:methods cls)
                          (map #(str "  " (method-signature %) ";"))
                          (str/join "\n"))
        body-parts (remove str/blank? [props init-decl method-decls])
        body       (if (empty? body-parts) "" (str "\n" (str/join "\n" body-parts) "\n"))
        ;; F32 L4.b.β (2026-08-24) — per-atom `_Atomic id _state` ivar
        ;; declared under `!CXC_SINGLE_MAIN_QUEUE` so L4.c can wire
        ;; commits and L4.d can wire cross-atom reads without a
        ;; separate flip on the class shape. Ivars block is emitted
        ;; between the superclass and the @property/method
        ;; declarations (canonical ObjC placement). Under the default
        ;; preprocessor flag the whole block guards out; classes
        ;; declare zero extra ivars and existing emit is byte-
        ;; identical.
        ivars-block "\n{\n#if !CXC_SINGLE_MAIN_QUEUE\n    _Atomic id _state;\n#endif\n}"]
    (str "@interface " (:name cls) " : " (:superclass cls) ivars-block body "@end")))

(defn- init-signature
  "Build the ObjC init method signature. No params → `- (instancetype)init`.
   With params → `- (instancetype)initWith<first>:(<type>)<name> <name>:(<type>)<name> ...`.
   The `initWith` prefix + uppercase W satisfies ARC's init-family rule."
  [init-params]
  (str "- (instancetype)"
       (init-with-parts-str init-params :name
                            #(str "(" (:c-type %) ")" (c-safe-id (:name %))))))

(defn emit-method-body
  "S2a-v2 2026-11-30 — body-only C text for a method node, no signature
   wrapper. The same assembly the host uses inside `emit-method-impl`'s
   `{ ... }`: prelude, arm-indexed body statements, optional
   dispatcher-tail no_arm trace, and transitionToEnd's atom-unregister
   hook. `cxc.delta-emit/delta-module` wraps this into a free function
   body for hot-reload.  Public because hot-reload pulls it from
   outside emit.clj."
  [m]
  (let [prelude (:prelude m)
        body    (loop [acc [] i 0 xs (:body m)]
                  (if (empty? xs)
                    acc
                    (let [x (first xs)]
                      (if (= :transition-branch (:node x))
                        (recur (conj acc (assoc x :arm-index i)) (inc i) (rest xs))
                        (recur (conj acc x) i (rest xs))))))
        dispatcher?  (some #(= :transition-branch (:node %)) body)
        tail-trace   (when dispatcher?
                       "    CXC_TRACE_EX(\"no_arm\", nil, self, [NSStringFromSelector(_cmd) UTF8String], \"tail\");")
        end-unreg   (when (and (= "transitionToEnd" (:selector m))
                               (not *no-repl?*))
                      "    _cxc_atom_unregister(self);")
        parts   (cond-> []
                  end-unreg     (conj end-unreg)
                  (seq prelude) (conj (emit-body 4 prelude))
                  (seq body)    (conj (emit-body 4 body))
                  tail-trace    (conj tail-trace))]
    (str/join "\n" parts)))

(defn- emit-method-impl [m]
  ;; Effect confinement B+C (2026-12-01) — on every ObjC method entry
  ;; save the current _cxc_originating_atom, write `self` into it if
  ;; currently NULL. __attribute__((cleanup)) restores on scope exit
  ;; including @throw propagation, so the pointer unwinds with the
  ;; stack. Nested calls preserve the outermost (arm-level) atom, so
  ;; capability calls downstream tag themselves with the atom that
  ;; initiated the chain rather than any plugin wrapper atom in the
  ;; middle. See runtime-helpers block for `_cxc_restore_orig`.
  (str (method-signature m) " {\n"
       "    void *__cxc_orig_prev __attribute__((cleanup(_cxc_restore_orig))) = _cxc_originating_atom;\n"
       "    if (_cxc_originating_atom == NULL) _cxc_originating_atom = (__bridge void *)self;\n"
       "    (void)__cxc_orig_prev;\n"
       (emit-method-body m)
       "\n}"))

(defn- phase-const->name-map
  "S1b 2026-11-29 — build `{const-name -> phase-name}` from a class's
   `:phase-constants` so the restart-menu metadata can emit the
   human-readable phase name alongside each arm."
  [cls]
  (into {} (map (juxt :name :value) (:phase-constants cls))))

(defn- restart-entries-for-class
  "S1b 2026-11-29 — enumerate every user message-triggered arm on a
   class. Returns a seq of `{:cls :phase :selector :has-guard?
   :wildcard?}`. Each method with at least one `:transition-branch`
   node contributes one entry per branch; the branch's
   `:source-phase-const` resolves to the phase name via
   `phase-const->name-map`. Wildcard-source arms emit `:phase=\"\"`
   and `:wildcard?=true`."
  [cls]
  (let [cls-name (str (:name cls))
        const->name (phase-const->name-map cls)]
    (->> (:methods cls)
         (mapcat
          (fn [m]
            (let [sel (str (:selector m))]
              (keep (fn [stmt]
                      (when (= :transition-branch (:node stmt))
                        (let [src-const (:source-phase-const stmt)
                              src-name  (when src-const
                                          (get const->name src-const))]
                          {:cls      cls-name
                           :phase    (or src-name "")
                           :selector sel
                           :has-guard? (boolean (:guard stmt))
                           :wildcard? (nil? src-const)})))
                    (:body m))))))))

(defn- emit-restart-menu-table
  "S1b 2026-11-29 — emit the per-class restart-menu metadata as a
   flat static C array of `_cxc_rrm_entry` tuples. Keyed on the full
   mangled class name so `NSStringFromClass([atom class])` matches
   directly. Wildcard-source arms land with `phase=\"\"` and
   `wildcard=1`; the REPL `restarts` op surfaces both so a client can
   tell a universally-open arm from a phase-specific one. Zero-cost
   for non-REPL use — the array is read-only static data with no
   initializer side effects."
  [prog]
  (let [entries (->> (:classes prog)
                     (mapcat restart-entries-for-class)
                     (remove nil?))
        esc     (fn [^String s] (-> s
                                    (str/replace "\\" "\\\\")
                                    (str/replace "\"" "\\\"")))
        row     (fn [e]
                  (str "    {\"" (esc (:cls e)) "\", "
                       "\"" (esc (:phase e)) "\", "
                       "\"" (esc (:selector e)) "\", "
                       (if (:has-guard? e) "1" "0") ", "
                       (if (:wildcard? e) "1" "0") "},"))
        rows    (str/join "\n" (map row entries))]
    (str "// S1b 2026-11-29 — restart-menu metadata. One row per\n"
         "// user `<phase> <: msg -> target` arm across every atom\n"
         "// class. Consumed by _cxc_repl_op_restarts which filters\n"
         "// on (class, phase) to render the arm menu for a live atom.\n"
         "typedef struct {\n"
         "    const char *cls;\n"
         "    const char *phase;\n"
         "    const char *selector;\n"
         "    int has_guard;\n"
         "    int wildcard;\n"
         "} _cxc_rrm_entry;\n"
         "static const _cxc_rrm_entry _cxc_rrm_table[] = {\n"
         (if (str/blank? rows) "" (str rows "\n"))
         "    {NULL, NULL, NULL, 0, 0}\n"
         "};\n")))

(defn- emit-implementation [cls]
  (let [init-body     (:init-body cls)
        init-params   (:init-params cls)
        init-stmts    (if (seq init-body)
                        (str "\n" (emit-body 8 init-body))
                        "")
        atom-init-trace (str "\n        CXC_TRACE(\"atom_init\", nil, self, "
                             "\"" (:name cls) "\");")
        ;; REPL hook: register with the live-atom table on construction.
        ;; _cxc_atom_register lazy-inits the registry on first call so
        ;; non-REPL builds pay only the one-time dispatch_once cost.
        ;; Only user atoms register; synthesized container shadows
        ;; (`_Cxc_ListOfX` / `_Cxc_MapOf…` / `_Cxc_SetOf…`), optional
        ;; wrappers (`_Cxc_Optional_…`), reason boxes (`_Cxc_R_*`),
        ;; and compiler plumbing (`Cxc*`) stay out so the registry
        ;; reads cleanly from the REPL side and those classes don't
        ;; need to carry a user-atom-shaped phase ivar.
        synth?       (or (str/starts-with? (str (:name cls)) "_Cxc_")
                         (contains? #{"CxcStream" "CxcTimerHandle"
                                      "_CxcAtomState"}
                                    (:name cls)))
        ;; Short display name — module-path-mangled classes carry
        ;; `path_segments_PascalName`. The REPL :atoms op surfaces
        ;; the short tail so humans see `HttpServer`, not
        ;; `me_danieltan_ars_http_HttpServer`. Heuristic: find the
        ;; last `_<UppercaseLetter>` and keep the suffix. Single-
        ;; segment names (`Counter`, `CxcMain`) pass through
        ;; unchanged. If the type was authored lowercase (uncommon
        ;; per cxc convention), the full mangled name is used.
        full-name    (str (:name cls))
        short-name   (let [m (re-find #"_([A-Z][^_]*)$" full-name)]
                       (if m (second m) full-name))
        atom-register-call (when-not (or synth? *no-repl?*)
                             (str "\n        _cxc_atom_register(self, \""
                                  short-name "\", \""
                                  full-name "\");"))
        init-block    (str (init-signature init-params) " {\n"
                           "    self = [super init];\n"
                           "    if (self) {"
                           atom-init-trace
                           atom-register-call
                           init-stmts
                           "\n    }\n"
                           "    return self;\n"
                           "}")
        method-impls  (str/join "\n\n" (map emit-method-impl (:methods cls)))
        body-blocks   (remove str/blank? [init-block method-impls])]
    (str "@implementation " (:name cls) "\n"
         (str/join "\n\n" body-blocks)
         "\n@end")))

(defn emit-phase-constants-extern
  "S2a-v2 2026-11-30 — `extern NSString * const k<Atom>_phase_<name>;`
   declarations, one per phase. Used by hot-reload delta modules to
   see the host's pinned phase-constant pointers; dyld resolves each
   at dlopen via `-undefined dynamic_lookup`, keeping the delta's
   `_phase == k...` pointer comparisons semantically equivalent to
   the host's."
  [cls]
  (when (seq (:phase-constants cls))
    (->> (:phase-constants cls)
         (map (fn [pc]
                (str "extern NSString * const " (:name pc) ";")))
         (str/join "\n"))))

(defn- emit-phase-constants
  "File-scope `NSString * const k<Atom>_phase_<name> = @\"<name>\";`
   lines, one per phase. Canonicalized: two reads of the same constant
   compare pointer-equal, so `_phase == kFoo_phase_alive` is O(1) with
   no `isEqualToString:` dispatch.

   S2a-v2 2026-11-30 — dropped `static` so each constant has external
   linkage. Hot-reload delta modules declare `extern NSString * const
   kFoo_phase_bar;` and resolve to the host's pinned pointer at
   dlopen via `-undefined dynamic_lookup`, keeping pointer-equality
   phase comparisons correct across the dylib boundary."
  [cls]
  (when (seq (:phase-constants cls))
    (->> (:phase-constants cls)
         (map (fn [pc]
                (str "NSString * const " (:name pc)
                     " = @\"" (escape-c-string (:value pc)) "\";")))
         (str/join "\n"))))

(defn- state-struct-field-line
  "F33 L2.a — one field's declaration inside `<Atom>_State`. Block-typed
   fields (`void (^)(void)`) need the field name spliced inside the
   `(^…)` — mirrors `emit-property`'s ObjC-block handling."
  [f]
  (let [c-type (:c-type f)
        nm     (:name f)]
    (if (and (string? c-type) (.contains ^String c-type "(^)"))
      (str "    " (.replace ^String c-type "(^)" (str "(^_" nm ")")) ";")
      (str "    " c-type " _" nm ";"))))

(defn- emit-state-struct
  "F33 L2.a — companion `typedef struct <Atom>_State { <c-type> _<name>; … } <Atom>_State;`
   for each atom's user `data:` fields. Reads/writes still target live
   ivars at L2.a; the type exists but nothing uses it yet — subsequent
   sub-landings (L2.b snapshot init, L2.c reads reroute) build on it.
   Emitted alongside phase constants + @interface at the top of the file.
   Returns nil when the atom has no data-fields — the trivial atoms
   (e.g. `def main` when it declares no fields) skip the emission."
  [cls]
  (when (seq (:data-fields cls))
    (let [fields (:data-fields cls)
          lines  (->> fields (map state-struct-field-line) (str/join "\n"))
          nm     (:name cls)]
      (str "typedef struct {\n" lines "\n} " nm "_State;"))))

(defn- emit-class-interface-block
  "State-struct typedef + phase constants + @interface for one class.
   Emitted in the interface pass at the top of the file so every
   class's selectors are visible before any @implementation body runs —
   matters for stream-fanout sites that message `id`-typed subscribers
   with the receiver-side `cxc_stream_<name>_from_<Source>` selector,
   which needs a visible declaration to pick a type signature.

   F33 L2.a (2026-08-23) — the `<Atom>_State` typedef precedes the
   phase constants + @interface. Dead code at L2.a; wiring lands in
   L2.b onward."
  [cls]
  (let [state-struct (emit-state-struct cls)
        phase-consts (emit-phase-constants cls)
        parts        (remove str/blank? [state-struct
                                         phase-consts
                                         (emit-interface cls)])]
    (str/join "\n\n" parts)))

;; ---------------------------------------------------------------------------
;; Program emission
;; ---------------------------------------------------------------------------

(defn- emit-main
  "C main() function. Four shapes:
     - `:dispatch-main` with no async sends: run body inside
       @autoreleasepool, return 0. Fits programs with no message-
       triggered transitions (their work runs synchronously during
       init and completes before return).
     - `:dispatch-main` with async sends: run bootstrap (Main atom
       construction) inside @autoreleasepool, then call
       dispatch_main() which never returns. cxc_shutdown() from a
       `-> end` transition on the main atom is the termination path
       (design §19).
     - `:main-runloop`: run bootstrap inside @autoreleasepool, then
       call `[NSApp run]` which never returns. AppKit owns the main
       thread's CFRunLoop; atoms use dispatch_async on main to touch
       AppKit. `[NSApp terminate:]` from event handlers or window
       delegate is the termination path. Prototype A of the runtime-
       shape landing (docs/design/runtime-shape.md, 2026-09-26).
     - `:uikit`: run bootstrap inside @autoreleasepool, then return
       UIApplicationMain(argc, argv, nil, @\"CxcAppDelegate\"). The
       delegate class (see `emit-uikit-delegate`) catches UIApplication
       callbacks and forwards them to the main atom as lifecycle
       messages (did_launch:, will_resign, did_background,
       will_foreground, did_activate). UIApplicationMain never returns."
  [main-node needs-dispatch-loop? runtime-shape]
  (let [body (emit-body 4 (:body main-node))
        ;; REPL hook — start the socket listener before any atom
        ;; construction so `:atoms` queries from the client side see
        ;; the Main atom and its children as they come up. No-op when
        ;; CXC_REPL isn't set in the environment.
        repl-start (if *no-repl?* "" "    _cxc_repl_start();")
        ;; REPL hold — for programs that would otherwise exit when
        ;; main returns (no dispatch_main, no runloop), keep the
        ;; process alive AND keep draining main queue while
        ;; CXC_REPL_HOLD=1. dispatch_main() never returns and the main
        ;; thread drives dispatch_get_main_queue() so :send ops land.
        ;; while (1) sleep(60) blocks the main thread and starves the
        ;; queue — REPL sends would succeed per the API but never
        ;; execute.
        ;; Gated separately from the REPL's own CXC_REPL env so the
        ;; default-on REPL (opt-out via CXC_REPL=0) does not change
        ;; program lifetime. Authors opt in to "keep running past
        ;; main() so I can poke it" via CXC_REPL_HOLD=1.
        repl-hold  (str "\n    if (getenv(\"CXC_REPL_HOLD\") != NULL) {\n"
                        "        dispatch_main();\n"
                        "    }")
        dispatch-suffix (case runtime-shape
                          :uikit
                          (str "\n        return UIApplicationMain("
                               "argc, argv, nil, @\"" app-delegate-class-name "\");")
                          :main-runloop
                          (str "\n    [NSApplication sharedApplication];"
                               "\n    [NSApp run];"
                               "\n    return 0;   /* unreachable */")
                          ;; :dispatch-main (default)
                          (if needs-dispatch-loop?
                            "\n    dispatch_main();\n    return 0;   /* unreachable */"
                            repl-hold))
        core (cond
               ;; :uikit keeps UIApplicationMain INSIDE the autoreleasepool —
               ;; standard iOS main() shape. The call never returns, so the
               ;; pool only matters for the bootstrap body preceding it.
               (= runtime-shape :uikit)
               (str "    @autoreleasepool {\n"
                    "    " repl-start "\n"
                    (indent-lines 4 body) dispatch-suffix "\n    }")

               (:autorelease? main-node)
               (str "    @autoreleasepool {\n"
                    "    " repl-start "\n"
                    (indent-lines 4 body) "\n    }" dispatch-suffix)

               :else
               (str repl-start "\n" body dispatch-suffix))]
    (str "int main(int argc, char *argv[]) {\n" core "\n}")))



(def scene-configuration-name
  "Scene-configuration name shared by Info.plist's
   UISceneConfigurationName and the UISceneConfiguration constructor
   that CxcAppDelegate hands iOS at scene-connect time."
  "Default Configuration")

(def ^:private uikit-scene-lifecycle-forwards
  "UIWindowSceneDelegate callbacks forwarded as messages on the Main
   atom. Scene disconnect fires while the process is alive, so it
   carries `will_disconnect` — process termination is a separate
   signal (applicationWillTerminate: on the app delegate) that the
   current atom contract does not forward."
  [{:scene-sel "sceneWillResignActive:"
    :atom-sel  "will_resign"}
   {:scene-sel "sceneDidEnterBackground:"
    :atom-sel  "did_background"}
   {:scene-sel "sceneWillEnterForeground:"
    :atom-sel  "will_foreground"}
   {:scene-sel "sceneDidBecomeActive:"
    :atom-sel  "did_activate"}
   {:scene-sel "sceneDidDisconnect:"
    :atom-sel  "will_disconnect"}])

(defn- emit-uikit-delegate
  "ObjC source for the cxc-generated UIScene-based delegates.
   `CxcAppDelegate` keeps a bare UIApplicationDelegate role so
   `UIApplicationMain` has something to construct; the Info.plist
   `UIApplicationSceneManifest` block already names
   `CxcSceneDelegate` as the window-scene delegate, so the app
   delegate stays empty and iOS wires scene connect from the
   plist without a runtime configuration override.
   `CxcSceneDelegate` adopts UIWindowSceneDelegate, owns the
   UIWindow, dispatches `did_launch(window:)` to the Main atom at
   scene-connect time, and forwards each lifecycle callback
   (`will_resign`, `did_background`, `will_foreground`,
   `did_activate`, `will_disconnect`) when the atom responds to
   the matching selector. The atom is constructed BEFORE
   UIApplicationMain so `cxc_main_atom` is populated by the time
   the scene delegate's first callback fires."
  []
  (str
    "@interface " app-delegate-class-name
    " : UIResponder <UIApplicationDelegate>\n"
    "@end\n\n"
    "@implementation " app-delegate-class-name "\n"
    "@end\n\n"
    "@interface " scene-delegate-class-name
    " : UIResponder <UIWindowSceneDelegate>\n"
    "@property (strong, nonatomic) UIWindow *window;\n"
    "@end\n\n"
    "@implementation " scene-delegate-class-name "\n"
    "- (void)scene:(UIScene *)scene "
    "willConnectToSession:(UISceneSession *)session "
    "options:(UISceneConnectionOptions *)connectionOptions {\n"
    "    if (![scene isKindOfClass:[UIWindowScene class]]) return;\n"
    "    UIWindowScene *windowScene = (UIWindowScene *)scene;\n"
    "    self.window = [[UIWindow alloc] initWithWindowScene:windowScene];\n"
    "    self.window.backgroundColor = [UIColor systemBackgroundColor];\n"
    "    UIViewController *rootVC = [[UIViewController alloc] init];\n"
    "    rootVC.view.backgroundColor = [UIColor systemBackgroundColor];\n"
    "    self.window.rootViewController = rootVC;\n"
    ;; Lowering synthesizes `did_launchWithwindow:` for
    ;; `did_launch(window: Any!)` and bare `did_launch` for the
    ;; no-arg form. One probe per shape, no fall-through, no
    ;; placeholder UI.
    "    SEL s_with = @selector(did_launchWithwindow:);\n"
    "    SEL s_bare = @selector(did_launch);\n"
    "    [self.window makeKeyAndVisible];\n"
    "    if ([cxc_main_atom respondsToSelector:s_with]) {\n"
    "        [cxc_main_atom performSelector:s_with withObject:self.window];\n"
    "    } else if ([cxc_main_atom respondsToSelector:s_bare]) {\n"
    "        [cxc_main_atom performSelector:s_bare];\n"
    "    }\n"
    "}\n"
    (str/join
      "\n"
      (for [{:keys [scene-sel atom-sel]} uikit-scene-lifecycle-forwards]
        (str "- (void)" scene-sel "(UIScene *)scene {\n"
             "    if ([cxc_main_atom respondsToSelector:@selector("
             atom-sel ")]) {\n"
             "        [cxc_main_atom performSelector:@selector("
             atom-sel ")];\n"
             "    }\n"
             "}")))
    "\n@end\n"))

;; ---------------------------------------------------------------------------
;; Track C/3 (2026-08-26) — runtime audit against ratified transport
;; defaults (spec §1.11 "Transport defaults (endpoint-decides)").
;;
;; Findings — the runtime primitives below implement the three defaults
;; ratified by Track C/1 correctly. Each finding is anchored at the
;; emitted-C line that provides evidence:
;;
;; 1. UNBOUNDED MAILBOX — CONFIRMED.
;;    `dispatch_queue_create(..., DISPATCH_QUEUE_SERIAL)` (:queue-init
;;    above) has no capacity limit; `dispatch_async` on the queue
;;    (`cxc_send_async` below) never blocks / drops. Every atom's
;;    mailbox is genuinely unbounded today.
;;
;; 2. SENDER SELF-THROTTLES — CONFIRMED.
;;    No receiver-driven backpressure primitive exists. Sender's only
;;    levers are (a) glyph choice — `:>` fire-and-forget vs `|>`
;;    sync-until-processing (`cxc_wait_for_processing`), and (b)
;;    upstream transformer atoms (throttle / debounce) in the source
;;    expression. The receiver has no way to signal "slow down" to the
;;    sender; matches spec intent.
;;
;; 3. PER-MAILBOX FIFO — CONFIRMED.
;;    `DISPATCH_QUEUE_SERIAL` guarantees FIFO dispatch by construction.
;;    Cross-atom ordering: under single-queue mode (default today) every
;;    atom's queue targets main, so blocks incidentally serialize to a
;;    single global order — stricter than spec, but not user-visible as
;;    a guarantee (F32 concurrent flip removes it). Under concurrent
;;    mode blocks from different atoms run on independent workers with
;;    no cross-atom ordering. Both modes satisfy the spec's "per-atom
;;    FIFO, no cross-atom" contract.
;;
;; C/2 opt-in (`def <Atom>(queue: bounded(N))`) is parsed and carried
;; on the def-atom node's `:queue-config` slot but NOT yet enforced at
;; runtime — `cxc_send_async` still calls `dispatch_async` unconditionally.
;; Enforcement (bounded-mailbox wrapper: per-queue pending counter +
;; discipline on overflow: block / drop / signal) is the deferred
;; follow-on landing.
;; ---------------------------------------------------------------------------

(def ^:private cxc-nil-sentinels
  ;; 2026-09-05 Path 1 slice 10 — the sentinel-lifting macros
  ;; (CXC_INT_NIL / CXC_INT_IS_NIL / …) are retired. Every nullable
  ;; primitive value now lives in a `_Cxc_Optional_<T>` envelope
  ;; (present + value); `<stdint.h>` remains part of the preamble
  ;; because the envelope typedefs and existing C code still depend
  ;; on the sized-int types.
  (str "#include <stdint.h>\n"
       "#include <math.h>\n"))

;; hickey-cycle-280 (2026-11-21) — round 2 finding #3. This was a `def`,
;; so `(linux?)` inside the string body resolved at namespace load, while
;; the other `(linux?)` sites (emit.clj:420, 934) resolved per-emit. Two
;; lifetimes for the same backend decision. Converted to a `defn` so both
;; sites now resolve during emission — one lifetime, one source of truth.
;; Cost is a single `(str …)` rebuild per compile, called once.
(defn- cxc-runtime-helpers []
  ;; Header-only runtime (design §22). The CXCAtom protocol declares
  ;; the wire operations every atom class satisfies implicitly:
  ;;   - own_queue: the atom's serial dispatch queue
  ;;   - nilSlot: parent-side nested-slot auto-nil (§7.2)
  ;;   - transitionToEnd: cascade entry-point (§7.3)
  ;; Helpers cast id → id<CXCAtom> for calls that need those messages,
  ;; cheaper than KVC / objc_msgSend / dynamic lookup.
  ;;
  ;; F31/F35 Landing 1 — the sync-send primitive is `cxc_wait_for_processing`
  ;; (spec framing: `|>` is a processing barrier, not "send with reply").
  ;; Under Layer 4 (CXC_SINGLE_MAIN_QUEUE) every atom's queue targets
  ;; main, so the primitive is a direct call. Under F32 (concurrent
  ;; queues) it upgrades to `dispatch_sync` onto the target's queue plus
  ;; cycle-detection scaffolding — the emit site is the single hook that
  ;; substitutes when the runtime toggle flips. See
  ;; plans/g4-actor-integrity/f31-f35-concurrency.md L1.
  (str
       ;; Trace runtime — behind CXC_TRACE build flag (added via --trace
       ;; CLI). Zero cost when the flag is off (macros expand to
       ;; ((void)0), unused params elided). When on: every send/recv/arm
       ;; event writes a JSONL line to CXC_TRACE_FD (fd number in env)
       ;; or CXC_TRACE_PATH (file path), else stderr. Sink is swappable
       ;; via env var — no re-instrumentation to switch modes.
       "#ifdef CXC_TRACE_ENABLED\n"
       "#include <stdio.h>\n"
       "#include <sys/time.h>\n"
       "#include <stdatomic.h>\n"
       "static FILE *cxc_trace_fp = NULL;\n"
       "static _Atomic uint64_t cxc_trace_seq = 0;\n"
       "static int cxc_trace_full = 0;\n"
       "static inline void cxc_trace_init(void) {\n"
       "    if (cxc_trace_fp) return;\n"
       "    const char *fd_env = getenv(\"CXC_TRACE_FD\");\n"
       "    if (fd_env && *fd_env) {\n"
       "        int fd = atoi(fd_env);\n"
       "        if (fd > 0) cxc_trace_fp = fdopen(fd, \"w\");\n"
       "    }\n"
       "    if (!cxc_trace_fp) {\n"
       "        const char *path_env = getenv(\"CXC_TRACE_PATH\");\n"
       "        if (path_env && *path_env) cxc_trace_fp = fopen(path_env, \"w\");\n"
       "    }\n"
       "    if (!cxc_trace_fp) cxc_trace_fp = stderr;\n"
       "    const char *level = getenv(\"CXC_TRACE_LEVEL\");\n"
       "    if (level && strcmp(level, \"full\") == 0) cxc_trace_full = 1;\n"
       "}\n"
       "static inline double cxc_trace_now_ms(void) {\n"
       "    struct timeval tv; gettimeofday(&tv, NULL);\n"
       "    return tv.tv_sec * 1000.0 + tv.tv_usec / 1000.0;\n"
       "}\n"
       "static inline void cxc_trace_event(const char *kind, id sender, id target, const char *msg, const char *extra) {\n"
       "    cxc_trace_init();\n"
       "    uint64_t seq = atomic_fetch_add(&cxc_trace_seq, 1);\n"
       "    const char *scls = sender ? [NSStringFromClass([sender class]) UTF8String] : \"-\";\n"
       "    const char *tcls = target ? [NSStringFromClass([target class]) UTF8String] : \"-\";\n"
       "    fprintf(cxc_trace_fp,\n"
       "        \"{\\\"seq\\\":%llu,\\\"t\\\":%.3f,\\\"kind\\\":\\\"%s\\\",\\\"sender_cls\\\":\\\"%s\\\",\\\"sender\\\":%llu,\\\"target_cls\\\":\\\"%s\\\",\\\"target\\\":%llu,\\\"msg\\\":\\\"%s\\\"%s%s%s}\\n\",\n"
       "        (unsigned long long)seq, cxc_trace_now_ms(),\n"
       "        kind ? kind : \"-\", scls, (unsigned long long)(uintptr_t)sender,\n"
       "        tcls, (unsigned long long)(uintptr_t)target,\n"
       "        msg ? msg : \"-\",\n"
       "        extra && *extra ? \",\\\"extra\\\":\\\"\" : \"\",\n"
       "        extra && *extra ? extra : \"\",\n"
       "        extra && *extra ? \"\\\"\" : \"\");\n"
       "    fflush(cxc_trace_fp);\n"
       "}\n"
       "#define CXC_TRACE(kind, sender, target, msg) cxc_trace_event((kind), (sender), (target), (msg), \"\")\n"
       "#define CXC_TRACE_EX(kind, sender, target, msg, extra) cxc_trace_event((kind), (sender), (target), (msg), (extra))\n"
       "#else\n"
       "#define CXC_TRACE(kind, sender, target, msg) ((void)(sender), (void)(target), (void)(msg))\n"
       "#define CXC_TRACE_EX(kind, sender, target, msg, extra) ((void)(sender), (void)(target), (void)(msg))\n"
       "#endif\n\n"
       ;; Effect confinement B+C (2026-12-01) — thread-local pointer
       ;; to the outermost arm-level atom currently executing on this
       ;; thread. Set on method entry when currently nil; restored on
       ;; scope exit via __attribute__((cleanup)). Capability calls
       ;; (plugin.get-sourced :ffi-calls) check this pointer and warn
       ;; (or raise under CXC_EFFECT_STRICT=1) when it is NULL —
       ;; meaning a side-effect has escaped any atom's horizon.
       ;; Trace tagging reads the same pointer so every cap_call event
       ;; carries the originating atom-id. Raw `void *` (not `id`) so
       ;; ARC stays out of the thread-local assignment path.
       ;; See docs/design/trace-as-runtime-artifact.md.
       "_Thread_local void *_cxc_originating_atom = NULL;\n"
       "static inline void _cxc_restore_orig(void **saved) {\n"
       "    _cxc_originating_atom = *saved;\n"
       "}\n"
       "static inline void _cxc_effect_check(const char *sym) {\n"
       "    if (_cxc_originating_atom == NULL) {\n"
       "        fprintf(stderr,\n"
       "                \"[cxc effect leak] capability '%s' called outside any atom arm body\\n\",\n"
       "                sym ? sym : \"<unknown>\");\n"
       "        if (getenv(\"CXC_EFFECT_STRICT\")) {\n"
       "            [NSException raise:@\"EffectOutsideAtomError\"\n"
       "                        format:@\"capability %s called outside atom\", sym ? sym : \"<unknown>\"];\n"
       "        }\n"
       "    }\n"
       "    CXC_TRACE(\"cap_call\", (__bridge id)_cxc_originating_atom, nil, sym);\n"
       "}\n\n"
       ;; 2026-09-16 — SeededPrng runtime state table. Park-Miller
       ;; minimal-standard LCG (a=16807, m=2^31-1). State lives here
       ;; as int64_t so multiplication stays inside int64 range
       ;; without UB (16807 * 2^31 fits in ~45 bits). Not thread-safe;
       ;; matches cxc's single-main-queue default. Cap of 128 concurrent
       ;; instances is a soft ceiling — game usage typically needs 1.
       ;;
       ;; hickey-cycle-277 (2026-11-21) — round 2 finding #11 part A.
       ;; Pre-cycle, `cxc_prng_new` returned -1 on exhaustion silently;
       ;; `cxc_prng_next(-1)` then turned that invalid handle into an
       ;; ordinary-looking zero. Caller got a "random" 0 forever and
       ;; never learned the handle table had overflowed. Fix: raise
       ;; NSException on both the exhaustion and the invalid-handle
       ;; paths. Invalid state produces an explicit failure instead of
       ;; a plausible random result. Reclamation (slot release when a
       ;; SeededPrng atom tears down) is deferred to a follow-on cycle
       ;; — it requires wiring a dealloc hook on SeededPrng. This
       ;; cycle closes the silent-degradation hole only; the 128
       ;; lifetime-instance ceiling stays until the follow-on lands.
       "#define CXC_PRNG_MAX 128\n"
       "static int64_t cxc_prng_state[CXC_PRNG_MAX];\n"
       "static int64_t cxc_prng_count = 0;\n"
       "static inline int64_t cxc_prng_new(int64_t seed) {\n"
       "    if (cxc_prng_count >= CXC_PRNG_MAX) {\n"
       "        [NSException raise:@\"CxcPrngExhaustion\"\n"
       "                    format:@\"cxc PRNG handle table full (max=%d lifetime-allocated SeededPrng instances). Reclamation is not wired yet — if you need more instances, raise CXC_PRNG_MAX or hold onto an existing instance.\", CXC_PRNG_MAX];\n"
       "        return -1;\n"
       "    }\n"
       "    int64_t h = cxc_prng_count++;\n"
       ;; Fold seed into [1, m-1]. seed=0 would fix state at 0
       ;; (LCG absorbing); remap to avoid the degenerate case.
       "    int64_t s = seed % 2147483646;\n"
       "    if (s < 0) s += 2147483646;\n"
       "    cxc_prng_state[h] = s + 1;\n"
       "    return h;\n"
       "}\n"
       "static inline int64_t cxc_prng_next(int64_t h) {\n"
       "    if (h < 0 || h >= cxc_prng_count) {\n"
       "        [NSException raise:@\"CxcPrngInvalidHandle\"\n"
       "                    format:@\"cxc_prng_next called with invalid handle %lld (allocated count=%lld). Was the SeededPrng constructed successfully?\", (long long)h, (long long)cxc_prng_count];\n"
       "        return 0;\n"
       "    }\n"
       "    int64_t s = cxc_prng_state[h];\n"
       "    s = (16807 * s) % 2147483647;\n"
       "    cxc_prng_state[h] = s;\n"
       "    return s;\n"
       "}\n"
       "static inline int64_t cxc_prng_below(int64_t h, int64_t n) {\n"
       "    if (n <= 0) return 0;\n"
       "    return cxc_prng_next(h) % n;\n"
       "}\n\n"
       ;; hickey-cycle-313 Phase 2 (2026-11-28) — FileSystem errno
       ;; plumbing. Thread-local slot each fs shim can stamp on
       ;; failure; `native_fs_last_error` reads it so cxc atoms can
       ;; raise IOError with a non-zero err_code. Thread-local
       ;; because concurrent fs atoms on sibling queues shouldn't
       ;; stomp each other. Code domain is mixed on purpose —
       ;; libc-backed shims (append) write errno, Foundation-backed
       ;; shims (read/write_text, read/write_bytes) write
       ;; NSError.code (NSCocoaErrorDomain). Callers treat it as
       ;; "non-zero means something more specific than generic
       ;; failure" and route on reason-string for domain-independent
       ;; branching. POSIX-only mapping is a follow-up.
       "static _Thread_local int64_t cxc_fs_last_err = 0;\n"
       "static inline void cxc_set_fs_err(int64_t code) { cxc_fs_last_err = code; }\n"
       "static inline int64_t cxc_get_fs_err(void) { return cxc_fs_last_err; }\n\n"
       ;; hickey-cycle-313 Phase 2 (2026-11-28) — FileSystem file-descriptor
       ;; table for incremental streaming. WriteFile/AppendFile hold an
       ;; Int64 handle into this table instead of buffering content; each
       ;; `write(data)` chunk writes directly. Cap of 128 concurrent open
       ;; handles is a soft ceiling matching cxc_prng_count — raise if
       ;; a workload opens more than that simultaneously. Reclamation
       ;; on close wraps the slot back to free; count tracks peak used.
       "#define CXC_FS_FD_MAX 128\n"
       "static FILE *cxc_fs_fd_table[CXC_FS_FD_MAX];\n"
       "static int64_t cxc_fs_fd_bytes[CXC_FS_FD_MAX];\n"
       "static inline int64_t cxc_fs_fd_open(const char *path, const char *mode) {\n"
       "    if (!path) { cxc_set_fs_err((int64_t)EINVAL); return -1; }\n"
       "    for (int64_t i = 0; i < CXC_FS_FD_MAX; i++) {\n"
       "        if (cxc_fs_fd_table[i] == NULL) {\n"
       "            FILE *f = fopen(path, mode);\n"
       "            if (!f) { cxc_set_fs_err((int64_t)errno); return -1; }\n"
       "            cxc_fs_fd_table[i] = f;\n"
       "            cxc_fs_fd_bytes[i] = 0;\n"
       "            return i;\n"
       "        }\n"
       "    }\n"
       "    cxc_set_fs_err((int64_t)EMFILE);\n"
       "    return -1;\n"
       "}\n"
       "static inline int64_t cxc_fs_fd_write(int64_t h, NSString *s) {\n"
       "    if (h < 0 || h >= CXC_FS_FD_MAX || !cxc_fs_fd_table[h] || !s) {\n"
       "        cxc_set_fs_err((int64_t)EBADF); return -1;\n"
       "    }\n"
       "    const char *cs = [s UTF8String];\n"
       "    size_t n = strlen(cs);\n"
       "    size_t w = fwrite(cs, 1, n, cxc_fs_fd_table[h]);\n"
       "    if (w < n) { cxc_set_fs_err((int64_t)errno); return -1; }\n"
       "    cxc_fs_fd_bytes[h] += (int64_t)w;\n"
       "    return (int64_t)w;\n"
       "}\n"
       "static inline int64_t cxc_fs_fd_close(int64_t h) {\n"
       "    if (h < 0 || h >= CXC_FS_FD_MAX || !cxc_fs_fd_table[h]) {\n"
       "        cxc_set_fs_err((int64_t)EBADF); return -1;\n"
       "    }\n"
       "    int64_t total = cxc_fs_fd_bytes[h];\n"
       "    int rc = fclose(cxc_fs_fd_table[h]);\n"
       "    cxc_fs_fd_table[h] = NULL;\n"
       "    cxc_fs_fd_bytes[h] = 0;\n"
       "    if (rc != 0) { cxc_set_fs_err((int64_t)errno); return -1; }\n"
       "    return total;\n"
       "}\n\n"
       "@protocol CXCAtom\n"
       (if (linux?)
         "@property (nonatomic, assign) dispatch_queue_t own_queue;\n"
         "@property (nonatomic, strong) dispatch_queue_t own_queue;\n")
       ;; Layer 5c lifecycle cleanup — atoms carry an NSMutableArray of
       ;; resources (dispatch timers, CxcStreams) they must release on
       ;; -> end. Removing all objects triggers ARC dealloc on each,
       ;; and each resource cleans itself up in dealloc (timer cancel,
       ;; stream teardown). Retires the previous "unbalanced
       ;; CFBridgingRetain forever" leak strategy of Layer 5c initial.
       "@property (nonatomic, strong) NSMutableArray *cxc_owned_resources;\n"
       "- (void)nilSlot:(NSString *)slotName;\n"
       "- (void)transitionToEnd;\n"
       "@end\n\n"
       ;; CxcTimerHandle — wraps a (dispatch_source_t, dispatch_queue_t)
       ;; pair so ARC controls its lifetime. On dealloc, cancels the
       ;; source (idempotent if already canceled) and drops the queue.
       ;; Atoms holding one in cxc_owned_resources dispose of both by
       ;; removing the handle from the array.
       "@interface CxcTimerHandle : NSObject\n"
       (if (linux?)
         "@property (nonatomic, assign) dispatch_source_t source;\n"
         "@property (nonatomic, strong) dispatch_source_t source;\n")
       (if (linux?)
         "@property (nonatomic, assign) dispatch_queue_t queue;\n"
         "@property (nonatomic, strong) dispatch_queue_t queue;\n")
       "@end\n\n"
       "@implementation CxcTimerHandle\n"
       "- (void)dealloc {\n"
       "    if (_source) dispatch_source_cancel(_source);\n"
       ;; Linux: `assign` properties don't release via ARC. Drop the +1
       ;; the ivar holds (handed over by the setter path under
       ;; OS_OBJECT_USE_OBJC=0, where dispatch_release is a C function)
       ;; before nulling.
       (if (linux?)
         (str "    if (_source) dispatch_release(_source);\n"
              "    _source = NULL;\n"
              "    if (_queue) dispatch_release(_queue);\n"
              "    _queue = NULL;\n")
         (str "    _source = nil;\n"
              "    _queue = nil;\n"))
       "}\n"
       "@end\n\n"
       ;; Q1 (2026-08-26) — async send swallows target's re-raised
       ;; NSException with a stderr log. F48's :end-catch-wrap now
       ;; re-throws after cleanup (companion emit + transitionToEnd
       ;; already fired); async callers have no frame to receive the
       ;; exception, so the swallow-with-log here preserves the
       ;; pre-Q1 "async fire-and-forget never crashes the process"
       ;; contract. The exception's userInfo[@"reason"] is already
       ;; delivered to subscribers via the companion emit fired by
       ;; F48 before the re-throw — the log is for oncall visibility.
       ;; 2026-09-21 — program-global `_cxc_send_group` tracks every
       ;; outstanding async send so the shutdown path can wait for
       ;; cascade quiescence before `exit(0)`. `dispatch_group_async`
       ;; enters the group at enqueue and leaves at block completion;
       ;; cxc_shutdown registers a `dispatch_group_notify` on main that
       ;; runs `exit(0)` once every enqueued block has drained. Under
       ;; single-queue mode this replaces the source-side settle-spin
       ;; workaround (Clock.every polling with a settle_ticks counter)
       ;; that atoms with async :> fanout previously needed at shutdown.
       "static dispatch_group_t _cxc_send_group;\n"
       "static dispatch_once_t _cxc_send_group_once;\n"
       "static inline dispatch_group_t cxc_send_group(void) {\n"
       "    dispatch_once(&_cxc_send_group_once, ^{\n"
       "        _cxc_send_group = dispatch_group_create();\n"
       "    });\n"
       "    return _cxc_send_group;\n"
       "}\n\n"
       "// REPL chaos hook — when _cxc_chaos_drop_rate > 0 (set via the\n"
       "// REPL `chaos <rate>` op), a fraction of async sends are silently\n"
       "// dropped to simulate loss under partial failure. Zero-cost when\n"
       "// chaos is off (atomic_load + double compare, no branch cost on\n"
       "// the hot path's typical zero).\n"
       (if *no-repl?*
         "#include <stdatomic.h>\nstatic _Atomic(double) _cxc_chaos_drop_rate = 0.0;\n"
         "extern _Atomic(double) _cxc_chaos_drop_rate;\n")
       "static inline void cxc_send_async(id target, const char *msg_name, void (^block)(void)) {\n"
       "    if (target == nil) return;\n"
       "    double __dr = atomic_load(&_cxc_chaos_drop_rate);\n"
       "    if (__dr > 0.0) {\n"
       "        double __r = (double)arc4random() / (double)UINT32_MAX;\n"
       "        if (__r < __dr) {\n"
       "            CXC_TRACE(\"chaos_drop\", nil, target, msg_name);\n"
       "            return;\n"
       "        }\n"
       "    }\n"
       "    CXC_TRACE(\"send\", nil, target, msg_name);\n"
       "    dispatch_group_async(cxc_send_group(), [(id<CXCAtom>)target own_queue], ^{\n"
       "        CXC_TRACE(\"recv\", nil, target, msg_name);\n"
       "        @try { block(); }\n"
       "        @catch (NSException *e) {\n"
       "            NSLog(@\"[cxc async unhandled] %@[%p] %@ %@\", NSStringFromClass([target class]), target, e.name, e.reason ?: @\"\");\n"
       "        }\n"
       "    });\n"
       "}\n\n"
       ;; F31/F35 L1 — sync-send primitive. Under Layer 4 (single main
       ;; queue), direct call is correct because every atom's own_queue
       ;; targets main and the caller is on main. The debug-build
       ;; dispatch_assert_queue verifies the invariant (fires only if
       ;; the queue target ever silently changes). F32 flips the else
       ;; branch to `dispatch_sync` onto the target's queue.
       "#ifndef CXC_SINGLE_MAIN_QUEUE\n"
       "#define CXC_SINGLE_MAIN_QUEUE 1\n"
       "#endif\n\n"
       ;; F32 L3 (2026-08-24) — runtime `|>` cycle detector. Per-thread
       ;; NSMutableSet tracks the atoms this thread currently has a
       ;; sync-send outstanding on. Re-entry (`|> A.foo()` called
       ;; while A is already in the sending set on this thread) is a
       ;; deadlock under concurrent mode (dispatch_sync on a queue
       ;; already locked by this thread) and an unbounded recursion
       ;; under single-queue mode; either way, panic with a clear
       ;; message. Uses -threadDictionary (thread-local storage) so
       ;; transient pool worker threads pick up an empty set. Fires
       ;; on BOTH modes — belt-and-suspenders alongside the F31 L3
       ;; compile-time cycle warning; catches dynamic-dispatch cycles
       ;; the compile-time walk can't see.
       ;; Q1 (2026-08-26) — sync-send helper now RETURNS the target's
       ;; re-raised NSException (nil on success). F48's :end-catch-wrap
       ;; catches internally in the target, runs cleanup (companion
       ;; emit + transitionToEnd), then re-throws. The helper's outer
       ;; @try captures on the sender's frame — no exception crosses
       ;; the dispatch_sync queue boundary under F32 (which would be
       ;; undefined behavior). Sender's emit inspects the return: bare
       ;; `|>` re-throws (its own F48 catches); `|>` with `or:` arms
       ;; dispatches on `userInfo[@"reason"]`.
       "static inline NSException *cxc_wait_for_processing(id target, const char *msg_name, void (^block)(void)) {\n"
       "    if (target == nil) return nil;\n"
       "    CXC_TRACE(\"send_sync\", nil, target, msg_name);\n"
       "    NSMutableDictionary *__td = [[NSThread currentThread] threadDictionary];\n"
       "    NSMutableSet *__sending = __td[@\"_cxc_sending_to\"];\n"
       "    if (__sending == nil) {\n"
       "        __sending = [NSMutableSet set];\n"
       "        __td[@\"_cxc_sending_to\"] = __sending;\n"
       "    }\n"
       "    NSValue *__key = [NSValue valueWithNonretainedObject:target];\n"
       "    if ([__sending containsObject:__key]) {\n"
       "        fflush(stderr); fprintf(stderr, \"cxc: `|>` cycle: sync-send to atom `%s` while a prior sync-send to the same atom on this thread is still awaiting reply (spec 1.11)\\n\", [NSStringFromClass([target class]) UTF8String]);\n"
       "        abort();\n"
       "    }\n"
       "    [__sending addObject:__key];\n"
       "    __block NSException *__captured = nil;\n"
       "    void (^__wrapped)(void) = ^{\n"
       "        CXC_TRACE(\"recv_sync\", nil, target, msg_name);\n"
       "        @try { block(); }\n"
       "        @catch (NSException *e) { __captured = e; }\n"
       "    };\n"
       "    @try {\n"
       "#if CXC_SINGLE_MAIN_QUEUE\n"
       "#ifdef DEBUG\n"
       "        dispatch_assert_queue([(id<CXCAtom>)target own_queue]);\n"
       "#endif\n"
       "        __wrapped();\n"
       "#else\n"
       "        dispatch_sync([(id<CXCAtom>)target own_queue], __wrapped);\n"
       "#endif\n"
       "    } @finally {\n"
       "        [__sending removeObject:__key];\n"
       "    }\n"
       "    return __captured;\n"
       "}\n\n"
       ;; Q2 (2026-08-26) — bounded(N) mailbox variants. Semaphore-based
       ;; backpressure: sem is created at capacity N in the target's
       ;; -cxc_structuralSetup; every enqueued message decrements the
       ;; sem, every dispatched block signals it. Async uses TIME_NOW
       ;; (drop-newest — spec §1.11: `:>` fire-and-forget preserved,
       ;; new message silently dropped when mailbox full). Sync uses
       ;; TIME_FOREVER (block-until-space — spec §1.11: `|>` waits
       ;; for room, composes with existing sync-await-processing).
       ;; Callers pass the sem directly (not looked up via protocol
       ;; dispatch) — the emit site knows the target class statically
       ;; and threads the sem via direct-ivar access; zero cost for
       ;; unbounded targets (helper never invoked).
       "static inline void cxc_send_async_bounded(id target, dispatch_semaphore_t sem, const char *msg_name, void (^block)(void)) {\n"
       "    if (target == nil) return;\n"
       "    if (dispatch_semaphore_wait(sem, DISPATCH_TIME_NOW) != 0) {\n"
       "        CXC_TRACE(\"send_dropped\", nil, target, msg_name);\n"
       "#ifdef DEBUG\n"
       "        NSLog(@\"[cxc bounded drop] %@[%p] mailbox full — dropping :> message\", NSStringFromClass([target class]), target);\n"
       "#endif\n"
       "        return;\n"
       "    }\n"
       "    CXC_TRACE(\"send\", nil, target, msg_name);\n"
       "    dispatch_async([(id<CXCAtom>)target own_queue], ^{\n"
       "        CXC_TRACE(\"recv\", nil, target, msg_name);\n"
       "        @try { block(); }\n"
       "        @catch (NSException *e) {\n"
       "            NSLog(@\"[cxc async unhandled] %@[%p] %@ %@\", NSStringFromClass([target class]), target, e.name, e.reason ?: @\"\");\n"
       "        }\n"
       "        dispatch_semaphore_signal(sem);\n"
       "    });\n"
       "}\n\n"
       "static inline NSException *cxc_wait_for_processing_bounded(id target, dispatch_semaphore_t sem, const char *msg_name, void (^block)(void)) {\n"
       "    if (target == nil) return nil;\n"
       "    dispatch_semaphore_wait(sem, DISPATCH_TIME_FOREVER);\n"
       "    NSException *__result = cxc_wait_for_processing(target, msg_name, block);\n"
       "    dispatch_semaphore_signal(sem);\n"
       "    return __result;\n"
       "}\n\n"
       ;; F32 L2 (2026-08-24) — shutdown drain. Under future concurrent
       ;; mode (F32 L1 flips atom queues from main-target to the global
       ;; pool), `exit(0)` can race with in-flight blocks that a
       ;; departing atom's `-> end do:` fired via `cxc_send_async`. The
       ;; barrier waits for all currently-executing pool blocks to
       ;; complete before we let the process die. Guarded on
       ;; `!CXC_SINGLE_MAIN_QUEUE` because under Layer 4 single-queue
       ;; mode (current default) atoms live on their own serial queues
       ;; target-set to main — there's nothing on the global pool to
       ;; drain, and the barrier would be a no-op with cost. F31/F35
       ;; L5-L7 sync cascade already guarantees children complete
       ;; before main's -transitionToEnd returns, so single-queue mode
       ;; has no gap to close.
       ;; 2026-09-21 — quiescence-await shutdown. `dispatch_group_notify`
       ;; runs the exit block on main WHEN every outstanding cxc_send_async
       ;; enqueue has completed (see `cxc_send_group` above). If the group
       ;; is already empty, the notify block enqueues immediately and fires
       ;; once main returns to its runloop; otherwise it fires after the
       ;; last in-flight block drains. Callers (main atom's `-> end` body)
       ;; return normally from -transitionToEnd; the process stays alive
       ;; on dispatch_main() until notify runs exit(0).
       "static inline void cxc_shutdown(void) {\n"
       "#if !CXC_SINGLE_MAIN_QUEUE\n"
       "    dispatch_barrier_sync(dispatch_get_global_queue(QOS_CLASS_DEFAULT, 0), ^{});\n"
       "#endif\n"
       "#if CXC_MAIN_RUNLOOP\n"
       "    /* Runtime shape :main-runloop — AppKit owns the process. The\n"
       "       atom hierarchy has torn down but [NSApp run] is still\n"
       "       driving events; the window keeps its last drawn frame\n"
       "       until the user closes it, at which point the window\n"
       "       delegate calls [NSApp terminate:nil]. exit(0) would race\n"
       "       AppKit teardown. */\n"
       "#else\n"
       "    dispatch_group_notify(cxc_send_group(), dispatch_get_main_queue(), ^{\n"
       "        exit(0);\n"
       "    });\n"
       "#endif\n"
       "}\n\n"
       ;; F32 L4.a (2026-08-24) — atomic-pointer-swap storage-flip
       ;; infrastructure, sub-landing 1 of N per the storage-flip
       ;; discipline (land fan-out sites as guarded dead code before
       ;; flipping storage reps). Introduces `_CxcAtomState` — an
       ;; ARC-managed wrapper carrying a heap-allocated
       ;; `<Atom>_State` struct pointer. Every commit under concurrent
       ;; mode (F32 L4.c) will allocate a fresh wrapper, populate it
       ;; from the transition's next-state bag, and atomically swap
       ;; the atom's `_state` slot; readers (L4.d) will atomic-load
       ;; the slot and dereference the wrapper's `state` pointer.
       ;; The wrapper's `-dealloc` frees the underlying malloc'd
       ;; buffer, so ARC handles cross-reader lifetime — the old
       ;; wrapper releases when no in-flight reader retains it.
       ;;
       ;; Guarded on `!CXC_SINGLE_MAIN_QUEUE` because Layer 4 single-
       ;; queue mode (current default) uses F33 L3's per-field ivar
       ;; commit, which is correct under main-serialized reads/writes.
       ;; Under default flag this whole block is preprocessor-guarded
       ;; out — zero runtime cost. Nothing references `_CxcAtomState`
       ;; yet; L4.b adds the per-atom `_state` ivar, L4.c wires
       ;; commits to populate it, L4.d flips cross-atom reads to
       ;; route through it.
       "#if !CXC_SINGLE_MAIN_QUEUE\n"
       ;; F32 L4.b.α (2026-08-24) — stdatomic pulled in under the
       ;; same guard so the `_cxc_state_load` / `_cxc_state_commit`
       ;; helpers below compile when concurrent mode is enabled. Under
       ;; the default preprocessor flag this whole block guards out;
       ;; the include only fires when the flip is opted in.
       "#include <stdatomic.h>\n"
       "@interface _CxcAtomState : NSObject\n"
       "@property (nonatomic, assign) void *state;\n"
       "@property (nonatomic, assign) size_t size;\n"
       "@end\n\n"
       "@implementation _CxcAtomState\n"
       "- (void)dealloc {\n"
       "    if (_state) { free(_state); _state = NULL; }\n"
       "}\n"
       "@end\n"
       ;; F32 L4.b.α (2026-08-24) — reader/writer runtime helpers for
       ;; the atomic-pointer-swap storage flip. `_cxc_state_load` does
       ;; an acquire-ordered atomic load and returns the referenced
       ;; wrapper (nil if never committed); readers dereference
       ;; `.state` to reach the underlying `<Atom>_State` struct.
       ;; `_cxc_state_commit` wraps a fresh copy of the caller-owned
       ;; `next` bag (memcpy'd into a malloc'd buffer so ARC's dealloc
       ;; can `free()` it) and does a release-ordered atomic store —
       ;; the old wrapper's refcount drops when no reader still
       ;; retains it, so ARC handles cross-reader lifetime. Both
       ;; helpers stay dead until L4.c wires the commit and L4.d
       ;; routes cross-atom reads. Under the default preprocessor
       ;; flag the whole block guards out; zero runtime cost.
       "static inline _CxcAtomState *_cxc_state_load(_Atomic id *slot) {\n"
       "    return (__bridge _CxcAtomState *)(void *)atomic_load_explicit(\n"
       "        (_Atomic(intptr_t) *)slot, memory_order_acquire);\n"
       "}\n\n"
       "static inline void _cxc_state_commit(_Atomic id *slot, const void *src, size_t size) {\n"
       "    _CxcAtomState *wrapper = [[_CxcAtomState alloc] init];\n"
       "    void *buf = malloc(size);\n"
       "    memcpy(buf, src, size);\n"
       "    wrapper.state = buf;\n"
       "    wrapper.size  = size;\n"
       "    id previous = (__bridge_transfer id)(void *)atomic_exchange_explicit(\n"
       "        (_Atomic(intptr_t) *)slot,\n"
       "        (intptr_t)(__bridge_retained void *)wrapper,\n"
       "        memory_order_release);\n"
       "    (void)previous; /* ARC releases on scope exit */\n"
       "}\n"
       ;; F32 L4.d.α (2026-08-24) — reader-side convenience wrapper.
       ;; `_cxc_state_load` returns the ARC-wrapper (or nil if the atom
       ;; has never committed); readers want the underlying `<Atom>_State
       ;; *` buffer. This helper does the wrapper→buffer projection with
       ;; a nil-safe guard so pre-first-commit reads return NULL instead
       ;; of dereferencing nil.wrapper.state (nil.state would return 0
       ;; via ObjC's nil-messaging, but expressing the guard explicitly
       ;; makes the read-path intent auditable at the C level). Callers
       ;; cast the returned `void *` to the atom's own `<Atom>_State *`.
       ;; Dead code until L4.d.β wires cross-atom `.field` reads to
       ;; route through this helper — self-reads stay on the L2
       ;; snapshot path.
       "static inline void *_cxc_atom_state_ptr(_Atomic id *slot) {\n"
       "    _CxcAtomState *w = _cxc_state_load(slot);\n"
       "    return w ? w.state : NULL;\n"
       "}\n"
       "#endif\n\n"
       ;; F39 L3 — `T!` runtime enforcement. Warning-grade per spec §3.6.1
       ;; line 3686: "logs a warning in development, configurable action
       ;; in release." The check itself is inlined at each observation
       ;; point (ctor-param bind, field write, method return) via a
       ;; plain `if (x == nil) cxc_nonnil_violation(...)` guard — no
       ;; dispatch, no allocation, one branch per site.
       "static inline void cxc_nonnil_violation(const char *site, const char *name) {\n"
       "    fprintf(stderr, \"cxc: `T!` violation at %s: `%s` is nil (spec §3.6.1)\\n\", site, name);\n"
       "}\n\n"
       ;; Own a resource for cleanup on the atom's -> end. Lazily
       ;; allocates the owner's resources array on first call —
       ;; atoms that never spawn timers/streams pay one pointer of
       ;; overhead (the nil ivar) and no allocation.
       "static inline void cxc_own_resource(id owner, id resource) {\n"
       "    if (owner == nil || resource == nil) return;\n"
       "    id<CXCAtom> a = (id<CXCAtom>)owner;\n"
       "    NSMutableArray *arr = a.cxc_owned_resources;\n"
       "    if (arr == nil) {\n"
       "        arr = [NSMutableArray array];\n"
       "        a.cxc_owned_resources = arr;\n"
       "    }\n"
       "    [arr addObject:resource];\n"
       "}\n\n"
       ;; hickey-cycle-315 — stream combinator transducers.
       ;;
       ;; A transducer block intercepts a stream event before dispatch.
       ;; Signature: `BOOL xf(id event, void (^k)(id))`. The block may:
       ;;   - call `k(event)` or `k(transformed)` to forward dispatch,
       ;;   - skip `k` entirely (filter miss),
       ;;   - return NO to signal the subscription is done (first / take).
       ;; Returns YES to keep the subscription alive.
       ;;
       ;; Combinators are compiler-blessed and generated inline at the
       ;; subscription site (lower.clj). Chain composition is compile-
       ;; time: `source.ev.filter(p).first()` lowers to one composed
       ;; block, so there's no `comp` dispatched at runtime by default.
       ;; The `_cxc_xf_compose` helper is still provided for cases where
       ;; the lower emits a two-stage compose (e.g. mixing a user-literal
       ;; predicate with a known combinator).
       "typedef BOOL (^_CxcXf)(id event, void (^dispatchFn)(id));\n\n"
       "static inline _CxcXf _cxc_xf_compose(_CxcXf outer, _CxcXf inner) {\n"
       "    if (outer == nil) return inner;\n"
       "    if (inner == nil) return outer;\n"
       "    return ^BOOL(id e, void (^k)(id)) {\n"
       "        __block BOOL innerAlive = YES;\n"
       "        BOOL outerAlive = outer(e, ^(id e2) {\n"
       "            innerAlive = inner(e2, k);\n"
       "        });\n"
       "        return outerAlive && innerAlive;\n"
       "    };\n"
       "}\n\n"
       ;; Layer 5 Step 7 — CxcStream: first-class stream value.
       ;; Method-returning-stream calls (e.g. clock.every(rate) at
       ;; Step 10) allocate a CxcStream per call. Subscribers register
       ;; on the stream's own hashtable; the source (Clock, or a Layer
       ;; 5b transformer) invokes cxc_emit on the stream to fan out to
       ;; subscribers. Teardown block runs on end (Layer 5b cancels
       ;; timers, releases OS resources).
       ;;
       ;; Value passing: CxcStream * is an id-typed handle; passed
       ;; through data fields, let bindings, and receive-glyph source
       ;; expressions like any other atom reference.
       ;;
       ;; Layer 5 Step 7 minimum: only `-cxc_emit` (no payload) plus
       ;; per-stream own_queue for hop parity with Layer 4b atoms.
       ;; Typed-payload emit (`-cxc_emit_Withk:...`) lands at Step 8
       ;; once a real user of method-returned streams (Clock.every
       ;; at Step 10) forces the shape.
       "@interface CxcStream : NSObject\n"
       (if (linux?)
         "@property (nonatomic, assign) dispatch_queue_t own_queue;\n"
         "@property (nonatomic, strong) dispatch_queue_t own_queue;\n")
       "@property (nonatomic, strong) NSHashTable *subscribers;\n"
       ;; Layer 5c Step 8: per-instance fanout selector + source
       ;; identity. Each CxcStream carries the receiver-side selector
       ;; name it dispatches to when emitting; a method-returned
       ;; stream (e.g. clock.every(rate)) uses the same encoding as
       ;; static streams (cxc_stream_<method>_from_<Source>Withsender:)
       ;; so subscribers implement one method regardless of source
       ;; kind. `source` fills the sender: arg at emit time — matches
       ;; Step 6b's fanout-side identity.
       "@property (nonatomic, copy) NSString *fanoutSelector;\n"
       "@property (nonatomic, weak) id source;\n"
       "@property (nonatomic, copy) void (^teardown)(void);\n"
       "- (instancetype)initWithSelector:(NSString *)selectorName source:(id)source;\n"
       "- (void)cxc_addSubscriber:(id)sub;\n"
       "- (void)cxc_removeSubscriber:(id)sub;\n"
       "- (void)cxc_emit;\n"
       "- (void)cxc_end;\n"
       "@end\n\n"
       "@implementation CxcStream\n"
       "- (instancetype)init {\n"
       "    self = [super init];\n"
       "    if (self) {\n"
       "        _own_queue = dispatch_queue_create(\"cxc.stream\", DISPATCH_QUEUE_SERIAL);\n"
       ;; F32 L5 (2026-08-24) — align stream own_queue with the L1 atom
       ;; own_queue guard. Under Layer 4 single-queue mode (default) the
       ;; stream's fan-out serializes on main, matching every atom's
       ;; behavior. Under future concurrent mode (CXC_SINGLE_MAIN_QUEUE=0)
       ;; the stream inherits libdispatch's default target (the default-
       ;; QoS global pool) — fan-out still serializes per-stream (queue
       ;; stays SERIAL) but no longer bottlenecks through main. Subscriber
       ;; delivery uses cxc_send_async into each subscriber's own_queue,
       ;; so this change only affects where the emit itself runs.
       "#if CXC_SINGLE_MAIN_QUEUE\n"
       "        dispatch_set_target_queue(_own_queue, dispatch_get_main_queue());\n"
       "#endif\n"
       "        _subscribers = [NSHashTable weakObjectsHashTable];\n"
       "    }\n"
       "    return self;\n"
       "}\n"
       "- (instancetype)initWithSelector:(NSString *)selectorName source:(id)source {\n"
       "    self = [self init];\n"
       "    if (self) {\n"
       "        _fanoutSelector = [selectorName copy];\n"
       "        _source = source;\n"
       "    }\n"
       "    return self;\n"
       "}\n"
       "- (void)cxc_addSubscriber:(id)sub {\n"
       "    if (sub != nil) [_subscribers addObject:sub];\n"
       "}\n"
       "- (void)cxc_removeSubscriber:(id)sub {\n"
       "    if (sub != nil) [_subscribers removeObject:sub];\n"
       "}\n"
       "- (void)cxc_emit {\n"
       "    SEL sel = _fanoutSelector ? NSSelectorFromString(_fanoutSelector)\n"
       "                              : @selector(cxc_stream_value);\n"
       "    __weak id src = _source;\n"
       "    for (id sub in _subscribers) {\n"
       ;; objc_msgSend cast — selector is dynamic, not declared on any
       ;; static receiver type at compile time; the NSObject fanout
       ;; category already declares it for the specific method streams
       ;; the program uses, but this generic path handles any.
       "        cxc_send_async(sub, _fanoutSelector ? [_fanoutSelector UTF8String] : \"cxc_stream_value\", ^{\n"
       "            ((void (*)(id, SEL, id))objc_msgSend)(sub, sel, src);\n"
       "        });\n"
       "    }\n"
       "}\n"
       "- (void)cxc_end {\n"
       "    if (_teardown) _teardown();\n"
       "    _teardown = nil;\n"
       "    [_subscribers removeAllObjects];\n"
       "}\n"
       ;; When an owning atom drops the stream from its
       ;; cxc_owned_resources, ARC calls dealloc — route through
       ;; cxc_end so any teardown block still fires (idempotent since
       ;; cxc_end nils _teardown after invoking it).
       "- (void)dealloc {\n"
       "    [self cxc_end];\n"
       ;; Linux: _own_queue is `assign`, so ARC does not drop its ref.
       ;; The +1 came from dispatch_queue_create in -init; balance it
       ;; here before the object disappears.
       (if (linux?)
         (str "    if (_own_queue) dispatch_release(_own_queue);\n"
              "    _own_queue = NULL;\n")
         "")
       "}\n"
       "@end"))

(defn- collect-fanout-selectors
  "Walk the emit AST for all :stream-fanout nodes; return a vector of
   unique {:selector :arg-names :arg-c-types} triples, in first-seen
   order. Feeds the NSObject category that declares every receiver-side
   fanout selector — needed because Apple clang treats a message send
   to an `id`-typed receiver with an unknown selector as a hard error
   (not a warning), so an unsubscribed stream would otherwise refuse
   to compile."
  [prog]
  (let [seen (java.util.LinkedHashSet.)
        out  (java.util.ArrayList.)]
    (walk/postwalk
     (fn [n]
       (when (and (map? n) (= :stream-fanout (:node n)))
         (let [key [(:selector n) (:arg-names n) (:arg-c-types n)]]
           (when-not (.contains seen key)
             (.add seen key)
             (.add out {:selector    (:selector n)
                        :arg-names   (:arg-names n)
                        :arg-c-types (:arg-c-types n)}))))
       n)
     (:classes prog))
    (vec out)))

(defn- emit-fanout-selector-category
  "One `@interface NSObject (CxcFanoutSelectors) ... @end` block
   declaring every receiver-side selector used by :stream-fanout in the
   program. Argument names come from :arg-names, types from :arg-c-types;
   zero-arg selectors emit as bare method names. Emitted ahead of any
   @implementation so every subscriber-facing selector is declared and
   `[sub selector]` message sends on `id` type-check even if no atom
   subscribes to that stream at build time."
  [prog]
  (let [entries (collect-fanout-selectors prog)]
    (when (seq entries)
      (let [decls (map (fn [{:keys [selector arg-names arg-c-types]}]
                         (if (empty? arg-names)
                           (str "- (void)" selector ";")
                           (let [parts (str/split selector #":")]
                             (str "- (void)"
                                  (str/join " "
                                            (map (fn [p n t]
                                                   (str p ":(" t ") " n))
                                                 parts arg-names arg-c-types))
                                  ";"))))
                       entries)]
        (str "@interface NSObject (CxcFanoutSelectors)\n"
             (str/join "\n" decls)
             "\n@end")))))

(defn emit
  "Emit a full .m source string from an :objc-program AST. Class output
   is split into an INTERFACES section (phase constants + @interface
   blocks) followed by an IMPLEMENTATIONS section — so every class's
   method declarations are visible before ANY @implementation body runs.
   Matters for stream fan-out: `[sub cxc_stream_beep_from_Emitter]` on
   an `id`-typed subscriber needs the subscriber-class's @interface to
   be in scope when the source's fanout body compiles."
  [prog]
  (binding [*no-repl?* (boolean (:no-repl? prog))]
  (let [runtime-shape (:runtime-shape prog :dispatch-main)
        runtime-shape-defines (when (= runtime-shape :main-runloop)
                                "#define CXC_MAIN_RUNLOOP 1")
        includes    (str/join "\n"   (map #(str "#import " %) (:includes prog)))
        ;; 2026-09-28 — extern declarations for non-system foreign
        ;; symbols. lower/collect-foreign-externs stashes these as
        ;; prepared C snippets; emit slots them right after includes so
        ;; every FFI call site further down in the file sees a proper
        ;; prototype. Kills the `-Wno-implicit-function-declaration`
        ;; band-aid user plugins previously needed at link time.
        foreign-externs (when (seq (:foreign-externs prog))
                          (str "// forward decls for plugin foreign symbols\n"
                               (str/join "\n" (:foreign-externs prog))))
        ;; CB-3 — one C-source fragment per plugin callback entry
        ;; (singleton pointer + subscribe-sym extern + static shim fn).
        callback-shims  (when (seq (:callback-shims prog))
                          (str "// plugin callback shims\n"
                               (str/join "\n\n" (:callback-shims prog))))
        ;; §4.18.3 slice 1 — class/field metadata table.
        ;; `native_class_names` and `native_class_field_names` dispatch
        ;; into these lookup functions. Slice 1 ships names only;
        ;; method/invariant/conformance metadata follows in later cycles.
        ;;
        ;; Both `:classes` (atoms + extended atoms) and `:structs`
        ;; (records, including prelude records like Duration / IOError)
        ;; contribute. Record names in `:structs` carry the compiler's
        ;; `_Cxc_` mangling prefix — strip it so the user-facing name is
        ;; what the author wrote. Synthesized support classes (CxcMain /
        ;; CxcStream / CxcTimerHandle), container shadows (_Cxc_ListOfX
        ;; / _Cxc_MapOf... / _Cxc_SetOf...) and Optional wrappers
        ;; (_Cxc_Optional_*) are elided — they're compiler internals,
        ;; not the user's type universe. Reason-box wrappers (_Cxc_R_*)
        ;; and decode-outcome structs (_Cxc_DecodeOutcome_*) likewise.
        reflection-table
        (when-not *no-repl?*
        (let [esc          (fn [^String s]
                             (-> s
                                 (str/replace "\\" "\\\\")
                                 (str/replace "\"" "\\\"")))
              strip-prefix (fn [^String n]
                             (if (str/starts-with? n "_Cxc_")
                               (subs n 5)
                               n))
              synth-prefixes #{"_Cxc_Optional_" "_Cxc_ListOf" "_Cxc_MapOf"
                               "_Cxc_SetOf" "_Cxc_R_" "_Cxc_DecodeOutcome_"}
              synth-class-names #{"CxcMain" "CxcStream" "CxcTimerHandle"
                                  "_CxcAtomState"}
              user-type?    (fn [n]
                              (let [s (str n)]
                                (and s
                                     (not (contains? synth-class-names s))
                                     (not (some #(str/starts-with? s %) synth-prefixes)))))
              user-classes  (filter #(user-type? (:name %)) (:classes prog))
              user-structs  (->> (:structs prog)
                                 (filter #(= :c-struct (or (:node %) :c-struct)))
                                 (filter #(user-type? (:name %))))
              selector-head (fn [^String sel]
                              (let [i (.indexOf sel ":")]
                                (if (neg? i) sel (subs sel 0 i))))
              synth-selectors #{"transitionToEnd" "checkInvariants"
                                "nilSlot" "nilSlotDirect"
                                "stateSnapshot" "stateApply"
                                "cxcAtomPhase"}
              class-method-names
              (fn [c]
                (->> (:methods c)
                     (keep (fn [m]
                             (when-let [s (:selector m)]
                               (selector-head (str s)))))
                     (remove #(str/starts-with? % "cxc_"))
                     (remove #(str/starts-with? % "_"))
                     (remove #(str/starts-with? % "cxc"))
                     (remove synth-selectors)
                     distinct
                     vec))
              entries       (concat
                              (map (fn [c] {:display (strip-prefix (str (:name c)))
                                            :fields  (map :name (:data-fields c))
                                            :methods (class-method-names c)
                                            :phases  (keep :value
                                                           (:phase-constants c))})
                                   user-classes)
                              (map (fn [s] {:display (strip-prefix (str (:name s)))
                                            :fields  (map :name (:fields s))
                                            :methods []
                                            :phases  []})
                                   user-structs))
              class-names   (str/join "\n"
                              (map (fn [e]
                                     (str "        @\"" (esc (:display e)) "\","))
                                   entries))
              field-blocks  (str/join "\n"
                              (map (fn [e]
                                     (let [fields (:fields e)
                                           names  (str/join "\n"
                                                    (map (fn [n]
                                                           (str "            @\""
                                                                (esc (str n))
                                                                "\","))
                                                         fields))]
                                       (str "    if (strcmp(cls, \""
                                            (esc (:display e))
                                            "\") == 0) { return [@["
                                            (if (seq fields) (str "\n" names "\n        ") "")
                                            "] componentsJoinedByString:@\"\\n\"]; }")))
                                   entries))
              method-blocks (str/join "\n"
                              (keep (fn [e]
                                     (let [ms (:methods e)]
                                       (when (seq ms)
                                         (let [names (str/join "\n"
                                                       (map (fn [n]
                                                              (str "            @\""
                                                                   (esc (str n))
                                                                   "\","))
                                                            ms))]
                                           (str "    if (strcmp(cls, \""
                                                (esc (:display e))
                                                "\") == 0) { return [@[\n"
                                                names "\n        "
                                                "] componentsJoinedByString:@\"\\n\"]; }")))))
                                   entries))
              ;; BOARD-24 (2026-11-13) — §4.18.3 slice 3 (phases).
              phase-blocks  (str/join "\n"
                              (keep (fn [e]
                                     (let [ps (:phases e)]
                                       (when (seq ps)
                                         (let [names (str/join "\n"
                                                       (map (fn [n]
                                                              (str "            @\""
                                                                   (esc (str n))
                                                                   "\","))
                                                            ps))]
                                           (str "    if (strcmp(cls, \""
                                                (esc (:display e))
                                                "\") == 0) { return [@[\n"
                                                names "\n        "
                                                "] componentsJoinedByString:@\"\\n\"]; }")))))
                                   entries))]
          (str "// §4.18.3 — reflection metadata lookups\n"
               "// Slice 1 (names): classes, fields. Slice 2 (methods): obs/method names.\n"
               "static NSString *_cxc_reflection_class_names(void) {\n"
               "    return [@[\n"
               class-names
               "\n    ] componentsJoinedByString:@\"\\n\"];\n"
               "}\n"
               "static NSString *_cxc_reflection_class_field_names(const char *cls) {\n"
               (if (seq field-blocks)
                 (str field-blocks "\n")
                 "")
               "    return @\"\";\n"
               "}\n"
               "static NSString *_cxc_reflection_class_method_names(const char *cls) {\n"
               (if (seq method-blocks)
                 (str method-blocks "\n")
                 "")
               "    return @\"\";\n"
               "}\n"
               "static NSString *_cxc_reflection_class_phase_names(const char *cls) {\n"
               (if (seq phase-blocks)
                 (str phase-blocks "\n")
                 "")
               "    return @\"\";\n"
               "}\n")))
        ;; S1b 2026-11-29 — restart-menu metadata table. Lives before
        ;; the repl-stub so `_cxc_repl_op_restarts` (defined there)
        ;; can walk the table at request time.
        restart-table (when-not *no-repl?* (emit-restart-menu-table prog))
        ;; REPL IPC substrate — live-atom registry + Unix-socket listener.
        ;; Always emitted so introspection functions link even in
        ;; non-REPL builds; the listener thread only starts when main()
        ;; sees CXC_REPL ≠ "0" (S0 default-on, 2026-11-28).
        repl-stub
        (when-not *no-repl?*
        (str "// ==========================================================\n"
             "// Trace capability (REPL substrate)\n"
             "// ==========================================================\n"
             "//\n"
             "// Framing: docs/design/trace-as-runtime-artifact.md.\n"
             "//\n"
             "// cxc has three phases with three artefacts:\n"
             "//   edit time    → code     (source)\n"
             "//   compile time → binary   (executable)\n"
             "//   run time     → TRACE    (history + frontier)\n"
             "//\n"
             "// Every op below is one of two primitives:\n"
             "//   query(trace-frontier)  — peek at the current state of some atom\n"
             "//   append(trace, event)   — inject a message, swap, pause, etc.\n"
             "//\n"
             "// The names keep `_cxc_repl_op_*` for wire-protocol stability.\n"
             "// Conceptually they're Trace-cap methods; the stub is the cap.\n"
             "// Programs that want no runtime-probe surface use --no-repl,\n"
             "// which strips this whole block from emit.\n"
             "//\n"
             "// REPL substrate — live atom registry + Unix-socket listener.\n"
             "// Register / unregister are called from every atom init /\n"
             "// transitionToEnd; the registry is a static NSMutableArray\n"
             "// guarded by a lock. _cxc_repl_listen spawns a background\n"
             "// pthread at main() entry by default (S0 2026-11-28 flipped\n"
             "// the gate; opt out with CXC_REPL=0) and binds to\n"
             "// $XDG_RUNTIME_DIR/cxc-repl-<pid>.sock, falling back to\n"
             "// ~/.cache/cxc/cxc-repl-<pid>.sock, then /tmp/cxc-repl-<pid>.sock\n"
             "// as last resort. The socket file is chmod 0600 after bind.\n"
             "#include <sys/socket.h>\n"
             "#include <sys/un.h>\n"
             "#include <sys/stat.h>\n"
             "#include <unistd.h>\n"
             "#include <pthread.h>\n"
             "#include <errno.h>\n"
             "#include <stdatomic.h>\n"
             "#include <objc/runtime.h>\n"
             "#include <objc/message.h>\n"
             ;; Pause-on-raise needs each atom's own_queue to suspend
             ;; or resume. The full CXCAtom protocol declaration lives
             ;; in the helpers block below; this stub precedes it, so
             ;; we resolve `own_queue` via objc_msgSend rather than
             ;; forward-declaring the protocol (which would clash with
             ;; the fuller declaration later).
             "static dispatch_queue_t _cxc_atom_own_queue(id atom) {\n"
             "    return ((dispatch_queue_t (*)(id, SEL))objc_msgSend)(\n"
             "        atom, @selector(own_queue));\n"
             "}\n"
             "static NSMapTable *_cxc_atoms_live = nil;\n"
             "static NSMapTable *_cxc_atoms_full_name = nil;\n"
             ;; REPL #3 (2026-11-30) — error-capture side table. Keyed on
             ;; the atom pointer, value is a snapshot NSDictionary carrying
             ;; the last NSException observed in the atom's F48 catch,
             ;; before the catch re-throws. Weak key so a dealloc'd atom
             ;; doesn't pin the error dictionary.
             "static NSMapTable *_cxc_atoms_last_error = nil;\n"
             ;; Pause-on-raise (2026-11-30) — trace-recording control.
             ;; Flag: when set, F48 catch suspends the atom's own_queue
             ;; and early-returns instead of transitionToEnd + rethrow.
             ;; Set: atoms currently in the paused state; dispatch_suspend
             ;; / dispatch_resume are refcounted so membership tracks
             ;; whether the balanced resume has been issued yet.
             "static _Atomic int _cxc_pause_on_raise = 0;\n"
             ;; Strong-ref set: a paused atom should stay retained even
             ;; if the author's strong ref drops, so the REPL can still
             ;; inspect it. Resume removes the entry, releasing the
             ;; strong ref.
             "static NSMutableSet *_cxc_atoms_paused = nil;\n"
             "static NSLock *_cxc_atoms_lock = nil;\n"
             "static dispatch_once_t _cxc_atoms_once;\n"
             "static NSString *_cxc_repl_sock_path = nil;\n"
             "static void _cxc_atoms_init(void) {\n"
             "    dispatch_once(&_cxc_atoms_once, ^{\n"
             "        // Weak-key, strong-value: weak key doesn't retain the\n"
             "        // atom (so ARC still collects it when author refs die),\n"
             "        // strong value holds the class-name NSString. The map\n"
             "        // auto-drops entries when their key atom dealloc's.\n"
             "        _cxc_atoms_live =\n"
             "          [NSMapTable mapTableWithKeyOptions:NSMapTableWeakMemory\n"
             "                                valueOptions:NSMapTableStrongMemory];\n"
             "        _cxc_atoms_full_name =\n"
             "          [NSMapTable mapTableWithKeyOptions:NSMapTableWeakMemory\n"
             "                                valueOptions:NSMapTableStrongMemory];\n"
             "        _cxc_atoms_last_error =\n"
             "          [NSMapTable mapTableWithKeyOptions:NSMapTableWeakMemory\n"
             "                                valueOptions:NSMapTableStrongMemory];\n"
             "        _cxc_atoms_paused = [NSMutableSet set];\n"
             "        _cxc_atoms_lock = [NSLock new];\n"
             "    });\n"
             "}\n"
             "void _cxc_atom_record_error(id self, NSException *e,\n"
             "                            const char *sel_name,\n"
             "                            NSString *phase) {\n"
             "    if (self == nil || e == nil) return;\n"
             "    _cxc_atoms_init();\n"
             "    NSDictionary *snap = @{\n"
             "        @\"name\":      e.name    ?: @\"\",\n"
             "        @\"reason\":    e.reason  ?: @\"\",\n"
             "        @\"selector\":  sel_name ? [NSString stringWithUTF8String:sel_name] : @\"\",\n"
             "        @\"phase\":     phase     ?: @\"\",\n"
             "        @\"ts\":        @([[NSDate date] timeIntervalSince1970])\n"
             "    };\n"
             "    [_cxc_atoms_lock lock];\n"
             "    [_cxc_atoms_last_error setObject:snap forKey:self];\n"
             "    [_cxc_atoms_lock unlock];\n"
             "}\n"
             "static void _cxc_atom_register(id self, const char *short_cls, const char *full_cls) {\n"
             "    _cxc_atoms_init();\n"
             "    [_cxc_atoms_lock lock];\n"
             "    [_cxc_atoms_live setObject:[NSString stringWithUTF8String:short_cls]\n"
             "                        forKey:self];\n"
             "    [_cxc_atoms_full_name setObject:[NSString stringWithUTF8String:full_cls]\n"
             "                             forKey:self];\n"
             "    [_cxc_atoms_lock unlock];\n"
             "}\n"
             "static void _cxc_atom_unregister(id self) {\n"
             "    if (_cxc_atoms_live == nil) return;\n"
             "    [_cxc_atoms_lock lock];\n"
             "    [_cxc_atoms_live removeObjectForKey:self];\n"
             "    [_cxc_atoms_lock unlock];\n"
             "}\n"
             ;; hickey-cycle-282 (2026-11-21) — round 2 finding #8 part B.
             ;; Phase inspection now hops onto the atom's queue (main
             ;; under CXC_SINGLE_MAIN_QUEUE) so KVC lands on a committed
             ;; state. Caller contract: MUST be invoked with
             ;; `_cxc_atoms_lock` released, otherwise the dispatch_sync
             ;; deadlocks against atom register/unregister waiting on
             ;; the same lock. `_cxc_repl_op_atoms` enforces this by
             ;; snapshotting (atom, cls, full) under the lock and
             ;; computing phases after release.
             "static NSString *_cxc_repl_atom_phase(id self) {\n"
             "    __block NSString *result = @\"\";\n"
             "    dispatch_sync(dispatch_get_main_queue(), ^{\n"
             "        @try {\n"
             "            id phase = [self valueForKey:@\"phase\"];\n"
             "            if (phase == nil) { result = @\"\"; return; }\n"
             "            if ([phase isKindOfClass:[NSString class]]) {\n"
             "                result = (NSString *)phase; return;\n"
             "            }\n"
             "            result = [phase description];\n"
             "        } @catch (NSException *e) { result = @\"\"; }\n"
             "    });\n"
             "    return result;\n"
             "}\n"
             ;; hickey-cycle-282 (2026-11-21) — two-phase walk: snapshot
             ;; (atom, cls, full) under the registry lock, release the
             ;; lock, then fetch each atom's phase via dispatch_sync to
             ;; main. The lock must drop before `_cxc_repl_atom_phase`
             ;; runs — register/unregister acquire the same lock from
             ;; main-thread init/dealloc, and holding it while sync-ing
             ;; to main would deadlock. `[keyEnumerator allObjects]`
             ;; produces a strong-retaining NSArray snapshot, so atoms
             ;; stay live through the phase-fetch pass.
             "static NSString *_cxc_repl_op_atoms(void) {\n"
             "    if (_cxc_atoms_live == nil) return @\"[]\";\n"
             "    NSMutableArray *snapshot = [NSMutableArray array];\n"
             "    [_cxc_atoms_lock lock];\n"
             "    for (id live in [[_cxc_atoms_live keyEnumerator] allObjects]) {\n"
             "        NSString *cls = [_cxc_atoms_live objectForKey:live];\n"
             "        if (cls == nil) continue;\n"
             "        NSString *full = [_cxc_atoms_full_name objectForKey:live];\n"
             "        NSMutableDictionary *row = [NSMutableDictionary dictionaryWithDictionary:@{\n"
             "            @\"atom\": live,\n"
             "            @\"cls\":  cls\n"
             "        }];\n"
             "        if (full != nil) row[@\"full\"] = full;\n"
             "        [snapshot addObject:row];\n"
             "    }\n"
             "    [_cxc_atoms_lock unlock];\n"
             "    NSMutableArray *out = [NSMutableArray array];\n"
             "    for (NSMutableDictionary *row in snapshot) {\n"
             "        id live = row[@\"atom\"];\n"
             "        NSString *cls = row[@\"cls\"];\n"
             "        NSString *full = row[@\"full\"];\n"
             "        [_cxc_atoms_lock lock];\n"
             "        BOOL paused = (_cxc_atoms_paused != nil &&\n"
             "                       [_cxc_atoms_paused containsObject:live]);\n"
             "        [_cxc_atoms_lock unlock];\n"
             "        NSMutableDictionary *entry = [NSMutableDictionary dictionaryWithDictionary:@{\n"
             "            @\"id\":    [NSString stringWithFormat:@\"%p\",\n"
             "                                                 (__bridge void *)live],\n"
             "            @\"class\": cls,\n"
             "            @\"phase\": _cxc_repl_atom_phase(live),\n"
             "            @\"paused\": @(paused ? 1 : 0)\n"
             "        }];\n"
             "        if (full != nil && ![full isEqualToString:cls]) {\n"
             "            entry[@\"full_class\"] = full;\n"
             "        }\n"
             "        [out addObject:entry];\n"
             "    }\n"
             "    NSData *d = [NSJSONSerialization dataWithJSONObject:out\n"
             "                                                options:0 error:nil];\n"
             "    if (!d) return @\"[]\";\n"
             "    return [[NSString alloc] initWithData:d encoding:NSUTF8StringEncoding];\n"
             "}\n"
             "// Chaos — when > 0, cxc_send_async drops the enqueue with the\n"
             "// given probability. Atomic double so toggling from the REPL\n"
             "// thread is safe.\n"
             "static _Atomic(double) _cxc_chaos_drop_rate = 0.0;\n"
             "static id _cxc_repl_lookup_atom(NSString *id_hex) {\n"
             "    if (_cxc_atoms_live == nil) return nil;\n"
             "    const char *target = [id_hex UTF8String];\n"
             "    [_cxc_atoms_lock lock];\n"
             "    id found = nil;\n"
             "    for (id live in [[_cxc_atoms_live keyEnumerator] allObjects]) {\n"
             "        char buf[32];\n"
             "        snprintf(buf, sizeof(buf), \"%p\", (__bridge void *)live);\n"
             "        if (strcmp(buf, target) == 0) { found = live; break; }\n"
             "    }\n"
             "    [_cxc_atoms_lock unlock];\n"
             "    return found;\n"
             "}\n"
             ;; hickey-cycle-281 (2026-11-21) — round 2 finding #8 part A.
             ;; Pre-cycle, this read called `-valueForKey:` on the socket
             ;; thread without entering the atom's serial queue. Under
             ;; CXC_SINGLE_MAIN_QUEUE the atom's work runs on main, so a
             ;; socket-thread KVC read could land mid-transition and observe
             ;; a half-applied state (old ivar on one field, new ivar on
             ;; another). The registry lock protects liveness, not
             ;; state-coherence. Fix: hop onto the owner's queue via
             ;; dispatch_sync, do the KVC read there, hand back the
             ;; serialized string. The lookup already drops
             ;; `_cxc_atoms_lock` before we hop, so no lock-ordering trap.
             ;; Phase-inspection (`_cxc_repl_atom_phase`, called inside
             ;; `_cxc_repl_op_atoms` while holding the registry lock) still
             ;; reads raw; routing it through main requires releasing the
             ;; lock first — deferred to a follow-on cycle.
             ;; REPL #1 (2026-11-30) — format Optional-wrapped primitives.
             ;; KVC on `_Cxc_Optional_T`-typed properties returns an
             ;; NSValue boxing the struct; the default `-description`
             ;; dumps hex bytes, which breaks eval and inspect readability.
             ;; Pick off the common `uint8_t present; <T> value;` layouts.
             "static NSString *_cxc_format_value(id val) {\n"
             "    if (val == nil) return @\"nil\";\n"
             "    if ([val isKindOfClass:[NSString class]]) return (NSString *)val;\n"
             "    if ([val isKindOfClass:[NSNumber class]]) return [(NSNumber *)val stringValue];\n"
             "    if ([val isKindOfClass:[NSValue class]]) {\n"
             "        const char *enc = [(NSValue *)val objCType];\n"
             "        // Clang strips struct names in objCType for anonymous\n"
             "        // tagless-looking structs, so we match on the encoding\n"
             "        // SHAPE (`{?=<fields>}`) not the typedef name. Every\n"
             "        // cxc `_Cxc_Optional_T` is `{uint8_t present; T value;}`.\n"
             "        if (enc) {\n"
             "            if (strcmp(enc, \"{?=Cq}\") == 0) {\n"
             "                struct { uint8_t p; int64_t v; } o;\n"
             "                [(NSValue *)val getValue:&o];\n"
             "                return o.p ? [NSString stringWithFormat:@\"%lld\", (long long)o.v] : @\"nil\";\n"
             "            }\n"
             "            if (strcmp(enc, \"{?=Cd}\") == 0) {\n"
             "                struct { uint8_t p; double v; } o;\n"
             "                [(NSValue *)val getValue:&o];\n"
             "                return o.p ? [NSString stringWithFormat:@\"%g\", o.v] : @\"nil\";\n"
             "            }\n"
             "            if (strcmp(enc, \"{?=CC}\") == 0) {\n"
             "                struct { uint8_t p; uint8_t v; } o;\n"
             "                [(NSValue *)val getValue:&o];\n"
             "                return o.p ? (o.v ? @\"true\" : @\"false\") : @\"nil\";\n"
             "            }\n"
             "        }\n"
             "    }\n"
             "    return [val description];\n"
             "}\n"
             "static NSString *_cxc_repl_op_read(NSArray<NSString *> *parts) {\n"
             "    if (parts.count < 2) return @\"error:read-needs-atom-id-and-obs\";\n"
             "    id atom = _cxc_repl_lookup_atom(parts[0]);\n"
             "    if (atom == nil) return @\"error:no-such-atom\";\n"
             "    NSString *obs = parts[1];\n"
             "    __block NSString *result = nil;\n"
             "    dispatch_sync(dispatch_get_main_queue(), ^{\n"
             "        @try {\n"
             "            id val = [atom valueForKey:obs];\n"
             "            result = _cxc_format_value(val);\n"
             "        } @catch (NSException *e) {\n"
             "            result = [NSString stringWithFormat:@\"error:read-failed:%@:%@\",\n"
             "                      e.name, e.reason ?: @\"\"];\n"
             "        }\n"
             "    });\n"
             "    return result;\n"
             "}\n"
             "static NSString *_cxc_repl_op_send(NSArray<NSString *> *parts) {\n"
             "    if (parts.count < 2) return @\"error:send-needs-atom-id-and-msg\";\n"
             "    id atom = _cxc_repl_lookup_atom(parts[0]);\n"
             "    if (atom == nil) return @\"error:no-such-atom\";\n"
             "    SEL sel = NSSelectorFromString(parts[1]);\n"
             "    if (sel == NULL || ![atom respondsToSelector:sel]) {\n"
             "        return [NSString stringWithFormat:@\"error:no-such-selector:%@\",\n"
             "                parts[1]];\n"
             "    }\n"
             "    // Dispatch to the atom's own_queue. Under\n"
             "    // CXC_SINGLE_MAIN_QUEUE the queue targets main, so\n"
             "    // single-queue invariants hold. Routing through\n"
             "    // own_queue (rather than straight to main) lets\n"
             "    // pause-on-raise's dispatch_suspend hold REPL-sent\n"
             "    // messages until resume. CXCAtom protocol isn't\n"
             "    // visible at this emit position, so use the\n"
             "    // _cxc_atom_own_queue helper (objc_msgSend cast).\n"
             "    dispatch_async(_cxc_atom_own_queue(atom), ^{\n"
             "        @try {\n"
             "            IMP imp = [atom methodForSelector:sel];\n"
             "            ((void (*)(id, SEL))imp)(atom, sel);\n"
             "        } @catch (NSException *e) {\n"
             "            NSLog(@\"[repl-send] %@ %@\", e.name, e.reason ?: @\"\");\n"
             "        }\n"
             "    });\n"
             "    return @\"ok\";\n"
             "}\n"
             "static NSString *_cxc_repl_op_chaos(NSArray<NSString *> *parts) {\n"
             "    // S0 2026-11-28: default-on REPL does not expose\n"
             "    // chaos. Fault injection is a reliability footgun\n"
             "    // when a dev binary promotes to prod with the\n"
             "    // socket still open. Opt in via CXC_REPL_CHAOS=1.\n"
             "    const char *chaos_gate = getenv(\"CXC_REPL_CHAOS\");\n"
             "    if (chaos_gate == NULL || strcmp(chaos_gate, \"1\") != 0) {\n"
             "        return @\"error:chaos-disabled:set-CXC_REPL_CHAOS=1-to-enable\";\n"
             "    }\n"
             "    if (parts.count < 1) return @\"error:chaos-needs-rate\";\n"
             "    double r = [parts[0] doubleValue];\n"
             "    if (r < 0.0) r = 0.0;\n"
             "    if (r > 1.0) r = 1.0;\n"
             "    atomic_store(&_cxc_chaos_drop_rate, r);\n"
             "    return [NSString stringWithFormat:@\"chaos:drop_rate=%g\", r];\n"
             "}\n"
             ;; BOARD-23 (2026-11-13) — `:swap` REPL op wires into
             ;; the hot-reload substrate. Protocol:
             ;;   swap <class> <selector> <dylib-path> <symbol>
             ;; Returns `ok` or `error:<code>` mirroring
             ;; cxc_hot_reload_swap's return codes.
             "int cxc_hot_reload_swap(const char *, const char *,\n"
             "                        const char *, const char *);\n"
             "static NSString *_cxc_repl_op_swap(NSArray<NSString *> *parts) {\n"
             "    if (parts.count < 4) return @\"error:swap-needs-cls-sel-dylib-sym\";\n"
             "    int rc = cxc_hot_reload_swap([parts[0] UTF8String],\n"
             "                                 [parts[1] UTF8String],\n"
             "                                 [parts[2] UTF8String],\n"
             "                                 [parts[3] UTF8String]);\n"
             "    if (rc == 0) return @\"ok\";\n"
             "    return [NSString stringWithFormat:@\"error:swap:rc=%d\", rc];\n"
             "}\n"
             ;; S0 2026-11-28 — batched hot-reload swap. Protocol:
             ;;   swap_batch <class> <dylib-path> <sel1> <sym1> <sel2> <sym2> ...
             ;; All N pairs pre-resolve before any method_setImplementation
             ;; runs; if any pair fails validation, the class is
             ;; unchanged and the error reports which pair index tripped.
             "int cxc_hot_reload_swap_batch(const char *, const char *,\n"
             "                              int, const char *const *,\n"
             "                              const char *const *, int *);\n"
             "static NSString *_cxc_repl_op_swap_batch(NSArray<NSString *> *parts) {\n"
             "    if (parts.count < 4 || ((parts.count - 2) % 2) != 0) {\n"
             "        return @\"error:swap_batch-needs-cls-dylib-and-sel-sym-pairs\";\n"
             "    }\n"
             "    NSUInteger n = (parts.count - 2) / 2;\n"
             "    const char **sels = (const char **)calloc(n, sizeof(const char *));\n"
             "    const char **syms = (const char **)calloc(n, sizeof(const char *));\n"
             "    if (sels == NULL || syms == NULL) {\n"
             "        free(sels); free(syms);\n"
             "        return @\"error:swap_batch:alloc-failed\";\n"
             "    }\n"
             "    for (NSUInteger i = 0; i < n; i++) {\n"
             "        sels[i] = [parts[2 + 2*i] UTF8String];\n"
             "        syms[i] = [parts[2 + 2*i + 1] UTF8String];\n"
             "    }\n"
             "    int failed_idx = -1;\n"
             "    int rc = cxc_hot_reload_swap_batch([parts[0] UTF8String],\n"
             "                                       [parts[1] UTF8String],\n"
             "                                       (int)n, sels, syms,\n"
             "                                       &failed_idx);\n"
             "    free(sels); free(syms);\n"
             "    if (rc == 0) {\n"
             "        return [NSString stringWithFormat:@\"ok:%lu\",\n"
             "                (unsigned long)n];\n"
             "    }\n"
             "    if (failed_idx >= 0) {\n"
             "        return [NSString stringWithFormat:\n"
             "                @\"error:swap_batch:rc=%d:idx=%d\",\n"
             "                rc, failed_idx];\n"
             "    }\n"
             "    return [NSString stringWithFormat:\n"
             "            @\"error:swap_batch:rc=%d\", rc];\n"
             "}\n"
             ;; S1a 2026-11-29 — inspect walks the class's direct
             ;; ivar list and reads each via KVC on the atom's queue
             ;; so the read observes a committed state. One
             ;; round-trip replaces an N-call `read` loop. Inherited
             ;; ivars (from CxcAtom base) are not surfaced yet;
             ;; S1 follow-on can walk the superclass chain if
             ;; needed. Errors on individual ivars surface in the
             ;; result map so one broken accessor does not take
             ;; down the whole snapshot.
             "static NSString *_cxc_repl_op_inspect(NSArray<NSString *> *parts) {\n"
             "    if (parts.count < 1) return @\"error:inspect-needs-atom-id\";\n"
             "    id atom = _cxc_repl_lookup_atom(parts[0]);\n"
             "    if (atom == nil) return @\"error:no-such-atom\";\n"
             "    Class c = [atom class];\n"
             "    unsigned int cnt = 0;\n"
             "    Ivar *ivars = class_copyIvarList(c, &cnt);\n"
             "    NSMutableDictionary *out = [NSMutableDictionary dictionary];\n"
             "    dispatch_sync(dispatch_get_main_queue(), ^{\n"
             "        for (unsigned int i = 0; i < cnt; i++) {\n"
             "            const char *name_c = ivar_getName(ivars[i]);\n"
             "            if (name_c == NULL) continue;\n"
             "            NSString *name = [NSString stringWithUTF8String:name_c];\n"
             "            @try {\n"
             "                id val = [atom valueForKey:name];\n"
             "                if (val == nil) {\n"
             "                    out[name] = @\"nil\";\n"
             "                } else if ([val isKindOfClass:[NSString class]]) {\n"
             "                    out[name] = val;\n"
             "                } else if ([val isKindOfClass:[NSNumber class]]) {\n"
             "                    out[name] = [(NSNumber *)val stringValue];\n"
             "                } else {\n"
             "                    out[name] = [val description];\n"
             "                }\n"
             "            } @catch (NSException *e) {\n"
             "                out[name] = [NSString stringWithFormat:@\"error:%@:%@\",\n"
             "                              e.name, e.reason ?: @\"\"];\n"
             "            }\n"
             "        }\n"
             "    });\n"
             "    if (ivars != NULL) free(ivars);\n"
             "    NSData *d = [NSJSONSerialization dataWithJSONObject:out\n"
             "                                                options:0 error:nil];\n"
             "    if (!d) return @\"error:inspect:json-fail\";\n"
             "    return [[NSString alloc] initWithData:d\n"
             "                                 encoding:NSUTF8StringEncoding];\n"
             "}\n"
             ;; S1c 2026-11-29 — restarts walks the static
             ;; `_cxc_rrm_table` emitted by S1b for entries whose
             ;; `cls` matches the atom's ObjC class and whose
             ;; `phase` matches the atom's current phase. Wildcard
             ;; entries (phase="") match any phase. Returns a JSON
             ;; array of `{selector, has_guard, wildcard}`. Guard
             ;; evaluation stays out of scope here (S4 territory);
             ;; `has_guard` surfaces authoring intent so the client
             ;; can filter or display accordingly. Table + typedef
             ;; are emitted in `restart-table` which precedes the
             ;; repl-stub in the top-level concat, so no forward
             ;; declaration is needed here.
             "static NSString *_cxc_repl_op_restarts(NSArray<NSString *> *parts) {\n"
             "    if (parts.count < 1) return @\"error:restarts-needs-atom-id\";\n"
             "    id atom = _cxc_repl_lookup_atom(parts[0]);\n"
             "    if (atom == nil) return @\"error:no-such-atom\";\n"
             "    __block NSString *cls_name = nil;\n"
             "    __block NSString *phase_name = nil;\n"
             "    dispatch_sync(dispatch_get_main_queue(), ^{\n"
             "        cls_name = NSStringFromClass([atom class]);\n"
             "        @try {\n"
             "            id p = [atom valueForKey:@\"phase\"];\n"
             "            if ([p isKindOfClass:[NSString class]]) phase_name = p;\n"
             "            else if (p != nil) phase_name = [p description];\n"
             "        } @catch (NSException *e) { /* phase_name stays nil */ }\n"
             "    });\n"
             "    if (cls_name == nil) return @\"error:restarts:no-class\";\n"
             "    if (phase_name == nil) phase_name = @\"\";\n"
             "    const char *cls_c = [cls_name UTF8String];\n"
             "    const char *phase_c = [phase_name UTF8String];\n"
             "    NSMutableArray *out = [NSMutableArray array];\n"
             "    for (const _cxc_rrm_entry *e = _cxc_rrm_table;\n"
             "         e->cls != NULL; e++) {\n"
             "        if (strcmp(e->cls, cls_c) != 0) continue;\n"
             "        if (e->phase[0] != '\\0' &&\n"
             "            strcmp(e->phase, phase_c) != 0) continue;\n"
             "        [out addObject:@{\n"
             "            @\"selector\": [NSString stringWithUTF8String:e->selector],\n"
             "            @\"has_guard\": (e->has_guard ? @YES : @NO),\n"
             "            @\"wildcard\": (e->wildcard ? @YES : @NO)\n"
             "        }];\n"
             "    }\n"
             "    NSData *d = [NSJSONSerialization dataWithJSONObject:out\n"
             "                                                options:0 error:nil];\n"
             "    if (!d) return @\"error:restarts:json-fail\";\n"
             "    return [[NSString alloc] initWithData:d\n"
             "                                 encoding:NSUTF8StringEncoding];\n"
             "}\n"
             ;; S3 2026-11-30 — typed send + typed restart.  The `send`
             ;; op only reaches zero-arg selectors; `send_typed` builds
             ;; an NSInvocation and fills args from a JSON array
             ;; against the method's ObjC type encoding.
             ;;
             ;; Supported arg types: int family (i,s,l,q), unsigned
             ;; variants (I,S,L,Q), double (d), float (f), bool (B),
             ;; and object (@, NSString today).  Record args and
             ;; non-primitive C structs are out of scope at v1.
             ;;
             ;; `restart` resolves an arm-tag against the S1 rrm table
             ;; and routes through send_typed.  Arm-tag at v1 is the
             ;; selector itself; guarded-arm disambiguation is a
             ;; follow-up.
             "static BOOL _cxc_set_invocation_arg(NSInvocation *inv, NSUInteger idx,\n"
             "                                    const char *type, id val,\n"
             "                                    NSString **err_out) {\n"
             "    if (type == NULL || *type == '\\0') {\n"
             "        *err_out = @\"empty-type-encoding\";\n"
             "        return NO;\n"
             "    }\n"
             "    // Strip ObjC type qualifiers (r,n,N,o,O,R,V) before\n"
             "    // reading the base kind so e.g. `rq` (const int64)\n"
             "    // and `q` both route to the int64 branch.\n"
             "    while (*type == 'r' || *type == 'n' || *type == 'N' ||\n"
             "           *type == 'o' || *type == 'O' || *type == 'R' ||\n"
             "           *type == 'V') type++;\n"
             "    char kind = *type;\n"
             "    if (![val isKindOfClass:[NSNumber class]] &&\n"
             "        ![val isKindOfClass:[NSString class]] &&\n"
             "        ![val isKindOfClass:[NSNull class]]) {\n"
             "        *err_out = [NSString stringWithFormat:@\"arg-%lu:unsupported-json-type\",\n"
             "                    (unsigned long)idx];\n"
             "        return NO;\n"
             "    }\n"
             "    switch (kind) {\n"
             "        case 'i': { int v = [(NSNumber *)val intValue];\n"
             "                   [inv setArgument:&v atIndex:idx]; return YES; }\n"
             "        case 's': { short v = [(NSNumber *)val shortValue];\n"
             "                   [inv setArgument:&v atIndex:idx]; return YES; }\n"
             "        case 'l': { long v = [(NSNumber *)val longValue];\n"
             "                   [inv setArgument:&v atIndex:idx]; return YES; }\n"
             "        case 'q': { long long v = [(NSNumber *)val longLongValue];\n"
             "                   [inv setArgument:&v atIndex:idx]; return YES; }\n"
             "        case 'I': { unsigned int v = [(NSNumber *)val unsignedIntValue];\n"
             "                   [inv setArgument:&v atIndex:idx]; return YES; }\n"
             "        case 'S': { unsigned short v = [(NSNumber *)val unsignedShortValue];\n"
             "                   [inv setArgument:&v atIndex:idx]; return YES; }\n"
             "        case 'L': { unsigned long v = [(NSNumber *)val unsignedLongValue];\n"
             "                   [inv setArgument:&v atIndex:idx]; return YES; }\n"
             "        case 'Q': { unsigned long long v = [(NSNumber *)val unsignedLongLongValue];\n"
             "                   [inv setArgument:&v atIndex:idx]; return YES; }\n"
             "        case 'd': { double v = [(NSNumber *)val doubleValue];\n"
             "                   [inv setArgument:&v atIndex:idx]; return YES; }\n"
             "        case 'f': { float v = [(NSNumber *)val floatValue];\n"
             "                   [inv setArgument:&v atIndex:idx]; return YES; }\n"
             "        case 'B': case 'c': {\n"
             "            BOOL v = [(NSNumber *)val boolValue];\n"
             "            [inv setArgument:&v atIndex:idx]; return YES; }\n"
             "        case '@': {\n"
             "            id v = [val isKindOfClass:[NSNull class]] ? nil : val;\n"
             "            if (v != nil && ![v isKindOfClass:[NSString class]] &&\n"
             "                ![v isKindOfClass:[NSNumber class]]) {\n"
             "                *err_out = [NSString stringWithFormat:@\"arg-%lu:object-must-be-string-or-number\",\n"
             "                             (unsigned long)idx];\n"
             "                return NO;\n"
             "            }\n"
             "            [inv setArgument:&v atIndex:idx]; return YES; }\n"
             "        default: {\n"
             "            *err_out = [NSString stringWithFormat:@\"arg-%lu:unsupported-type:%c\",\n"
             "                         (unsigned long)idx, kind];\n"
             "            return NO; }\n"
             "    }\n"
             "}\n"
             "static NSString *_cxc_repl_op_send_typed(NSArray<NSString *> *parts) {\n"
             "    if (parts.count < 3) return @\"error:send_typed-needs-atom-sel-json\";\n"
             "    id atom = _cxc_repl_lookup_atom(parts[0]);\n"
             "    if (atom == nil) return @\"error:no-such-atom\";\n"
             "    SEL sel = NSSelectorFromString(parts[1]);\n"
             "    if (sel == NULL || ![atom respondsToSelector:sel]) {\n"
             "        return [NSString stringWithFormat:@\"error:no-such-selector:%@\",\n"
             "                parts[1]];\n"
             "    }\n"
             "    NSString *args_json = [[parts subarrayWithRange:\n"
             "        NSMakeRange(2, parts.count - 2)] componentsJoinedByString:@\" \"];\n"
             "    NSData *data = [args_json dataUsingEncoding:NSUTF8StringEncoding];\n"
             "    NSError *jerr = nil;\n"
             "    id json = [NSJSONSerialization JSONObjectWithData:data options:0 error:&jerr];\n"
             "    if (json == nil || ![json isKindOfClass:[NSArray class]]) {\n"
             "        return [NSString stringWithFormat:@\"error:send_typed:bad-json:%@\",\n"
             "                jerr.localizedDescription ?: @\"not-an-array\"];\n"
             "    }\n"
             "    NSArray *args = (NSArray *)json;\n"
             "    NSMethodSignature *sig = [atom methodSignatureForSelector:sel];\n"
             "    if (sig == nil) return @\"error:send_typed:no-signature\";\n"
             "    NSUInteger expected = sig.numberOfArguments - 2;\n"
             "    if (args.count != expected) {\n"
             "        return [NSString stringWithFormat:@\"error:send_typed:arity-mismatch:want=%lu:got=%lu\",\n"
             "                (unsigned long)expected, (unsigned long)args.count];\n"
             "    }\n"
             "    NSInvocation *inv = [NSInvocation invocationWithMethodSignature:sig];\n"
             "    [inv setSelector:sel];\n"
             "    [inv setTarget:atom];\n"
             "    for (NSUInteger i = 0; i < args.count; i++) {\n"
             "        NSString *err = nil;\n"
             "        if (!_cxc_set_invocation_arg(inv, i + 2,\n"
             "                                      [sig getArgumentTypeAtIndex:i + 2],\n"
             "                                      args[i], &err)) {\n"
             "            return [NSString stringWithFormat:@\"error:send_typed:%@\", err];\n"
             "        }\n"
             "    }\n"
             "    [inv retainArguments];\n"
             "    dispatch_async(dispatch_get_main_queue(), ^{\n"
             "        @try { [inv invoke]; }\n"
             "        @catch (NSException *e) {\n"
             "            NSLog(@\"[repl-send_typed] %@ %@\", e.name, e.reason ?: @\"\");\n"
             "        }\n"
             "    });\n"
             "    return @\"ok\";\n"
             "}\n"
             "static NSString *_cxc_repl_op_restart(NSArray<NSString *> *parts) {\n"
             "    if (parts.count < 2) return @\"error:restart-needs-atom-and-tag\";\n"
             "    id atom = _cxc_repl_lookup_atom(parts[0]);\n"
             "    if (atom == nil) return @\"error:no-such-atom\";\n"
             "    const char *cls_c = [NSStringFromClass([atom class]) UTF8String];\n"
             "    const char *tag_c = [parts[1] UTF8String];\n"
             "    // v1: arm-tag is the selector itself.  Validate it\n"
             "    // appears in the rrm table under the atom's class so\n"
             "    // restart can only fire user-authored arms (not any\n"
             "    // responds-to-selector target).\n"
             "    BOOL found = NO;\n"
             "    for (const _cxc_rrm_entry *e = _cxc_rrm_table;\n"
             "         e->cls != NULL; e++) {\n"
             "        if (strcmp(e->cls, cls_c) == 0 &&\n"
             "            strcmp(e->selector, tag_c) == 0) {\n"
             "            found = YES; break;\n"
             "        }\n"
             "    }\n"
             "    if (!found) {\n"
             "        return [NSString stringWithFormat:@\"error:restart:no-arm:%@\",\n"
             "                parts[1]];\n"
             "    }\n"
             "    // Route through send_typed with the given args.\n"
             "    NSMutableArray *forward = [NSMutableArray array];\n"
             "    [forward addObject:parts[0]];\n"
             "    [forward addObject:parts[1]];\n"
             "    if (parts.count > 2) {\n"
             "        [forward addObjectsFromArray:[parts subarrayWithRange:\n"
             "            NSMakeRange(2, parts.count - 2)]];\n"
             "    } else {\n"
             "        [forward addObject:@\"[]\"];\n"
             "    }\n"
             "    return _cxc_repl_op_send_typed(forward);\n"
             "}\n"
             ;; REPL #3 (2026-11-30) — surface the last exception caught
             ;; by F48's end-catch-wrap on an atom. Scans
             ;; `_cxc_atoms_last_error` by hex-id directly (not through
             ;; `_cxc_repl_lookup_atom`) so a dead-but-held atom still
             ;; surfaces its error — F48's teardown calls
             ;; `_cxc_atom_unregister` before the record check, pulling
             ;; the atom out of `_cxc_atoms_live`. The parent's strong
             ;; ref keeps it alive in `_cxc_atoms_last_error`.
             "static NSString *_cxc_repl_op_last_error(NSArray<NSString *> *parts) {\n"
             "    if (parts.count < 1) return @\"error:usage:last_error <atom-id>\";\n"
             "    if (_cxc_atoms_last_error == nil) return @\"null\";\n"
             "    const char *target = [parts[0] UTF8String];\n"
             "    NSDictionary *snap = nil;\n"
             "    [_cxc_atoms_lock lock];\n"
             "    for (id atom in [[_cxc_atoms_last_error keyEnumerator] allObjects]) {\n"
             "        char buf[32];\n"
             "        snprintf(buf, sizeof(buf), \"%p\", (__bridge void *)atom);\n"
             "        if (strcmp(buf, target) == 0) {\n"
             "            snap = [_cxc_atoms_last_error objectForKey:atom];\n"
             "            break;\n"
             "        }\n"
             "    }\n"
             "    [_cxc_atoms_lock unlock];\n"
             "    if (snap == nil) return @\"null\";\n"
             "    NSError *err = nil;\n"
             "    NSData *data = [NSJSONSerialization dataWithJSONObject:snap\n"
             "                                                   options:0\n"
             "                                                     error:&err];\n"
             "    if (data == nil) return @\"error:json\";\n"
             "    return [[NSString alloc] initWithData:data encoding:NSUTF8StringEncoding];\n"
             "}\n"
             ;; Pause-on-raise (2026-11-30) — three trace-recording-control
             ;; ops. `set_pause_on_raise` toggles the F48 catch branch;
             ;; `pause` / `resume` explicitly suspend / resume an atom's
             ;; own_queue outside the F48 path. Membership in the paused
             ;; set is the source of truth for whether a resume is owed
             ;; (dispatch_suspend / dispatch_resume are refcounted).
             "static NSString *_cxc_repl_op_set_pause_on_raise(NSArray<NSString *> *parts) {\n"
             "    if (parts.count < 1) return @\"error:usage:set_pause_on_raise <0|1>\";\n"
             "    int v = [parts[0] intValue];\n"
             "    atomic_store(&_cxc_pause_on_raise, v ? 1 : 0);\n"
             "    return v ? @\"on\" : @\"off\";\n"
             "}\n"
             "static NSString *_cxc_repl_op_pause(NSArray<NSString *> *parts) {\n"
             "    if (parts.count < 1) return @\"error:usage:pause <atom-id>\";\n"
             "    id atom = _cxc_repl_lookup_atom(parts[0]);\n"
             "    if (atom == nil) return @\"error:not-found\";\n"
             "    _cxc_atoms_init();\n"
             "    [_cxc_atoms_lock lock];\n"
             "    BOOL already = [_cxc_atoms_paused containsObject:atom];\n"
             "    if (!already) [_cxc_atoms_paused addObject:atom];\n"
             "    [_cxc_atoms_lock unlock];\n"
             "    if (already) return @\"error:already-paused\";\n"
             "    dispatch_suspend(_cxc_atom_own_queue(atom));\n"
             "    return @\"paused\";\n"
             "}\n"
             "static NSString *_cxc_repl_op_resume(NSArray<NSString *> *parts) {\n"
             "    if (parts.count < 1) return @\"error:usage:resume <atom-id>\";\n"
             "    id atom = _cxc_repl_lookup_atom(parts[0]);\n"
             "    if (atom == nil) return @\"error:not-found\";\n"
             "    [_cxc_atoms_lock lock];\n"
             "    BOOL was_paused = (_cxc_atoms_paused != nil &&\n"
             "                       [_cxc_atoms_paused containsObject:atom]);\n"
             "    if (was_paused) [_cxc_atoms_paused removeObject:atom];\n"
             "    [_cxc_atoms_lock unlock];\n"
             "    if (!was_paused) return @\"error:not-paused\";\n"
             "    dispatch_resume(_cxc_atom_own_queue(atom));\n"
             "    return @\"resumed\";\n"
             "}\n"
             ;; Called from F48 end-catch-wrap. Returns 1 if the caller
             ;; should early-return (atom now suspended), 0 if the normal
             ;; path should continue. Separate from `_cxc_repl_op_pause`
             ;; because the F48 call doesn't need an atom-id string and
             ;; shouldn't surface "already-paused" as an error — a double
             ;; raise just stays paused.
             "static int _cxc_atom_pause_from_catch(id self) {\n"
             "    if (!atomic_load(&_cxc_pause_on_raise)) return 0;\n"
             "    _cxc_atoms_init();\n"
             "    [_cxc_atoms_lock lock];\n"
             "    BOOL first = ![_cxc_atoms_paused containsObject:self];\n"
             "    if (first) [_cxc_atoms_paused addObject:self];\n"
             "    [_cxc_atoms_lock unlock];\n"
             "    if (first) dispatch_suspend(_cxc_atom_own_queue(self));\n"
             "    return 1;\n"
             "}\n"
             "static NSString *_cxc_repl_handle(NSString *line) {\n"
             "    NSString *trimmed = [line stringByTrimmingCharactersInSet:\n"
             "        [NSCharacterSet whitespaceAndNewlineCharacterSet]];\n"
             "    NSArray *tokens = [trimmed componentsSeparatedByCharactersInSet:\n"
             "        [NSCharacterSet whitespaceCharacterSet]];\n"
             "    if (tokens.count == 0) return @\"error:empty\";\n"
             "    NSString *op = tokens[0];\n"
             "    NSArray *args = [tokens subarrayWithRange:\n"
             "        NSMakeRange(1, tokens.count - 1)];\n"
             "    // -- protocol liveness --\n"
             "    if ([op isEqualToString:@\"ping\"])  return @\"pong\";\n"
             "    // -- query(trace-frontier): read current state --\n"
             "    if ([op isEqualToString:@\"atoms\"]) return _cxc_repl_op_atoms();\n"
             "    if ([op isEqualToString:@\"read\"])  return _cxc_repl_op_read(args);\n"
             "    if ([op isEqualToString:@\"inspect\"]) return _cxc_repl_op_inspect(args);\n"
             "    if ([op isEqualToString:@\"restarts\"]) return _cxc_repl_op_restarts(args);\n"
             "    if ([op isEqualToString:@\"last_error\"]) return _cxc_repl_op_last_error(args);\n"
             "    // -- append(trace, event): perturb the running program --\n"
             "    if ([op isEqualToString:@\"send\"])  return _cxc_repl_op_send(args);\n"
             "    if ([op isEqualToString:@\"send_typed\"]) return _cxc_repl_op_send_typed(args);\n"
             "    if ([op isEqualToString:@\"restart\"]) return _cxc_repl_op_restart(args);\n"
             "    if ([op isEqualToString:@\"chaos\"]) return _cxc_repl_op_chaos(args);\n"
             "    if ([op isEqualToString:@\"swap\"])  return _cxc_repl_op_swap(args);\n"
             "    if ([op isEqualToString:@\"swap_batch\"]) return _cxc_repl_op_swap_batch(args);\n"
             "    if ([op isEqualToString:@\"set_pause_on_raise\"]) return _cxc_repl_op_set_pause_on_raise(args);\n"
             "    if ([op isEqualToString:@\"pause\"]) return _cxc_repl_op_pause(args);\n"
             "    if ([op isEqualToString:@\"resume\"]) return _cxc_repl_op_resume(args);\n"
             "    return [NSString stringWithFormat:@\"error:unknown-op:%@\", op];\n"
             "}\n"
             "static void _cxc_repl_cleanup(void) {\n"
             "    if (_cxc_repl_sock_path != nil) {\n"
             "        unlink([_cxc_repl_sock_path UTF8String]);\n"
             "    }\n"
             "}\n"
             "static char _cxc_repl_sock_path_c[108];\n"
             "static void *_cxc_repl_thread(void *_arg) {\n"
             "    (void)_arg;\n"
             "    int s = socket(AF_UNIX, SOCK_STREAM, 0);\n"
             "    if (s < 0) {\n"
             "        fflush(stderr); fprintf(stderr, \"cxc-repl: socket() failed errno=%d\\n\", errno);\n"
             "        return NULL;\n"
             "    }\n"
             "    struct sockaddr_un addr; memset(&addr, 0, sizeof(addr));\n"
             "    addr.sun_family = AF_UNIX;\n"
             "    strncpy(addr.sun_path, _cxc_repl_sock_path_c,\n"
             "            sizeof(addr.sun_path) - 1);\n"
             "    unlink(addr.sun_path);\n"
             "    if (bind(s, (struct sockaddr *)&addr, sizeof(addr)) < 0) {\n"
             "        fflush(stderr); fprintf(stderr, \"cxc-repl: bind(%s) failed errno=%d\\n\",\n"
             "                addr.sun_path, errno);\n"
             "        close(s); return NULL;\n"
             "    }\n"
             "    // S0 2026-11-28: owner-only perms on the socket\n"
             "    // file. Default-on REPL means every binary has a\n"
             "    // live socket; restricting to the same uid keeps\n"
             "    // the attack surface local-user only. Non-fatal on\n"
             "    // failure so a chmod-refused filesystem still boots.\n"
             "    if (chmod(addr.sun_path, 0600) != 0) {\n"
             "        fprintf(stderr, \"cxc-repl: chmod(%s, 0600) failed errno=%d\\n\",\n"
             "                addr.sun_path, errno);\n"
             "    }\n"
             "    if (listen(s, 4) < 0) {\n"
             "        fflush(stderr); fprintf(stderr, \"cxc-repl: listen() failed errno=%d\\n\", errno);\n"
             "        close(s); return NULL;\n"
             "    }\n"
             "    atexit(_cxc_repl_cleanup);\n"
             "    fprintf(stderr, \"cxc-repl: ready on %s\\n\", addr.sun_path);\n"
             "    while (1) {\n"
             "        int c = accept(s, NULL, NULL);\n"
             "        if (c < 0) continue;\n"
             "        char buf[4096]; ssize_t n = read(c, buf, sizeof(buf) - 1);\n"
             "        if (n <= 0) { close(c); continue; }\n"
             "        buf[n] = '\\0';\n"
             "        @autoreleasepool {\n"
             "            NSString *req = [NSString stringWithUTF8String:buf];\n"
             "            NSString *resp = _cxc_repl_handle(req);\n"
             "            NSString *out = [resp stringByAppendingString:@\"\\n\"];\n"
             "            const char *obytes = [out UTF8String];\n"
             "            write(c, obytes, strlen(obytes));\n"
             "        }\n"
             "        close(c);\n"
             "    }\n"
             "    return NULL;\n"
             "}\n"
             "static void _cxc_repl_start(void) {\n"
             "    // S0 2026-11-28: default-on REPL. Skip only when\n"
             "    // CXC_REPL=0 is set explicitly. Prior opt-in\n"
             "    // semantics (start iff CXC_REPL=1) kept the\n"
             "    // listener dark on every dev build that forgot\n"
             "    // the env var; default-on matches Lisp-image norm.\n"
             "    const char *gate = getenv(\"CXC_REPL\");\n"
             "    if (gate != NULL && strcmp(gate, \"0\") == 0) return;\n"
             "    _cxc_atoms_init();\n"
             "    // Resolve socket directory:\n"
             "    //   1. $XDG_RUNTIME_DIR if set (Linux systemd norm)\n"
             "    //   2. $HOME/.cache/cxc (mkdir -p on first use)\n"
             "    //   3. /tmp as last resort if HOME is unset\n"
             "    // Combined with chmod 0600 at bind time in the\n"
             "    // listener, the attack surface is same-uid only.\n"
             "    const char *_cxc_repl_base = NULL;\n"
             "    const char *_cxc_repl_xdg = getenv(\"XDG_RUNTIME_DIR\");\n"
             "    char _cxc_repl_fallback_dir[256];\n"
             "    if (_cxc_repl_xdg != NULL && _cxc_repl_xdg[0] != '\\0') {\n"
             "        _cxc_repl_base = _cxc_repl_xdg;\n"
             "    } else {\n"
             "        const char *_cxc_repl_home = getenv(\"HOME\");\n"
             "        if (_cxc_repl_home != NULL && _cxc_repl_home[0] != '\\0') {\n"
             "            snprintf(_cxc_repl_fallback_dir,\n"
             "                     sizeof(_cxc_repl_fallback_dir),\n"
             "                     \"%s/.cache/cxc\", _cxc_repl_home);\n"
             "            struct stat _cxc_repl_st;\n"
             "            if (stat(_cxc_repl_fallback_dir, &_cxc_repl_st) != 0) {\n"
             "                char _cxc_repl_parent[256];\n"
             "                snprintf(_cxc_repl_parent,\n"
             "                         sizeof(_cxc_repl_parent),\n"
             "                         \"%s/.cache\", _cxc_repl_home);\n"
             "                mkdir(_cxc_repl_parent, 0700);\n"
             "                mkdir(_cxc_repl_fallback_dir, 0700);\n"
             "            }\n"
             "            _cxc_repl_base = _cxc_repl_fallback_dir;\n"
             "        } else {\n"
             "            _cxc_repl_base = \"/tmp\";\n"
             "        }\n"
             "    }\n"
             "    snprintf(_cxc_repl_sock_path_c, sizeof(_cxc_repl_sock_path_c),\n"
             "             \"%s/cxc-repl-%d.sock\", _cxc_repl_base, getpid());\n"
             "    _cxc_repl_sock_path =\n"
             "        [NSString stringWithUTF8String:_cxc_repl_sock_path_c];\n"
             "    pthread_t tid;\n"
             "    pthread_create(&tid, NULL, _cxc_repl_thread, NULL);\n"
             "    pthread_detach(tid);\n"
             "    fprintf(stderr, \"cxc-repl: listening on %s\\n\",\n"
             "            _cxc_repl_sock_path_c);\n"
             "}\n"))
        fanout-cat  (emit-fanout-selector-category prog)
        helpers     (when (:needs-runtime? prog) (cxc-runtime-helpers))
        enums       (str/join "\n\n" (map emit-any-enum (:enums prog)))
        structs     (str/join "\n\n" (map emit-struct   (:structs prog)))
        ;; Track A/2.a (2026-08-26) — reason-box wrapper classes.
        ;; Slotted between structs and fn-prototypes so the wrapped
        ;; struct type is complete when the @interface's @public
        ;; `value` ivar is declared, and so downstream record
        ;; synthesized fns / class @interfaces see the wrapper types.
        reason-boxes (str/join "\n\n" (map emit-reason-box (:reason-boxes prog)))
        ;; F15 L2.c.iii.a — named-tuple typedef block. Populated by
        ;; lower/build when the parsed AST contains any :type-named-tuple
        ;; nodes (L2.c.iii.b will wire this up). Today every program
        ;; leaves this field unset, so the string is blank and no
        ;; typedef block appears in the emit — zero-cost forward-compat
        ;; hook. The typedef block is C-level structural definitions
        ;; that must precede any type reference; placing it after
        ;; structs mirrors the pattern.
        named-tuple-typedefs (or (:named-tuple-typedefs prog) "")
        ;; F37 Landing 4 — emit all synthesized-function prototypes
        ;; before any bodies so nested-record encoders can reference
        ;; each other regardless of declaration order in `:functions`.
        ;; Zero-cost for non-mutual cases (prototype + body pair) and
        ;; keeps the emit pipeline unaware of dependency ordering.
        fn-prototypes (when (seq (:functions prog))
                        (str "// forward function declarations\n"
                             (str/join "\n"
                                       (map emit-function-prototype (:functions prog)))))
        functions   (str/join "\n\n" (map emit-function (:functions prog)))
        ;; Forward @class declarations for every user/synthesized class
        ;; so cross-references in @interface method signatures (e.g. a
        ;; List container declaring `- (void)... :(Element *)e`) don't
        ;; hit "unknown type" errors from clang when their @interface
        ;; order happens to be Container-before-Element.
        forward-classes (when (seq (:classes prog))
                          (str "// forward declarations\n"
                               (str/join "\n"
                                         (map #(str "@class " (:name %) ";")
                                              (:classes prog)))))
        ;; 2026-10-04 (chapter 9 sub-case 2 of recursive-user-types emit
        ;; gap) — tagged-enum payload fields can carry pointers to
        ;; container classes (`_Cxc_ListOfX *`) when a payload is
        ;; `List of X` / `Map of (K, V)` / `Set of X`. Those pointer
        ;; types need a forward `@class` decl in scope BEFORE the
        ;; payload-struct typedef the tagged-enum emit produces. Hoist
        ;; the forward-classes block to this earlier slot ONLY when at
        ;; least one tagged enum has a pointer-typed payload field —
        ;; programs with no tagged enums (or tagged enums with purely
        ;; primitive payloads) emit the same byte sequence as before,
        ;; so cards.m parity holds for the no-tagged-enum base case.
        tagged-enum-needs-forward? (some (fn [e]
                                           (and (= :c-tagged-enum (:node e))
                                                (some (fn [ce]
                                                        (some #(objc-pointer-c-type? (:c-type %))
                                                              (:payload ce)))
                                                      (:entries e))))
                                         (:enums prog))
        forward-classes-pre-enums (when (and tagged-enum-needs-forward?
                                             (seq (:classes prog)))
                                    forward-classes)
        interfaces  (str/join "\n\n" (map emit-class-interface-block (:classes prog)))
        impls       (str/join "\n\n" (map emit-implementation (:classes prog)))
        ;; File-scope handle that main() assigns to. Lives across the
        ;; @autoreleasepool boundary into dispatch_main()/UIApplicationMain
        ;; so the atom isn't released before the queue starts draining.
        ;; :uikit exports the symbol so shim .m files can bridge gesture
        ;; events back to the main atom via `extern id cxc_main_atom;`.
        ;; BOARD-2 (2026-11-13) — always expose `cxc_main_atom` so C
        ;; harnesses can `extern id cxc_main_atom;` regardless of
        ;; runtime shape. Previously only :uikit shape dropped the
        ;; `static`; dispatch_main and main_runloop shapes kept it
        ;; file-local, blocking the "C-side callback → cxc atom"
        ;; wiring pattern.
        main-static (when (some #(= "CxcMain" (:name %)) (:classes prog))
                      "CxcMain *cxc_main_atom = nil;")
        ;; BOARD-2 (2026-11-13) — public C ABI for zero-arg message
        ;; send to a running atom. Dispatches on the main queue to
        ;; respect CXC_SINGLE_MAIN_QUEUE. C harness obtains the
        ;; `id` via `extern id cxc_main_atom;` or via a returned
        ;; handle from a prior cxc call. Multi-arg marshalling via
        ;; a typed arg_buffer is follow-on work (needs selector-
        ;; signature reflection to encode args).
        ;; BOARD-22 slice-1 (2026-11-13) — runtime substrate for
        ;; hot-reload. `cxc_hot_reload_swap` dlopens a delta dylib,
        ;; resolves the exported symbol, and swaps the method IMP
        ;; on the named class. Daemon-side delta compile pipeline
        ;; (design doc §Pipeline sketch) stays out of scope for
        ;; this landing; the runtime hook is the foundation every
        ;; delta mechanism calls into. REPL `:swap` (BOARD-23)
        ;; dispatches through this function.
        hot-reload-abi
        (str "// Hot-reload substrate — dylib_path dlopened, sym_name\n"
             "// resolved via dlsym, method IMP swapped. Returns 0 on\n"
             "// success, negative on error:\n"
             "//   -1 dlopen, -2 dlsym, -3 class,\n"
             "//   -4 selector/method not declared directly on class\n"
             "//     (inherited methods rejected so a swap cannot bleed\n"
             "//      into siblings sharing the superclass's IMP),\n"
             "//   -5 null input.\n"
             "// hickey-cycle-256 (2026-11-13): the IMP's calling\n"
             "// convention and the base-build object layout are the\n"
             "// caller's contract — this hook is a development-only\n"
             "// primitive, not a validated replacement surface.\n"
             "#include <dlfcn.h>\n"
             "#include <objc/runtime.h>\n"
             "static Method cxc_find_direct_method(Class c, SEL s) {\n"
             "    unsigned int cnt = 0;\n"
             "    Method *list = class_copyMethodList(c, &cnt);\n"
             "    Method hit = NULL;\n"
             "    for (unsigned int i = 0; i < cnt; i++) {\n"
             "        if (method_getName(list[i]) == s) { hit = list[i]; break; }\n"
             "    }\n"
             "    free(list);\n"
             "    return hit;\n"
             "}\n"
             "int cxc_hot_reload_swap(const char *cls_name,\n"
             "                        const char *sel_name,\n"
             "                        const char *dylib_path,\n"
             "                        const char *sym_name) {\n"
             "    if (cls_name == NULL || sel_name == NULL ||\n"
             "        dylib_path == NULL || sym_name == NULL) return -5;\n"
             "    // Resolve the target BEFORE loading the delta so\n"
             "    // -3/-4 do not leak a dylib handle.\n"
             "    Class c = objc_getClass(cls_name);\n"
             "    if (c == NULL) return -3;\n"
             "    SEL s = sel_registerName(sel_name);\n"
             "    Method m = cxc_find_direct_method(c, s);\n"
             "    if (m == NULL) return -4;\n"
             "    void *h = dlopen(dylib_path, RTLD_NOW | RTLD_LOCAL);\n"
             "    if (h == NULL) return -1;\n"
             "    IMP imp = (IMP)dlsym(h, sym_name);\n"
             "    if (imp == NULL) { dlclose(h); return -2; }\n"
             "    method_setImplementation(m, imp);\n"
             "    return 0;\n"
             "}\n"
             ;; S0 2026-11-28 — batched swap for atomic multi-method
             ;; hot reload. One dlopen, N method_setImplementation
             ;; under a single dispatch_sync so no other main-queue
             ;; code sees a half-swapped class. Error codes mirror
             ;; cxc_hot_reload_swap plus an out-param that reports
             ;; which pair index failed on -2/-4 paths.
             "int cxc_hot_reload_swap_batch(const char *cls_name,\n"
             "                              const char *dylib_path,\n"
             "                              int n,\n"
             "                              const char *const *sels,\n"
             "                              const char *const *syms,\n"
             "                              int *failed_idx) {\n"
             "    if (failed_idx != NULL) *failed_idx = -1;\n"
             "    if (cls_name == NULL || dylib_path == NULL ||\n"
             "        sels == NULL || syms == NULL || n <= 0) return -5;\n"
             "    Class c = objc_getClass(cls_name);\n"
             "    if (c == NULL) return -3;\n"
             "    void *h = dlopen(dylib_path, RTLD_NOW | RTLD_LOCAL);\n"
             "    if (h == NULL) return -1;\n"
             "    Method *methods = (Method *)calloc((size_t)n, sizeof(Method));\n"
             "    IMP *imps = (IMP *)calloc((size_t)n, sizeof(IMP));\n"
             "    if (methods == NULL || imps == NULL) {\n"
             "        free(methods); free(imps);\n"
             "        return -5;\n"
             "    }\n"
             "    // Pre-resolve every (Method, IMP). If any entry\n"
             "    // fails here, no method_setImplementation has run,\n"
             "    // so the class state is unchanged.\n"
             "    for (int i = 0; i < n; i++) {\n"
             "        if (sels[i] == NULL || syms[i] == NULL) {\n"
             "            if (failed_idx != NULL) *failed_idx = i;\n"
             "            free(methods); free(imps);\n"
             "            return -5;\n"
             "        }\n"
             "        SEL s = sel_registerName(sels[i]);\n"
             "        Method m = cxc_find_direct_method(c, s);\n"
             "        if (m == NULL) {\n"
             "            if (failed_idx != NULL) *failed_idx = i;\n"
             "            free(methods); free(imps);\n"
             "            return -4;\n"
             "        }\n"
             "        IMP imp = (IMP)dlsym(h, syms[i]);\n"
             "        if (imp == NULL) {\n"
             "            if (failed_idx != NULL) *failed_idx = i;\n"
             "            free(methods); free(imps);\n"
             "            return -2;\n"
             "        }\n"
             "        methods[i] = m;\n"
             "        imps[i] = imp;\n"
             "    }\n"
             "    // Apply all N swaps under one main-queue barrier so\n"
             "    // no other main-queue code observes a half-swapped\n"
             "    // state. dispatch_sync from main would deadlock, so\n"
             "    // fast-path when already on main.\n"
             "    void (^apply)(void) = ^{\n"
             "        for (int i = 0; i < n; i++) {\n"
             "            method_setImplementation(methods[i], imps[i]);\n"
             "        }\n"
             "    };\n"
             "    if ([NSThread isMainThread]) apply();\n"
             "    else dispatch_sync(dispatch_get_main_queue(), apply);\n"
             "    free(methods);\n"
             "    free(imps);\n"
             "    // Dylib stays mapped. dlclose while any swapped\n"
             "    // method is on any thread's stack is undefined.\n"
             "    // Leak is intentional and matches cxc_hot_reload_swap.\n"
             "    return 0;\n"
             "}\n")
        atom-send-abi
        (str "void cxc_atom_send(id target, const char *sel_name) {\n"
             "    if (target == nil || sel_name == NULL) return;\n"
             "    SEL s = sel_registerName(sel_name);\n"
             "    if (s == NULL || ![target respondsToSelector:s]) return;\n"
             "    if ([NSThread isMainThread]) {\n"
             "        IMP imp = [target methodForSelector:s];\n"
             "        ((void (*)(id, SEL))imp)(target, s);\n"
             "    } else {\n"
             "        dispatch_async(dispatch_get_main_queue(), ^{\n"
             "            IMP imp = [target methodForSelector:s];\n"
             "            ((void (*)(id, SEL))imp)(target, s);\n"
             "        });\n"
             "    }\n"
             "}\n"
             ;; BOARD-2 arg_buffer (2026-11-13) — typed-arg variants
             ;; for the common callback shapes. Covers keyboard
             ;; (int code, const char *text), mouse (int x, int y,
             ;; int button), timer (int dt_ms). Marshalling goes
             ;; through NSInvocation so the receiver's selector
             ;; signature determines the actual argument encoding
             ;; (the Variant is a block that writes to the invocation
             ;; at index 2+). Multi-type fan-out beats one opaque
             ;; `void *` buffer because the C caller already knows
             ;; its arg types.
             "static void _cxc_atom_send_block(id target, SEL s,\n"
             "                                 void (^configure)(NSInvocation *)) {\n"
             "    if (target == nil || s == NULL) return;\n"
             "    if (![target respondsToSelector:s]) return;\n"
             "    NSMethodSignature *sig = [target methodSignatureForSelector:s];\n"
             "    if (sig == nil) return;\n"
             "    NSInvocation *inv = [NSInvocation invocationWithMethodSignature:sig];\n"
             "    [inv setTarget:target];\n"
             "    [inv setSelector:s];\n"
             "    configure(inv);\n"
             "    [inv retainArguments];\n"
             "    if ([NSThread isMainThread]) {\n"
             "        [inv invoke];\n"
             "    } else {\n"
             "        dispatch_async(dispatch_get_main_queue(), ^{ [inv invoke]; });\n"
             "    }\n"
             "}\n"
             "void cxc_atom_send_i(id target, const char *sel_name, int64_t a) {\n"
             "    SEL s = sel_registerName(sel_name);\n"
             "    _cxc_atom_send_block(target, s, ^(NSInvocation *inv) {\n"
             "        int64_t v = a; [inv setArgument:&v atIndex:2];\n"
             "    });\n"
             "}\n"
             "void cxc_atom_send_ii(id target, const char *sel_name,\n"
             "                      int64_t a, int64_t b) {\n"
             "    SEL s = sel_registerName(sel_name);\n"
             "    _cxc_atom_send_block(target, s, ^(NSInvocation *inv) {\n"
             "        int64_t va = a, vb = b;\n"
             "        [inv setArgument:&va atIndex:2];\n"
             "        [inv setArgument:&vb atIndex:3];\n"
             "    });\n"
             "}\n"
             "void cxc_atom_send_s(id target, const char *sel_name,\n"
             "                     const char *s_arg) {\n"
             "    SEL s = sel_registerName(sel_name);\n"
             "    NSString *ns = s_arg ? [NSString stringWithUTF8String:s_arg] : nil;\n"
             "    _cxc_atom_send_block(target, s, ^(NSInvocation *inv) {\n"
             "        NSString *tmp = ns; [inv setArgument:&tmp atIndex:2];\n"
             "    });\n"
             "}\n"
             "void cxc_atom_send_is(id target, const char *sel_name,\n"
             "                      int64_t i, const char *s_arg) {\n"
             "    SEL s = sel_registerName(sel_name);\n"
             "    NSString *ns = s_arg ? [NSString stringWithUTF8String:s_arg] : nil;\n"
             "    _cxc_atom_send_block(target, s, ^(NSInvocation *inv) {\n"
             "        int64_t vi = i; [inv setArgument:&vi atIndex:2];\n"
             "        NSString *tmp = ns; [inv setArgument:&tmp atIndex:3];\n"
             "    });\n"
             "}\n")
        uikit-delegate (when (= runtime-shape :uikit)
                         (emit-uikit-delegate))
        main        (emit-main (:main prog) (:needs-dispatch-loop? prog)
                                runtime-shape)]
    (str/join "\n\n"
              (remove str/blank? [runtime-shape-defines
                                  includes
                                  foreign-externs
                                  reflection-table
                                  restart-table
                                  repl-stub
                                  cxc-nil-sentinels
                                  helpers
                                  ;; 2026-10-04 — forward @class decls
                                  ;; HOISTED to pre-enums when a tagged
                                  ;; enum carries pointer-typed payload.
                                  ;; Empty for programs with no such
                                  ;; shape so cards.m stays byte-identical
                                  ;; (the standard `forward-classes` slot
                                  ;; between enums and structs below runs
                                  ;; unchanged).
                                  forward-classes-pre-enums
                                  enums
                                  ;; @class forward decls precede struct
                                  ;; typedefs so a record field carrying a
                                  ;; pointer-to-container-class (e.g.
                                  ;; `_Cxc_ListOfToolCall * tool_calls`)
                                  ;; compiles even when the container's
                                  ;; @interface lands later in the file.
                                  ;; Pointer types only need the class
                                  ;; name in scope — the full @interface
                                  ;; comes later in the INTERFACES block.
                                  forward-classes
                                  structs
                                  reason-boxes
                                  named-tuple-typedefs
                                  ;; 2026-09-18 — interfaces must precede
                                  ;; free-function bodies. Record observable
                                  ;; bodies (emitted as C functions of
                                  ;; `self`) can now dispatch container
                                  ;; methods (`hand.at(0)`); the receiver
                                  ;; type is a container class whose full
                                  ;; @interface must be visible at the
                                  ;; call site or clang can't type the
                                  ;; ObjC message send. Pre-fix order was
                                  ;; fn-prototypes → functions → interfaces.
                                  interfaces
                                  ;; CB-3 — plugin callback shim bodies
                                  ;; sit after @interface blocks so the
                                  ;; shim's typed cast
                                  ;; `(<Atom> *)g_cxc_<lib>_<atom>` sees
                                  ;; the full method table and resolves
                                  ;; the selector. Forward @class alone
                                  ;; (what we had earlier) only typechecks
                                  ;; pointers, not instance-message sends.
                                  callback-shims
                                  fn-prototypes functions
                                  fanout-cat impls
                                  main-static atom-send-abi
                                  hot-reload-abi
                                  uikit-delegate main])))))
