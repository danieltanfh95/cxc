(ns cxc.lower
  "Lower cxc AST to ObjC/C AST.

   ObjC/C AST vocabulary (Clojure data — a subset of what real ObjC allows,
   grown feature by feature alongside the parser):

     {:node :objc-program
      :includes  [\"<stdio.h>\"] or [\"<Foundation/Foundation.h>\"]
      :structs   [ ... :c-struct ... ]        ; C typedef structs (records)
      :functions [ ... :c-function ... ]      ; C free functions (record methods)
      :classes   [ ... :objc-class ... ]      ; ObjC classes (def-atoms)
      :main      {:body [ ... :stmt ... ]
                  :autorelease? <bool>}}      ; wrap body in @autoreleasepool

     {:node :c-struct
      :name    \"V\"
      :fields  [ {:name \"x\" :c-type \"int\"} ... ]}

     {:node :c-function
      :name        \"V_plus\"
      :return-type \"V\"
      :params      [ {:name \"self\" :c-type \"V\"} ... ]
      :body        [ ... :stmt ... ]}

     {:node :objc-class
      :name        \"Counter\"
      :superclass  \"NSObject\"
      :properties  [ {:name \"n\" :c-type \"int\" :attrs [\"assign\"]} ... ]
      :init-body   [ ... :stmt ... ]}

   Statement nodes (in :body vectors):
     {:node :call    :fn \"printf\" :args [ ... :expr ... ]}
     {:node :return  :value <expr>}
     {:node :assign  :lhs <expr> :rhs <expr>}

   Expression nodes:
     {:node :str             :value \"hello\"}
     {:node :int             :value 42}
     {:node :float           :value 3.14}
     {:node :name            :sym \"self\"}
     {:node :binop           :op \"+\" :left <expr> :right <expr>}
     {:node :field           :target <expr> :field \"x\"}
     {:node :struct-lit      :type \"V\" :fields [{:name \"x\" :value <expr>} ...]}
     {:node :objc-alloc-init :class \"Counter\"}
     {:node :call            :fn \"printf\" :args [ ... ]}

   Coverage: full v1.0 language surface — records / def-atom actors
   (transitions, observables, capabilities, invariants) / F9
   extensions with target-typed dispatch / F31-F35 concurrent-actor
   semantics / F37 canonical bytes / F39 nullability / F48/Q1 typed-
   reason recovery / F52 module let-bindings / F56 emit-boundary
   mangling. Feature-by-feature status lives in plans/g*/.

   Ctx map threaded through `infer-type` / `lower-expr`.
   ---------------------------------------------------------------------
   Ctx is a plain map. Every base key is present on every ctx that
   reaches `lower-expr`; scope-scoped keys are added by an `assoc`
   inside a particular lowering context and disappear when that
   context's frame returns. Callers use `mk-ctx` (below) to build
   the base ctx from env-builder outputs.

   BASE (required — always present after `mk-ctx`):
     :record-env       <name -> {:fields :field-index
                                 :methods :method-index :kind ...}>
     :atom-env         <name -> {:fields :field-index :extras
                                 :kind :method-index ...}>
     :enum-env         <name -> {:cases :case-entries ...}>
     :symbol-table     <full resolve/build-symbol-table>  ; F51 unified
     :decl->module     <name -> module-kw>                ; F51 b.ii-2
     :module-map       <module-kw -> #{decl-names}>       ; F51 b.ii-2
     :named-tuple-env  <mangled-name -> shape>            ; F15 L2.c.iii
     :locals           <name -> ty>                       ; may be {}

   SCOPE-SCOPED (added by a specific lowering frame; absent otherwise):
     :c-param-names       source names bound as parameters in this scope;
                          only their C variable names are mangled.
     :self-fields         set by atom-body method lowering (F5 methods
                          reading own fields via `self.x`).
     :snapshot-name       set by then: bag / pre-store invariant / F49
                          field-update lowering. Values are C-side var
                          names: `\"__cxc_snap\"`, `\"__cxc_next\"`.
     :field-substitutions substitution map applied inside a store's
                          expression rewrite (F49 pre-store invariant).
     :in-loop?            set by loop bodies to allow break/continue.
     :companion-receive   set inside companion (F31) receive lowering
                          when the atom carries a companion protocol.

   LEGACY (may be absent — do not fail if missing):
     :protocol-env        F51 hasn't absorbed protocols into
                          `:symbol-table` yet; `def-kind` reads this
                          as a fallback. Retires when F51 covers
                          protocols.

   Adding a new key: extend `mk-ctx` (base) or document the scope
   frame that owns it (scope-scoped). Never let a key appear
   silently in some paths and not others."
  (:require [clojure.set]
            [clojure.string :as str]
            [clojure.walk :as walk]
            [cxc.diagnostics :refer [fail-nyi! fail-user! fail-compile!]]
            [cxc.env :as env]
            [cxc.mangle :as mangle :refer [->c-safe c-safe-id]]
            [cxc.named-tuple :as named-tuple]
            [cxc.prelude :as prelude]
            [cxc.resolve :as resolve]
            [cxc.util.io :refer [eprintln]]
            [cxc.util.walk :refer [tree-nodes]]
            [cxc.type-kw :as type-kw
             :refer [primitive-c-type cxc-type->c base-type-name
                     list-container-class-name cxc-type->type-kw
                     int-family? float-family? numeric-family? int-bit-width
                     primitive-envelope-eligible?
                     type-kw->c-type
                     optional-tk? unwrap-tk type-kw->cxc-name-str
                     optional-type-name]]
            [cxc.lower.util :as util
             :refer [nonnil-check-stmt capitalize-first]]
            [cxc.lower.ffi-builtins :as ffi
             :refer [ffi-builtins ffi-builtin? cap-call-builtin?]]
            [cxc.lower.enum :as lower-enum-ns
             :refer [lower-enum]]
            [cxc.lower.optional :as lower-optional
             :refer [collect-optional-types synth-optional-typedef
                     synth-optional-typedefs]]
            [cxc.lower.callback-shims :as callback-shims]
            [cxc.lower.f37-bytes :as f37
             :refer [record-synth-as-bytes-name record-has-user-as-method?
                     f37-bytes-encodable-field?
                     enum-synth-as-bytes-name
                     enum-synth-to-string-name
                     enum-eligible-for-as-bytes-synthesis?
                     record-synth-from-bytes-name
                     record-eligible-for-from-bytes-synthesis?
                     f37-decode-eligible-field?
                     synthesize-decode-outcome-struct
                     synthesized-record-functions]]
            [cxc.lower.record-synth :as record-synth
             :refer [record-synth-equals-name]]
            [cxc.lower.map-set-containers :as map-set-containers
             :refer [synthesize-map-container-class
                     synthesize-set-container-class]]
            [cxc.lower.list-container :as list-container
             :refer [synthesize-list-container-class]]
            ;; hickey-cycle-307a — Seq universal-factory container.
            [cxc.lower.seq-container :as seq-container
             :refer [synthesize-seq-container-class]]
            [cxc.lower.program-scan :as program-scan
             :refer [program-has-async-sends? sync-send-edges
                     warn-sync-send-cycles! program-uses-panic?]]
            [cxc.lower.container-entries :as container-entries
             :refer [container-entry-defaults
                     list-instantiations-from-atom-env
                     map-instantiations-from-atom-env
                     set-instantiations-from-atom-env
                     seq-instantiations-from-atom-env
                     synthesize-list-container-entries
                     synthesize-map-container-entries
                     synthesize-set-container-entries
                     synthesize-seq-container-entries]]
            [cxc.lower.selectors :as selectors
             :refer [c-method-name objc-method-selector
                     stream-selector
                     stream-source-methods]]
            [cxc.lower.def-atom-accessors :as def-atom-accessors
             :refer [def-atom-effective-data-section
                     def-atom-transitions
                     def-atom-observables
                     def-atom-invariants
                     def-atom-use-caps
                     def-atom-on-nil-entries
                     def-atom-handler-decls
                     transition-is-handler-shape?
                     transition->handler-decl
                     def-atom-body-extras
                     def-atom-class-functions]]
            [cxc.lower.default-validate :as default-validate
             :refer [validate-defaults-after-required!
                     default-expr-const-shape?
                     validate-default-is-const!]]
            [cxc.lower.method-entry :as method-entry
             :refer [handler-decl->method-entry param-type-name]]
            [cxc.lower.field-normalize :as field-normalize
             :refer [fields-from-data-section]]
            [cxc.lower.extensions :as extensions
             :refer [build-extension-env
                     compose-record-env-with-extensions
                     compose-atom-env-with-extensions]]
            [cxc.lower.conformance :as conformance
             :refer [validate-explicit-conformances!
                     inherit-defaults-into-env]]
            [cxc.lower.int-picker :as int-picker
             :refer [narrow-fields-by-invariants]]
            [cxc.lower.protocol-env :as protocol-env
             :refer [build-protocol-env]]
            [cxc.lower.record-env :as record-env
             :refer [build-record-env
                     validate-no-agent-fields-in-records!]]
            [cxc.lower.enum-env :as enum-env-ns
             :refer [build-enum-env]]
            [cxc.lower.shape-collection :as shape-collection
             :refer [emit-nodes-in
                     collect-stream-shapes
                     collect-message-shapes
                     collect-companion-shapes
                     augment-atom-env-with-companions]]
            [cxc.lower.ctor-params :as ctor-params-ns
             :refer [ctor-params-normalized]]
            [cxc.lower.tree-shake :as tree-shake
             :refer [reachable-prelude-atoms]]
            [cxc.lower.call-shape :as call-shape
             :refer [enum-payload-call?
                     record-from-bytes-call?
                     enum-case-access?]]
            [cxc.lower.field-preds :as field-preds
             :refer [field-is-list-of?
                     field-list-element-name
                     field-is-map-of?
                     field-is-set-of?
                     field-set-element-name
                     field-storage-value-typed?]]
            [cxc.lower.phase-helpers :as phase-helpers
             :refer [initial-phase-for
                     collect-phase-names
                     phase-constant-name
                     wildcard-on-enter?
                     message-triggered?
                     transition-source
                     transition-trigger-kind
                     transition-msg-name
                     transition-display-name
                     wildcards-by-target-phase]]
            [cxc.lower.dispatch-helpers :as dispatch-helpers
             :refer [arm-patterns
                     check-dispatch-exhaustiveness!
                     scrut-ty->c-type
                     dispatch-scrutinee-supported?
                     reference-tk?]]
            [cxc.lower.emit-names :as emit-names
             :refer [class-name-for-atom
                     reason-box-name
                     synth-reason-box]]
            [cxc.lower.proposition-helpers :as proposition-helpers
             :refer [proposition-error-call
                     collect-self-field-refs]]
            [cxc.lower.args-resolve :as args-resolve
             :refer [resolve-args-against-params]]
            [cxc.lower.self-field :as self-field-ns
             :refer [field-needs-slot-setter?
                     field-nonnil?
                     self-field-info]]
            [cxc.lower.protocol-shapes :as protocol-shapes
             :refer [structurally-satisfies-protocol?]]))

(set! *warn-on-reflection* true)

;; M1b prep — compile-error funnels (fail-nyi! / fail-user! /
;; fail-compile!) extracted to cxc.diagnostics. See its ns docstring
;; for the classification rules.

(defn- mk-ctx
  "Construct the base lowering ctx from env-builder outputs. See the
   ns docstring above for the full ctx schema — this constructor
   installs every BASE key so downstream `(get ctx :foo)` never
   silently returns nil for one of them. Scope-scoped keys
   (`:self-fields`, `:snapshot-name`, `:field-substitutions`,
   `:in-loop?`, `:companion-receive`, `:c-param-names`) are added by their
   owning lowering frame via `assoc`, not here.

   All base keys are required. A missing arg indicates a caller bug
   (env-builder pipeline shortcut, test harness bypassing an env);
   fail loud rather than propagate nil through infer-type / lookup."
  [{:keys [record-env atom-env enum-env symbol-table
           decl->module module-map named-tuple-env top-nodes]}]
  (let [require-map! (fn [k v may-be-empty?]
                       (when-not (map? v)
                         (throw (ex-info (str "mk-ctx: " k " required"
                                              (when may-be-empty? " (may be {})"))
                                         {:got v}))))]
    (require-map! ":record-env"      record-env      false)
    (require-map! ":atom-env"        atom-env        false)
    (require-map! ":enum-env"        enum-env        false)
    (require-map! ":symbol-table"    symbol-table    false)
    (require-map! ":decl->module"    decl->module    true)
    (require-map! ":module-map"      module-map      true)
    (require-map! ":named-tuple-env" named-tuple-env true))
  {:record-env      record-env
   :atom-env        atom-env
   :enum-env        enum-env
   :symbol-table    symbol-table
   :decl->module    decl->module
   :module-map      module-map
   :named-tuple-env named-tuple-env
   :top-nodes       top-nodes
   :locals          {}})

;; M1b prep — atom-env :kind + phantom-cap helpers moved to cxc.env
;; (2026-08-28) so leaf namespaces can reach them without back-
;; referencing cxc.lower. Rebound below for unqualified use.
(def synthesized-atom-kinds  env/synthesized-atom-kinds)
(def synthesized-atom-kind?  env/synthesized-atom-kind?)
(def phantom-atom-names      env/phantom-atom-names)
(def phantom-atom-name?      env/phantom-atom-name?)

;; 2026-10-04 — Linux cloud port, mirror of cxc.emit/linux?. Gates
;; `(nonatomic, assign)` for dispatch-typed @properties so cards.m on
;; macOS stays byte-identical. See the long comment in cxc.emit for
;; why strong-attributed dispatch properties segfault on Linux's
;; libobjc2 + swift-corelibs-libdispatch stack.
(defn- linux? []
  (let [os-name (System/getProperty "os.name")]
    (and os-name (.startsWith (.toLowerCase os-name) "linux"))))

;; M1b prep — F56 emit-boundary mangling extracted to cxc.mangle.
;; `*decl->module*` + `->c-safe` live there. cxc.lower uses the
;; `mangle/` alias.

;; ---------------------------------------------------------------------------
;; F69 L2 — Unified body-shape lookup.
;;
;; parse-def-atom stamps `:inferred-kind` on every reshaped node:
;;   :structural     — record-shaped (fields + observables only)
;;   :tagged-variant — enum-shaped   (case markers only)
;;   :agent          — class-shaped  (transitions / use: / ctor params)
;;   :protocol       — protocol-shaped (signature-only members)
;;
;; `def-kind` gives lowering-time consumers a single query into the
;; three-env world — instead of ad-hoc `(contains? record-env nm)` /
;; `(contains? atom-env nm)` chains, callers ask
;; `(def-kind ctx name)` and pattern-match on the result. Downstream
;; callers migrate opportunistically; L2 stops at the API.
;; ---------------------------------------------------------------------------

(defn def-kind
  "Return the F69 body-shape of `name` as it appears in the compiled
   world: :structural / :tagged-variant / :agent / :protocol / nil.

   Primary read path: F51 unified symbol table (`ctx[:symbol-table]`).
   Falls back to `:protocol-env` because protocols are not (yet) in
   the F51 table — F51 L1 covers records/def-atoms/enums only. When
   the symbol table absorbs protocols the fallback retires.

   `name` is a def's user-visible short name (not the mangled C name)."
  [ctx name]
  (let [entry (resolve/lookup ctx name)]
    (case (:kind entry)
      :record   :structural
      :def-atom :agent
      :enum     :tagged-variant
      (when (contains? (:protocol-env ctx) name) :protocol))))

;; M1c — `c-string-lit` and `nonnil-check-stmt` moved to cxc.lower.util.

(defn- by-name
  "Index a seq of `{:name ... :...}` records by `:name`. Used at every
   lower-time site that needs O(1) field/payload lookup off a records'
   `:fields` / enum case `:payload` collection."
  [xs]
  (into {} (map (juxt :name identity)) xs))

(defn- resolve-payload-binding-type
  "Shared `ty-node → {:tk :c-ty}` resolution across record / enum /
   reason-record payload-binding lowering. Strips `:type-nonnil` outer,
   extracts the base type name, and resolves the type-kw plus ObjC C-type
   against the standard four envs on `ctx`."
  [ty-node ctx]
  (let [inner (if (= :type-nonnil (:node ty-node))
                (:inner ty-node) ty-node)
        nm    (base-type-name inner)]
    {:tk   (cxc-type->type-kw nm ctx ty-node)
     :c-ty (cxc-type->c ty-node ctx)}))

(defn- ty-node->type-kw
  "Resolve an AST type-node (annotation / param type / payload field type)
   to its type-kw via the standard four envs on `ctx`. `site` is the AST
   node whose source range attaches to any diagnostic the lookup raises."
  [ty-node ctx site]
  (cxc-type->type-kw (base-type-name ty-node) ctx site))

(defn- type-kw-of
  "Resolve a bare type-name string to its type-kw via the four envs on
   `ctx`. Use when the caller has the name already in string form from
   `:cxc-ty` / `:cxc-return-ty` / `:type` slots; see `ty-node->type-kw`
   for raw AST type-nodes."
  [ty-name ctx site]
  (cxc-type->type-kw ty-name ctx site))

(defn- envelope-lifted-param-locals
  "2026-09-05 Path 1 slice 8-A — resolve observable params' type-kw via
   the four envs on `ctx` and lift bare-T primitive-eligible params to
   `[:optional raw-tk]`. Caller-side body inference needs this to agree
   with `lower-record-observable-fn` / `lower-observable-method`, which
   emit via `param-tk`."
  [params ctx]
  (into {}
        (map (fn [p]
               (let [raw-name (param-type-name (:type p))
                     nonnil?  (= :type-nonnil (:node (:type p)))
                     raw-tk   (type-kw-of raw-name ctx p)]
                 [(:name p)
                  (if (and (not nonnil?)
                           (primitive-envelope-eligible? raw-tk))
                    [:optional raw-tk]
                    raw-tk)]))
             params)))

(defn- declared-return-tk
  "2026-09-04 Path 1 slice 1-wider — resolve an observable's declared
   `:- T` return type: raw type-kw when `T!` or non-primitive, lifted to
   `[:optional raw-tk]` when bare-T primitive-envelope-eligible. Returns
   nil when the observable has no declared return type (body inference
   drives it)."
  [return-type ctx]
  (when return-type
    (let [raw-tk (ty-node->type-kw return-type ctx return-type)
          envelope? (and (not= :type-nonnil (:node return-type))
                         (primitive-envelope-eligible? raw-tk))]
      (if envelope? [:optional raw-tk] raw-tk))))

(defn- optional-ret-value?
  "F39 L5b-ii-d — true iff a LOWERED expression node yields an Optional
   (`_Cxc_Optional_<T>`) at C-level. Recognizes the emit-side
   `:c-optional-*` shapes (already committed to Optional) and a `:field`
   read of an ivar backed by an Optional-storage self-field. Used at
   method-return check-insertion time; the raw-AST `infer-type` doesn't
   run on lowered forms."
  [node ctx]
  (cond
    (not (map? node)) false
    (contains? #{:c-optional-binop :c-optional-unary :c-optional-dot
                 :c-optional-obs-call
                 :c-optional-chained-cmp :c-optional-nil-check
                 :c-value-nonnil-unwrap :c-print-optional
                 :c-optional-cond}
               (:node node))
    true

    ;; `_field` direct ivar read on the enclosing atom.
    (and (= :name (:node node))
         (string? (:sym node))
         (.startsWith ^String (:sym node) "_"))
    (let [nm (subs (:sym node) 1)
          f  (get (:self-fields ctx) nm)]
      (boolean (:optional? f)))

    :else false))

;; M1c — validate-defaults-after-required!, default-expr-const-shape?,
;; validate-default-is-const! moved to cxc.lower.default-validate.

;; M1c — program-scan helpers (async-sends?, sync-send-edges,
;; warn-sync-send-cycles!, uses-panic?, resolve-target-atom-name)
;; moved to cxc.lower.program-scan.

;; ---------------------------------------------------------------------------
;; Type env
;; ---------------------------------------------------------------------------

;; M1b — the cxc type surface (`primitive-c-type`, `cxc-type->c`,
;; `base-type-name`, `list-container-class-name`, `cxc-type->type-kw`,
;; `int-family?` / `float-family?` / `numeric-family?` / `int-bit-width`,
;; `type-kw->c-type`, `map-key-val-of`, `optional-tk?` / `unwrap-tk`,
;; `type-kw->cxc-name-str`, `optional-type-name`) lives in
;; `cxc.type-kw`. lower.clj `:refer`s them so the ~130 existing call
;; sites keep their unqualified names.


;; M1c — validate-reference-modifier-type! + fields-from-data-section
;; moved to cxc.lower.field-normalize.

;; M1c — normalize-method-param, observable->method-entry,
;; handler-decl->method-entry moved to cxc.lower.method-entry.

;; M1c — user-declared-atom? + validate-no-agent-fields-in-records!
;; moved to cxc.lower.record-env.

;; ---------------------------------------------------------------------------
;; F51 L3b(b.ii)-2 — module attribution + qualified declaration lookup.
;;
;; The AST that reaches `lower` carries `:module` nodes interspersed
;; with declarations (multi-file: assembled from per-module ASTs with
;; synthetic `:module` markers between files; single-file: an implicit
;; `:main` module for pre-any-`:module`-marker declarations), so
;; declaration provenance is recoverable at lower time by stream-
;; walking (same pattern as `resolve/build-symbol-table`).
;;
;; b.ii-1 added `:resolves-to <module-kw>` metadata on reference nodes
;; via `resolve/resolve-references`. b.ii-3 (multi-file) and b.ii-5c
;; (single-file) preserve that metadata end-to-end — direct-AST
;; plumbing replaces the retired concat+reparse.
;;
;; `resolve-decl-lookup` prefers `:resolves-to` when present and falls
;; back to short-name. env entries carry `:module` provenance, and a
;; `:module-map` keyed by module-kw → #{short-name ...} sits alongside
;; the flat envs. The short-name fallback still catches unmigrated
;; sites; b.ii-5e retires it.
;; ---------------------------------------------------------------------------

;; M1a — attribute-modules-to-decls / module-map-from-attribution /
;; resolve-decl-lookup / env-lookup / decl-lookup extracted to
;; `cxc.env`. Callers below use the `env/` alias.

;; M1c — build-record-env moved to cxc.lower.record-env.

;; ---------------------------------------------------------------------------
;; F9 L2 — protocol-env: name -> {:accepts :accepts-index :conforms :defaults}
;;
;;   :accepts        vec of {:name :params :return-type} — method signatures
;;                   derived from sync/async signature-only body nodes
;;   :accepts-index  {name -> entry} for O(1) lookup + dupe detection
;;   :conforms       vec of type-nodes this protocol extends (protocol->protocol
;;                   subtyping; §3.4.5). Validated in L5.
;;   :defaults       raw methods-section entries (default implementations).
;;                   Parsed and stored here; inheritance semantics land in L6.
;;
;; Type-resolution against internal protocol entries is deferred — L2 only
;; establishes the registry. L5+ validates conforming atoms cover it.
;; ---------------------------------------------------------------------------

;; M1c — protocol-defs / protocol-signature->accepts-entry /
;; validate-unique-protocol-signatures! moved to cxc.lower.protocol-env.

(declare infer-type rewrite-self-field-refs expr->xf-middles)

(defn- try-infer-type
  "Infer a type-kw for `expr` under `ctx`, or return nil if the
   inference machinery raises `:not-yet-implemented`. Catches ONLY
   that kind — anything else propagates so genuine bugs stay visible.

   Use at sites where 'we couldn't type this' is a legitimate
   outcome (helper defaults with un-inferrable expressions, best-
   effort diagnostic annotations). Everywhere else, call `infer-type`
   directly — a throw there means the inference contract was violated
   and the caller wants to hear about it."
  [expr ctx]
  (try
    (infer-type expr ctx)
    (catch clojure.lang.ExceptionInfo e
      (when-not (= :not-yet-implemented (:kind (ex-data e)))
        (throw e))
      nil)))

(defn- container-method-not-yet-registered?
  "2026-09-18 — true when a `:cxc-user-error` describes a method lookup
   on a synthesized container atom (`_Cxc_ListOf...`, `_Cxc_MapOf...`,
   `_Cxc_SetOf...`) that hasn't been populated yet. Observation-body
   inference runs BEFORE container synthesis registers `at`/`count`/
   `filter`/`get` on those container atoms, so an observation like
   `top_hand(s: Card) :- hand.at(0) ?? s` hits this transiently. The
   post-synth re-inference pass retries with a full atom-env.

   2026-09-24 — also treats `observation-body-deferred:` errors and
   plain `method/observable X on atom A` misses as deferrable. Those
   fire when an obs body calls another obs whose body itself deferred
   on pass 1, so the callee never landed in the atom's index. Same
   swallow-on-pass-1, propagate-on-pass-2 story — pass 2 rebuilds a
   full index and the second attempt succeeds or fails for real."
  [ex]
  (let [d (ex-data ex)
        what (str (:what d))]
    (and (= :cxc-user-error (:kind d))
         (or (re-find #"on atom `_Cxc_(ListOf|MapOf|SetOf)" what)
             (re-find #"^observation-body-deferred:" what)
             (re-find #"^method/observable `[^`]+` on atom `" what)))))

(defn- try-infer-observation-body
  "Infer an observation body's type-kw; on the FIRST env pass, tolerate
   container-method-lookup failures (container synthesis hasn't landed
   yet). Any other failure — including from a re-inference pass with
   `defer?` false — propagates."
  [expr ctx defer?]
  (try
    (infer-type expr ctx)
    (catch clojure.lang.ExceptionInfo e
      (if (and defer? (container-method-not-yet-registered? e))
        nil
        (throw e)))))

(defn- infer-protocol-defaults
  "F67 L4b — post-pass over protocol-env: for each default observable
   whose `:cxc-return-ty` is still nil (helper default with no matching
   protocol signature), infer the return type by walking the observable
   body expression with `infer-type` and stringify via
   `type-kw->cxc-name-str`. Runs AFTER
   `infer-observables-in-{record,atom}-env` so the ctx has real envs
   for cross-record/atom references; helper bodies are typically
   literals or arithmetic that infer cheaply.

   `base-ctx` is the caller's fully-formed lowering ctx (per `mk-ctx`
   at the top of lower). Sharing it here — instead of assembling a
   partial 4-key ctx on the fly — is what M4 restored: the sub-ctx
   now carries every BASE key so a helper-default expression that
   happens to touch `:module-map` / `:decl->module` / `:symbol-table`
   / `:named-tuple-env` resolves cleanly instead of hitting
   silently-swallowed exceptions."
  [protocol-env base-ctx]
  (reduce-kv
   (fn [acc pn info]
     (let [defaults' (mapv (fn [d]
                             (if (:cxc-return-ty d)
                               d
                               (let [expr (get-in d [:body :stmts 0 :expr])
                                     tk   (try-infer-type expr base-ctx)
                                     nm   (type-kw->cxc-name-str tk)]
                                 (cond-> d
                                   nm (assoc :cxc-return-ty nm)))))
                           (:defaults info))]
       (assoc acc pn (assoc info :defaults defaults'))))
   {}
   protocol-env))

;; M1c — build-protocol-env moved to cxc.lower.protocol-env.

;; M1c — F9 L3 (build-extension-env) + F9 L4 (compose-{record,atom}-env-
;; with-extensions + supporting fns) moved to cxc.lower.extensions.

;; M1c — F9 L5 (validate-explicit-conformances!) + F9 L6
;; (inherit-defaults-into-env + supporting fns) moved to
;; cxc.lower.conformance.


;; M1c — def-atom-{data-section,top-level-fields,effective-data-section}
;; moved to cxc.lower.def-atom-accessors.

;; M1c — ctor-params-normalized moved to cxc.lower.ctor-params.

;; M1c — def-atom-{transitions,observables,invariants,use-caps,on-nil-entries}
;; moved to cxc.lower.def-atom-accessors.

;; M1c — shape-collection cluster (payload-signature, emit-nodes-in,
;; collect-{stream,message,companion}-shapes, proposition-nodes-in-
;; transition, collect-companion-demand, augment-atom-env-with-
;; companions) moved to cxc.lower.shape-collection.

;; M1c — def-atom-{handler-decls,body-extras,class-functions} +
;; transition-{is-handler-shape?,->handler-decl} moved to
;; M1c — F36 L2a int picker (collect-bounds-for-field, pick-sized-atom,
;; narrow-fields-by-invariants + sized-int-atoms / picker-eligible-
;; cxc-tys data) moved to cxc.lower.int-picker.


(defn- expand-phase-swallow-arms
  "2026-09-20 — expand `phase <: * -> phase` shorthand into per-message
   swallow arms. For each phase-swallow declaration, iterate over
   messages the atom accepts elsewhere and synthesize a `phase <:
   <msg>(<payload>) -> <target>` arm with an empty body for each
   (phase, msg) pair not already covered by an explicit arm.

   Kills the boilerplate cluster on terminal phases:

       dead <: take_damage(amount: Int!) -> dead
       dead <: heal(amount: Int!) -> dead
       dead <: silence -> dead
       dead <: buff_atk(amount: Int!) -> dead
       dead <: attach_thorn -> dead

   collapses to

       dead <: * -> dead

   Explicit opt-out only — silent drops in unspecified phases still
   abort (F3 coverage guarantee is preserved because the expansion
   only adds arms; it never suppresses missing-arm errors)."
  [txns]
  (let [swallow?      (fn [t]
                        (and (:phase-swallow? t)
                             (= :wildcard-msg
                                (:node (transition-source t)))))
        swallow-arms  (filterv swallow? txns)
        regular-arms  (filterv (complement swallow?) txns)
        ident-msg?    (fn [t]
                        (and (:receive t)
                             (= "<:" (get-in t [:receive :glyph]))
                             (= :ident (:node (transition-source t)))))
        msg-payloads  (reduce (fn [acc t]
                                (let [nm      (:name (transition-source t))
                                      payload (get-in t [:receive :msg :payload])]
                                  (if (contains? acc nm) acc (assoc acc nm payload))))
                              {}
                              (filter ident-msg? regular-arms))
        covered       (into #{}
                            (keep (fn [t]
                                    (when (and (ident-msg? t)
                                               (= :phase (get-in t [:source :kind])))
                                      [(get-in t [:source :name])
                                       (:name (transition-source t))])))
                            regular-arms)
        synthesized
        (mapcat (fn [t]
                  (let [phase  (get-in t [:source :name])
                        target (:target t)]
                    (keep (fn [[msg-name payload]]
                            (when-not (contains? covered [phase msg-name])
                              {:node :transition
                               :source (:source t)
                               :receive {:glyph "<:"
                                         :msg {:source {:node :ident :name msg-name}
                                               :payload payload
                                               :params nil}}
                               :target target
                               :src-line (:src-line t)
                               :body []
                               :phase-swallow-synth? true}))
                          msg-payloads)))
                swallow-arms)]
    (into regular-arms synthesized)))

(defn- transition-unguarded?
  "True when a transition body carries no `|:` proposition. Shared by
   wildcard-source and concrete-source duplicate-arm checks."
  [t]
  (not-any? #(= :proposition (:node %)) (:body t)))

(defn- validate-wildcard-source-arms!
  "L10 — reject wildcard-source arms (`* <: msg ...`) that are genuinely
   ambiguous: >1 arms on the same message where at least one arm has no
   guard. 2026-09-18 relaxation: every-arm-guarded is legal and routes
   through guard-dispatch at runtime."
  [name raw-txns]
  (let [wildcard-txns (filterv #(= :wildcard (get-in % [:source :kind]))
                               raw-txns)
        by-msg (group-by (fn [t] (:name (transition-source t)))
                         wildcard-txns)
        dup    (some (fn [[msg ts]]
                       (when (and msg
                                  (> (count ts) 1)
                                  (some transition-unguarded? ts))
                         msg))
                     by-msg)]
    (when dup
      (fail-compile!
       :cxc-l10-duplicate-wildcard-source-arm
       (str "atom `" name "` declares two wildcard-source "
            "arms `* <: " dup " ... -> ...` on the same "
            "message and at least one arm has no `|:` "
            "guard, so the guarded arm can never fire. "
            "Add a guard to every wildcard arm on this "
            "message, or fold the unguarded arm's body "
            "into an `else` guard.")
       (first raw-txns)))))

(defn- validate-concrete-source-arms!
  "D2 2026-10-02 — reject >=2 unguarded concrete-source arms on same
   (phase, msg): the first fires every time; the rest are dead code.
   One unguarded + N guarded is the legal catch-all idiom."
  [name raw-txns]
  (let [concrete-txns (filterv #(= :phase (get-in % [:source :kind]))
                               raw-txns)
        by-pm  (group-by (fn [t]
                           [(get-in t [:source :name])
                            (:name (transition-source t))])
                         concrete-txns)
        dup    (some (fn [[[phase msg] ts]]
                       (let [u (count (filter transition-unguarded? ts))]
                         (when (and phase msg (> u 1))
                           [phase msg u])))
                     by-pm)]
    (when dup
      (let [[phase msg u] dup]
        (fail-user!
         (str "atom `" name "` declares " u
              " unguarded arms on `" phase " <: " msg
              "`, so arms after the first are dead code. "
              "Add a `|: <guard>` to all but at most one, "
              "or merge the bodies into one arm.")
         (first raw-txns))))))

(defn- walk-then-updates
  "Walk a seq of transitions and yield every `{:field :expr}` update
   entry found inside `:then-clause` nodes. Pure traversal; used by
   the plugin-leak lint."
  [transitions]
  (let [out (atom [])]
    (walk/postwalk
      (fn [n]
        (when (and (map? n) (= :then-clause (:node n)))
          (doseq [u (:updates n)]
            (swap! out conj u)))
        n)
      transitions)
    @out))

(defn- validate-no-plugin-leaks!
  "Effect confinement A (2026-12-01) — warn when `=>` writes a plugin
   capability object (held in a `use` slot) into a non-`use` field on
   the same atom. The aliased field escapes the use-slot binding and
   lets downstream arms invoke the capability without the slot's
   intent being visible at the author's declaration site. Direct
   dataflow only: catches `escaped => fs` where `fs` is a use-slot
   identifier. Nested aliasing (method-call-returned caps, let-chain
   aliases) stays out of scope at v1.0 — v1.0 has no statement let
   and no method that returns a cap, so the direct pattern is the
   realistic surface. Honours the spec §3.5 warn-don't-block stance:
   stderr only, no compile error."
  [atom-name use-caps transitions]
  (let [slot-names (set (map :name use-caps))]
    (when (seq slot-names)
      (doseq [u (walk-then-updates transitions)]
        (let [lhs (:field u)
              rhs (:expr u)]
          (when (and (not (contains? slot-names lhs))
                     (= :ident (:node rhs))
                     (contains? slot-names (:name rhs)))
            (eprintln
              (str "warning: atom `" atom-name "` stages `"
                   lhs " => " (:name rhs) "`; this aliases the "
                   "`use " (:name rhs) ": ...` capability into "
                   "a non-`use` field, so the capability object "
                   "escapes its slot binding. Downstream reads of "
                   "`" lhs "` can invoke the capability without "
                   "declaring the intent. Either rename `" lhs
                   "` into a `use` slot, or pass the capability "
                   "through a method argument instead of staging "
                   "it onto a data field."))))))))

(defn- phase-chain-transition?
  "hickey-cycle-314 D8 — `a -> b` sugar form: source is a named phase,
   no receive glyph, no `|:` proposition guards, not a phase-swallow
   shorthand (`a <: * -> b`).  The chain inlines into the preceding
   transition's body at lower time without going through the bus."
  [t]
  (and (= :phase (get-in t [:source :kind]))
       (nil? (:receive t))
       (not (:phase-swallow? t))
       (not (some #(= :proposition (:node %)) (:body t)))))

(defn- resolve-phase-chains
  "hickey-cycle-314 D8 (2026-11-30) — inline unconditional phase-chain
   sugar transitions into preceding transitions that target the chain
   source.

   Input:  all transitions on an atom.
   Output: transitions with chains inlined and chain-transition records
           removed.

   Rules:
   - A `chain` transition is one matching `phase-chain-transition?`.
   - Multiple chains sharing the same source phase are rejected
     (ambiguous phase swap).
   - For every non-chain transition T whose `:target` is a chain
     source, T's `:body` gains the chain's body appended, and T's
     `:target` becomes the chain's target.  Repeats on transitive
     chains (`a -> b`, `b -> c` → T's target resolves to `c`).
   - Cycles (e.g. `a -> b`, `b -> a`) are rejected.
   - A chain source with no preceding transition targeting it is a
     dead chain — the chain transition drops silently.  The atom's
     initial phase is handled by `initial-phase-for` on the resolved
     transitions; if the first-mentioned target is a chain source,
     the rewrite flows through its preceding on-enter wildcard."
  [atom-name transitions]
  (let [chains      (filter phase-chain-transition? transitions)
        non-chains  (remove phase-chain-transition? transitions)
        src-of      (fn [t] (get-in t [:source :name]))
        chain-map   (into {} (map (fn [c] [(src-of c)
                                           {:target (:target c)
                                            :body   (:body c)}])
                                  chains))
        dup-sources (->> chains
                         (map src-of)
                         frequencies
                         (keep (fn [[s n]] (when (> n 1) s))))
        _ (when (seq dup-sources)
            (fail-user!
             (str "atom `" atom-name "` has multiple phase-chain transitions "
                  "from source phase `" (first dup-sources) "`. Each `a -> b` "
                  "chain is unique per source. Pick one target, or add `<:` / "
                  "`|:` to disambiguate.")
             {:atom atom-name :duplicate-sources (vec dup-sources)}))
        resolve-tgt (fn resolve-tgt [tgt acc-body seen]
                      (if-let [c (get chain-map tgt)]
                        (if (contains? seen tgt)
                          (fail-user!
                           (str "atom `" atom-name "` has a phase-chain cycle "
                                "through `" tgt "` — `a -> b -> ... -> a` is "
                                "not resolvable at compile time.")
                           {:atom atom-name :cycle (conj seen tgt)})
                          (recur (:target c)
                                 (into acc-body (:body c))
                                 (conj seen tgt)))
                        {:target tgt :extra-body acc-body}))
        rewrite-t   (fn [t]
                      (if (contains? chain-map (:target t))
                        (let [{:keys [target extra-body]}
                              (resolve-tgt (:target t) [] #{})]
                          (-> t
                              (update :body #(into (vec %) extra-body))
                              (assoc :target target)))
                        t))]
    (if (seq chains)
      (mapv rewrite-t non-chains)
      transitions)))

(defn- build-atom-env
  "Build the atom-env from every top-level `def X:` — includes `main`
   whenever the program has any other user-declared atoms (so main can
   send to them via the same shape check as any other sender) OR
   whenever main itself declares message-triggered transitions
   (needs a class to receive messages). Prelude atoms are ignored for
   this decision so records-only user programs don't get promoted to
   ObjC classes just because Clock exists in the prelude — user
   programs that DO reference a prelude atom will separately reach
   into it via the shape check and pull main in through referenced
   atoms.

   For pure hello-world (no user atoms, no receive transitions on
   main), main stays out of the env and the old main-atom-body path
   handles it as a plain function body."
  [top-nodes enum-env module-map]
  (let [;; F13 L1 — build-record-env runs after this pass, so we can't
        ;; thread the full record-env into fields-from-data-section.
        ;; But the modifier-validation check only needs *names* to
        ;; distinguish records from atoms/enums; a lightweight
        ;; name-set built from top-nodes suffices as the `record-env`
        ;; argument.
        record-name-set (set (map :name (filter #(= :record (:node %)) top-nodes)))
        other-atoms (filter #(and (= :def-atom (:node %))
                                  (not= "main" (:name %))
                                  (not (contains? prelude/atom-names
                                                  (:name %))))
                            top-nodes)
        main-node   (first (filter #(and (= :def-atom (:node %))
                                         (= "main" (:name %)))
                                   top-nodes))
        main-has-message-txn?
        (boolean (some #(contains? #{"<:" "<|"} (get-in % [:receive :glyph]))
                       (resolve/body-transitions (:body main-node))))
        ;; A use: cap on main brings that atom's lifecycle into main's
        ;; — cascade end + parent-back-ref plumbing require main to be
        ;; a real atom class. Atom-typed data fields on main are
        ;; handled by `main-has-atom-field?` below (spec-canonical
        ;; §1.11 shape); this predicate covers the `use:` surface.
        main-has-atom-slot-or-cap?
        (boolean (some #(= :use-section (:node %))
                       (:body main-node)))
        ;; F67 L5 — fields at atom body live either under `:data-section`
        ;; (legacy `data:`) or as top-level `:field` nodes (post-collapse).
        ;; Collect from both surfaces uniformly for the promote-to-class
        ;; heuristics below.
        main-fields
        (let [top (filterv #(= :field (:node %)) (:body main-node))
              sec (mapcat :fields
                          (filter #(= :data-section (:node %)) (:body main-node)))]
          (into top sec))
        ;; A List of T field on main is atom-typed (compiler-synth
        ;; container class), so its ivar needs a real class to live on.
        ;; Plain-main-body path can't hold instance state — promote to
        ;; atom class whenever main carries container-typed data fields.
        main-has-list-field?
        (boolean (some #(= :type-of (get-in % [:type :node]))
                       main-fields))
        ;; Layer 6 Step 12 — Block-typed data field needs ivar storage
        ;; (ObjC block type `void (^)(void)`), so main must be an atom
        ;; class. Distinct from list-field because Block is a :type-ref
        ;; (a "primitive" in the C mapping), not a :type-of.
        main-has-block-field?
        (boolean (some #(and (= :type-ref (get-in % [:type :node]))
                             (= "Block" (get-in % [:type :name])))
                       main-fields))
        ;; F34 L3 companion — an atom-typed `data:` field on main
        ;; requires main to be a real ObjC class so the field can live
        ;; as an ivar and transition-body identifier refs resolve to
        ;; `self.field` via `:self-fields`. Mirrors what nested-slot
        ;; declarations were previously doing under the retired
        ;; `def slot: Type` form.
        atom-name-set
        (into #{} (concat (map :name other-atoms) prelude/atom-names))
        main-has-atom-field?
        (boolean (some (fn [f]
                         (and (= :type-ref (get-in f [:type :node]))
                              (contains? atom-name-set
                                         (get-in f [:type :name]))))
                       main-fields))
        include-main? (or (seq other-atoms)
                          main-has-message-txn?
                          main-has-atom-slot-or-cap?
                          main-has-list-field?
                          main-has-block-field?
                          main-has-atom-field?)
        atoms    (if include-main?
                   (filter #(= :def-atom (:node %)) top-nodes)
                   other-atoms)
        skeleton (into {} (map (fn [a] [(:name a) {:fields [] :field-index {}
                                                   :ctor-params [] :methods []
                                                   :method-index {} :observables []
                                                   :invariants [] :transitions []
                                                   :extras []}])
                               atoms))
        atom-names (set (keys skeleton))]
    (reduce
     (fn [env a]
       (let [name          (:name a)
             dsec          (def-atom-effective-data-section a)
             raw-txns      (expand-phase-swallow-arms
                            (def-atom-transitions a))
             ;; L10 (2026-08-25) — reject wildcard-source arms that are
             ;; GENUINELY ambiguous: >1 arms on the same message where at
             ;; least one arm has no guard (unguarded arm matches every
             ;; time, so a second arm couldn't differentiate itself).
             ;;
             ;; 2026-09-18 relaxation — when every wildcard arm on the
             ;; same message carries a `|:` pattern guard, dispatch by
             ;; guard at runtime (same shape as concrete-source arms
             ;; with guards). This unblocks the `* <: msg(seat: Int!) ->
             ;; self |: seat == 0 then: …` / `|: seat == 1 then: …`
             ;; consolidation pattern for fan-in handlers routed via
             ;; `self :>` where source atoms aren't distinguishable.
             _             (validate-wildcard-source-arms! name raw-txns)
             _             (validate-concrete-source-arms! name raw-txns)

             ;; L10.b (2026-08-25) — concrete-over-`*` precedence: when a
             ;; handler-shape arm (`* <: msg(args) -> *`) shares its
             ;; message name with a concrete-source arm on the same atom,
             ;; the wildcard arm is reclassified as a phase-wildcard
             ;; transition (routed through the transition dispatch method
             ;; alongside the concrete arms). Concrete arms fire first in
             ;; their phase; the wildcard arm fires in every other phase.
             ;; Isolated handler-shape arms (no concrete overlap) still
             ;; route through the handler-decl path — that shape is a
             ;; distinct concept for side-effect-only side channels.
             ;;
             ;; 2026-09-18 — same reclassification for the "multiple
             ;; guarded wildcard arms" case: if two or more handler-shape
             ;; arms share a message name and each has a `|:` guard, we
             ;; reclassify them as wildcard-source phase-transitions so
             ;; guard-dispatch fires at runtime (same shape as concrete-
             ;; source multi-arm dispatch). Otherwise the handler-decl
             ;; uniqueness check below rejects them.
             concrete-msg-names
             (set (keep #(when (and (:receive %)
                                    (= "<:" (get-in % [:receive :glyph]))
                                    (= :phase (get-in % [:source :kind]))
                                    (= :ident (:node (transition-source %))))
                           (:name (transition-source %)))
                        raw-txns))
             ;; Names of `* <: msg -> self` handler-shape arms that appear
             ;; more than once AND every occurrence has a `|:` guard.
             ;; Same reclassification path as L10.b.
             guarded? (fn [t]
                        (some #(= :proposition (:node %)) (:body t)))
             multi-guarded-handler-names
             (let [hs   (filter transition-is-handler-shape? raw-txns)
                   grp  (group-by #(:name (transition-source %)) hs)]
               (set (keep (fn [[nm ts]]
                            (when (and (> (count ts) 1)
                                       (every? guarded? ts))
                              nm))
                          grp)))
             overlapping-wildcard?
             (fn [t]
               (and (transition-is-handler-shape? t)
                    (or (contains? concrete-msg-names
                                   (:name (transition-source t)))
                        (contains? multi-guarded-handler-names
                                   (:name (transition-source t))))))
             ;; F67 L3 — split handler-shape (`* <: msg(args) -> *`) from
             ;; real phase transitions. Handler-shape lower via the
             ;; handler-decl path (see below); real transitions keep
             ;; their existing phase-machine treatment.
             ;; L10.b — but if the handler-shape arm overlaps a concrete
             ;; arm's message name, reclassify it as a wildcard-source
             ;; transition (concrete-wins precedence).
             handler-txns  (filterv #(and (transition-is-handler-shape? %)
                                          (not (overlapping-wildcard? %)))
                                    raw-txns)
             transitions   (filterv (fn [t]
                                      (or (not (transition-is-handler-shape? t))
                                          (overlapping-wildcard? t)))
                                    raw-txns)
             ;; hickey-cycle-314 D8 (2026-11-30) — phase-chain sugar.
             ;; Resolve unconditional `a -> b` (source=phase, no receive,
             ;; no proposition guards) by inlining the chain body into
             ;; every preceding transition that targets `a`, then
             ;; removing the chain from the transition list. No
             ;; synthetic message is injected on the bus; the swap is
             ;; a compile-time rewrite.
             transitions   (resolve-phase-chains name transitions)
             observables   (def-atom-observables a)
             invariants    (def-atom-invariants a)
             use-caps      (def-atom-use-caps a)
             on-nil-raw    (def-atom-on-nil-entries a)
             extras        (def-atom-body-extras a)
             class-fns     (def-atom-class-functions a)
             ;; use: caps are sugar for a required ctor-param plus a
             ;; same-named data-field defaulted to that ctor-param.
             ;; Type must be an atom (capability atoms are the intended
             ;; kind); user-declared collisions raise below.
             ;; L-panic-cap (2026-08-26) — phantom capability atoms
             ;; are compiler-known types with no runtime state; they
             ;; license their `use:` slot but never resolve to a
             ;; user-defined atom. Recognized here so validation
             ;; passes without requiring the user to `def` them.
             _             (doseq [c use-caps]
                             (let [ty-nm (base-type-name (:type c))]
                               (when-not (or (contains? atom-names ty-nm)
                                             (phantom-atom-name? ty-nm))
                                 (fail-nyi!
                                  (str "use: `" (:name c) "` requires an atom type; got `"
                                       ty-nm "` (Layer 3.1 only "
                                       "supports capability atom types in use: for now)")
                                  c))))
             cap-idents     (mapv (fn [c] {:node :ident :name (:name c)}) use-caps)
             cap-as-params  (mapv (fn [c] {:name (:name c) :type (:type c) :default nil})
                                  use-caps)
             cap-as-fields  (mapv (fn [c id] {:name (:name c) :type (:type c) :default id
                                              :cxc-compiler-synthesized true})
                                  use-caps cap-idents)
             ;; F41 — data fields without a `:default` become **required
             ;; ctor params** per spec §10 ("constructor parameters
             ;; become data fields; construction auto-synthesised from
             ;; data fields + parameters"). Prior impl silently
             ;; zero-initialized them. Rewrite each no-default data
             ;; field so its default IS the synthesized ctor param ident
             ;; of the same name — reuses the existing ctor-param
             ;; passthrough machinery (same pattern as `use:` caps).
             ;;
             ;; Preserves declaration order: explicit `def X(a, b):`
             ;; ctor params come first, then F41-synthesized field
             ;; params in data-declaration order, then use:-capability
             ;; params. Named-args at call sites keep order irrelevant
             ;; for callers.
             ;;
             ;; Skipped for:
             ;; - `main` atom — has a dedicated construction path;
             ;;   env-cap wiring for main-with-ctor-params is Layer 5
             ;;   scope tracked separately.
             ;; - Container-typed fields (`List of T`, `Map of (K,V)`,
             ;;   `Set of T`) — they auto-initialize to empty via
             ;;   `default-init-stmt-for`. No literal syntax exists for
             ;;   passing containers as ctor args, and empty-container
             ;;   default is the ergonomic behavior anyway.
             container-outer? #{"List" "Map" "Set"}
             container-field?
             (fn [f] (and (= :type-of (get-in f [:type :node]))
                          (container-outer? (get-in f [:type :outer]))))
             ;; 2026-10-02 — defaulted data fields with a LITERAL default
             ;; (`hp: Int! = 50`, `tag: String = "hero"`) also promote to
             ;; ctor params; the literal default rides on the synthesized
             ;; param, so `Entity()` keeps the default and
             ;; `Entity(hp: 100)` overrides. Previously only no-default
             ;; fields were promoted, forcing the user to write the
             ;; `def Entity(hp_init: Int!): hp: Int! = hp_init` aliased-
             ;; head boilerplate for every defaulted field they wanted
             ;; constructible.
             ;;
             ;; Scope: literal defaults only (`:lit-int / :lit-float /
             ;; :lit-string / :lit-bool / :lit-nil` and enum-access
             ;; `.<case>` on a known enum). Non-literal defaults
             ;; (`size: Int! = width * height`, `prng: SeededPrng =
             ;; SeededPrng(seed: seed)`) reference other ctor params
             ;; and MUST evaluate inside the init body where those
             ;; params are in scope. Promoting them to the ctor surface
             ;; would ask resolve-args-against-params to type-check an
             ;; expr with no local binding — the "no local-binding env
             ;; yet" error path.
             literal-default?
             (fn [d]
               (and (map? d)
                    (contains? #{:lit-int :lit-float :lit-string
                                 :lit-bool :lit-nil}
                               (:node d))))
             ;; 2026-10-02 — empty collection literals (`List of T = []`,
             ;; `Map of (K,V) = {}`, `Set of T = #{}`) used to qualify
             ;; here so `Enc(deck: d)` ctor-arg override would work on a
             ;; `deck: List of Card = []` body field. That extension is
             ;; retired because the promotion carries the raw `:list`/
             ;; `:map`/`:set` AST as the ctor param's default, which
             ;; `resolve-args-against-params` hands to `lower-expr` at
             ;; call-site; `lower-expr` has no arm for those nodes
             ;; (the empty-container case lives on the field-init side
             ;; via `default-init-stmt-for` → `lower-list-literal-init`).
             ;; Pattern 05, v27d1 cards, and any `List of X = []` field
             ;; with an atom that triggered F41 synth were silently
             ;; routing through the broken path. Reverted; container
             ;; ctor-override now requires the header form
             ;; (`def Enc(deck: List of Card):`) which the raw-ctor
             ;; path covers correctly.
             ;; 2026-10-02 — container fields now also promote so that
             ;; `def Enc: deck: List of Card = []` accepts `Enc(deck: d)`
             ;; override. The field keeps its empty-list default; the
             ;; ctor param defaults to that default and can be overridden
             ;; by named arg at construction. Mirrors the raw-ctor-eligible?
             ;; relaxation on the ctor-header path.
             f41-promotable? (fn [_] (not= "main" name))
             ;; hickey-cycle-314 D2 (2026-11-30) — fields staged by `=>`
             ;; in the initial-phase on-enter body are given their
             ;; initial value by that staging; they do NOT need to
             ;; become required ctor params. This lifts the `def main:`
             ;; carve-out — every atom now uses the same shape:
             ;;
             ;;   def Counter:
             ;;       n: Int
             ;;       -> init
             ;;           n => 0
             ;;
             ;; Without this exemption, non-main `Counter` would demand
             ;; `Counter(n: 0)` at every construction site.
             init-phase-name (initial-phase-for transitions)
             init-staged-fields
             (set
              (for [t     transitions
                    :when (and (= :implicit (get-in t [:source :kind]))
                               (nil? (:receive t))
                               (= init-phase-name (:target t)))
                    c     (:body t)
                    :when (= :then-clause (:node c))
                    u     (:updates c)]
                (:field u)))
             ;; 2026-10-02 — a container field with NO default stays as a
             ;; plain field (initialized to empty via default-init-stmt-for).
             ;; Promoting it would make it a REQUIRED ctor param, which
             ;; can violate spec §3.8.5 ordering when defaulted fields come
             ;; first in source. Containers with an empty-literal default
             ;; still promote via the arm below (DEFAULTED param, no ordering
             ;; issue), keeping the `deck: List of Card = []` + override win.
             f41-eligible? (fn [f] (and (f41-promotable? f)
                                        (nil? (:default f))
                                        (not (container-field? f))
                                        (not (contains? init-staged-fields
                                                        (:name f)))))
             f41-transform
             (reduce (fn [acc f]
                       (cond
                         (f41-eligible? f)
                         (-> acc
                             (update :fields conj
                                     (assoc f
                                            :default {:node :ident :name (:name f)}
                                            :cxc-f41-synthesized true))
                             (update :ctor-params conj
                                     {:name (:name f) :type (:type f)
                                      :default nil
                                      :cxc-f41-synthesized true}))

                         (and (f41-promotable? f) (literal-default? (:default f)))
                         (-> acc
                             (update :fields conj
                                     (assoc f
                                            :default {:node :ident :name (:name f)}
                                            :cxc-f41-synthesized true))
                             (update :ctor-params conj
                                     {:name (:name f) :type (:type f)
                                      :default (:default f)
                                      :cxc-f41-synthesized true}))

                         :else
                         (update acc :fields conj f)))
                     {:fields [] :ctor-params []}
                     (or (:fields dsec) []))
             ;; Mirror of F41 for raw parenthesized ctor-params.
             ;; `def X(a: T):` promotes `a` to a persistent field with
             ;; `:default = ident(a)` — the ctor-param initializes the
             ;; ivar during construction, and the ivar carries the value
             ;; for reads in any later transition body. Without this,
             ;; ctor-params were only in scope inside the initial-phase
             ;; wildcard body, forcing users to write `raw_a: T = a`
             ;; boilerplate. Matches PATTERNS.md "constructor params
             ;; ARE data fields" commitment and spec §1.11.
             ;;
             ;; Skipped for:
             ;; - container-shaped types (same rule as F41)
             ;; - `main` atom (same rule as F41)
             ;; - ctor-param whose name collides with an explicit data
             ;;   field: the user already declared their own storage
             ;;   (typical: `def X(a: T): raw_a: T = a`); mirror would
             ;;   dupe. The existing data field's default captures the
             ;;   ctor-param via ident.
             ;; - ctor-param whose name collides with an observable:
             ;;   the observable is the user's chosen external read
             ;;   surface (typical: `def X(v: T): raw: T = v; v :- ...`);
             ;;   mirror would trip the F8 L3a observable-vs-field
             ;;   collision guard.
             existing-field-names (set (map :name (or (:fields dsec) [])))
             observable-names     (set (map :name observables))
             ;; 2026-10-02 — container ctor params (`def X(deck: List of T):`)
             ;; previously excluded because "no literal syntax exists for
             ;; passing containers as ctor args". Users do pass them as
             ;; variables (`Enc(deck: d)`), and without the mirror the
             ;; ctor param disappears from any later transition body
             ;; context, surfacing as "type-of identifier `deck` (no
             ;; local-binding env yet)". Mirror container ctor params
             ;; to fields too, matching the Int!/String ctor-param
             ;; behavior.
             raw-ctor-eligible?
             (fn [p] (and (not= "main" name)
                          (not (contains? existing-field-names (:name p)))
                          (not (contains? observable-names (:name p)))))
             raw-ctor-as-fields
             (mapv (fn [p]
                     {:name    (:name p)
                      :type    (:type p)
                      :default {:node :ident :name (:name p)}
                      :cxc-f41-synthesized true})
                   (filter raw-ctor-eligible? (:ctor-params a)))
             ;; §3.8.5 ordering: required params first, defaulted
             ;; last. The three required sources (explicit-required,
             ;; cap-as-params, f41-promoted-data-fields) merge in
             ;; that order; defaulted-explicit tails the list.
             ;; BOARD-25 (hickey-cycle-260 2026-11-14): previously
             ;; cap-as-params interleaved after the full explicit
             ;; list, so `def Atom(config: T! = default): use dep:
             ;; Dep` placed the required `dep` after the defaulted
             ;; `config` and tripped §3.8.5. Partition explicit
             ;; ctor-params by `:default` instead and rebuild the
             ;; merged list so the author can keep defaulted config
             ;; in the header alongside `use:`. Validate the raw
             ;; explicit list first so a user-written `(a=1, b)`
             ;; still surfaces the §3.8.5 error instead of being
             ;; silently reordered.
             explicit-ctor-params (vec (:ctor-params a))
             _              (validate-defaults-after-required!
                             (str "def-atom `" name "` header params")
                             explicit-ctor-params)
             explicit-required    (filterv #(nil? (:default %))
                                           explicit-ctor-params)
             explicit-defaulted   (filterv #(some? (:default %))
                                           explicit-ctor-params)
             ;; 2026-11-17 — the f41 segment itself can interleave
             ;; defaulted/required in body-declaration order (body
             ;; fields have no §3.8.5 analog — the user never wrote
             ;; them as ctor-params). Partition the f41 segment the
             ;; same way as explicit-ctor-params so the merged list
             ;; stays §3.8.5-valid without telling the user to
             ;; "reorder ctor-params" they didn't write.
             f41-ctor         (:ctor-params f41-transform)
             f41-required     (filterv #(nil? (:default %)) f41-ctor)
             f41-defaulted    (filterv #(some? (:default %)) f41-ctor)
             merged-ctor    (-> explicit-required
                                (into cap-as-params)
                                (into f41-required)
                                (into f41-defaulted)
                                (into explicit-defaulted))
             merged-fields  (-> (:fields f41-transform)
                                (into raw-ctor-as-fields)
                                (into cap-as-fields))
             _             (let [n->count (frequencies (map :name merged-ctor))
                                 dupes    (filter #(> (val %) 1) n->count)]
                             (when (seq dupes)
                               (fail-user!
                                (str "duplicate ctor-param names on def-atom `" name
                                     "` (likely collision between use: and explicit "
                                     "ctor-params): " (mapv key dupes))
                                {:atom name :dupes (mapv key dupes)})))
             _             (let [n->count (frequencies (map :name merged-fields))
                                 dupes    (filter #(> (val %) 1) n->count)]
                             (when (seq dupes)
                               (fail-user!
                                (str "duplicate field names on def-atom `" name
                                     "` (collision between data:/use:): "
                                     (mapv key dupes))
                                {:atom name :dupes (mapv key dupes)})))
             ;; 2026-09-27 — reserved runtime property collision.
             ;; The atom emit unconditionally declares @property phase
             ;; (NSString for state-machine phase), own_queue, parent,
             ;; parent_slot_name, cxc_owned_resources. A user-defined
             ;; field with any of these names produces a duplicate
             ;; @property declaration in the generated .m and fails at
             ;; C compile ("property has a previous declaration").
             ;; Reject at lower time with a targeted diagnostic naming
             ;; the collision and a rename suggestion.
             _             (let [reserved #{"phase" "own_queue" "parent"
                                            "parent_slot_name"
                                            "cxc_owned_resources"}
                                 hits (filter #(contains? reserved (:name %))
                                              merged-fields)]
                             (when (seq hits)
                               (fail-user!
                                (str "field name `" (:name (first hits))
                                     "` on def-atom `" name "` collides"
                                     " with a reserved atom-runtime"
                                     " property. Reserved names: "
                                     (str/join ", " (sort reserved))
                                     ". Rename the field (e.g. `" (:name (first hits))
                                     "_v` or a domain-specific name like"
                                     " `stage` for `phase`).")
                                {:atom name :field (:name (first hits))})))
             merged-dsec   (assoc (or dsec {:node :data-section}) :fields merged-fields)
             fields        (-> (fields-from-data-section merged-dsec
                                                         {:record-env record-name-set
                                                          :atom-env   env
                                                          :enum-env   enum-env
                                                          :module-map module-map})
                               ;; F36 Landing 2a: invariant-driven picker
                               ;; narrows Int fields whose invariants
                               ;; range-bound them to fit a sized atom.
                               ;; Safe because F49 Landing A's pre-store
                               ;; check runs on the wide source before
                               ;; the narrowing store.
                               (narrow-fields-by-invariants invariants))
             _             (let [site (str "def-atom `" name "` ctor-params")]
                             (validate-defaults-after-required! site merged-ctor)
                             (validate-default-is-const!       site merged-ctor env enum-env record-name-set))
             ;; NOTE: atom `data:` field defaults are field
             ;; INITIALIZERS, not ctor-param defaults — the auto-ctor
             ;; produced by F41 uses ctor-params (which get const-
             ;; checked above), and any default on a field runs in the
             ;; field initializer, not at the ctor call site. Spec
             ;; §3.8.5 governs param defaults, so no const-check here.
             ;; build-record-env runs after build-atom-env, so we can't
             ;; thread the full record-env in. But ctor-param type
             ;; lowering only needs a truthy env-hit for `T` to resolve
             ;; to a record c-type (see `cxc-type->c` :type-ref branch:
             ;; the entry itself is not read, only `resolve-decl-lookup`'s
             ;; boolean answer). A name-keyed sentinel env is sufficient
             ;; and lets `def Atom(x: SomeRecord)` compile.
             ctor-record-env (zipmap record-name-set (repeat {}))
             ctor-params   (ctor-params-normalized merged-ctor
                                                   {:record-env ctor-record-env
                                                    :atom-env   env
                                                    :enum-env   enum-env
                                                    :module-map module-map})
             ;; F67 L4 — atom bodies no longer carry `methods:` (retired
             ;; under Proposal G class-body collapse); observables +
             ;; wildcard-self-transitions provide the callable surface.
             ;; `base-methods` remains as `[]` to preserve the merge
             ;; shape below; handler-shaped transitions still fold into
             ;; the method table.
             base-methods  []
             ;; F14 / F67 L3 — handler-shaped declarations lower as
             ;; method entries in the shared dispatch table. Two source
             ;; forms feed this pipeline:
             ;;   (a) legacy `-> name(args):` handler-decl nodes — kept
             ;;       during the F14 grace window (retirement lands in
             ;;       parse-handler-decl per F67 L3).
             ;;   (b) `* <: name(args) -> * do: ...` transitions —
             ;;       collapsed to handler-decl-shaped nodes here.
             ;; Downstream shape check (unique name; no collision with
             ;; methods:) then runs uniformly against the merged set
             ;; (spec §1265, §2160).
             handler-decls (into (def-atom-handler-decls a)
                                 (mapv transition->handler-decl handler-txns))
             _             (let [dups (->> handler-decls
                                           (map :name)
                                           frequencies
                                           (filter (fn [[_ n]] (> n 1)))
                                           (map first))]
                             (when (seq dups)
                               (fail-compile!
                                :cxc-f14-duplicate-handler-decl
                                (str "atom `" name "` declares handler `-> "
                                     (first dups) "(...):` more than once "
                                     "(spec §1265: each handler name unique per atom).")
                                (first handler-decls))))
             method-names  (set (map :name base-methods))
             _             (doseq [hd handler-decls]
                             (when (contains? method-names (:name hd))
                               (fail-compile!
                                :cxc-f14-handler-name-collides-with-method
                                (str "atom `" name "` declares handler `-> "
                                     (:name hd) "(...):` AND a `methods:` entry "
                                     "with the same name — handlers share the "
                                     "atom's method table (spec §2160), so this "
                                     "would create ambiguous dispatch. Rename one, "
                                     "or fold the handler body into the method.")
                                hd)))
             handler-methods (mapv #(handler-decl->method-entry name %) handler-decls)
             methods       (into base-methods handler-methods)
             ;; F39 L8 (spec §4.10.9) — collect on_nil entries. Store as a
             ;; method-name → raw-value-expr map so call-site lowering
             ;; picks up the fallback with full ctx (record-env / atom-env
             ;; not fully constructed here). Validation:
             ;;   (a) method name must resolve to an own method or observable
             ;;       (protocol-inherited entries validated post-L4 folding
             ;;       via a separate pass — deferred; the L8 MVP checks
             ;;       against local surface only).
             ;;   (b) value expression must be compile-time const per
             ;;       `default-expr-const-shape?`.
             ;; Duplicate entries collide with a targeted diagnostic.
             obs-names     (set (map :name observables))
             method-names* (set (map :name methods))
             ;; F8 L3a follow-on — reject data-field / observable name
             ;; collisions inside one atom. Silent collision would
             ;; make the observable dead code (`.field` on an atom
             ;; dispatches to the field/property path before the
             ;; observable lookup) — confusing for users writing
             ;; `computed: n: Int = ...` alongside `data: n: Int`.
             ;; Also blocks `then: n => ...` from firing on the
             ;; observable and hitting the L3a setter-error path.
             _             (let [field-names (set (map :name fields))
                                 collisions (filter #(contains? field-names %) obs-names)]
                             (when-let [c (first collisions)]
                               (fail-nyi!
                                (str "F8 L3a: observable `" c "` on atom `"
                                     name "` collides with a data field of the "
                                     "same name. The field would win at `.` "
                                     "dispatch and the observable would be dead "
                                     "code. Rename one or move the derivation to "
                                     "`computed:` under a different name.")
                                {:atom name :name c})))
             _             (let [dups (->> on-nil-raw
                                           (map :method)
                                           frequencies
                                           (filter (fn [[_ n]] (> n 1)))
                                           (map first))]
                             (when (seq dups)
                               (fail-compile!
                                :cxc-f39-on-nil-duplicate-entry
                                (str "atom `" name "` declares `on_nil:` entry "
                                     "`" (first dups) "` more than once — each "
                                     "method name appears at most once per "
                                     "section (spec §4.10.9).")
                                {:atom name :dupes (mapv identity dups)})))
             _             (doseq [{m :method v :value} on-nil-raw]
                             (when-not (or (contains? method-names* m)
                                           (contains? obs-names m))
                               (fail-compile!
                                :cxc-f39-on-nil-unknown-method
                                (str "atom `" name "` declares `on_nil:` entry "
                                     "for `" m "` but the atom has no method "
                                     "or observable by that name. Add the "
                                     "declaration, drop the entry, or fix a "
                                     "typo. (Protocol-inherited entries via "
                                     "`extend " name "(P):` are validated by "
                                     "a follow-on pass; this L8 MVP checks "
                                     "only own-surface names.) See spec §4.10.9.")
                                {:atom name :method m}))
                             (when-not (default-expr-const-shape? v)
                               (fail-nyi!
                                (str "on_nil entry `" m "` on atom `" name
                                     "` — value must be a compile-time "
                                     "constant (spec §3.8.5 permits primitive "
                                     "literals, `nil`, unary `-`/`not` on "
                                     "those); got `" (:node v) "` node.")
                                {:atom name :method m :value v})))
             on-nil-entries (into {} (map (juxt :method :value) on-nil-raw))
             ;; Include handler-shape arms (`* <: msg -> self`) in the
             ;; message-index so senders can send to atoms whose only
             ;; arm on that message is a wildcard-source one. Without
             ;; this, a sole wildcard arm would leave the message
             ;; unregistered even though it clearly responds to it.
             message-index (collect-message-shapes name (into (vec transitions) handler-txns))
             companion-index (collect-companion-shapes name transitions)
             ;; L-panic-cap (2026-08-26) — thread the raw `use:` cap
             ;; list onto atom-env so `panic(...)` at a call site can
             ;; check that the enclosing atom declared
             ;; `use panic: SystemPanic`. Cap type-names are captured
             ;; as user-visible strings (F56 L2+L3 retired the postwalk
             ;; — atom-env is now keyed by user-visible names too).
             raw-use-caps  (mapv (fn [c] {:name (:name c)
                                          :type-name (base-type-name (:type c))})
                                 use-caps)
             ;; Effect confinement A (2026-12-01) — warn when a `=>`
             ;; stages a use-slot capability into a non-`use` field,
             ;; aliasing the cap out of its declared slot. Stderr
             ;; warning only; respects §3.5 warn-don't-block. See
             ;; docs/design/trace-as-runtime-artifact.md.
             _             (validate-no-plugin-leaks! name raw-use-caps transitions)
             ;; Streams this atom EMITS (untargeted `:>` in any transition
             ;; body). Indexed by stream name; the ordered list preserves
             ;; declaration order so the emitted ivars + methods have a
             ;; stable footprint. Layer 4 Step 13.
             ;; hickey-cycle-311 Phase 1 — bare `:> X(args)` on self
             ;; resolves to the handler `self :> X(args)` when X is a
             ;; declared self-handler, and to the stream emit when X
             ;; is a declared self-stream. The two indexes agree on
             ;; semantics for every unique name.
             ;;
             ;; When the atom declares a handler `<: X -> ...` AND
             ;; also has bare `:> X(...)` sites in the body, those
             ;; `:>` sites are self-sends on the handler, NOT stream
             ;; emits — reclassify by (a) passing handler-names into
             ;; collect-stream-shapes so handler-named emits skip
             ;; the stream-emit shape validation (positional args,
             ;; async-only, same-payload-shape — those rules apply
             ;; to actual streams, not self-sends), and (b) filtering
             ;; stream-order so downstream (stream-source-methods /
             ;; infer-stream-payload-types / cxc_emit_X synth) never
             ;; sees X as a stream. Any `<: other.X` subscriber on a
             ;; remote atom would receive nothing from this atom; that
             ;; is the design smell the shadow warning below flags at
             ;; atom-env build time (mirrors 310's alias/let shadow
             ;; warnings in style and severity — non-fatal, pointing
             ;; at a rename as the primary fix). Memo §3 "Open
             ;; questions — Stream-emit of a stream shared with a
             ;; handler" leaned reject-at-declaration; the shadow-
             ;; warning form matches the task's severity bar while
             ;; keeping the surface-feature example (the memo's
             ;; `:> emit_frame` / `running <: emit_frame` pattern)
             ;; compilable.
             raw-emit-names  (set (map :msg (emit-nodes-in transitions)))
             handler-names   (set (keys message-index))
             shadowed        (clojure.set/intersection raw-emit-names handler-names)
             _               (doseq [nm (sort shadowed)]
                               (eprintln
                                (str "warning: atom `" name "` declares `<: "
                                     nm "(...)` message handler AND `:> " nm
                                     "(...)` emit site. The emit sites now "
                                     "self-send on the handler (hickey-cycle-"
                                     "311 target inference), so `<: " name
                                     "." nm "` subscribers on other atoms "
                                     "receive nothing. Rename one if the "
                                     "stream broadcast was intended — stream "
                                     "emits typically carry a past-tense tag "
                                     "(`" nm "_fired`), handlers typically "
                                     "name the request (`do_" nm "`).")))
             stream-index    (collect-stream-shapes name transitions handler-names)
             stream-order    (vec (remove shadowed
                                          (distinct (map :msg (emit-nodes-in transitions)))))
             ;; Streams this atom SUBSCRIBES to, indexed by the local
             ;; field name whose value is the source atom. Layer 4b uses
             ;; this to synthesize slot setters that (un)register on
             ;; field mutation. Format: {"action" ["cast_completed"], ...}
             subscription-map
             (reduce
              (fn [acc t]
                (let [src (transition-source t)]
                  (if (and (= "<:" (get-in t [:receive :glyph]))
                           (= :dot (:node src))
                           (= :ident (get-in src [:target :node])))
                    (update acc (get-in src [:target :name])
                            (fnil conj []) (:field src))
                    acc)))
              {}
              transitions)
             subscription-map (into {} (map (fn [[k v]] [k (vec (distinct v))])
                                            subscription-map))
             ;; Names of fields that are owned atom slots — Step 11
             ;; installs a parent back-ref on each after construction, and
             ;; -transitionToEnd cascades end into each on this atom's end.
             ;;
             ;; F31/F35 Landing 4 broadened the set to any atom-typed
             ;; `data:` field with a default (the spec-canonical §1.11
             ;; shape). A field qualifies iff its declared type resolves
             ;; to a regular-kind atom (excludes primitives, records,
             ;; enums, and synthesized container atoms). `use:` cap
             ;; fields and F41-synthesized ctor-param fields carry an
             ;; explicit `:cxc-compiler-synthesized` marker and are
             ;; excluded — caps live in the shared env, not as owned
             ;; children.
             regular-atom-name?
             (fn [nm]
               (let [info (get env nm)]
                 (and info
                      (not (synthesized-atom-kind? (:kind info))))))
             ;; F13 L2 — `weak` / `unowned` fields are non-owning
             ;; references. The child atom has a different owner (or
             ;; no owner); this atom must NOT install a parent back-
             ;; ref or cascade end into it. Skip such fields when
             ;; collecting owned-slot names.
             data-slot-names
             (vec
              (keep (fn [f]
                      (let [ty-nm (base-type-name (:type f))]
                        (when (and (not (:cxc-compiler-synthesized f))
                                   (not (:cxc-f41-synthesized f))
                                   (not (:modifier f))
                                   (regular-atom-name? ty-nm))
                          (:name f))))
                    (:fields merged-dsec)))
             slot-names    (vec (distinct data-slot-names))]
         (assoc env name {:fields        fields
                          :field-index   (into {} (map (juxt :name identity) fields))
                          :ctor-params   ctor-params
                          :methods       methods
                          :method-index  (into {} (map (juxt :name identity) methods))
                          :observables   observables
                          :invariants    invariants
                          :transitions   transitions
                          :message-index message-index
                          :companion-index companion-index
                          :use-caps      raw-use-caps
                          :stream-index  stream-index
                          :stream-order  stream-order
                          :subscription-map subscription-map
                          :slot-names    slot-names
                          :on-nil-entries on-nil-entries
                          :extras        extras
                          :class-fns     class-fns
                          ;; Q2 (2026-08-26) — bounded(N) mailbox
                          ;; discipline. Carried through so lower-atom
                          ;; can emit the sem ivar + init, and
                          ;; lower-send can route to the bounded
                          ;; runtime helpers. Nil = unbounded (default).
                          :queue-config  (:queue-config a)})))
     skeleton
     atoms)))


;; M1c — container-entry synth (container-entry-defaults,
;; *-instantiations-from-atom-env, synthesize-*-container-entries)
;; moved to cxc.lower.container-entries.

;; M1c — build-enum-env moved to cxc.lower.enum-env.

;; ---------------------------------------------------------------------------
;; Type inference (ctx-threaded)
;; ---------------------------------------------------------------------------

;; M1b — `optional-tk?` and `unwrap-tk` moved to cxc.type-kw.

(defn- expr-nonnil?
  "2026-09-04 — conservative compile-time non-null check on a raw
   parser-AST expression node. Returns true when the expression is
   provably non-nil at compile time: literal ints/floats/strings/bools,
   `let x: T! = ...` bindings tracked in `:locals-nonnil?`, and self-
   field accesses where the field's declared type is wrapped in
   `:type-nonnil`. Everything else conservatively returns false. Used
   by the primitive nil-propagating binop decision to skip the runtime
   nil-guard when the compiler can prove neither operand can be nil
   at the sentinel value."
  [expr ctx]
  (case (:node expr)
    (:lit-int :lit-float :lit-string :lit-bool)
    true

    :ident
    (let [nm (:name expr)]
      (or (contains? (get ctx :locals-nonnil? #{}) nm)
          ;; F5/F33 method + transition bodies stash the owning atom's
          ;; fields under `:self-fields` so bare-ident data-field reads
          ;; resolve. `fields-from-data-section` populates `:nonnil?`
          ;; from the declared `Int!` wrap.
          (boolean (:nonnil? (get (:self-fields ctx) nm)))))

    :call
    (let [callee (:callee expr)]
      (and (= :ident (:node callee))
           (or (contains? (:atom-env   ctx) (:name callee))
               (contains? (:record-env ctx) (:name callee)))))

    :dot
    (let [tgt      (:target expr)
          fld-name (:field expr)
          ;; F5 method lowering stores `self` in :locals as
          ;; `{"self" {:atom <atom-name>}}`. Recover the owning atom
          ;; and consult its :field-index for the raw field record
          ;; (`fields-from-data-section` populates `:nonnil?` from the
          ;; declared `:type-nonnil` wrap).
          self-info (get (:locals ctx) "self")
          owner    (and (= :self (:node tgt))
                        (map? self-info)
                        (:atom self-info))
          fld      (when owner
                     (get-in (:atom-env ctx)
                             [owner :field-index fld-name]))]
      (boolean (:nonnil? fld)))

    :binop
    ;; Comparisons and logical operators produce 0/1 in C, never the
    ;; sentinel value. Recognizing this lets Kleene short-circuit
    ;; upstream skip the wrap on `a == b`, `x and y`, etc. `and`/`or`
    ;; themselves recurse — if either operand is nullable Bool, that
    ;; recursion yields false and Kleene fires.
    (let [op (:op expr)]
      (cond
        (contains? #{"==" "!=" "<" "<=" ">" ">=" "is"} op)
        true
        (contains? #{"and" "or"} op)
        (and (expr-nonnil? (:left  expr) ctx)
             (expr-nonnil? (:right expr) ctx))
        :else false))

    :unary
    (or (= "!" (:op expr))                         ; boolean negation, 0/1
        (expr-nonnil? (:expr expr) ctx))

    false))

(defn- infer-binop-type
  [{:keys [op left right]} ctx]
  ;; A3 (2026-09-03) — `x is <variant-pattern>` is always :bool;
  ;; short-circuit before inferring the RHS (which is a syntactic
  ;; pattern-marker, not a value-yielding expression).
  (if (and (= "is" op) (= :variant-pattern (:node right)))
    :bool
  (let [lt (infer-type left  ctx)
        rt (infer-type right ctx)
        ;; F39 L5b-ii-c (Sub-B) — Optional propagation on binops.
        ;; Dead until Sub-P flips the storage flag (no expression can
        ;; infer as Optional today because no field is `:optional?`).
        ;; Rules per plan: arith → [:optional inner-result]; ord →
        ;; [:optional :bool]; eq/neq → :bool (nil-aware, two nils are
        ;; equal). Logical and/or/is stay :bool. `??` returns RHS type.
        any-opt? (or (optional-tk? lt) (optional-tk? rt))
        lt*      (unwrap-tk lt)
        rt*      (unwrap-tk rt)
        maybe-opt (fn [r] (if any-opt? [:optional r] r))]
    (cond
      (#{"==" "!="} op) :bool
      (and (#{"<" "<=" ">" ">="} op) any-opt?) [:optional :bool]
      (#{"<" "<=" ">" ">="} op) :bool
      ;; 2026-09-04 Path 1 slice 6 — envelope-Bool `and`/`or` yields
      ;; `[:optional :bool]` per Kleene truth table (either operand
      ;; nil can propagate to a nil result unless a dominant present
      ;; value short-circuits). Raw-Bool operands stay `:bool`.
      (and (#{"and" "or"} op) any-opt?) [:optional :bool]
      (#{"and" "or"} op) :bool
      (= "is" op) :bool
      (= "??" op) rt

      ;; Audit F47: `in` is a membership predicate (spec §1.3). Full
      ;; lowering — dispatching to a container's contains method — is
      ;; deferred; but the type IS bool regardless of operand kinds,
      ;; and inferring it as :bool here prevents accidental arithmetic
      ;; classification below.
      (= "in" op) :bool

      ;; 2026-09-02 — String concatenation. `String + String` → String
      ;; (rendered at the emit layer via `[left stringByAppendingString:
      ;; right]`). Nil-tolerant: an ObjC message to nil returns nil, so
      ;; `nil_string + "x"` yields nil (matches ObjC nil-messaging
      ;; semantics; callers wanting non-nil concat should guard first).
      (and (= "+" op) (= :string lt*) (= :string rt*))
      (maybe-opt :string)

      ;; Phase D F36a Landing 1b — arithmetic widening rules:
      ;;
      ;; 1. int + float (either side) → float family wins (int→float
      ;;    is always widening; standard C/PL convention). Result's
      ;;    float width is the float operand's width.
      ;; 2. Same int family (both signed or both unsigned) → pick the
      ;;    wider operand's type-kw. Same for same-width case (identity).
      ;; 3. Cross-signedness (signed int + unsigned int) → reject.
      ;;    Semantics vary by width; explicit conversion required
      ;;    (spec §3.11 narrowing/widening methods).
      ;; 4. Two floats → pick wider.
      ;;
      ;; Bare `:int` and `:float` are the defaults (Int64 and Double,
      ;; treated as widest-in-family for widening arithmetic).
      ;; F39 L5b-ii-c — arithmetic branches operate on the unwrapped
      ;; families (`lt*` / `rt*`); the result rewraps if either side
      ;; was Optional. Dead today (no expression infers Optional).
      (and (float-family? lt*) (float-family? rt*))
      (maybe-opt (if (>= (or (and (vector? lt*) (second lt*)) 64)
                         (or (and (vector? rt*) (second rt*)) 64))
                   lt* rt*))

      (and (float-family? lt*) (int-family? rt*))
      (maybe-opt lt*)

      (and (int-family? lt*) (float-family? rt*))
      (maybe-opt rt*)

      (and (int-family? lt*) (int-family? rt*))
      (let [l-fam (or (and (vector? lt*) (first lt*)) :int)
            r-fam (or (and (vector? rt*) (first rt*)) :int)]
        (cond
          (not= l-fam r-fam)
          (fail-user! (str "binop " op " mixes signed " lt* " with unsigned " rt*
                          " — spec §3.11 requires an explicit conversion")
                     {:left lt :right rt})
          :else
          (let [lw (int-bit-width lt*)
                rw (int-bit-width rt*)]
            (maybe-opt (if (>= lw rw) lt* rt*)))))

      :else (fail-user! (str "binop " op " between " lt " and " rt)
                       {:left lt :right rt})))))

;; M1c — F15 L4 (compiler-known-protocol-shapes + protocol-req-matches-
;; method? + structurally-satisfies-protocol?) moved to
;; cxc.lower.protocol-shapes.

;; 2026-09-05 Path 1 slice 1-wider full — early forward-decl so the
;; caller-side dispatch inference below can consult the envelope
;; return-type lift alongside the full-form helper definitions further
;; down (near the other slice 8-A helpers).
(declare method-return-tk)

(defn- infer-method-call-type
  "For `target.method(args)`: infer target-ty, look up method on the
   record OR atom (falling back to observable-index for atoms), return
   its cxc-return-ty translated to a type-kw. Observables carry
   :type-kw directly."
  [call-node ctx]
  (let [dot         (:callee call-node)
        target-ty-raw (infer-type (:target dot) ctx)
        ;; 2026-09-04 Path 1 slice 2 — envelope-transparency at
        ;; type-inference: `.method()` on an envelope-typed target
        ;; resolves the same method table as the raw inner type. Nil-
        ;; receiver semantics (return nil without dispatching) lives at
        ;; the lowering layer, not here.
        envelope-target? (optional-tk? target-ty-raw)
        target-ty   (unwrap-tk target-ty-raw)
        method-name (:field dot)
        ;; 2026-09-04 Path 1 slice 7 — primitive methods that
        ;; return an envelope when the target is envelope. `.abs()`,
        ;; `.min()`, `.max()` propagate nil through. `.to_string()`
        ;; returns raw String (reference-shaped, nil-carrying) so no
        ;; envelope wrap needed. Consumers depend on this to route
        ;; `let r: Int = n.abs()` (envelope RHS) through slice 2e's
        ;; envelope storage flip.
        envelope-wrap-int? (and envelope-target?
                                (int-family? target-ty)
                                (contains? #{"abs" "min" "max"
                                             "bitand" "bitor" "bitxor"
                                             "shl" "shr"}
                                           method-name))]
    (cond
      ;; hickey-cycle-309 Phase 1 — `.is_nil` escape hatch. The memo's
      ;; "equality-against-nil" open question forces a non-propagating
      ;; predicate so Kleene equality has a type-level base case. Return
      ;; :bool for any nullable receiver (envelope-boxed value, reference-
      ;; shaped atom/String/Bytes/Any/Block). Non-nullable receivers
      ;; (`T!`, raw primitive) fail at `lower-method-call`; inference
      ;; still returns :bool so the downstream diagnostic reads naturally.
      (and (= "is_nil" method-name)
           (empty? (:args call-node)))
      :bool

      ;; F37 Landing 2 — `.as() -> Bytes` on a record with primitive-only
      ;; fields. Method isn't user-declared (there'd be an entry in
      ;; :method-index otherwise, which is checked further down); the
      ;; call intercept in lower-method-call dispatches to the
      ;; synthesized function. Type is :bytes so downstream annotations
      ;; (`let b: Bytes = p.as()`) unify cleanly.
      (and (map? target-ty) (:record target-ty)
           (= "as" method-name)
           (empty? (:args call-node))
           (nil? (get-in (:record-env ctx)
                         [(:record target-ty) :method-index "as"])))
      :bytes

      ;; F37 Landing 5 — `.as() -> Bytes` on an enum. Discriminator
      ;; width picked by case count per §3.10.10 (≤256 → UInt8,
      ;; ≤65536 → UInt16, otherwise UInt32). Payload cases append
      ;; per-field encoding after the discriminator.
      (and (map? target-ty) (:enum target-ty)
           (= "as" method-name)
           (empty? (:args call-node)))
      :bytes

      ;; 2026-10-02 — `.to_string() -> String!` on any enum. Returns
      ;; the case name as an NSString, no payload formatting. Payload
      ;; details, if the user wants them, require manual code.
      (and (map? target-ty) (:enum target-ty)
           (= "to_string" method-name)
           (empty? (:args call-node)))
      :string

      (and (map? target-ty) (:record target-ty))
      (let [rn   (:record target-ty)
            info (get (:record-env ctx) rn)
            m    (get (:method-index info) method-name)
            o    (get (:observable-index info) method-name)
            ;; F15 L4 Sub-3 — structural fallback on direct-method
            ;; lookup miss. Consult compiler-known protocol shapes:
            ;; if `method-name` names an instance-method requirement
            ;; of some shape AND the record structurally satisfies it,
            ;; the shape's return type wins. Today the As<T> shape's
            ;; only instance-method is `as` — a case the F37 intercept
            ;; already handles at line 3583; the fallback is dead code
            ;; at v1.0. Scaffolding for future compiler-known
            ;; protocols (Constructible<T> per F42 L1 etc.) whose
            ;; return type is unambiguous from the shape alone.
            struct-hit
            (when (and (nil? m) (nil? o)
                       (= "as" method-name)
                       (structurally-satisfies-protocol? info rn "As" :bytes))
              :bytes)]
        (cond
          m          (or (method-return-tk m ctx)
                         (cxc-type->type-kw (:cxc-return-ty m) ctx call-node))
          ;; F67 L4a — record observables dispatch the same as record
          ;; methods (both lower to `<Rec>_<name>(self, ...)` C
          ;; functions); type-kw was pre-computed at env build.
          o          (:type-kw o)
          struct-hit struct-hit
          :else
          (let [methods (sort (concat (keys (:method-index info))
                                      (keys (:observable-index info))))
                hint    (when (seq methods)
                          (str " — available: "
                               (str/join ", " methods)))]
            (fail-user! (str "method/observable `" method-name "` on record `" rn "`"
                             hint)
                        call-node))))

      ;; 2026-10-01 — list sugars: min_by/max_by/first on List of T return
      ;; [:optional T]. Must be registered in infer-type so let-binding
      ;; type-checks don't dead-end at the method-index miss. Actual AST
      ;; rewrite happens in lower-method-call.
      ;; hickey-cycle-312 Phase 2 (2026-11-25) — lifted to :seq-container
      ;; receivers; the lower-method-call rewrite delegates through
      ;; `.to_list()` so the existing List sugar fires. infer-type must
      ;; register the return-kw pre-rewrite so a `let m: T? = s.min_by(f)`
      ;; type-check resolves on the Seq node directly.
      (and (map? target-ty) (:atom target-ty)
           (contains? #{:list-container :seq-container}
                      (:kind (env/env-lookup ctx :atom-env (:atom target-ty))))
           (contains? #{"min_by" "max_by" "first"} method-name)
           (= 1 (count (:args call-node)))
           (= :lambda (get-in (:args call-node) [0 :value :node])))
      (let [elem-name (:element-type (env/env-lookup ctx :atom-env
                                                     (:atom target-ty)))
            elem-tk   (cxc-type->type-kw elem-name ctx call-node)]
        [:optional elem-tk])

      ;; hickey-cycle-315 — `.all(p)` / `.any(p)` on List/Seq return Bool.
      ;; Actual rewrite fires in lower-method-call; infer-type registers
      ;; the return-kw so downstream type-checks resolve pre-rewrite.
      (and (map? target-ty) (:atom target-ty)
           (contains? #{:list-container :seq-container}
                      (:kind (env/env-lookup ctx :atom-env (:atom target-ty))))
           (contains? #{"any" "all"} method-name)
           (= 1 (count (:args call-node)))
           (= :lambda (get-in (:args call-node) [0 :value :node])))
      :bool

      ;; hickey-cycle-315 step 2c — `.take(n)` / `.drop(n)` on List/Seq.
      ;; Container-preserving transducer middles. No standalone method
      ;; lowering yet (step 2d widens that); for now these exist only
      ;; inside a fused chain, where `try-fuse-chain` peels them from
      ;; the receiver and emits one stmt-expression. infer-type returns
      ;; the receiver type so downstream `.sum()` / `.count()` etc. on
      ;; the outer call resolve.
      (and (map? target-ty) (:atom target-ty)
           (contains? #{:list-container :seq-container}
                      (:kind (env/env-lookup ctx :atom-env (:atom target-ty))))
           (contains? #{"take" "drop"} method-name)
           (= 1 (count (:args call-node))))
      target-ty

      ;; hickey-cycle-316 (2026-12-03) — `.transduce(xf)` on List/Seq.
      ;; Container-preserving method whose xf argument is a Transducer
      ;; of T (leading-dot literal at v1.0 B1, let-bound chain at B2,
      ;; `.compose` composition at B3). Lowering handled inside
      ;; `try-fuse-chain` via `peel-middles` splice; infer-type just
      ;; registers the return as the receiver type so outer `.sum()` /
      ;; `.count()` / etc. resolve.
      ;;
      ;; Phase F.2 gate (2026-12-06): if the xf argument doesn't resolve
      ;; to a static Transducer chain, emit a cycle-316-aware diagnostic
      ;; instead of the generic "method `transduce` not found on atom"
      ;; miss. Covers the common Phase F.1-era pitfall where an author
      ;; writes `xs.transduce(user_xf)` on a user-defined Transducer-
      ;; conformer record (the compiler-driven loop is post-v1.0).
      (and (map? target-ty) (:atom target-ty)
           (contains? #{:list-container :seq-container}
                      (:kind (env/env-lookup ctx :atom-env (:atom target-ty))))
           (= "transduce" method-name)
           (= 1 (count (:args call-node))))
      (if (expr->xf-middles (get-in call-node [:args 0 :value]) ctx)
        target-ty
        (fail-user! (str "hickey-cycle-316 Phase F.2 — `.transduce(xf)` "
                         "requires a static Transducer value for `xf` at "
                         "v1.0 (leading-dot literal `.filter(...).map(...)`, "
                         "let-bound chain, or `.compose` composition). "
                         "User-defined Transducer-conformer records are "
                         "declarable today (Phase F.1 shape) but the "
                         "compiler-driven `.transduce(user_xf)` reduce "
                         "loop is post-v1.0 wire-up. At v1.0, drive a "
                         "user-defined xf element-by-element — see "
                         "`examples/user-defined-transducer.cxc` for the "
                         "shape.")
                    call-node))

      ;; hickey-cycle-315 — `.phase()` on any non-container atom returns the
      ;; current phase name as a String. Backed by the @property phase
      ;; (NSString) already declared on every emitted atom class. Users
      ;; compare `w.phase() == "end"` for termination checks and for the
      ;; `workers.all(w => w.phase() == "end")` completion-guard idiom.
      (and (map? target-ty) (:atom target-ty)
           (let [kind (:kind (env/env-lookup ctx :atom-env (:atom target-ty)))]
             (not (contains? #{:list-container :map-container :set-container
                               :seq-container}
                             kind)))
           (= "phase" method-name)
           (zero? (count (:args call-node))))
      :string

      ;; hickey-cycle-312 Phase 2 — zero-arg `.first` on `Seq of T`
      ;; returns the first element (nil envelope on empty). Rewritten
      ;; in lower-method-call to `.to_list().at(0)`.
      ;; hickey-cycle-315 step 2d — widened to List of T so fused
      ;; chains `xs.filter(p).first()` and `xs.take(n).first()` resolve
      ;; their outer return type (the fusion path handles the actual
      ;; lowering; this only needs a return-kw registration).
      (and (map? target-ty) (:atom target-ty)
           (contains? #{:list-container :seq-container}
                      (:kind (env/env-lookup ctx :atom-env (:atom target-ty))))
           (= "first" method-name)
           (zero? (count (:args call-node))))
      (let [elem-name (:element-type (env/env-lookup ctx :atom-env
                                                     (:atom target-ty)))
            elem-tk   (cxc-type->type-kw elem-name ctx call-node)]
        [:optional elem-tk])

      ;; hickey-cycle-312 Phase 1 — `.fold(init, (acc, elem) => body)`
      ;; on a Seq container. Return type-kw mirrors init's type-kw.
      ;; Registered here so downstream let-binding type-checks on a
      ;; fold result (`let m: X = s.fold(X_init, …)`) don't dead-end
      ;; at the method-index miss. The actual stmt-expr lowering fires
      ;; in `lower-seq-fold-call`. The two-param-lambda shape is
      ;; gated so a one-arg `.fold(x)` call falls through to the
      ;; generic "method not found" diagnostic instead of silently
      ;; returning the first arg's type.
      (and (map? target-ty) (:atom target-ty)
           (contains? #{:list-container :seq-container}
                      (:kind (env/env-lookup ctx :atom-env (:atom target-ty))))
           (= "fold" method-name)
           (= 2 (count (:args call-node)))
           (= :lambda (get-in (:args call-node) [1 :value :node]))
           (= 2 (count (get-in (:args call-node) [1 :value :params]))))
      (infer-type (get-in (:args call-node) [0 :value]) ctx)

      ;; hickey-cycle-295 — cross-type `.map` on `List of T` where the
      ;; lambda body infers to a type different from T. Return-type
      ;; registration in container_entries.clj is `class-name` (same-
      ;; container) because the method-index entry is static; this
      ;; branch inspects the lambda body with its param bound to the
      ;; element type and, when the body infers to a different type-kw,
      ;; swaps the static return for the correct `_Cxc_ListOf<out>`
      ;; container. Scope at this cycle: `List of Int → List of String`
      ;; only; other input/output pairs fall through to the static
      ;; registration (same-container) and are a user error at ObjC
      ;; synth time until future cycles widen the surface.
      (and (map? target-ty) (:atom target-ty)
           (= :list-container
              (:kind (env/env-lookup ctx :atom-env (:atom target-ty))))
           (= "map" method-name)
           (= 1 (count (:args call-node)))
           (= :lambda (get-in (:args call-node) [0 :value :node])))
      (let [elem-name (:element-type (env/env-lookup ctx :atom-env
                                                     (:atom target-ty)))
            elem-tk   (cxc-type->type-kw elem-name ctx call-node)
            lambda    (get-in (:args call-node) [0 :value])
            param-nm  (get-in lambda [:params 0 :name])
            body-ctx  (assoc-in ctx [:locals param-nm] elem-tk)
            body-tk   (infer-type (:body lambda) body-ctx)]
        (if (= body-tk elem-tk)
          target-ty
          {:atom (list-container-class-name
                   (type-kw->cxc-name-str body-tk))}))

      (and (map? target-ty) (:atom target-ty))
      (let [an (:atom target-ty)
            m  (get-in (:atom-env ctx) [an :method-index method-name])
            o  (get-in (:atom-env ctx) [an :observable-index method-name])]
        (cond
          m (let [raw-tk (cxc-type->type-kw (:cxc-return-ty m) ctx call-node)]
              ;; 2026-09-16 — container-synth methods opt-in to Optional
              ;; return via `:return-optional?`. Used by List `.at(i)`
              ;; so callers see `[:optional T]` and downstream `??`
              ;; / `.field` route through envelope machinery.
              (if (:return-optional? m)
                [:optional raw-tk]
                raw-tk))
          o (:type-kw o)
          :else
          (let [entry   (get (:atom-env ctx) an)
                list?   (= :list-container (:kind entry))
                ;; hickey-cycle-312 Phase 2 — the min_by / max_by /
                ;; first sugars also fire on :seq-container receivers
                ;; (delegating through .to_list()). Surface them in
                ;; the diagnostic hint for Seq too so a typo on a Seq
                ;; receiver gets the same "available: …" list.
                seq?    (= :seq-container (:kind entry))
                base    (concat (keys (:method-index entry))
                                (keys (:observable-index entry)))
                sugars  (when (or list? seq?) ["min_by" "max_by" "first"])
                methods (sort (distinct (concat base sugars)))
                ;; DIS-020 — if method-name matches a transition trigger
                ;; on the atom, user is trying to dispatch a lifecycle
                ;; message as a synchronous method call (common inside
                ;; List callbacks like `chunks.filter(c => c.load())`).
                ;; Name the mode distinction and the two valid dispatch
                ;; forms. Found via mapgen project 2026-10-21.
                transition-msg? (contains? (:message-index entry) method-name)
                hint    (cond
                          transition-msg?
                          (str " — `" method-name "` is a lifecycle "
                               "message, not a method. Dispatch it "
                               "with `|> <receiver>." method-name "(…)` "
                               "from inside a `then:` body (sync send), "
                               "or `<receiver> :> " method-name "(…)` for "
                               "an async send. Method dispatch (`.` "
                               "syntax inside callbacks and expressions) "
                               "resolves only observations and methods.")
                          (seq methods)
                          (str " — available: "
                               (str/join ", " methods)))]
            (fail-user! (str "method/observable `" method-name "` on atom `" an "`"
                             hint)
                        call-node))))

      ;; F37 L6a — primitive-method dispatch on `:bytes` values.
      ;; `.at(offset) -> Int` returns a widened byte; `.slice(start,
      ;; length) -> Bytes` returns a fresh NSMutableData covering the
      ;; requested range (Range grammar hasn't landed yet, so the
      ;; two-positional-arg shape is the interim MVP surface). `.bytes`
      ;; (raw pointer) has no cxc-type representation and stays
      ;; compiler-internal until F37 L6 wires it into decode synthesis.
      (and (keyword? target-ty) (= :bytes target-ty)
           (= "at" method-name))
      :int

      (and (keyword? target-ty) (= :bytes target-ty)
           (= "slice" method-name))
      :bytes

      ;; 2026-09-03 — `Bytes.to_string() -> String`. UTF-8-decodes the
      ;; underlying NSData. Nil bytes → nil String; non-UTF-8 bytes
      ;; → nil (Foundation returns nil from -initWithData:encoding:
      ;; on invalid sequences). Round-trips `String.to_bytes()`.
      (and (keyword? target-ty) (= :bytes target-ty)
           (= "to_string" method-name))
      :string

      ;; BOARD-27 (hickey-cycle-261 2026-11-14) — `.base64()` and
      ;; `.to_hex()` on Bytes. Both total (encoding never fails);
      ;; nil receiver yields nil String. The inverse `from_base64`
      ;; / `from_hex` live on String so the receiver decides which
      ;; direction (OOP method-on-value shape). No `use:` cap —
      ;; pure value transforms, no IO or entropy.
      (and (keyword? target-ty) (= :bytes target-ty)
           (contains? #{"base64" "to_hex"} method-name))
      :string

      ;; FL-15 (2026-09-02) — pointer methods on `Ptr of T`. Type-kw
      ;; shape is `[:ptr <inner-tk>]` (foreign-type-node->tk output).
      ;; `.deref()`  — zero-arg, returns inner-tk (C: `*p`).
      ;; `.at(idx)`  — one-arg, returns inner-tk (C: `p[idx]`).
      ;; No bounds check; caller responsibility (raw C pointer).
      (and (vector? target-ty) (= :ptr (first target-ty))
           (contains? #{"deref" "at"} method-name))
      (second target-ty)

      ;; FL-17 (2026-09-02) — `CString.to_string() -> String`. NULL-
      ;; tolerant: a NULL `char *` (e.g. `getenv` miss) returns nil
      ;; String rather than crashing `+stringWithUTF8String:`. The C
      ;; layer sees `String` type-kw `:string` → `NSString *`.
      (and (vector? target-ty) (= :cstring (first target-ty))
           (= "to_string" method-name))
      :string

      ;; 2i (2026-09-02) — `Int.to_string() -> String`. Renders a
      ;; 64-bit signed integer as a decimal String via
      ;; `+[NSString stringWithFormat:@"%lld", (long long)n]`.
      ;; Zero-arg. Matches FL-17's shape so users can write
      ;; `count.to_string()` in log messages without needing the
      ;; awkward `native_int_to_string(count)` intrinsic form.
      (and (int-family? target-ty) (= "to_string" method-name))
      :string

      ;; 2026-10-04 — `Int.to_char_string() -> String!`. Interprets
      ;; the receiver as a Unicode code point and returns a one-
      ;; character String. The round-trip pair for `.code_at(i)`:
      ;; `(s.code_at(i)).to_char_string() == s.substring(i, 1)` for
      ;; ASCII bytes 0-127. Code points > 127 produce the proper
      ;; UTF-8 one-character String (NSString `stringWithFormat:
      ;; @"%C"` + a UTF-16 unit; for the BMP it round-trips; code
      ;; points above U+FFFF need surrogate-pair encoding which is
      ;; outside this landing's scope).
      (and (int-family? target-ty) (= "to_char_string" method-name))
      :string

      ;; BOARD-14 (2026-11-13) — int-width narrowing / widening methods.
      ;; Explicit cast for FFI where the C side takes a specific width.
      ;; `.as_int32()`/`.as_int16()`/`.as_int8()` narrow (two's complement
      ;; wrap on overflow — matches C integer conversion rules).
      ;; `.as_int64()` widens. All zero-arg. Envelope targets propagate
      ;; via the envelope-wrap machinery. Non-nullable receiver → non-
      ;; nullable result, since C cast cannot fail.
      (and (int-family? target-ty)
           (contains? #{"as_int8" "as_int16" "as_int32" "as_int64"} method-name))
      (if envelope-wrap-int?
        [:optional (case method-name
                     "as_int8"  [:int 8]
                     "as_int16" [:int 16]
                     "as_int32" [:int 32]
                     "as_int64" :int)]
        (case method-name
          "as_int8"  [:int 8]
          "as_int16" [:int 16]
          "as_int32" [:int 32]
          "as_int64" :int))

      ;; 2026-09-03 — `Int.abs() -> Int`, `Int.min(other) -> Int`,
      ;; `Int.max(other) -> Int`. Compile-time ternaries; no branch
      ;; on the runtime side of a helper call.
      ;;
      ;; 2026-09-04 Path 1 slice 7 — envelope target propagates
      ;; envelope through the method (nil in, nil out).
      (and (int-family? target-ty)
           (contains? #{"abs" "min" "max"
                        "bitand" "bitor" "bitxor" "shl" "shr"} method-name))
      (if envelope-wrap-int? [:optional :int] :int)

      ;; 2026-09-03 — `Bool.to_string() -> String`. Renders as
      ;; "true" / "false". Convenient for log message
      ;; interpolation alongside Int.to_string.
      (and (= :bool target-ty) (= "to_string" method-name))
      :string

      ;; hickey-cycle-296 — `Bool.to_int() -> Int`. `true` → 1,
      ;; `false` → 0. Enables arithmetic over boolean predicates
      ;; without an inline `||: b : 1 |?: 0` per call site. Scope:
      ;; non-envelope Bool only; a nullable Bool must unwrap via
      ;; `?? false` before `.to_int()` (cxc's explicit-nil rule —
      ;; don't silently coerce nil to 0).
      (and (= :bool target-ty) (= "to_int" method-name))
      :int

      ;; hickey-cycle-303 — `Float.to_string() -> String`. Renders via
      ;; `+[NSString stringWithFormat:@"%f", (double)v]`. Enables
      ;; universal to_string() wrapping for the print → console.write
      ;; rewrite without having to branch on numeric subkind.
      (and (float-family? target-ty) (= "to_string" method-name))
      :string

      ;; 2026-09-03 — String helpers backed by Foundation NSString.
      ;;   .length()             -> Int    (character count)
      ;;   .contains(sub)        -> Bool   (containsString:)
      ;;   .starts_with(pre)     -> Bool   (hasPrefix:)
      ;;   .ends_with(suf)       -> Bool   (hasSuffix:)
      ;;   .substring(start, len)-> String (nil on out-of-range)
      ;;   .index_of(sub)        -> Int    (-1 if not found)
      ;;   .trim()               -> String (leading + trailing whitespace)
      ;;   .replace(from, to)    -> String (all occurrences)
      (and (= :string target-ty)
           (contains? #{"length" "contains" "starts_with" "ends_with"
                        "substring" "index_of" "trim" "replace"
                        "to_int_or" "to_bool_or" "to_double_or"
                        "uppercase" "lowercase" "to_bytes"
                        "path_join" "basename" "dirname" "extension"
                        "trim_prefix" "trim_suffix"
                        "repeat" "pad_left" "pad_right"
                        "split" "code_at" "compare_to"
                        "from_base64" "from_hex"
                        "not_empty" "to_string"}
                      method-name))
      (case method-name
        "length"        :int
        "index_of"      :int
        "to_int_or"     :int
        "to_bool_or"    :bool
        "to_double_or"  :float
        "to_bytes"      :bytes
        "to_string"     :string
        ;; BOARD-27 — `.from_base64()` / `.from_hex()` return nullable
        ;; Bytes; nil signals invalid input (bad base64, odd-length or
        ;; non-hex digits). Nullable per the Corvid rule — the
        ;; caller must fence with `?? fallback` at the boundary.
        "from_base64"   :bytes
        "from_hex"      :bytes
        "code_at"       :int
        "compare_to"    :int
        ;; hickey-cycle-293 (2026-11-23) — `.not_empty()` returns the
        ;; receiver when length > 0, else nil. Names the empty→absent
        ;; conversion explicitly so the caller composes with `??` for
        ;; the fallback, matching Clojure's `(or (not-empty coll)
        ;; default)` idiom. Preserves envelope-over-sentinel: `""`
        ;; stays a valid String value; only this method maps empty
        ;; to nil, at the call site where the author declared that
        ;; semantics is desired.
        ("substring" "trim" "replace" "uppercase" "lowercase"
         "path_join" "basename" "dirname" "extension"
         "trim_prefix" "trim_suffix"
         "repeat" "pad_left" "pad_right"
         "split" "not_empty") :string
        :bool)

      :else
      (fail-user! "method call on non-record/non-atom target" call-node))))


;; Layer 6 Step 1: retired `method-stream-payload-shapes` registry.
;; Payload type for `<: source.method(...){k: T}` receives now derives
;; from the method's declared `-> Stream of T` return type node — read
;; inline in `lower-receive-glyph-transitions`' `:method-stream` branch
;; via `:cxc-return-ty-node`.

;; M1c — enum-payload-call? + record-from-bytes-call? moved to
;; cxc.lower.call-shape.

(defn- foreign-type-node->tk
  "FL-3/FL-7 (2026-09-02) — map a foreign signature type-node to an
   inference type-kw. Handles:
   - `:type-ref` — delegates to cxc-type->type-kw by name
   - `:type-of \"Ptr\"` — synthesizes `[:ptr <inner-tk>]` with
     `:cxc-c-type` metadata so type-kw->c-type recovers `<T> *`. Only
     valid in FFI context; ordinary field storage would need its own
     landing.
   Throws fail-nyi on unrecognized shapes with a targeted message."
  [ty-node ctx site]
  (case (:node ty-node)
    :type-ref
    (cxc-type->type-kw (:name ty-node) ctx site)
    :type-of
    (case (:outer ty-node)
      "Ptr"
      (let [inner-c (cxc-type->c (:inner ty-node) ctx)
            inner-tk (foreign-type-node->tk (:inner ty-node) ctx site)]
        (with-meta [:ptr inner-tk] {:cxc-c-type (str inner-c " *")}))
      (fail-nyi! (str "FL-7: `" (:outer ty-node) " of ...` unsupported in "
                      "foreign signature position (only `Ptr of T` at v1.0)")
                 site))
    ;; 2026-09-04 — `T!` at FFI position (either user-written or auto-
    ;; wrapped by parse's `wrap-ffi-primitives-nonnil`). Unwrap and
    ;; recurse; `T!` at boundary opts out of sentinel-lifting, so the
    ;; type-kw is the plain inner. The `!` semantics matter at the cxc
    ;; call site (return isn't wrapped in nil-propagation), not at
    ;; FFI-signature inference.
    :type-nonnil
    (foreign-type-node->tk (:inner ty-node) ctx site)
    (fail-nyi! (str "FL-3: unknown foreign type-node kind " (:node ty-node))
               site)))

(defn- foreign-ref-return-type
  "FL-3 (2026-09-02) — infer the return type of a `:foreign-ref` symbol
   when it's the callee of a `:call`. Two signature shapes:
   - bare `:type-ref` (`symbol \"foo\" -> Int`) — interpreted as zero-arg
     function returning that type
   - `:foreign-fn-type` (`symbol \"foo\" -> (A, B) -> C`) — return is `:return`
   FL-7: `Ptr of T` return types produce `[:ptr T]` type-kw."
  [foreign-ref ctx]
  (let [sig (:signature foreign-ref)]
    (case (:node sig)
      :type-ref      (foreign-type-node->tk sig ctx foreign-ref)
      :type-of       (foreign-type-node->tk sig ctx foreign-ref)
      :foreign-fn-type
      (foreign-type-node->tk (:return sig) ctx foreign-ref)
      (fail-nyi! (str "FL-3: unknown foreign signature kind " (:node sig))
                 foreign-ref))))

(defn- foreign-signature-arg-types
  "FL-6/FL-10 (2026-09-02) — return the vector of arg type-nodes from a
   foreign signature. Handles:
   - bare `:type-ref` — zero-arg (returns []); signature is treated as
     `-> RetType`
   - `:foreign-fn-type` with `:args :type-tuple` — anonymous multi-arg
     (returns each type in `:types`)
   - `:foreign-fn-type` with `:args :type-named-tuple` — FL-10 named
     multi-arg (returns each field's `:type`; names are documentation-
     only at v1.0, discarded here)
   - `:foreign-fn-type` with any other `:args` node — single-arg
     (returns [that-node])"
  [sig]
  (case (:node sig)
    :type-ref []
    :foreign-fn-type
    (let [args-node (:args sig)]
      (case (:node args-node)
        :type-tuple       (vec (:types args-node))
        :type-named-tuple (mapv :type (:fields args-node))
        [args-node]))
    []))

(defn- check-foreign-call-arity!
  "hickey-cycle-274 (2026-11-20) — one checked ABI seam for foreign calls.

   Before this, three call-lowering paths (direct `plugin.get(SYM)(args)`,
   `:foreign-selector-call`, `:foreign-class-selector-call`) each ran
   `(mapv ... (range (count (:args node))) (:args node))` with
   `(nth arg-tys i nil)` to pull the signature-expected type. Excess args
   passed `nil` to `marshal-foreign-arg`, which coerced them through
   without conversion — a zero-arg signature accepted one argument in a
   direct probe. The nil-slot pattern is the band-aid; the seam is the
   arity contract that each site was individually ignoring.

   Checked here: `(count args)` must equal `(count arg-tys)`. No variadic
   foreign signatures exist at v1.0 (see `foreign-signature-arg-types`),
   so a fixed equality is the whole rule."
  [arg-tys args node call-form-name sym]
  (let [expected (count arg-tys)
        actual   (count args)]
    (when-not (= expected actual)
      (fail-user!
        (str call-form-name " `" sym "`: foreign signature declares "
             expected " arg" (when (not= expected 1) "s")
             ", call passes " actual ". Foreign signatures are fixed-arity "
             "at v1.0 (no variadic ABI); add or remove args to match.")
        node))))

(def ^:private foreign-symbol-headers
  "FL-18 (2026-09-02) — per-symbol header include map. A foreign
   symbol referenced anywhere in the program that appears here causes
   the mapped header to be added to the file's `#import` set. Kept
   deliberately narrow: covers only foreign symbols known to require
   a header outside cxc's default include set (`<Foundation/…>`,
   `<objc/message.h>`, `<stdio.h>`, `<stdlib.h>`, `<string.h>`,
   `<libkern/OSByteOrder.h>`, `<execinfo.h>`).

   Emitting extern declarations from plugin manifest signatures is
   NOT viable at v1.0 — cxc's type-kw surface can't express libc's
   `int` (Int64 vs int32_t) or non-const `char *` (only CString =
   `const char *`), so machine-generated externs conflict with
   stdlib prototypes. Users instead route through the plugin marker
   as usual; the compiler augments includes for symbols outside the
   default coverage. Grows as new plugin drafts land."
  {"_NSGetArgv" "<crt_externs.h>"
   "_NSGetArgc" "<crt_externs.h>"})

(def ^:private extern-skip-libraries
  "2026-09-28. Libraries whose symbols are already prototyped by the
   base include set (Foundation transitively pulls in `<stdio.h>` /
   `<stdlib.h>` / `<string.h>` / `<pthread.h>` / `<math.h>` on macOS).
   Emitting our own `extern` for a symbol declared by these headers
   would either duplicate the declaration or, worse, disagree on
   return type (cxc's `Int` is `int64_t`; libc's `int` is `int32_t`).

   Foreign symbols from OTHER libraries — user plugins, third-party
   dylibs — get externs emitted from the manifest signature so the
   emitted .m compiles without `-Wno-implicit-function-declaration`."
  #{"libc" "libSystem" "libpthread" "libm"})

(defn- foreign-signature-c-type
  "Return the C type string for a foreign-signature type node, or nil
   when the node isn't a plain primitive/CString we can extern safely.
   `Ptr of T` and other wrapper types are conservatively skipped —
   they'd need explicit extern-boundary handling. `T!` (type-nonnil)
   wrappers are unwrapped — non-nil-ness is a source-level annotation,
   not a C-level type distinction."
  [ty-node]
  (let [inner (if (and (map? ty-node) (= :type-nonnil (:node ty-node)))
                (:inner ty-node)
                ty-node)]
    (when (and (map? inner) (= :type-ref (:node inner)))
      (primitive-c-type (:name inner)))))

(defn- foreign-ref->extern-decl
  "Format a `extern <ret> <sym>(<params>);` declaration for a foreign
   symbol, or nil if the signature has any unprintable type. Emitted
   at the top of the .m so the plugin's FFI call sites compile without
   `-Wno-implicit-function-declaration`."
  [foreign-ref]
  (let [sig     (:signature foreign-ref)
        ret-ty  (case (:node sig)
                  :type-ref        sig
                  :type-of         sig
                  :foreign-fn-type (:return sig)
                  nil)
        arg-tys (foreign-signature-arg-types sig)
        ret-c   (foreign-signature-c-type ret-ty)
        arg-cs  (mapv foreign-signature-c-type arg-tys)]
    (when (and ret-c (every? some? arg-cs))
      (str "extern " ret-c " " (:symbol foreign-ref)
           "("
           (if (empty? arg-cs) "void" (clojure.string/join ", " arg-cs))
           ");"))))

(defn- collect-foreign-refs
  "Walk `nodes` (arbitrary nested map/vector tree) and return a vec of
   unique `:foreign-ref` nodes, dedup by (library, symbol) — first
   encountered wins."
  [nodes]
  (->> (tree-nodes nodes)
       (filter #(and (map? %)
                     (= :foreign-ref (:node %))
                     (:library %) (:symbol %)))
       (reduce (fn [[seen out] n]
                 (let [k [(:library n) (:symbol n)]]
                   (if (contains? seen k)
                     [seen out]
                     [(conj seen k) (conj out n)])))
               [#{} []])
       second))

(defn- collect-foreign-externs
  "Collect extern declarations for every non-system foreign symbol
   referenced in `top-nodes`. Symbols whose library is in
   `extern-skip-libraries` (already prototyped by base includes) get
   skipped. Symbols whose signature isn't purely primitive+CString
   get skipped too (they'd need a marshal shim to extern safely)."
  [top-nodes]
  (->> (collect-foreign-refs top-nodes)
       (remove #(contains? extern-skip-libraries (:library %)))
       (keep foreign-ref->extern-decl)
       vec))

(defn- extra-includes-for-foreign-symbols
  "FL-18 (2026-09-02) — return the additional header include strings
   required by any foreign symbols referenced in `top-nodes`. Consults
   `foreign-symbol-headers`; symbols not in the map contribute nothing
   (assumed covered by the default include set)."
  [top-nodes]
  (into #{}
        (keep #(get foreign-symbol-headers (:symbol %)))
        (collect-foreign-refs top-nodes)))

(defn- foreign-arg-needs-cstring-marshal?
  "FL-6 (2026-09-02) — true when a foreign signature arg position expects
   a C-string / byte-buffer at the boundary. Recognized targets:
   - `String` — libc-style `const char *` parameters (puts, getenv key, etc.)
   - `CString` — explicit `const char *` (FL-8 distinct primitive)
   - `Ptr of Byte` / `Ptr of Char` — byte-buffer parameters (write, read).
     A string literal at such a slot is auto-marshaled via [UTF8String];
     for genuine binary buffers, callers construct a Ptr explicitly.
   Matches the bare `:type-ref` shape and `:type-of \"Ptr\"` with a
   byte-typed inner; other wrappers pass through as no-marshal."
  [ty-node]
  (or
    (and (map? ty-node)
         (= :type-ref (:node ty-node))
         (contains? #{"String" "CString"} (:name ty-node)))
    (and (map? ty-node)
         (= :type-of (:node ty-node))
         (= "Ptr" (:outer ty-node))
         (= :type-ref (get-in ty-node [:inner :node]))
         (contains? #{"Byte" "Char" "UInt8" "Int8"}
                    (get-in ty-node [:inner :name])))))

(defn- marshal-foreign-arg
  "Given a lowered cxc arg expression and its C-signature type-node,
   wrap the expression with the appropriate marshaling for the C
   boundary. Currently only handles String → CString via `[expr
   UTF8String]`. Non-marshaled types pass through unchanged."
  [lowered-arg arg-ty-node]
  (if (foreign-arg-needs-cstring-marshal? arg-ty-node)
    {:node :objc-msg
     :recv lowered-arg
     :selector "UTF8String"
     :args []}
    lowered-arg))

(defn- validate-stackalloc-args
  "FL-16 (2026-09-02) — shared shape validator for the `stackalloc`
   intrinsic. Enforces: exactly 2 args; first is a bare type identifier
   naming a primitive; second is a positive `:lit-int`. Returns
   `{:type-name STR :n INT :inner-tk :tk :inner-c \"c-type\"}` on
   success; throws `fail-user!` with the specific violation otherwise.
   Called from both `infer-type` (so the diagnostic fires at
   type-check time regardless of downstream consumers) and
   `lower-expr` (so the emit closure gets the same guarantees)."
  [call-node ctx]
  (let [args (:args call-node)]
    (when-not (= 2 (count args))
      (fail-user! (str "stackalloc expects 2 args (TYPE, N-literal), got "
                       (count args))
                  call-node))
    (let [[ty-arg n-arg] args]
      (when-not (= :ident (get-in ty-arg [:value :node]))
        (fail-user!
          (str "stackalloc first arg must be a bare type identifier "
               "(e.g. `Int32`); got "
               (pr-str (get-in ty-arg [:value :node])))
          call-node))
      (when-not (= :lit-int (get-in n-arg [:value :node]))
        (fail-user!
          (str "stackalloc second arg must be a compile-time integer "
               "literal (fixed array length); got "
               (pr-str (get-in n-arg [:value :node])))
          call-node))
      (let [type-name (get-in ty-arg [:value :name])
            n         (get-in n-arg [:value :value])]
        (when-not (and (integer? n) (pos? n))
          (fail-user!
            (str "stackalloc length must be a positive integer, got "
                 (pr-str n))
            call-node))
        {:type-name type-name
         :n         n
         :inner-tk  (cxc-type->type-kw type-name ctx call-node)
         :inner-c   (cxc-type->c {:node :type-ref :name type-name} ctx)}))))

(defn- infer-call-type
  [{:keys [callee] :as node} ctx]
  (case (:node callee)
    :foreign-ref
    ;; FL-3 (2026-09-02) — call of a resolved foreign symbol. Infer
    ;; from the parsed foreign signature.
    (foreign-ref-return-type callee ctx)

    :ident
    (let [nm (:name callee)]
      (cond
        (contains? (:record-env ctx) nm) {:record nm}
        (contains? (:atom-env   ctx) nm) {:atom nm}
        (= "print" nm)                   :void
        ;; F31/F35 Landing 2 — panic halts the process. Type-wise it
        ;; never returns; the closest cxc type is :void (return-position
        ;; use is illegal but not currently type-checked).
        (= "panic" nm)                   :void
        (= "clamp" nm)                   ;; polymorphic on first arg
        (let [args (:args node)
              _    (when-not (= 3 (count args))
                     (fail-user! (str "clamp expects 3 args (x, lo, hi), got "
                                      (count args))
                                 node))
              x-ty (infer-type (:value (first args)) ctx)]
          (when-not (numeric-family? x-ty)
            (fail-user! (str "clamp arg must be numeric; got " (pr-str x-ty))
                        node))
          x-ty)
        ;; hickey-cycle-298 — `range(n: Int) :- List of Int` and
        ;; `range(start: Int, end: Int) :- List of Int` intrinsic.
        ;; Materializes `[0, n)` (1-arg) or `[start, end)` (2-arg) as
        ;; a `_Cxc_ListOfInt *` at the call site. Collapses hand-
        ;; literal `[0, 1, 2, ..., n-1]` shapes and the five-aliased
        ;; `row_at`/`render` patterns in game-of-life. The co-synth
        ;; trigger in `list-instantiations-from-atom-env` ensures
        ;; `_Cxc_ListOfInt` is live whenever a `range(...)` call
        ;; appears anywhere in the source.
        (= "range" nm)
        (let [args (:args node)
              _    (when-not (or (= 1 (count args)) (= 2 (count args)))
                     (fail-user! (str "range expects 1 or 2 args "
                                      "(end: Int) or (start:, end:), got "
                                      (count args))
                                 node))
              tys  (mapv #(infer-type (:value %) ctx) args)]
          (doseq [t tys]
            (when-not (= :int t)
              (fail-user! (str "range args must be Int, got "
                               (pr-str t))
                          node)))
          {:atom "_Cxc_ListOfInt"})
        ;; FL-16 (2026-09-02) — `stackalloc(TYPE_IDENT, N_LIT) -> Ptr
        ;; of TYPE`. First arg is a bare identifier naming a primitive
        ;; type; second is a compile-time integer literal. Returns
        ;; `Ptr of T` (type-kw `[:ptr <inner-tk>]`) so `.deref()` /
        ;; `.at(i)` from FL-15 work on the result, and so FL-6 marshal
        ;; treats the value as a T* at foreign call sites (`pipe(fds)`
        ;; etc.). The array's lifetime is the enclosing block — writes
        ;; that must outlive the block are the caller's responsibility.
        ;;
        ;; Full shape validation (type ident + int literal + positive
        ;; length) runs here so the actionable diagnostic fires even
        ;; when the caller wraps the result (`print(stackalloc(...))`
        ;; would otherwise reach `print`'s NYI for `[:ptr T]` first).
        (= "stackalloc" nm)
        (let [{:keys [inner-tk inner-c]} (validate-stackalloc-args node ctx)]
          (with-meta [:ptr inner-tk] {:cxc-c-type (str inner-c " *")}))
        (ffi-builtin? nm)                (:return-kw (get ffi-builtins nm))
        ;; Layer 6 Step 12 — bare call on a Block-typed self-field.
        ;; `cb()` where cb is `data: cb: Block` in the enclosing atom
        ;; invokes the stored block. MVP is zero-arg void-return only,
        ;; so return :void.
        (and (get-in ctx [:self-fields nm])
             (= "Block" (:cxc-ty (get-in ctx [:self-fields nm]))))
        :void
        ;; hickey-cycle-310 Phase 1 — bare obs(args) in expression position
        ;; resolves to self.obs(args) when the name names an observable on
        ;; the enclosing self-scope and nothing in the local scope shadows
        ;; it. Steps 1-3 of the memo's resolution order (locals, params,
        ;; `use`d caps) all live in `:locals`; checking here is enough to
        ;; let them win. The ident-callee is rewritten to a `:dot` on self
        ;; and the node re-runs through `infer-method-call-type`, which
        ;; already handles record / atom observable dispatch.
        (and (not (contains? (:locals ctx) nm))
             (self-field-ns/self-observation-info nm ctx))
        (infer-method-call-type
         (assoc node :callee {:node :dot
                              :target {:node :self}
                              :field nm})
         ctx)
        :else (fail-user! (str "call to `" nm "`") node)))
    :dot   (if-let [enum-payload (enum-payload-call? node ctx)]
             {:enum (:name enum-payload)}
             (if-let [record-from (record-from-bytes-call? node ctx)]
               ;; F37 L6 — result is the per-record decode-outcome
               ;; struct. No cxc surface type today; downstream code
               ;; can only pattern-match via the .converted / .invalid
               ;; C-level accessors. Marker keyword lets infer-type
               ;; callers know this is a "decode outcome" without
               ;; committing to a cxc-visible type surface.
               {:decode-outcome (:name record-from)}
               (infer-method-call-type node ctx)))
    (fail-nyi! (str "call with non-ident/non-dot callee " (:node callee)) node)))

(defn- assert-not-optional-guard!
  "F39 L5b-ii-c (Sub-I) — reject an Optional-typed non-Bool expression
   in a boolean guard position (arm-head `|:`, dispatch `if`, `while`
   cond, etc). Non-Bool nil-punning stops at control-flow: the user
   must terminate the Optional with `?? default` or `!= nil`.

   2026-09-04 Path 1 slice 5 — Optional<Bool> in control-flow is
   allowed and unwrapped as `.present && .value` at emit (nil-Bool
   degrades to false); only Optional<Int> / <Float> / etc. still
   trip this guard because their truthiness would be ambiguous."
  [guard-expr guard-tk site node]
  (when (and (optional-tk? guard-tk)
             (not= :bool (unwrap-tk guard-tk)))
    (fail-compile!
     :cxc-f39-optional-in-control-flow
     (str "F39 L5b-ii-c: " site " expects a Bool but got an Optional value. "
          "Nil-punning stops at control-flow — terminate the Optional first: "
          "either `<expr> ?? <default>` to coalesce or `<expr> != nil` to test "
          "presence. See spec §3.6.1.")
     (or node guard-expr))))

(defn- optional-bool-guard?
  "2026-09-04 Path 1 slice 5 — true when a control-flow guard is
   envelope-typed Bool. Callers stamp `:cond-envelope? true` on the
   produced :c-while / :c-if-chain / :c-ternary / :c-if-chain-branch
   node so emit switches from `(cond > 0)` sentinel wrap to
   `(cond.present && cond.value)` envelope unwrap."
  [tk]
  (and (optional-tk? tk) (= :bool (unwrap-tk tk))))

(defn- wrap-field-tk
  "F39 L5b-ii-c — when the field's storage is Optional-boxed
   (`:optional? true`), wrap the raw inner type-kw in
   `[:optional inner]` so downstream inference/lowering knows the
   read yields an Optional value. Dead until Sub-P flips
   `fields-from-data-section` to set the flag; currently `:optional?`
   is always false and this returns `tk` unchanged."
  [field tk]
  (if (:optional? field) [:optional tk] tk))

(defn- infer-raw-observation-return
  "hickey-cycle-255 (2026-11-13) — compute a peer-observation's return
   type from its raw body when `infer-observables-in-{record,atom}-env`
   has not yet filled in `:type-kw`. One construction for both record
   and atom owners: fresh self-fields from the owner, obs's own params
   lifted via `envelope-lifted-param-locals`, and `self` bound to the
   owner's type-kw. Caller locals are dropped — the referenced
   observation sits in its own declaration scope, not the caller's.
   Bare field names in the body are rewritten to `self.<name>` (same
   rewrite the record-env inference pass applies at line ~9778), so
   call sites like `items.at(0)` in Foo resolve against Foo's fields
   rather than a caller's local named `items`.

   Cycle detection: `[owner obs-name]` is threaded through
   `:infer-stack` on ctx; a self-referential observation
   (`again :- self.again`) short-circuits to nil instead of recursing
   past the stack. nil propagates up to the outer dot's non-aggregate
   diagnostic, same as a fully-missing member — a cycle can never
   produce a concrete type here."
  [{:keys [kind owner env-kw]} ctx obs-node]
  (let [stack-key   [owner (:name obs-node)]
        infer-stack (or (:infer-stack ctx) #{})]
    (when-not (contains? infer-stack stack-key)
      (let [owner-fields (into {} (map (juxt :name identity)
                                       (get-in ctx [env-kw owner :fields])))
            field-names  (set (keys owner-fields))
            param-names  (set (map :name (:params obs-node)))
            bare-ctx     (select-keys ctx [:record-env :atom-env :enum-env
                                           :module-map :named-tuple-env
                                           :symbol-table])
            param-locals (envelope-lifted-param-locals (:params obs-node)
                                                       bare-ctx)
            obs-ctx      (assoc bare-ctx
                                :self-fields owner-fields
                                :locals (assoc param-locals
                                               "self" {kind owner})
                                :infer-stack (conj infer-stack stack-key))
            rewritten    (rewrite-self-field-refs (:expr obs-node)
                                                  field-names param-names)]
        (infer-type rewritten obs-ctx)))))

(defn- field-type-for-aggregate-owner
  "hickey-cycle-255 (2026-11-13) — one lookup for record and atom
   owners. Env-kw selects the environment; `kind` goes on the
   emitted type-kw. Resolution order: concrete field, typed
   observation, raw observation inferred via
   `infer-raw-observation-return`."
  [{:keys [kind owner env-kw] :as owner-spec} ctx field-name node]
  (let [info (get-in ctx [env-kw owner])
        f    (get-in info [:field-index field-name])
        o    (get-in info [:observable-index field-name])
        raw  (some #(when (= field-name (:name %)) %) (:observables info))
        label (name kind)]
    (cond
      f (wrap-field-tk f (cxc-type->type-kw (:cxc-ty f) ctx node))
      (and o (:type-kw o)) (:type-kw o)
      raw (or (infer-raw-observation-return owner-spec ctx raw)
              (fail-user! (str "observation `" owner "." field-name
                               "` cannot type-check inside a cross-"
                               label " dot chain (cycle or unresolved "
                               "upstream type)")
                          node))
      :else
      (fail-user! (str "field/observable `" field-name "` on "
                       label " `" owner "`")
                  node))))

(defn- field-type-for-owner [owner-ty ctx field-name node]
  (cond
    ;; hickey-cycle-309 Phase 1 — bare `.is_nil` predicate on a nullable
    ;; receiver. The memo recommends the no-parens zero-arg observation
    ;; form; mirror the atom/record zero-arg obs convention here so a
    ;; standalone `x.is_nil` in a guard or observation body types as
    ;; :bool without a trailing `()`. Parenthesised `x.is_nil()` is the
    ;; call path and is handled at `infer-method-call-type` /
    ;; `lower-method-call`.
    (and (= "is_nil" field-name)
         (or (optional-tk? owner-ty)
             (reference-tk? owner-ty)))
    :bool

    ;; hickey-cycle-309 Phase 1 — `.is_nil` on a non-nullable receiver
    ;; (`T!`, raw primitive). The predicate is a type-level tautology
    ;; (always false), almost certainly a mistake in user source. Fire
    ;; a targeted diagnostic naming the predicate rather than falling
    ;; through to the opaque "field access on non-aggregate type"
    ;; message.
    (= "is_nil" field-name)
    (fail-user!
     (str "hickey-cycle-309 Phase 1: `.is_nil` applies only to nullable "
          "values. `" (pr-str owner-ty) "` is non-nullable at the type "
          "level (declared as `T!` or a raw primitive — see memory "
          "`corvid-nullability-rule`). Drop the `.is_nil` check, or "
          "widen the declaration to bare-`T` nullable.")
     node)

    ;; F39 L5b-ii-c — dot on Optional<Record>. Inner field type wraps
    ;; in Optional (nil-punning propagation). Recurse with the inner
    ;; record type; outer wrap always yields Optional regardless of
    ;; whether the inner field was itself Optional (nil-flow).
    ;;
    ;; 2026-09-24 — same rule for Optional<Atom>: field / observable
    ;; access on an atom that arrived through a nullable slot (`List of
    ;; Atom`.at(i), a nullable field) propagates Optional through. The
    ;; user code shape is `self.some_parametric_obs(x).field` where the
    ;; parametric obs returns an atom envelope; without this the dot-
    ;; access hits the non-aggregate branch and fails.
    (and (vector? owner-ty) (= :optional (first owner-ty))
         (let [inner (second owner-ty)]
           (and (map? inner) (or (:record inner) (:atom inner)))))
    (let [inner-ty (second owner-ty)
          inner-tk (field-type-for-owner inner-ty ctx field-name node)]
      [:optional (unwrap-tk inner-tk)])

    ;; F37b L1 — `Bytes` inspection surface. `.length` returns Int
    ;; (grapheme/element-count convention, matches List/String;
    ;; §3.10.10 uses UInt32 for the wire-length prefix but user-
    ;; facing `.length` is a count). NSMutableData exposes a
    ;; readonly `length` property → ObjC property syntax on the
    ;; emit side lowers as `[bytes length]` unchanged; only the
    ;; type-inference plumbing needs to learn the shape.
    (= :bytes owner-ty)
    (case field-name
      "length" :int
      (fail-user! (str "field `" field-name "` on Bytes — only `.length` "
                      "ships in F37b L1 (spec §3.10.10). Slice/at/builder "
                      "methods follow when a use case forces them.")
                 node))

    ;; F15 L2.c.iii.c.ε.β.γ (2026-08-24) — `.field` access on a value
    ;; whose type-kw is `{:named-tuple <mangled>}`. Consult the
    ;; `:named-tuple-env` threaded into ctx (ε.β.β), look up the field's
    ;; declared type via `named-tuple/field-type`, then translate to the
    ;; ambient type-kw vocabulary via `cxc-type->type-kw`. Nullability
    ;; is expressed at the mangling level (`Nn_` prefix on non-nil
    ;; primitives), so wrap-field-tk isn't needed — the type-kw
    ;; already carries the family. Nested named-tuple field types
    ;; recurse: the nested shape's mangled name maps to
    ;; `{:named-tuple <nested-mangled>}` via cxc-type->type-kw's γ.α
    ;; prefix-recognition branch. Missing shape (mangled not in env)
    ;; or missing field (field not on shape) both fail with a targeted
    ;; diagnostic pointing at the mangled name — same discipline as
    ;; the record-side "unknown field" case below.
    (and (map? owner-ty) (:named-tuple owner-ty))
    (let [mangled (:named-tuple owner-ty)
          shape   (get (:named-tuple-env ctx) mangled)
          type-node (when shape
                      (named-tuple/field-type (:named-tuple-env ctx)
                                              mangled field-name))]
      (cond
        (nil? shape)
        (fail-nyi! (str "named-tuple shape `" mangled "` not found in "
                        ":named-tuple-env — should have been registered "
                        "during lowering via collect-shapes")
                   node)

        (nil? type-node)
        (fail-user! (str "field `" field-name "` not present on named "
                        "tuple `" mangled "` (available: "
                        (str/join ", " (map :name (:fields shape))) ")")
                   node)

        :else
        (ty-node->type-kw type-node ctx node)))

    (and (map? owner-ty) (:record owner-ty))
    (field-type-for-aggregate-owner
     {:kind :record :owner (:record owner-ty)
      :env-kw :record-env} ctx field-name node)

    (and (map? owner-ty) (:atom owner-ty))
    (field-type-for-aggregate-owner
     {:kind :atom :owner (:atom owner-ty)
      :env-kw :atom-env} ctx field-name node)

    ;; 2026-10-22 — String is a reference type with no user-visible
    ;; field surface; `s.length` reads as if it were a field, which
    ;; it isn't — the surface is `s.length()` method dispatch.
    ;; Point at the method shape explicitly instead of the opaque
    ;; "non-aggregate" fail-through. mapgen (micro-rts-roguelite)
    ;; 2026-10-21 flagged the gap. TYP-010.
    (= :string owner-ty)
    (fail-user! (str "`" field-name "` is not a field on String. "
                     "String has no field surface at v1.0 — the "
                     "corresponding method is `s." field-name "()`. "
                     "List and Args expose `count` as an observation "
                     "(`xs.count`), String exposes length as a method "
                     "(`s.length()`); the two shapes don't share a "
                     "spelling. [TYP-010]")
                node)

    :else
    (fail-user! "field access on non-aggregate type" node)))

;; M1c — enum-case-access? moved to cxc.lower.call-shape.

(defn- infer-type [node ctx]
  (case (:node node)
    :lit-string :string
    :lit-int    :int
    :lit-float  :float
    :lit-bool   :bool
    :lit-nil    :nil
    :lambda     (if (empty? (:params node))
                  ;; Layer 6 Step 12 — zero-arg lambda's type is :block.
                  ;; MVP restricts to void-return, so no signature to
                  ;; encode beyond the marker. lower-expr :lambda
                  ;; handles the actual block-literal emit.
                  :block
                  (fail-nyi! (str "lambda expression with " (count (:params node))
                                  " params — needs a consumer to invoke "
                                  "through (Layer 5 collection methods "
                                  "`.map`/`.for_each`; will lower to ObjC "
                                  "blocks)")
                             node))
    :self       (or (get (:locals ctx) "self")
                    (fail-user! "type-of `self` outside a method body" node))
    :ident      (or
                 ;; F49 pre-store invariant substitution — when
                 ;; `:field-substitutions` maps this ident to a
                 ;; pre-lowered scalar (a ctor-param or default expr),
                 ;; the observable type is the SCALAR's inner type, NOT
                 ;; the field's Optional storage. Otherwise binop
                 ;; dispatch (Sub-C) sees Optional and emits `.value`
                 ;; access on a scalar temp. Ctor-param substitutions
                 ;; map to `{:node :name :sym p}` — look up param type
                 ;; in `:locals`.  Default substitutions are pre-lowered
                 ;; expressions — recursive infer produces the same
                 ;; scalar type since the default is scalar-source.
                 (when-let [sub (get (:field-substitutions ctx) (:name node))]
                   (cond
                     (= :name (:node sub))
                     (get (:locals ctx) (:sym sub))
                     (= :int (:node sub))    :int
                     (= :float (:node sub))  :float
                     :else                    nil))
                 (get (:locals ctx) (:name node))
                 (when-let [f (get (:self-fields ctx) (:name node))]
                   ;; F39 L5b-ii-c — self-field ident reads Optional
                   ;; storage as `[:optional inner]`. Observables carry
                   ;; :type-kw directly (already Optional-aware if
                   ;; their body reads an Optional field via Sub-A).
                   (or (:type-kw f)
                       ;; 2026-09-24 — an observation whose body deferred
                       ;; on pass 1 has :type-kw nil and no :cxc-ty (obs
                       ;; entries never carry :cxc-ty). If a later obs
                       ;; on the same atom reads it via ident, we used to
                       ;; NPE inside cxc-type->type-kw. Throw a defer-
                       ;; classifiable error instead so pass 1 can swallow
                       ;; it (via `try-infer-observation-body`) and pass 2
                       ;; retries with the fully-typed obs known.
                       (when (nil? (:cxc-ty f))
                         (fail-user!
                          (str "observation-body-deferred: self-observation `"
                               (:name node) "` was not typed yet in this pass")
                          node))
                       (wrap-field-tk
                        f
                        (cxc-type->type-kw (:cxc-ty f) ctx node))))
                 (fail-nyi! (str "type-of identifier `" (:name node)
                                 "` (no local-binding env yet)")
                            node))
    :binop      (infer-binop-type node ctx)
    ;; F39 L5b-ii-c — chained-cmp propagates Optional when any operand
    ;; is Optional (Sub-B/F rule mirrored on the type-side).
    :chained-cmp (let [op-tks (mapv #(infer-type % ctx) (:operands node))]
                   (if (some optional-tk? op-tks) [:optional :bool] :bool))
    :neg        (let [t     (infer-type (:expr node) ctx)
                      opt?  (optional-tk? t)
                      inner (unwrap-tk t)]
                  (cond
                    (numeric-family? inner)
                    (if opt? [:optional inner] inner)
                    :else
                    (fail-user! (str "unary minus on non-numeric type "
                                     (pr-str t))
                                node)))
    :not        (let [t (infer-type (:expr node) ctx)]
                  (if (optional-tk? t) [:optional :bool] :bool))
    :call       (infer-call-type node ctx)
    :dot        (if-let [enum-case (enum-case-access? node ctx)]
                  {:enum (:name enum-case)}
                  (field-type-for-owner (infer-type (:target node) ctx)
                                        ctx (:field node) node))
    ;; F19 L2 — subscript index access. String[i] returns Int (Unicode
    ;; codepoint from `-characterAtIndex:`, cast to int64_t at emit).
    ;; List of T / Map / Set indexing tangles with F42/F43 container
    ;; infrastructure (element unboxing, key-type validation, spec-
    ;; undefined bounds behavior) — defer to a follow-on that coordinates
    ;; with those landings. Bounds behavior for String[i] matches
    ;; NSString: NSRangeException on OOB, caught by F48's `@try/@catch`
    ;; transition wrapper.
    :subscript  (let [target-ty (infer-type (:target node) ctx)]
                  (cond
                    (= target-ty :string) :int
                    :else
                    (fail-user! (str "subscript `expr[i]` on target of type "
                                    (pr-str target-ty)
                                    " — F19 L2 handles `String[i]` only. "
                                    "List / Map indexing waits on F42 "
                                    "(from_literal) + F43 (container-as-"
                                    "atom); use `.get`/`.contains` for now.")
                               node)))
    ;; K5 L1 — `if` at expression position. Both branches unify to a
    ;; common type; L1 takes the then-branch's type as the block type
    ;; F18 L2 — `do:` at expression position. Value = last statement's
    ;; expression value; if the final statement is not an :expr-stmt
    ;; (bare let, void call), block has type :void (Unit). Empty body
    ;; is also :void per open-Q3 ratified decision. `let`-bindings
    ;; introduced earlier in the block are visible when inferring the
    ;; final expression's type — thread ctx through the stmts.
    :do-block-expr
    (let [stmts   (:stmts node)
          [final-ctx final-stmt]
          (reduce (fn [[c _last] s]
                    (case (:node s)
                      :let-stmt
                      (let [ann     (:type s)
                            ann-kw  (when ann (ty-node->type-kw ann c ann))
                            tk      (or ann-kw (infer-type (:expr s) c))]
                        [(update c :locals assoc (:name s) tk) s])
                      :alias-stmt
                      (let [tk (infer-type (:expr s) c)]
                        [(update c :locals assoc (:name s) tk) s])
                      [c s]))
                  [ctx nil] stmts)]
      (cond
        (nil? final-stmt)              :void
        (= :expr-stmt (:node final-stmt)) (infer-type (:expr final-stmt) final-ctx)
        :else                           :void))
    :foreign-ref
    ;; FL-3 (2026-09-02) — bare `:foreign-ref` in expression position
    ;; (not as a call callee). Would need function-pointer typing on the
    ;; storage slot; deferred until a fixture requires it. Diagnostic
    ;; points at the immediate call-form workaround.
    (fail-nyi!
      (str "FL-3: `plugin.get(\"" (:symbol node) "\")` used as a value "
           "(not immediately called). MVP FFI lowering only supports the "
           "call form `plugin.get(\"" (:symbol node) "\")(args...)`; "
           "storing the resolved symbol as a function pointer waits on a "
           "follow-on landing.")
      node)
    ;; FL-13 (2026-09-02) — resolved instance-selector call. The
    ;; signature's return type drives inference; FL-12's `Any`
    ;; substitution has already collapsed ObjC-typed slots to `id`.
    :foreign-selector-call
    (foreign-type-node->tk (:return (:signature node)) ctx node)
    ;; FL-14 (2026-09-02) — resolved class-selector call. Same
    ;; return-type inference as instance-selectors; only the emit
    ;; form differs (`[ClassName sel:args]` vs `[recv sel:args]`).
    :foreign-class-selector-call
    (foreign-type-node->tk (:return (:signature node)) ctx node)
    ;; 2026-09-03 — `||: <guard>: <body>` chain in expression
    ;; position (R6 multi-arm-dispatch). All body arms must produce
    ;; the same type (checked at the C-ternary emit); infer-type
    ;; peeks at the FIRST arm's body as the representative type.
    ;; This unblocks composing `||:` inside larger expressions
    ;; (`"x " + (||: c: "y" ||: else: "z")`) — previously the
    ;; infer-type fallthrough NYI-erred at any concat / method-call
    ;; site that carried a `||:` sub-expression.
    :multi-arm-dispatch
    ;; 2026-11-15 — prefer the first non-`raise` arm's body type.
    ;; `raise T(...)` types as `:any` (`id`-shaped) per the next
    ;; case here; if the first arm happens to raise, picking it as
    ;; the whole dispatch's type widens the join to `:any` and
    ;; downstream sites that need the concrete peer-arm type
    ;; (observable-return's `__cxc_ov` wrapper, ARC conditional-arm
    ;; compatibility) collapse to `id`. Scan for the first
    ;; non-raise arm instead; fall back to arm 0 if every arm is a
    ;; `raise`, matching the pre-fix behaviour for
    ;; raise-everywhere bodies (which are already stmt-emitted).
    ;; 2026-11-17 — the skip must walk recursively through nested
    ;; `:multi-arm-dispatch` arm bodies. A nested chain whose arms
    ;; ALL raise still types as `:any`; the outer scan must treat
    ;; such a nested arm as a raise-arm and keep looking for a real
    ;; value-arm. `always-raises?` captures the shape.
    (let [arms (:arms node)
          always-raises?
          (fn always-raises? [body-node]
            (case (:node body-node)
              :raise true
              :multi-arm-dispatch
              (every? (fn [a] (always-raises? (:body a)))
                      (:arms body-node))
              false))
          value-arm (some (fn [a]
                            (when-not (always-raises? (:body a)) a))
                          arms)]
      (infer-type (:body (or value-arm (first arms))) ctx))

    ;; 2d-iii (2026-09-02) — `raise T(args)` never returns; type it as
    ;; `:any` (id-shaped) so it composes into any expression position.
    ;; The stmt-expr emit ends in `((id)nil)` which the C compiler
    ;; accepts as `id` — @throw guarantees the trailing dead code is
    ;; unreachable. Ancillary `or-recovery` type-check special-cases
    ;; `:any` from a raise so `x or T(let r): raise Y(...)` doesn't
    ;; fail the arm-body compatibility check.
    :raise      :any
    :list
    (if (empty? (:items node))
      (fail-compile! :empty-list-no-element-type
        (str "Empty list literal `[]` in expression position has no element type. "
             "Corvid needs an element-type context for `[]`, and only field-default "
             "position (`xs: List of T = []`) supplies one. In a transition update "
             "(`xs => []`), a `let` RHS (`let ys: List of T = []`), or any other "
             "assignment position, the parser has no type to attach. "
             "Rewrite: use `<field>.empty()` to build a same-typed empty container "
             "(e.g. `xs => xs.empty()`; same for `m => m.empty()` on Map and "
             "`s => s.empty()` on Set).")
        node)
      (fail-nyi! "infer-type :list (non-empty) at this position" node))
    (fail-nyi! (str "infer-type " (:node node)) node)))

;; ---------------------------------------------------------------------------
;; Expression lowering (ctx-threaded)
;; ---------------------------------------------------------------------------

(declare lower-expr lower-stmt lower-body-stmts
         lower-list-literal-init lower-set-literal-init)

(defn- elaborate-cond
  "hickey-cycle-275 (2026-11-20) — one validated-boolean path for every
   single-expression control-flow cond site. Before this, three sites
   (`:while-stmt`, `||:` multi-arm dispatch per-arm cond, single-guard
   dispatch arm) each ran their own `assert-not-optional-guard!` +
   `optional-bool-guard?` pair; one site (`:if-stmt`) ran neither — a
   `Bool?` cond on `if` silently always-fired because the envelope
   struct coerces truthy in a C bool position.

   Returns `{:lo <lowered> :envelope? <bool>}`. Caller stamps the
   envelope flag on the produced emit node so emit switches from
   `(cond > 0)` sentinel wrap to `(cond.present && cond.value)`
   envelope unwrap.

   NOT used for the transition `|:` proposition reduce (lower.clj:7440)
   which combines multiple guards via `&&` and has its own envelope-
   flag aggregation — that's a different shape (vector reduce) and is
   out of scope for this cycle."
  [cond-node ctx site-label]
  (let [cond-tk (infer-type cond-node ctx)
        _       (assert-not-optional-guard! cond-node cond-tk
                                            site-label cond-node)]
    {:lo        (lower-expr cond-node ctx)
     :envelope? (optional-bool-guard? cond-tk)}))

(defn- lower-record-ctor
  [callee-node args ctx]
  (let [record-name (:name callee-node)
        rec        (env/decl-lookup ctx :record-env callee-node)
        _          (when-not rec
                     (fail-compile!
                      :cxc-f51-unresolved-name
                      (str "record `" record-name "` constructor call "
                           "resolved to no env entry — attribution hint "
                           "`:resolves-to " (pr-str (:resolves-to callee-node))
                           "` did not match a module declaring this name. "
                           "(F51 L3b(b.ii)-5d Batch 7 strict-lookup diagnostic.)")
                      callee-node))
        field-recs (:fields rec)
        field-idx  (by-name field-recs)
        params     (mapv (fn [f] {:name (:name f) :default (:default f)})
                         field-recs)
        resolved   (resolve-args-against-params
                    (str "record `" record-name "` constructor")
                    params args)
        ;; F39 L5b-ii-c (Sub-L) — auto-wrap ctor arg when the target
        ;; field's storage is Optional-boxed. Symmetric with Sub-K's
        ;; then-update wrap. Dead until Sub-P flips `:optional?`.
        wrap-value (fn [nm v]
                     (let [f-info (get field-idx nm)
                           list-lit? (and (map? v) (= :list (:node v))
                                          (field-is-list-of? f-info))
                           lo     (if list-lit?
                                    ;; Record ctor arg `xs: [e1, e2]` (or
                                    ;; `xs: []`) for a `List of T` field.
                                    ;; Same synthesis as atom-side field
                                    ;; default (`lower-list-literal-init`)
                                    ;; but returned as an expression value:
                                    ;; `[[_Cxc_ListOfT alloc]
                                    ;;   initWithElements:@[<boxed items>]]`.
                                    ;; Empty items = empty container.
                                    (let [elem (field-list-element-name f-info)]
                                      (:rhs (lower-list-literal-init
                                             f-info elem (:items v) ctx)))
                                    (lower-expr v ctx))]
                       (if (:optional? f-info)
                         (let [tk       (infer-type v ctx)
                               opt-c    (:c-type f-info)
                               already? (optional-tk? tk)
                               nil?*    (= :nil tk)]
                           (cond
                             already? lo
                             nil?*    {:node :struct-lit :type opt-c
                                       :fields [{:name "present"
                                                 :value {:node :int :value 0}}]}
                             :else    {:node :struct-lit :type opt-c
                                       :fields [{:name "present"
                                                 :value {:node :int :value 1}}
                                                {:name "value" :value lo}]}))
                         lo)))
        fields   (mapv (fn [{:keys [name value]}]
                         {:name name :value (wrap-value name value)})
                       resolved)]
    {:node :struct-lit :type (->c-safe record-name) :fields fields}))

(defn- lower-enum-payload-ctor
  "F16 L1 — lower `E.case(named args)` where `case` carries a payload.
   Emits a `:c-tagged-init` node the emitter renders as a designated-
   initializer compound literal:
     ((E){ .tag = E_Tag_case, .data.case = { .field = val, ... } })
   Named-only args per §3.7.1 (positional destructuring rejected in
   the payload declaration; call-site still accepts positional via
   `resolve-args-against-params`, matching record ctor discipline)."
  [enum-name call-node ctx]
  (let [case-nm  (:field (:callee call-node))
        en-info  (env/decl-lookup ctx :enum-env (:target (:callee call-node)))
        payload  (get-in en-info [:payload-index case-nm])
        params   (mapv (fn [f] {:name (:name f) :default (:default f)})
                       payload)
        resolved (resolve-args-against-params
                  (str "enum `" enum-name "." case-nm "` payload constructor")
                  params (:args call-node))
        fields   (mapv (fn [{:keys [name value]}]
                         {:name name :value (lower-expr value ctx)})
                       resolved)]
    {:node      :c-tagged-init
     :enum-name (->c-safe enum-name)
     :case-name case-nm
     :fields    fields}))

;; M1c — resolve-args-against-params moved to cxc.lower.args-resolve.

(defn- check-named-tuple-ctor-conformance!
  "F15 L2.d.ii.β (2026-08-24) — for each ctor param whose declared
   type is `:type-named-tuple`, check that the caller-supplied arg's
   value structurally conforms to the required shape per spec §3.4.
   Runs after `resolve-args-against-params` so defaults are folded in.

   Two accepted arg shapes today:
   - Record instance (`{:record N}` type-kw): look up the record's
     lowered fields (each carrying a raw `:type` node preserved by
     L2.d.ii.α) and run `structural-conforms?` against the required
     named tuple's `:fields`.
   - Same-shape named tuple (`{:named-tuple <mangled>}` type-kw):
     equivalence is C-level identity per D4 — same mangled name ⇒
     conforms; different ⇒ fails with a targeted diagnostic naming
     both mangled shapes.

   Skips params where the arg's type doesn't yet infer (nil type-kw)
   or is something other than a record / named-tuple — those either
   fail elsewhere (primitives at cxc-type->c) or are legal shapes not
   yet in L2.d.ii.β scope (atoms, enums). Extend as call-site
   patterns emerge."
  [atom-name ctor-params resolved ctx]
  (doseq [p ctor-params
          :when (= :type-named-tuple (get-in p [:type :node]))]
    (let [param-name (:name p)
          required   (:type p)
          arg-value  (some #(when (= param-name (:name %)) (:value %)) resolved)
          arg-tk     (when arg-value (infer-type arg-value ctx))]
      (cond
        (nil? arg-tk) nil

        (and (map? arg-tk) (:record arg-tk))
        (let [record-name  (:record arg-tk)
              value-fields (:fields (env/env-lookup ctx :record-env record-name))
              result       (named-tuple/structural-conforms?
                            value-fields (:fields required))]
          (when-not (:conforms result)
            (let [required-mangled (named-tuple/canonical-named-tuple-name required)
                  reason-msg (case (:reason result)
                               :missing-field
                               (str " missing field `" (:field result)
                                    "` (record has: "
                                    (str/join ", " (:available result)) ")")
                               :wrong-type
                               (str " field `" (:field result)
                                    "` type mismatch (expected "
                                    (pr-str (:expected result))
                                    ", got " (pr-str (:got result)) ")")
                               "")]
              (fail-user! (str "atom ctor `" atom-name "` param `"
                              param-name "`: record `" record-name
                              "` does not structurally conform to named tuple `"
                              required-mangled "` —" reason-msg
                              " (spec §3.4 structural conformance)")
                         {:atom atom-name :param param-name
                          :record record-name
                          :required required-mangled
                          :reason (:reason result)}))))

        (and (map? arg-tk) (:named-tuple arg-tk))
        (let [arg-mangled      (:named-tuple arg-tk)
              required-mangled (named-tuple/canonical-named-tuple-name required)]
          (when-not (= arg-mangled required-mangled)
            (fail-user! (str "atom ctor `" atom-name "` param `"
                            param-name "`: named tuple `"
                            arg-mangled "` does not match required `"
                            required-mangled
                            "` (spec §3.4 structural conformance —"
                            " named-tuple shapes must be C-level identical)")
                       {:atom atom-name :param param-name
                        :got arg-mangled :required required-mangled})))

        :else nil))))

(defn- runtime-auto-provisioned-cap?
  "F76-cousin (2026-09-02) — true for capability types that get filled
   by the runtime linker rather than explicitly constructed at the
   call site. Currently: phantom caps (SystemPanic, ...) plus `Plugin`
   (R11 sole FFI capability; auto-provisioned from the enclosing
   module's plugin marker at construction time), plus prelude
   capability atoms (Http, Json, EnvVars, EnvMut, Console, Args, Time,
   Random, Hash, FileSystem, Subprocess) so user-defined capability atoms
   composing them (e.g. `def Claude: use http: Http`) don't force
   the caller to hoist those slots up to every construction site.

   Used by `lower-atom-ctor` to auto-fill missing ctor-arg values for
   these types before `resolve-args-against-params` runs — closes the
   depth-2+ case that F50's main-bootstrap handles at depth-1.

   A7 (2026-09-03) — prelude caps join the auto-provision set so
   user-authored capability atoms shipped via a plugin (`def Claude:
   use http: Http`) construct cleanly without demanding caller-hoisted
   slots at every construction site. Composition without ceremony is
   what makes the plugin model usable end-to-end."
  [ty-name]
  (or (phantom-atom-name? ty-name)
      (= "Plugin" ty-name)
      (contains? #{"Http" "Json" "EnvVars" "EnvMut" "Console" "Args"
                   "Time" "Random" "Hash" "FileSystem" "Subprocess"}
                 ty-name)))

(defn- lower-atom-ctor
  "`X(a: 1, b: 2)` → ObjC init call. With no ctor params, emits plain
   `[[X alloc] init]`. With ctor params, emits an :objc-init-with node
   carrying the resolved (name, value) pairs — one selector part per
   param in declaration order.

   F76-cousin (2026-09-02): ctor-params typed as auto-provisioned caps
   (phantom or Plugin) that the caller didn't supply get filled inline
   via a recursive `lower-atom-ctor T [] ctx`. Same trick F50 does at
   main-bootstrap, extended one level deeper so cross-module capability
   atoms (`use console: Console` where Console itself has `use plugin:
   Plugin` in its body) construct cleanly without demanding a caller-
   supplied `plugin` arg."
  [callee-node args ctx]
  (let [atom-name   (:name callee-node)
        rec         (env/decl-lookup ctx :atom-env callee-node)
        ;; L-panic-cap (2026-08-26) — phantom capability atoms have
        ;; no env entry and lower to a dummy `[[Cls alloc] init]`
        ;; that emit renders inert. Skip the strict-lookup
        ;; diagnostic in that case.
        phantom?    (phantom-atom-name? atom-name)
        _           (when-not (or rec phantom?)
                      (fail-compile!
                       :cxc-f51-unresolved-name
                       (str "atom `" atom-name "` constructor call "
                            "resolved to no env entry — attribution hint "
                            "`:resolves-to " (pr-str (:resolves-to callee-node))
                            "` did not match a module declaring this name. "
                            "(F51 L3b(b.ii)-5d Batch 7 strict-lookup diagnostic.)")
                       callee-node))
        ctor-params (:ctor-params rec)]
    (if (empty? ctor-params)
      (do
        (when (seq args)
          (fail-user! (str "atom constructor args on `" atom-name
                           "` — atom declares no ctor params")
                      {:atom atom-name :args args}))
        {:node :objc-alloc-init :class (class-name-for-atom atom-name)})
      ;; F76-cousin: pre-fill auto-provisioned cap ctor-params the
      ;; caller omitted. Values carry `::pre-lowered` so the final
      ;; wrapper skips redundant `lower-expr`.
      (let [named-supplied  (into #{} (keep :name args))
            positional-args (filter #(nil? (:name %)) args)
            positional-slots (set (map :name (take (count positional-args) ctor-params)))
            supplied?       (fn [p]
                              (or (contains? named-supplied (:name p))
                                  (contains? positional-slots (:name p))))
            auto-args (keep (fn [p]
                              (let [ty-nm (base-type-name (:type p))]
                                (when (and (not (supplied? p))
                                           (nil? (:default p))
                                           (runtime-auto-provisioned-cap? ty-nm))
                                  (let [ref  {:node :ident :name ty-nm
                                              :resolves-to (or (:resolves-to (:type p))
                                                               (:resolves-to
                                                                 (:inner (:type p))))}
                                        init (lower-atom-ctor ref [] ctx)]
                                    {:kind :named :name (:name p)
                                     :value (with-meta init {::pre-lowered true})}))))
                            ctor-params)
            args      (into (vec args) auto-args)
            resolved  (resolve-args-against-params
                       (str "`" atom-name "` constructor")
                       ctor-params args)]
        (check-named-tuple-ctor-conformance! atom-name ctor-params
                                             resolved ctx)
        {:node :objc-init-with
         :class (class-name-for-atom atom-name)
         :args  (mapv (fn [{:keys [name value]}]
                        {:name name
                         :value (if (::pre-lowered (meta value))
                                  (vary-meta value dissoc ::pre-lowered)
                                  (lower-expr value ctx))})
                      resolved)}))))

;; M1c — c-method-name / objc-method-selector moved to cxc.lower.selectors.

(declare lower-for-each-call lower-filter-call lower-sort-by-call
         lower-map-call lower-map-indexed-call
         ;; hickey-cycle-307a — Seq-specific lambda-dispatch lowerings.
         lower-seq-map-call lower-seq-flat-map-call
         ;; hickey-cycle-312 Phase 1 — Seq `.fold(init, (acc, elem) => body)`.
         lower-seq-fold-call
         lambda-body-stmts unbox-prelude-for-element)

(defn- resolve-lambda-arg-node
  "hickey-cycle-314 Q9 Gap B — unwrap a lambda held by one or more
   aliases so a lambda consumer (`.for_each` / `.filter` / `.sort_by`
   / `.map` / `.map_indexed` / `.fold`) sees the lambda node at the
   call-arg position even when the user routed it through
   `alias key_fn :- (x => x.k)`. Follows an alias chain up to 8 hops
   (cycle-break guard; practice sees 1-2); any non-ident or
   undeferred ident short-circuits to the original node."
  [arg-value-node ctx]
  (loop [n arg-value-node depth 0]
    (cond
      (> depth 8) n
      (and (= :ident (:node n))
           (contains? (:deferred-lambdas ctx) (:name n)))
      (recur (get-in ctx [:deferred-lambdas (:name n) :lambda])
             (inc depth))
      :else n)))
(declare param-envelope-eligible? param-tk param-c-type
         method-return-envelope? method-return-c-type)

(defn- primitive-raw-c-arg
  "Raw-C-template FFI calls (String.to_int_or, prelude FFI builtins,
   ...) expect each arg to already be a scalar; splicing an
   `_Cxc_Optional_<T>` envelope into a `(int64_t)(...)` cast is a
   syntax error. If the source arg is envelope-typed, wrap the
   lowered node in `:c-value-nonnil-unwrap`; otherwise pass through."
  [lowered source ctx site arg-name]
  (let [tk (try (infer-type source ctx) (catch Exception _ nil))]
    (if (optional-tk? tk)
      {:node  :c-value-nonnil-unwrap
       :inner lowered
       :site  site
       :name  arg-name}
      lowered)))

;; hickey-cycle-315 step 2c — generic container-pipeline fusion.
;;
;; `detect-chain-shape` walks a parsed method-call AST bottom-up. It
;; peels transducer-eligible middle calls (`.filter`, `.map`, `.take`,
;; `.drop`) off the receiver chain and classifies the outer call as a
;; terminal if the kind is known. The returned shape carries:
;;
;;     {:receiver     <AST of base container>
;;      :container-ty <atom-env entry of receiver>
;;      :element-kw   :int / :string / :bool / etc.
;;      :middles      [{:kind :filter :param "x" :body <AST>}
;;                     {:kind :map    :param "x" :body <AST>}
;;                     {:kind :take   :n <AST>}
;;                     {:kind :drop   :n <AST>}]
;;      :terminal     {:kind :count}
;;                  | {:kind :sum}
;;                  | {:kind :first}
;;                  | {:kind :first-p :param "x" :body <AST>}
;;                  | {:kind :at :idx <AST>}
;;                  | {:kind :for-each :param "x" :body <AST>}
;;                  | {:kind :fold :seed <AST> :acc "acc" :elem "e" :body <AST>}
;;                  | {:kind :any :param "x" :body <AST>}
;;                  | {:kind :all :param "x" :body <AST>}}
;;
;; At v1.0 the scope is `List of Int` / `Seq of Int`. Other element
;; types fall back to the un-fused per-method lowerings. Step 2d
;; widens the element-type matrix; step 3 exposes the chain as a
;; first-class `Transducer of T` value.

(def ^:private transducer-middles
  #{"filter" "map" "take" "drop"})

(def ^:private transducer-terminals
  #{"count" "sum" "first" "at" "for_each" "fold" "any" "all"})

(declare expr->xf-middles)

(defn- peel-middles
  "Walk an AST starting from `node`; collect every transducer-eligible
   middle call into a vector and return [base middles] where `base` is
   the deepest non-middle AST.

   hickey-cycle-316 (2026-12-03) — also peels `.transduce(xf)` calls
   whose xf argument resolves to a static Transducer value. Resolution
   via `expr->xf-middles` which recognizes leading-dot literal chains,
   let-bound names (B2 transducer-lets), and `.compose` compositions
   (B3). Enables `xs.transduce(xf).count()` to fuse identically to the
   direct chain across all three Transducer construction forms. The
   `ctx` argument is optional (nil-safe) for callers that peel in
   contexts without a lower-time ctx."
  ([node] (peel-middles node nil))
  ([node ctx]
   (loop [cur node, acc []]
     (cond
       ;; hickey-cycle-316 — leading-dot root; stop, acc is the
       ;; transducer's middles.
       (= :transducer-start (:node cur))
       [cur acc]

       ;; middle on a dot-call
       (and (= :call (:node cur))
            (= :dot (:node (:callee cur)))
            (contains? transducer-middles (:field (:callee cur))))
       (let [field   (:field (:callee cur))
             args    (:args cur)
             middle  (case field
                       "filter"
                       (let [lam (get-in args [0 :value])]
                         (when (= :lambda (:node lam))
                           {:kind :filter
                            :param (get-in lam [:params 0 :name])
                            :body (:body lam)}))
                       "map"
                       (let [lam (get-in args [0 :value])]
                         (when (= :lambda (:node lam))
                           {:kind :map
                            :param (get-in lam [:params 0 :name])
                            :body (:body lam)}))
                       "take"
                       {:kind :take :n (get-in args [0 :value])}
                       "drop"
                       {:kind :drop :n (get-in args [0 :value])})]
         (if middle
           (recur (:target (:callee cur))
                  (into [middle] acc))
           [cur acc]))

       ;; hickey-cycle-316 — .transduce(xf) where xf resolves to a
       ;; static Transducer value. Splice xf's middles into acc and
       ;; recurse on the receiver.
       (and (= :call (:node cur))
            (= :dot (:node (:callee cur)))
            (= "transduce" (:field (:callee cur)))
            (= 1 (count (:args cur))))
       (let [xf-arg     (get-in cur [:args 0 :value])
             xf-middles (expr->xf-middles xf-arg ctx)]
         (if xf-middles
           (recur (:target (:callee cur))
                  (into (vec xf-middles) acc))
           [cur acc]))

       :else
       [cur acc]))))

(defn- expr->xf-middles
  "Convert a Transducer-valued expression to its middle-descriptor
   vec, or nil if the expression isn't a recognisable static
   Transducer form. Three cases.

   1. Leading-dot literal chain — peel directly via `peel-middles`.
   2. Let-bound name (B2) — look up in ctx `:transducer-lets`.
   3. `.compose(other)` chain (B3) — concatenate the recursive peel
      of the target (left side) and the arg (right side).

   Used by both `peel-middles` (to resolve `.transduce(xf)` args) and
   `lower-let-stmt` (to detect transducer-lets at binding time)."
  [node ctx]
  (or
   ;; 1. Leading-dot literal chain.
   (let [[base middles] (peel-middles node ctx)]
     (when (and (= :transducer-start (:node base))
                (seq middles))
       middles))

   ;; 2. Named transducer-let.
   (when (and ctx (= :ident (:node node)))
     (get-in ctx [:transducer-lets (:name node)]))

   ;; 3. .compose(other) — concatenate both sides.
   (when (and (= :call (:node node))
              (= :dot (:node (:callee node)))
              (= "compose" (:field (:callee node)))
              (= 1 (count (:args node))))
     (let [target      (:target (:callee node))
           other       (get-in node [:args 0 :value])
           target-mids (expr->xf-middles target ctx)
           other-mids  (expr->xf-middles other ctx)]
       (when (and target-mids other-mids)
         (into (vec target-mids) other-mids))))))

(defn- classify-terminal
  "Given the outer call-node, return a terminal descriptor or nil."
  [call-node]
  (let [dot         (:callee call-node)
        method-name (:field dot)
        args        (:args call-node)]
    (when (contains? transducer-terminals method-name)
      (case method-name
      "count"  (when (empty? args) {:kind :count})
      "sum"    (when (empty? args) {:kind :sum})
      "first"  (cond
                 (empty? args) {:kind :first}
                 (and (= 1 (count args))
                      (= :lambda (get-in args [0 :value :node])))
                 (let [lam (get-in args [0 :value])]
                   {:kind :first-p
                    :param (get-in lam [:params 0 :name])
                    :body (:body lam)}))
      "at"     (when (= 1 (count args))
                 {:kind :at :idx (get-in args [0 :value])})
      "for_each" (when (and (= 1 (count args))
                            (= :lambda (get-in args [0 :value :node])))
                   (let [lam (get-in args [0 :value])]
                     {:kind :for-each
                      :param (get-in lam [:params 0 :name])
                      :body (:body lam)}))
      "fold"   (when (and (= 2 (count args))
                          (= :lambda (get-in args [1 :value :node]))
                          (= 2 (count (get-in args [1 :value :params]))))
                 (let [lam (get-in args [1 :value])]
                   {:kind :fold
                    :seed (get-in args [0 :value])
                    :acc  (get-in lam [:params 0 :name])
                    :elem (get-in lam [:params 1 :name])
                    :body (:body lam)}))
      "any"    (when (and (= 1 (count args))
                          (= :lambda (get-in args [0 :value :node])))
                 (let [lam (get-in args [0 :value])]
                   {:kind :any
                    :param (get-in lam [:params 0 :name])
                    :body (:body lam)}))
      "all"    (when (and (= 1 (count args))
                          (= :lambda (get-in args [0 :value :node])))
                 (let [lam (get-in args [0 :value])]
                   {:kind :all
                    :param (get-in lam [:params 0 :name])
                    :body (:body lam)}))
      nil))))

(defn- fusion-elem-info
  "Per-element-type bundle used by the chain fusion emitter:
     :tk            — type-kw for lambda-param binding during lower.
     :c-type        — local C type for the per-iter element.
     :unbox         — fn [id-expr] → c-expr that reads id into that type.
     :optional-c    — _Cxc_Optional_<T> C type for first/at.
     :optional-zero — the `{0}` zero-init literal of that Optional.
     :optional-ctor — fn [value-expr] → the `{.present=1, .value=v}`
                       compound literal.
   Returns the primitive matrix for Int / String / Bool directly. For
   user records, checks `record-env` for POD shape (every field a
   fixed-width numeric or Bool per `set-supported?`); POD records
   unbox through a GNU statement-expression that memcpy's the NSValue
   bytes into a stack local. Non-POD records (object-pointer fields
   like String or nested records) return nil so fusion falls back to
   the un-fused path, which routes through existing raw-struct
   machinery that preserves ARC on object fields."
  [elem-name ctx]
  (case elem-name
    "Int"    {:tk            :int
              :c-type        "int64_t"
              :unbox         (fn [eid] (str "[(NSNumber *)" eid " longLongValue]"))
              :optional-c    "_Cxc_Optional_Int64"
              :optional-zero "(_Cxc_Optional_Int64){0}"
              :optional-ctor (fn [v] (str "(_Cxc_Optional_Int64){.present = 1, "
                                          ".value = " v "}"))}
    "String" {:tk            :string
              :c-type        "NSString *"
              :unbox         (fn [eid] (str "(NSString *)" eid))
              :optional-c    "_Cxc_Optional_String"
              :optional-zero "(_Cxc_Optional_String){0}"
              :optional-ctor (fn [v] (str "(_Cxc_Optional_String){.present = 1, "
                                          ".value = " v "}"))}
    "Bool"   {:tk            :bool
              :c-type        "BOOL"
              :unbox         (fn [eid] (str "[(NSNumber *)" eid " boolValue]"))
              :optional-c    "_Cxc_Optional_Bool"
              :optional-zero "(_Cxc_Optional_Bool){0}"
              :optional-ctor (fn [v] (str "(_Cxc_Optional_Bool){.present = 1, "
                                          ".value = " v "}"))}
    (when (and (contains? (:record-env ctx) elem-name)
               (map-set-containers/set-supported? elem-name
                                                   (:record-env ctx)))
      (let [mangled (->c-safe elem-name)
            opt-c   (str "_Cxc_Optional_" mangled)]
        {:tk            {:record elem-name}
         :c-type        mangled
         :unbox         (fn [eid]
                          (str "({ " mangled " __tmp; "
                               "[(NSValue *)" eid " getValue:&__tmp "
                               "size:sizeof(" mangled ")]; __tmp; })"))
         :optional-c    opt-c
         :optional-zero (str "(" opt-c "){0}")
         :optional-ctor (fn [v] (str "(" opt-c "){.present = 1, "
                                     ".value = " v "}"))}))))

(defn- container-receiver
  "If `receiver-ast` is a `List of T` or `Seq of T` whose element type
   is in the fusion matrix (see `fusion-elem-info`), return a map with
   :kind, :element, and :elem-info. Nil otherwise so fusion falls
   back to the per-method lowering."
  [receiver-ast ctx]
  (let [target-ty (unwrap-tk (infer-type receiver-ast ctx))
        info      (when (and (map? target-ty) (:atom target-ty))
                    (env/env-lookup ctx :atom-env (:atom target-ty)))
        kind      (:kind info)
        elem      (:element-type info)
        ei        (when elem (fusion-elem-info elem ctx))]
    (when (and (contains? #{:list-container :seq-container} kind)
               ei)
      {:kind kind :element elem :elem-info ei})))

(defn- lower-chain-middle
  "Lower one middle for the fusion emitter. For filter/map, binds the
   lambda param against the element type-kw in ctx and lowers the body."
  [middle elem-tk ctx]
  (case (:kind middle)
    (:filter :map)
    (let [pname    (:param middle)
          body-ctx (-> ctx
                       (assoc-in [:locals pname] elem-tk)
                       (update :c-param-names (fnil conj #{}) pname))
          body-lo  (lower-expr (:body middle) body-ctx)]
      (assoc middle
             :param-c (c-safe-id pname)
             :body-lo body-lo))

    (:take :drop)
    (assoc middle :n-lo (lower-expr (:n middle) ctx))))

(defn- lower-chain-terminal
  "Lower the terminal descriptor so the emitter can consume lowered
   nodes. Binds predicate / for-each / any / all lambda params against
   the element type-kw. Fold binds `acc` to the seed's inferred type-kw
   and `elem` to the element type-kw, so a List of String folded into
   Int (`xs.filter(…).fold(0, (acc, s) => acc + s.length())`) resolves
   both locals."
  [terminal elem-tk ctx]
  (case (:kind terminal)
    (:count :sum :first :at)
    (cond-> terminal
      (= :at (:kind terminal))
      (assoc :idx-lo (lower-expr (:idx terminal) ctx)))

    (:first-p :for-each :any :all)
    (let [pname    (:param terminal)
          body-ctx (-> ctx
                       (assoc-in [:locals pname] elem-tk)
                       (update :c-param-names (fnil conj #{}) pname))
          body-lo  (lower-expr (:body terminal) body-ctx)]
      (assoc terminal
             :param-c (c-safe-id pname)
             :body-lo body-lo))

    :fold
    (let [acc-name  (:acc terminal)
          elem-name (:elem terminal)
          seed-tk   (infer-type (:seed terminal) ctx)
          body-ctx  (-> ctx
                        (assoc-in [:locals acc-name] seed-tk)
                        (assoc-in [:locals elem-name] elem-tk)
                        (update :c-param-names
                                (fnil into #{}) [acc-name elem-name]))
          seed-lo   (lower-expr (:seed terminal) ctx)
          body-lo   (lower-expr (:body terminal) body-ctx)
          seed-c    (type-kw->c-type seed-tk (:seed terminal))]
      (assoc terminal
             :acc-c   (c-safe-id acc-name)
             :elem-c  (c-safe-id elem-name)
             :seed-lo seed-lo
             :body-lo body-lo
             :seed-c  seed-c))))

(defn- fused-chain-c
  "Render the fused C stmt-expression for one chain shape. `arg-strs`
   contains the rendered strings in order: receiver, then all arg-nodes
   captured in `arg-order` (middle bodies/counts, terminal bodies/seeds).
   `shape` carries the pre-resolved param-c names, terminal kind, and
   element :c-type / :unbox / :optional-c / :optional-ctor / :optional-
   zero."
  [shape arg-strs]
  (let [xs-str       (first arg-strs)
        idx->str     (into {} (map vector (range) (rest arg-strs)))
        terminal     (:terminal shape)
        middles      (:middles shape)
        term-kind    (:kind terminal)
        elem-info    (:elem-info shape)
        elem-c       (:c-type elem-info)
        elem-unbox   ((:unbox elem-info) "_cxc_e")
        opt-c        (:optional-c elem-info)
        opt-zero     (:optional-zero elem-info)
        opt-ctor     (:optional-ctor elem-info)
        acc-decl-ret
        (case term-kind
          :count     {:decl "__block int64_t __cxc_acc = 0;"
                      :step "__cxc_acc++;"
                      :ret  "__cxc_acc"}
          :sum       {:decl "__block int64_t __cxc_acc = 0;"
                      :step "__cxc_acc += _cxc_x;"
                      :ret  "__cxc_acc"}
          :first     {:decl (str opt-c " __cxc_acc = " opt-zero ";")
                      :step (str "__cxc_acc = " (opt-ctor "_cxc_x") "; break;")
                      :ret  "__cxc_acc"}
          :first-p   (let [pbody (idx->str (:body-idx terminal))
                           pname (:param-c terminal)]
                       {:decl (str opt-c " __cxc_acc = " opt-zero ";")
                        :step (str elem-c " " pname " = _cxc_x; "
                                   "if (" pbody ") { __cxc_acc = "
                                   (opt-ctor "_cxc_x") "; break; }")
                        :ret  "__cxc_acc"})
          :at        (let [idx-str (idx->str (:idx-idx terminal))]
                       {:decl (str "int64_t __cxc_i = 0; "
                                   "int64_t __cxc_target = (" idx-str "); "
                                   opt-c " __cxc_acc = " opt-zero ";")
                        :step (str "if (__cxc_i == __cxc_target) { "
                                   "__cxc_acc = " (opt-ctor "_cxc_x") "; "
                                   "break; "
                                   "} __cxc_i++;")
                        :ret  "__cxc_acc"})
          :for-each  (let [pbody (idx->str (:body-idx terminal))
                           pname (:param-c terminal)]
                       {:decl ""
                        :step (str elem-c " " pname " = _cxc_x; "
                                   "(void)(" pbody ");")
                        :ret  "(void)0"})
          :fold      (let [sbody  (idx->str (:body-idx terminal))
                           seed   (idx->str (:seed-idx terminal))
                           acc    (:acc-c terminal)
                           elem   (:elem-c terminal)
                           seed-c (:seed-c terminal)]
                       {:decl (str "__block " seed-c " __cxc_acc = (" seed ");")
                        :step (str seed-c " " acc " = __cxc_acc; "
                                   elem-c " " elem " = _cxc_x; "
                                   "__cxc_acc = (" sbody ");")
                        :ret  "__cxc_acc"})
          :any       (let [pbody (idx->str (:body-idx terminal))
                           pname (:param-c terminal)]
                       {:decl "__block BOOL __cxc_acc = NO;"
                        :step (str elem-c " " pname " = _cxc_x; "
                                   "if (" pbody ") { __cxc_acc = YES; break; }")
                        :ret  "__cxc_acc"})
          :all       (let [pbody (idx->str (:body-idx terminal))
                           pname (:param-c terminal)]
                       {:decl "__block BOOL __cxc_acc = YES;"
                        :step (str elem-c " " pname " = _cxc_x; "
                                   "if (!(" pbody ")) { __cxc_acc = NO; break; }")
                        :ret  "__cxc_acc"}))
        ;; Middle layers nest inner-to-outer; each gets its own brace
        ;; block so sibling lambda params (e.g. two `x`s) don't collide.
        ;; `_cxc_x` lives in the outer for-body scope so a `map` rebind
        ;; is visible to later middles. continue/break escape any
        ;; nested block to the enclosing for.
        wrap-middles
        (fn [inner-c]
          (reduce
           (fn [acc middle]
             (let [i (:middle-idx middle)]
               (case (:kind middle)
                 :filter
                 (let [pname (:param-c middle)
                       pbody (idx->str (:body-idx middle))]
                   (str "{ " elem-c " " pname " = _cxc_x; "
                        "if (!(" pbody ")) { continue; } "
                        acc " }"))
                 :map
                 (let [pname (:param-c middle)
                       pbody (idx->str (:body-idx middle))]
                   (str "{ " elem-c " " pname " = _cxc_x; "
                        "_cxc_x = (" pbody "); "
                        acc " }"))
                 :take
                 (str "if (__cxc_take_" i " <= 0) break; "
                      "__cxc_take_" i "--; "
                      acc)
                 :drop
                 (str "if (__cxc_drop_" i " > 0) { "
                      "__cxc_drop_" i "--; continue; } "
                      acc))))
           inner-c
           (reverse middles)))
        middle-state-decls
        (apply str
               (for [m middles
                     :let [i (:middle-idx m) n-str (idx->str (:n-idx m))]
                     :when (contains? #{:take :drop} (:kind m))]
                 (case (:kind m)
                   :take (str "int64_t __cxc_take_" i " = (" n-str "); ")
                   :drop (str "int64_t __cxc_drop_" i " = (" n-str "); "))))
        ;; Terminal step lives in its own brace block so a `.filter(s
        ;; => …)` middle and a `.for_each(s => …)` terminal (sharing
        ;; the same lambda param name) don't redeclare `s` in the same
        ;; scope.
        loop-body  (wrap-middles (str "{ " (:step acc-decl-ret) " }"))
        void-term? (= :for-each term-kind)
        head       (str "({ "
                        middle-state-decls
                        (:decl acc-decl-ret) " "
                        "for (id _cxc_e in [(" xs-str ") elements]) { "
                        elem-c " _cxc_x = " elem-unbox "; "
                        loop-body
                        "} ")]
    (if void-term?
      (str head "(void)0; })")
      (str head (:ret acc-decl-ret) "; })"))))

(defn- try-fuse-chain
  "hickey-cycle-315 step 2c/2d — generic container-pipeline fusion.
   If `call-node` is a transducer-eligible terminal whose target chain
   peels down to a `List of T` / `Seq of T` receiver with T in the
   fusion matrix (Int, String, Bool at v1.0), emit a single fused
   stmt-expression. Sum gates on Int-only (nonsense for other types)."
  [call-node ctx]
  (when-let [terminal (classify-terminal call-node)]
    (let [chain-src        (:target (:callee call-node))
          [base middles]   (peel-middles chain-src ctx)
          receiver-info    (container-receiver base ctx)
          elem-info        (:elem-info receiver-info)
          elem-tk          (:tk elem-info)
          sum-ok?          (or (not= :sum (:kind terminal))
                               (= :int elem-tk))]
      ;; Fire fusion only when at least one middle is present AND the
      ;; terminal is defined for this element type. Bare terminals
      ;; (`.count`, `.sum`, `.fold`, …) fall through to their pre-
      ;; existing per-container lowering so test snapshots stay stable.
      (when (and receiver-info (seq middles) sum-ok?)
        (let [target-lo        (lower-expr base ctx)
              lowered-middles  (mapv #(lower-chain-middle % elem-tk ctx) middles)
              lowered-terminal (lower-chain-terminal terminal elem-tk ctx)
              ;; Collect every lowered sub-node into one :args vector so
              ;; emit renders each one through emit-expr. Track each
              ;; node's index on the terminal/middles so the emitter
              ;; closure can look up rendered strings.
              {:keys [args middles-with-idx]}
              (reduce
               (fn [{:keys [args] :as st} [i m]]
                 (let [m-idx (assoc m :middle-idx i)
                       [new-args new-m]
                       (case (:kind m)
                         (:filter :map)
                         [(conj args (:body-lo m))
                          (assoc m-idx :body-idx (count args))]
                         (:take :drop)
                         [(conj args (:n-lo m))
                          (assoc m-idx :n-idx (count args))])]
                   {:args new-args
                    :middles-with-idx (conj (:middles-with-idx st)
                                            new-m)}))
               {:args [] :middles-with-idx []}
               (map-indexed vector lowered-middles))
              [args terminal-with-idx]
              (case (:kind lowered-terminal)
                (:count :sum :first)
                [args lowered-terminal]
                :first-p
                [(conj args (:body-lo lowered-terminal))
                 (assoc lowered-terminal :body-idx (count args))]
                :at
                [(conj args (:idx-lo lowered-terminal))
                 (assoc lowered-terminal :idx-idx (count args))]
                (:for-each :any :all)
                [(conj args (:body-lo lowered-terminal))
                 (assoc lowered-terminal :body-idx (count args))]
                :fold
                (let [args1 (conj args (:seed-lo lowered-terminal))
                      seed-idx (dec (count args1))
                      args2 (conj args1 (:body-lo lowered-terminal))
                      body-idx (dec (count args2))]
                  [args2 (assoc lowered-terminal
                                :seed-idx seed-idx
                                :body-idx body-idx)]))
              final-args (into [target-lo] args)
              shape      {:middles   middles-with-idx
                          :terminal  terminal-with-idx
                          :elem-info elem-info}]
          {:node :ffi-call
           :name (str "_cxc_fuse_chain_"
                      (name (:kind terminal)) "_"
                      (:element receiver-info) "_"
                      (name (:kind receiver-info)))
           :args final-args
           :emit-c-fn (fn [arg-strs] (fused-chain-c shape arg-strs))})))))

(defn- lower-method-call
  "`target.method(args)` dispatches on target type:
   - record target → C free function call `Record_method(target, args...)`
     with self as first positional arg
   - atom target → ObjC message send `[target methodWithArg:...]` with
     arg-name-derived selector parts, falling back to observable-index
     for zero-arg synthesized getters
   - list-container target + method `for_each` → special-cased block
     literal path (Layer 5 Step 5); the lambda arg gets bound + body
     lowered inside a fresh ctx with the element name in locals

   F40 Landing 2 — args are resolved against the method's declared
   params via `resolve-args-against-params`: named and positional
   both accepted, defaults inserted where callers omit an arg, and
   dup/unknown/surplus/collision all fail at the call site."
  [call-node ctx]
  (or
   (try-fuse-chain call-node ctx)
   (if-let [sugar
           ;; 2026-10-01 — three list sugars that rewrite to existing
           ;; primitives (sort_by / filter + at(0)), removing the
           ;; sort_by(λ).at(0) ?? fallback boilerplate common in
           ;; translated code.
           ;;   xs.min_by(f) → xs.sort_by(f).at(0)
           ;;   xs.max_by(f) → xs.sort_by(x => 0 - f(x)).at(0)
           ;;   xs.first(p)  → xs.filter(p).at(0)
           ;; max_by negates the key so the smallest-after-sort is the
           ;; max original. All three return `T` (nullable) because
           ;; .at(0) returns nullable; caller uses `?? default`.
           ;;
           ;; hickey-cycle-312 Phase 2 (2026-11-25) — Seq receivers
           ;; delegate through `.to_list()` so the existing List
           ;; rewrite fires. Single materialisation; preserves the
           ;; exact emit shape as today's List variant.
           ;;   seq.min_by(f) → seq.to_list().min_by(f) → …
           ;;   seq.max_by(f) → seq.to_list().max_by(f) → …
           ;;   seq.first(p)  → seq.to_list().first(p)  → …
           ;; Zero-arg `.first` on Seq is new surface (no List analog)
           ;; and rewrites straight to `.to_list().at(0)` — .at IS the
           ;; "first element, nil envelope on empty" shape.
           (let [dot         (:callee call-node)
                 method-name (:field dot)
                 args        (:args call-node)]
             (cond
               ;; Lambda form: .min_by(f) / .max_by(f) / .first(p) on
               ;; List or Seq.
               (and (= 1 (count args))
                    (= :lambda (get-in args [0 :value :node]))
                    (contains? #{"min_by" "max_by" "first"} method-name))
               (let [tty  (unwrap-tk (infer-type (:target dot) ctx))
                     kind (and (map? tty) (:atom tty)
                               (:kind (env/env-lookup ctx :atom-env (:atom tty))))]
                 (cond
                   (= kind :list-container)
                   (let [lam     (get-in args [0 :value])
                         prim    (if (= method-name "first") "filter" "sort_by")
                         lam-arg (if (= method-name "max_by")
                                   (let [xparam    (get-in lam [:params 0 :name])
                                         orig-body (:body lam)]
                                     {:kind :positional
                                      :value {:node :lambda
                                              :params [{:name xparam}]
                                              :body {:node :binop :op "-"
                                                     :left {:node :lit-int :value 0}
                                                     :right orig-body}}})
                                   {:kind :positional :value lam})]
                     {:node :call
                      :callee {:node :dot
                               :target {:node :call
                                        :callee {:node :dot
                                                 :target (:target dot)
                                                 :field prim}
                                        :args [lam-arg]}
                               :field "at"}
                      :args [{:kind :positional
                              :value {:node :lit-int :value 0}}]})

                   ;; hickey-cycle-312 Phase 2 — Seq receiver: delegate
                   ;; through `.to_list()` so the List arm above fires
                   ;; on the recursive pass.
                   (= kind :seq-container)
                   {:node :call
                    :callee {:node :dot
                             :target {:node :call
                                      :callee {:node :dot
                                               :target (:target dot)
                                               :field "to_list"}
                                      :args []}
                             :field method-name}
                    :args args}))

               ;; hickey-cycle-312 Phase 2 — zero-arg `.first` on Seq
               ;; returns the first element (nil envelope on empty).
               ;; Rewrites to `.to_list().at(0)`; .at carries the
               ;; envelope-return machinery for every eligible element
               ;; type (primitive, String, POD record).
               (and (zero? (count args))
                    (= "first" method-name))
               (let [tty  (unwrap-tk (infer-type (:target dot) ctx))
                     kind (and (map? tty) (:atom tty)
                               (:kind (env/env-lookup ctx :atom-env (:atom tty))))]
                 (when (= kind :seq-container)
                   {:node :call
                    :callee {:node :dot
                             :target {:node :call
                                      :callee {:node :dot
                                               :target (:target dot)
                                               :field "to_list"}
                                      :args []}
                             :field "at"}
                    :args [{:kind :positional
                            :value {:node :lit-int :value 0}}]}))

               ;; hickey-cycle-315 — `.phase()` on a non-container atom reads
               ;; the ObjC @property phase (NSString) already declared on
               ;; every emitted atom class. No method-index entry needed;
               ;; the sugar rewrites to a direct property read via the
               ;; selector `phase`. Return type is :string; infer-type
               ;; registers it pre-rewrite so downstream resolves.
               (and (zero? (count args))
                    (= "phase" method-name))
               (let [tty  (unwrap-tk (infer-type (:target dot) ctx))
                     kind (and (map? tty) (:atom tty)
                               (:kind (env/env-lookup ctx :atom-env (:atom tty))))]
                 (when (and tty (:atom tty)
                            (not (contains? #{:list-container :map-container
                                              :set-container :seq-container}
                                            kind)))
                   {:node     :objc-msg
                    :recv     (lower-expr (:target dot) ctx)
                    :selector (objc-method-selector "phase" [])
                    :args     []}))

               ;; hickey-cycle-315 — `.any(p)` / `.all(p)` as predicate
               ;; completion/existence checks. Sugar over .filter + .count.
               ;;   xs.any(p) → xs.filter(p).count > 0
               ;;   xs.all(p) → xs.filter(p).count == xs.count
               ;; Seq receivers delegate through `.to_list()` same as
               ;; .first(p).
               (and (= 1 (count args))
                    (= :lambda (get-in args [0 :value :node]))
                    (contains? #{"any" "all"} method-name))
               (let [tty  (unwrap-tk (infer-type (:target dot) ctx))
                     kind (and (map? tty) (:atom tty)
                               (:kind (env/env-lookup ctx :atom-env (:atom tty))))]
                 (cond
                   (= kind :list-container)
                   (let [lam      (get-in args [0 :value])
                         filtered {:node :call
                                   :callee {:node :dot
                                            :target (:target dot)
                                            :field "filter"}
                                   :args [{:kind :positional :value lam}]}
                         filt-ct  {:node :dot :target filtered :field "count"}]
                     (if (= method-name "any")
                       {:node :binop :op ">"
                        :left filt-ct
                        :right {:node :lit-int :value 0}}
                       {:node :binop :op "=="
                        :left filt-ct
                        :right {:node :dot :target (:target dot) :field "count"}}))

                   (= kind :seq-container)
                   {:node :call
                    :callee {:node :dot
                             :target {:node :call
                                      :callee {:node :dot
                                               :target (:target dot)
                                               :field "to_list"}
                                      :args []}
                             :field method-name}
                    :args args}))))]
    ;; hickey-cycle-315 — sugars that return a terminal lowered form
    ;; (e.g. :objc-msg for `.phase()`) pass through; source-level sugars
    ;; (:call / :dot / :binop) re-enter `lower-expr`.
    (if (contains? #{:objc-msg :c-optional-obs-call :field} (:node sugar))
      sugar
      (lower-expr sugar ctx))
  (let [dot           (:callee call-node)
        target-ty-raw (infer-type (:target dot) ctx)
        ;; 2026-09-04 Path 1 slice 1 — envelope transparency at method
        ;; dispatch. When the target is `[:optional inner]` (nullable
        ;; primitive envelope), unwrap the type-kw for method dispatch
        ;; and inject `.value` at the C level so the method body sees
        ;; the raw scalar. Full nil-propagation (nil receiver → nil
        ;; result) is Path 1 slice 7's concern; slice 1 just makes the
        ;; unwrap path exist so envelope-typed targets don't
        ;; dead-end at "method call on non-record/non-atom target".
        envelope-target? (optional-tk? target-ty-raw)
        target-ty     (unwrap-tk target-ty-raw)
        method-name   (:field dot)
        args          (:args call-node)
        target-lo0    (lower-expr (:target dot) ctx)
        target-lo     (if envelope-target?
                        {:node :c-optional-unwrap-value :inner target-lo0}
                        target-lo0)
        list-cont?  (and (map? target-ty) (:atom target-ty)
                         (= :list-container
                            (:kind (env/env-lookup ctx :atom-env (:atom target-ty)))))
        ;; hickey-cycle-297b — `.filter(pred)` extended to Set
        ;; containers. The lambda-block setup is uniform (same
        ;; `:element-type` key on the atom-env entry, same
        ;; unbox-prelude-for-element dispatch), so lower-filter-call
        ;; works on both — only the classifier needs to admit the Set
        ;; kind.
        set-cont?  (and (map? target-ty) (:atom target-ty)
                        (= :set-container
                           (:kind (env/env-lookup ctx :atom-env (:atom target-ty)))))
        ;; hickey-cycle-307a — Seq container predicate. Seq shares
        ;; `.for_each` / `.filter` selectors with List (same ObjC
        ;; block prelude + element-unbox pathway), and introduces
        ;; `.map` / `.flat_map` with their own lowering.
        seq-cont?   (and (map? target-ty) (:atom target-ty)
                         (= :seq-container
                            (:kind (env/env-lookup ctx :atom-env (:atom target-ty)))))
        iter-cont?  (or list-cont? seq-cont?)
        ;; Q9 Gap B — one-arg lambda-consumer predicates resolve through
        ;; deferred-lambdas so `alias key_fn :- (x => k); xs.sort_by(key_fn)`
        ;; still hits the consumer path. See resolve-lambda-arg-node above.
        arg0-lambda (and (seq args)
                         (resolve-lambda-arg-node (get-in args [0 :value]) ctx))
        arg1-lambda (and (< 1 (count args))
                         (resolve-lambda-arg-node (get-in args [1 :value]) ctx))
        for-each-with-lambda?
        (and iter-cont?
             (= "for_each" method-name)
             (= 1 (count args))
             (= :lambda (:node arg0-lambda)))
        ;; A5 (2026-09-03) — `xs.filter(x => body)` on a List container.
        ;; Same shape as for_each: lambda body → ObjC block, unbox
        ;; prelude for typed access to the element. Filter block
        ;; returns BOOL from the body expression. 297b extends to Set,
        ;; 307a extends to Seq.
        filter-with-lambda?
        (and (or iter-cont? set-cont?)
             (= "filter" method-name)
             (= 1 (count args))
             (= :lambda (:node arg0-lambda)))
        ;; 2026-09-17 — `xs.sort_by(x => x.field)` mirror of filter,
        ;; returning int64_t sort keys instead of BOOL. List-only
        ;; (Seq has no sort_by at 307a MVP).
        sort-by-with-lambda?
        (and list-cont?
             (= "sort_by" method-name)
             (= 1 (count args))
             (= :lambda (:node arg0-lambda)))
        ;; hickey-cycle-294 — `.map(x => body)` closes spec drift at
        ;; §5.6.1 line 7578. One-arg lambda, body returns element type,
        ;; result is a fresh List of the same element type. Scope at
        ;; this cycle: List of Int element type only; non-Int element
        ;; types fail-nyi so the boxing path doesn't fork.
        map-with-lambda?
        (and list-cont?
             (= "map" method-name)
             (= 1 (count args))
             (= :lambda (:node arg0-lambda)))
        ;; hickey-cycle-294 — `.map_indexed((v, i) => body)`. Two-arg
        ;; lambda; v is unboxed to element type, i bound as int64_t.
        ;; Returns fresh List of element type (same scope restriction
        ;; as .map). Unblocks index-aware transforms like game-of-life's
        ;; cells rebuild without introducing a separate range primitive.
        map-indexed-with-lambda?
        (and list-cont?
             (= "map_indexed" method-name)
             (= 1 (count args))
             (= :lambda (:node arg0-lambda))
             (= 2 (count (:params arg0-lambda))))
        ;; hickey-cycle-307a — `.map(e => expr)` / `.flat_map(e => expr)`
        ;; on a Seq container. Each builds an ObjC block with the
        ;; correct return type (id / id) and unboxes the element
        ;; param to the Seq's T. Same-type T → T at 307a; cross-type
        ;; U is 307b.
        seq-map-with-lambda?
        (and seq-cont?
             (= "map" method-name)
             (= 1 (count args))
             (= :lambda (:node arg0-lambda)))
        seq-flat-map-with-lambda?
        (and seq-cont?
             (= "flat_map" method-name)
             (= 1 (count args))
             (= :lambda (:node arg0-lambda)))
        ;; hickey-cycle-312 Phase 1 — `.fold(init, (acc, elem) => body)` on
        ;; a Seq container. Two-arg lambda; first arg is any expression
        ;; whose inferred type-kw determines U (the accumulator /
        ;; return type). Lowering walks `_elements` via the public
        ;; property getter and threads a mutable local accumulator;
        ;; surface stays functional (body sees `acc` as a value-shaped
        ;; let-local, `=>` composition is prose-only at Phase 1).
        seq-fold-with-lambda?
        (and seq-cont?
             (= "fold" method-name)
             (= 2 (count args))
             (= :lambda (:node arg1-lambda))
             (= 2 (count (:params arg1-lambda))))
        method-info
        (cond
          (and (map? target-ty) (:record target-ty))
          ;; F67 L4a — parametric observables (`name(args) :- expr`)
          ;; dispatch through the same C-function pathway as record
          ;; methods. Return an observable-synthesized entry that
          ;; mimics the method shape (self as first param) so
          ;; `resolve-args-against-params` works uniformly.
          (let [rec-entry (env/env-lookup ctx :record-env (:record target-ty))]
            (or (get-in rec-entry [:method-index method-name])
                (when-let [o (get-in rec-entry [:observable-index method-name])]
                (let [tk (:type-kw o)
                      ret-name (cond
                                 (keyword? tk) (name tk)
                                 (and (map? tk) (:record tk)) (:record tk)
                                 (and (map? tk) (:atom tk))   (:atom tk)
                                 :else (str tk))]
                  {:name          method-name
                   :params        (into [{:name "self" :cxc-ty (:record target-ty)
                                          :is-self? true}]
                                        ;; 2026-09-27 — propagate `:nonnil?` on
                                        ;; parametric-record-obs params so `T!`
                                        ;; args at the call site skip the Optional
                                        ;; envelope wrap (mirrors the atom-obs
                                        ;; branch below).
                                        (mapv (fn [p]
                                                {:name    (:name p)
                                                 :cxc-ty  (param-type-name (:type p))
                                                 :nonnil? (= :type-nonnil (:node (:type p)))
                                                 :default (:default p)})
                                              (:params o)))
                   :cxc-return-ty ret-name
                   :cxc-observable? true}))))
          (and (map? target-ty) (:atom target-ty))
          ;; F67 L4 — parametric observables on atoms dispatch as
          ;; ObjC methods. Method-index lookup first (own/handler
          ;; methods, protocol defaults inherited); fall back to
          ;; observable-index and synthesize a method-shape entry so
          ;; `resolve-args-against-params` fires uniformly.
          (let [atom-entry (env/env-lookup ctx :atom-env (:atom target-ty))]
            (or (get-in atom-entry [:method-index method-name])
                (when-let [o (get-in atom-entry [:observable-index method-name])]
                (let [tk (:type-kw o)
                      ret-name (cond
                                 (keyword? tk) (name tk)
                                 (and (map? tk) (:record tk)) (:record tk)
                                 (and (map? tk) (:atom tk))   (:atom tk)
                                 :else (str tk))]
                  {:name          method-name
                   :params        (into [{:name "self" :cxc-ty (:atom target-ty)
                                          :is-self? true :nonnil? true}]
                                        (mapv (fn [p]
                                                {:name    (:name p)
                                                 :cxc-ty  (param-type-name (:type p))
                                                 :nonnil? (= :type-nonnil (:node (:type p)))
                                                 :default (:default p)})
                                              (:params o)))
                   :cxc-return-ty ret-name
                   :cxc-observable? true})))))
        ;; F40 Landing 2: user-facing params (skip self, which is
        ;; either flagged `:is-self? true` on user-authored methods or
        ;; carries name "self" on prelude-synthesized container
        ;; methods).
        user-params
        (when method-info
          (remove #(or (:is-self? %) (= "self" (:name %)))
                  (:params method-info)))
        ;; When we can resolve, do so: named+positional get merged,
        ;; defaults inserted, decl-order preserved. When we can't
        ;; (prelude container synth, observables, for_each-with-lambda),
        ;; fall back to positional args as-supplied.
        ordered-args
        (cond
          for-each-with-lambda?     args
          filter-with-lambda?       args
          sort-by-with-lambda?      args
          map-with-lambda?          args
          map-indexed-with-lambda?  args
          seq-map-with-lambda?      args
          seq-flat-map-with-lambda? args
          seq-fold-with-lambda?     args
          method-info
          (mapv (fn [{:keys [name value]}] {:kind :positional :name name :value value})
                (resolve-args-against-params
                 (str "method call `" method-name "` on "
                      (pr-str target-ty))
                 (mapv (fn [p] {:name (:name p) :default (:default p)})
                       user-params)
                 args))
          :else args)]
    ;; hickey-cycle-309 Phase 1 — `.is_nil` escape hatch. Fires BEFORE
    ;; the envelope-target `.value` unwrap (via `target-lo0`, not
    ;; `target-lo`) so the envelope presence bit is read directly. Shape
    ;; dispatch:
    ;;   envelope-boxed value → `:c-optional-nil-check` (.present == 0)
    ;;   reference (atom/String/Bytes/Any/Block) → raw `ptr == nil`
    ;;   non-nullable (`T!` / raw primitive) → compile error; the
    ;;     predicate is a type-level tautology and almost certainly a
    ;;     mistake in user source.
    ;; Return type is raw Bool either way — this is the non-propagating
    ;; base case the 309 memo requires so Kleene equality can keep its
    ;; "nil-in nil-out" rule without infinite regress on the nil-test
    ;; question.
    (if (and (= "is_nil" method-name) (empty? args))
      (cond
        envelope-target?
        {:node    :c-optional-nil-check
         :inner   target-lo0
         :negate? false}

        (reference-tk? target-ty)
        {:node :binop
         :op   "=="
         :left  target-lo0
         :right {:node :nil}}

        :else
        (fail-user!
          (str "hickey-cycle-309 Phase 1: `.is_nil` applies only to "
               "nullable values. `" (pr-str target-ty-raw) "` is non-"
               "nullable at the type level (declared as `T!` or a raw "
               "primitive — see memory `corvid-nullability-rule`). Drop "
               "the `.is_nil` check, or widen the declaration to bare-"
               "`T` nullable.")
          call-node))
    (if for-each-with-lambda?
      (lower-for-each-call target-lo target-ty arg0-lambda ctx)
      (if filter-with-lambda?
        (lower-filter-call target-lo target-ty arg0-lambda ctx)
      (if sort-by-with-lambda?
        (lower-sort-by-call target-lo target-ty arg0-lambda ctx)
      (if map-with-lambda?
        (lower-map-call target-lo target-ty arg0-lambda ctx)
      (if map-indexed-with-lambda?
        (lower-map-indexed-call target-lo target-ty arg0-lambda ctx)
      (if seq-map-with-lambda?
        (lower-seq-map-call target-lo target-ty arg0-lambda ctx)
      (if seq-flat-map-with-lambda?
        (lower-seq-flat-map-call target-lo target-ty arg0-lambda ctx)
      (if seq-fold-with-lambda?
        (lower-seq-fold-call target-lo target-ty
                             (get-in args [0 :value])
                             arg1-lambda
                             ctx)
      ;; F37 Landing 2 — `.as()` on a record with primitive-byte-eligible
      ;; fields dispatches to `<Record>_cxc_as_bytes(target)`. Fires
      ;; only when the user hasn't declared their own `as` method
      ;; (§3.3.2 rule 6 override). Non-primitive fields raise a
      ;; targeted fail-nyi naming the offending field and pointing at
      ;; the follow-on landing (Landing 3+) that unblocks it. Ignores
      ;; args (an `.as(order: ...)` overload would resolve through the
      ;; ordinary user-method path via :method-index, distinct
      ;; signature per §3.11.4).
      (if (and (map? target-ty) (:record target-ty)
               (= "as" method-name) (empty? args))
        (let [rec-name (:record target-ty)
              info     (env/env-lookup ctx :record-env rec-name)]
          (cond
            (record-has-user-as-method? info)
            {:node :call
             :fn   (c-method-name rec-name "as")
             :args [target-lo]}

            (every? #(f37-bytes-encodable-field? % (:record-env ctx) (:enum-env ctx))
                    (:fields info))
            {:node :call
             :fn   (record-synth-as-bytes-name rec-name)
             :args [target-lo]}

            :else
            (let [bad (first (remove #(f37-bytes-encodable-field?
                                       % (:record-env ctx) (:enum-env ctx))
                                     (:fields info)))]
              (fail-nyi!
               (str "F37 Landings 2 + 3: cannot synthesize `.as() -> Bytes` for "
                    "record `" rec-name "." (:name bad) "` (type `"
                    (:cxc-ty bad) "`" (when (:optional? bad) " Optional-boxed")
                    "). Primitive fields (Bool / sized-int / Int / Float / "
                    "Double), `String!` fields, and eligible nested-record/"
                    "enum fields ship at Landings 2-5 + encoder-symmetry; "
                    "Optional in F39 Landing 9, atoms require user-written "
                    "`.as()` (spec §3.4.6). Write `function as(self) -> "
                    "Bytes:` on the record to override.")
               call-node))))
      (if (and (map? target-ty) (:enum target-ty)
               (= "to_string" method-name) (empty? args))
        ;; 2026-10-02 — enum `.to_string()` dispatch to the synthesized
        ;; `<Enum>_cxc_to_string(a) -> NSString *` free function.
        ;; Target-lo is the lowered enum value (int for value-only,
        ;; tagged struct for payload cases). Function body switches
        ;; over the discriminator and returns the case name verbatim.
        {:node :call
         :fn   (enum-synth-to-string-name (:enum target-ty))
         :args [target-lo]}
        (if (and (map? target-ty) (:enum target-ty)
                 (= "as" method-name) (empty? args))
        ;; F37 Landing 5 — enum canonical bytes. Value-only enums are
        ;; always eligible (single discriminator byte). Payload cases
        ;; must have all-encodable fields; a targeted fail-nyi names
        ;; the offending case + field type otherwise.
        (let [en-name (:enum target-ty)
              info    (env/env-lookup ctx :enum-env en-name)]
          (if (enum-eligible-for-as-bytes-synthesis? info (:record-env ctx))
            {:node :call
             :fn   (enum-synth-as-bytes-name en-name)
             :args [target-lo]}
            (fail-nyi!
             (str "F37 Landing 5: cannot synthesize `.as() -> Bytes` for "
                  "enum `" en-name "` — at least one payload field is not "
                  "yet bytes-encodable. Primitive (`Bool` / sized-int / "
                  "`Float` / `Double`) and `String!` payload fields encode; "
                  "nested records / atoms / containers land in later "
                  "landings.")
             call-node)))
        (let [arg-exprs-raw (mapv #(lower-expr (:value %) ctx) ordered-args)
            ;; 2026-09-04 Path 1 slice 8-B — envelope-to-raw unwrap
            ;; at method-dispatch arg-pass. Aligned with user-params
            ;; by position; skipped for the self slot and for prelude
            ;; synth methods that don't expose user-params.
            ;;
            ;; 2026-09-05 slice 8-A — inverse case: raw-to-envelope
            ;; wrap. When the callee param is now envelope (bare-T
            ;; primitive param under Path 1) and the caller passes a
            ;; raw scalar (literal `42`, or another raw), wrap in
            ;; `:c-envelope-lit` so the C signatures agree. Four
            ;; matrix cases at each (param, arg) position:
            ;;
            ;;   callee param   |  caller arg tk   |  action
            ;;   ---------------+------------------+---------
            ;;   envelope       |  envelope        |  pass through
            ;;   envelope       |  raw scalar      |  wrap :c-envelope-lit
            ;;   raw (T!/ref)   |  envelope        |  unwrap :c-value-nonnil-unwrap
            ;;   raw (T!/ref)   |  raw             |  pass through
            target-display-name
            (cond
              (and (map? target-ty) (:record target-ty)) (:record target-ty)
              (and (map? target-ty) (:atom   target-ty)) (:atom   target-ty)
              (keyword? target-ty)                       (name   target-ty)
              :else                                      (pr-str target-ty))
            arg-exprs
            (if (and user-params
                     (= (count user-params) (count ordered-args))
                     (= (count user-params) (count arg-exprs-raw)))
              (mapv (fn [i arg-lo param]
                      (let [arg-tk   (infer-type (:value (nth ordered-args i))
                                                 ctx)
                            arg-opt? (optional-tk? arg-tk)
                            param-env? (param-envelope-eligible? param ctx)]
                        (cond
                          ;; envelope param, envelope arg — pass through
                          (and param-env? arg-opt?)
                          arg-lo

                          ;; envelope param, raw scalar arg — wrap
                          param-env?
                          {:node   :c-envelope-lit
                           :c-type (param-c-type param ctx)
                           :value  arg-lo}

                          ;; raw param, envelope arg — unwrap
                          arg-opt?
                          {:node  :c-value-nonnil-unwrap
                           :inner arg-lo
                           :site  (str "method call `" target-display-name
                                       "." method-name "` arg")
                           :name  (or (:name param) (str "arg" i))}

                          ;; raw param, raw arg — pass through
                          :else
                          arg-lo)))
                    (range (count arg-exprs-raw))
                    arg-exprs-raw
                    user-params)
              ;; 2026-09-05 slice 8-A — with `user-params` absent
              ;; the primitive-method dispatch below decides per-shape
              ;; whether the emit template wants envelope or raw args.
              ;; Envelope-native templates (Int.min/max/abs, Bool.
              ;; to_string, envelope-target String methods) handle
              ;; `[:optional :T]` locals in place; raw-template
              ;; templates (String.to_int_or fallback, container
              ;; helpers not covered by the synth-container flip)
              ;; unwrap at their own emit site.
              arg-exprs-raw)
            ;; Audit F44 — List container's `add`/`remove` take the
            ;; element as `id`, so primitive callers need boxing at
            ;; the call site. Element type comes from the container's
            ;; `:element-type` field (a cxc type name string). Atoms
            ;; and records pass through as-is.
            list-add-or-remove?
            (and list-cont?
                 (contains? #{"add" "remove" "append"} method-name)
                 (= 1 (count arg-exprs)))
            arg-exprs
            (if list-add-or-remove?
              (let [arg-tk    (infer-type (:value (first ordered-args)) ctx)
                    unwrapped (unwrap-tk arg-tk)]
                (cond
                  (contains? #{:int :float :bool} unwrapped)
                  [{:node :objc-num-lit :kind :box :expr (first arg-exprs)}]

                  ;; 2026-09-17 — record args need NSValue-boxing at the
                  ;; call site so they flow into the `(id)e` container
                  ;; slot. Mirrors the list-literal record-boxing path.
                  (and (map? unwrapped) (:record unwrapped))
                  [{:node :objc-nsvalue-box
                    :inner (first arg-exprs)
                    :c-type (->c-safe (:record unwrapped))}]

                  :else arg-exprs))
              arg-exprs)]
        (cond
          (and (map? target-ty) (:record target-ty))
          {:node :call
           :fn   (c-method-name (:record target-ty) method-name)
           :args (into [target-lo] arg-exprs)}

          ;; F37 L6a — `Bytes.at(offset) -> Int`. Reads the byte at
          ;; `offset` and widens to Int64 so downstream numeric code
          ;; doesn't require an explicit cast. Bounds are the caller's
          ;; responsibility — pair with `bytes.length` when
          ;; iterating. Emits `((int64_t)((const uint8_t *)[bytes bytes])[offset])`
          ;; — one Objective-C property access + one pointer index +
          ;; a widen. No allocation, no message send in the hot path.
          (and (keyword? target-ty) (= :bytes target-ty)
               (= "at" method-name))
          (do (when-not (= 1 (count arg-exprs))
                (fail-user! (str "F37 L6a: `Bytes.at` expects exactly one "
                                 "arg (offset), got " (count arg-exprs))
                            call-node))
              {:node      :ffi-call
               :name      "cxc_bytes_at"
               :args      [target-lo (first arg-exprs)]
               :emit-c-fn (fn [[b o]]
                            (str "((int64_t)((const uint8_t *)["
                                 b " bytes])[" o "])"))})

          ;; FL-15 (2026-09-02) — pointer dereference / indexed load on
          ;; `Ptr of T`. `.deref()` emits `(*p)`; `.at(i)` emits `p[i]`.
          ;; No bounds check — raw C pointers, caller's responsibility.
          ;; Interception runs BEFORE the record/atom/list-container
          ;; branches so a pointer receiver never hits the "not a
          ;; record/atom" fail-user.
          (and (vector? target-ty) (= :ptr (first target-ty))
               (= "deref" method-name))
          (do (when-not (zero? (count arg-exprs))
                (fail-user! (str "FL-15: `Ptr of T`.deref() takes no args, got "
                                 (count arg-exprs))
                            call-node))
              {:node      :ffi-call
               :name      "cxc_ptr_deref"
               :args      [target-lo]
               :emit-c-fn (fn [[p]] (str "(*" p ")"))})

          (and (vector? target-ty) (= :ptr (first target-ty))
               (= "at" method-name))
          (do (when-not (= 1 (count arg-exprs))
                (fail-user! (str "FL-15: `Ptr of T`.at(idx) takes one arg "
                                 "(index), got " (count arg-exprs))
                            call-node))
              {:node      :ffi-call
               :name      "cxc_ptr_at"
               :args      [target-lo (first arg-exprs)]
               :emit-c-fn (fn [[p i]] (str "(" p ")[" i "]"))})

          ;; FL-17 (2026-09-02) — CString.to_string() intrinsic. NULL-
          ;; tolerant conversion so `getenv` misses return nil rather
          ;; than crashing `+stringWithUTF8String:` (which is documented
          ;; unsafe with NULL). Zero-arg; return `NSString *` or `nil`.
          (and (vector? target-ty) (= :cstring (first target-ty))
               (= "to_string" method-name))
          (do (when-not (zero? (count arg-exprs))
                (fail-user! (str "FL-17: `CString.to_string()` takes no args, "
                                 "got " (count arg-exprs))
                            call-node))
              {:node      :ffi-call
               :name      "cxc_cstring_to_string"
               :args      [target-lo]
               :emit-c-fn (fn [[c]]
                            (str "((" c ") ? [NSString stringWithUTF8String:"
                                 c "] : nil)"))})

          ;; 2026-10-04 — `Int.to_char_string()` — Unicode code-point
          ;; render. Zero-arg. `+[NSString stringWithFormat:@"%C",
          ;; (unichar)n]`. Code points 0-U+FFFF round-trip through
          ;; `.code_at(0)`; higher code points truncate to the low 16
          ;; bits (surrogate-pair encoding outside this landing's
          ;; scope — the self-host scan-string hex-escape slice only
          ;; needs 0-255, well within range).
          (and (int-family? target-ty)
               (= "to_char_string" method-name))
          (do (when-not (zero? (count arg-exprs))
                (fail-user! (str "`Int.to_char_string()` takes no args, "
                                 "got " (count arg-exprs))
                            call-node))
              {:node      :ffi-call
               :name      "cxc_int_to_char_string"
               :args      [(if envelope-target? target-lo0 target-lo)]
               :emit-c-fn (fn [[n]]
                            ;; `+stringWithCharacters:length:` (not
                            ;; `stringWithFormat:@"%C"`) so U+0000
                            ;; survives — the format path treats
                            ;; `%C` as a C-string-style terminator
                            ;; and silently truncates.
                            (if envelope-target?
                              (str "({ __auto_type __cxc_cs = (" n "); "
                                   "unichar __cxc_cu = (unichar)(__cxc_cs.value); "
                                   "__cxc_cs.present "
                                   "? [NSString stringWithCharacters:&__cxc_cu length:1] "
                                   ": @\"\"; })")
                              (str "({ unichar __cxc_cu = (unichar)(" n "); "
                                   "[NSString stringWithCharacters:&__cxc_cu length:1]; })")))})

          ;; 2i (2026-09-02) — `Int.to_string()` — decimal render.
          ;; `+[NSString stringWithFormat:@"%lld", (long long)n]`.
          ;; Zero-arg. Callers most often want this for log/error
          ;; message interpolation via String concat.
          (and (int-family? target-ty)
               (= "to_string" method-name))
          (do (when-not (zero? (count arg-exprs))
                (fail-user! (str "2i: `Int.to_string()` takes no args, "
                                 "got " (count arg-exprs))
                            call-node))
              ;; 2026-09-04 Path 1 slice 7 — envelope target. Use the
              ;; UNWRAPPED envelope (`target-lo0`, no `.value` inject)
              ;; so we can check `.present` before formatting; absent →
              ;; @"nil", present → format `.value`.
              ;;
              ;; 2026-09-05 Path 1 slice 10 — the sentinel fallback
              ;; (`CXC_INT_IS_NIL(n) ? "nil" : ...`) is dead: under
              ;; Path 1 raw `:int64` targets are `Int!` non-nil, so
              ;; the check never fires. Envelope-target and raw-`T!`
              ;; target are the only reachable shapes.
              {:node      :ffi-call
               :name      "cxc_int_to_string"
               :args      [(if envelope-target? target-lo0 target-lo)]
               :emit-c-fn (fn [[n]]
                            (if envelope-target?
                              (str "({ __auto_type __cxc_ts = (" n "); "
                                   "__cxc_ts.present "
                                   "? [NSString stringWithFormat:@\"%lld\", "
                                   "(long long)(__cxc_ts.value)] "
                                   ": @\"nil\"; })")
                              (str "[NSString stringWithFormat:@\"%lld\", "
                                   "(long long)(" n ")]")))})

          ;; BOARD-14 (2026-11-13) — int-width cast methods. Zero-arg,
          ;; emit plain C cast. Narrowing (Int!.as_int32) wraps per
          ;; C integer conversion rules. Widening (Int32!.as_int64) is
          ;; sign-preserving. Outer envelope-wrap machinery handles
          ;; nullable propagation, so we emit the unwrapped cast here.
          (and (int-family? target-ty)
               (contains? #{"as_int8" "as_int16" "as_int32" "as_int64"}
                          method-name))
          (do (when-not (zero? (count arg-exprs))
                (fail-user! (str "BOARD-14: `" method-name "` takes no args, got "
                                 (count arg-exprs))
                            call-node))
              (let [ctype (case method-name
                            "as_int8"  "int8_t"
                            "as_int16" "int16_t"
                            "as_int32" "int32_t"
                            "as_int64" "int64_t")]
                {:node      :ffi-call
                 :name      (str "cxc_" method-name)
                 :args      [target-lo]
                 :emit-c-fn (fn [[n]]
                              (str "((" ctype ")(" n "))"))}))

          ;; 2026-09-03 — `Int.abs()` / `Int.min(other)` / `Int.max(other)`.
          ;; Compile-time ternary expansion; no helper call. `abs()` is
          ;; zero-arg; `min`/`max` take exactly one Int.
          ;;
          ;; 2026-10-01 — `Int.bitand/bitor/bitxor/shl/shr(other)` added.
          ;; Compile-time to C bitwise operators. One-arg; both operands
          ;; treated as signed 64-bit (`int64_t`). Required by MT19937
          ;; and other bit-level protocols; before this, users wrote
          ;; recursive bit-by-bit observations. Spec §3.9 names these
          ;; as `Numeric.bitand` etc; module-dispatch for the `Numeric.`
          ;; prefix isn't landed yet, so the method form on `Int!` is
          ;; the available surface.
          (and (int-family? target-ty)
               (contains? #{"abs" "min" "max"
                            "bitand" "bitor" "bitxor" "shl" "shr"} method-name))
          (let [want-args (if (= "abs" method-name) 0 1)]
            (when-not (= want-args (count arg-exprs))
              (fail-user! (str "Int." method-name " takes " want-args
                               " arg(s), got " (count arg-exprs))
                          call-node))
            ;; 2026-09-04 Path 1 slice 7 — envelope target: unwrap
            ;; presence, apply raw formula on `.value`, wrap result
            ;; back in envelope. Any absent operand → envelope-nil.
            ;;
            ;; 2026-09-05 Path 1 slice 10 — sentinel fallback removed:
            ;; raw `:int64` targets under Path 1 are always `Int!` non-
            ;; nil, so the nil-propagate branch never fires. Envelope-
            ;; target and raw-`T!` are the reachable shapes; raw-`T!`
            ;; uses the naked `base-emit` (no nil check).
            ;; 2026-10-26 — min/max/abs are ternary- or negation-shaped,
            ;; so a naive text expansion `(a < b ? a : b)` emits each
            ;; operand twice. For an operand that is itself a recursive
            ;; observation call, the next-level emit sees the operand
            ;; twice, which cascades: a chain of N `min` calls expands
            ;; to O(2^N) text and exhausts the JVM during emit. Flagged
            ;; by mapgen (micro-rts-roguelite) 2026-10-22 prefab road
            ;; distance pass. Materialise operands into `__auto_type`
            ;; locals via GNU stmt-expr so each operand is emitted once.
            ;; bitand/bitor/bitxor/shl/shr use infix C operators that
            ;; name each operand once already, so they stay as direct
            ;; expressions.
            (let [base-emit (case method-name
                              "abs"    (fn [[n]]     (str "({ __auto_type __cxc_mna = (" n "); "
                                                          "__cxc_mna < 0 ? -__cxc_mna : __cxc_mna; })"))
                              "min"    (fn [[a b]]   (str "({ __auto_type __cxc_mna = (" a "); "
                                                          "__auto_type __cxc_mnb = (" b "); "
                                                          "__cxc_mna < __cxc_mnb ? __cxc_mna : __cxc_mnb; })"))
                              "max"    (fn [[a b]]   (str "({ __auto_type __cxc_mxa = (" a "); "
                                                          "__auto_type __cxc_mxb = (" b "); "
                                                          "__cxc_mxa > __cxc_mxb ? __cxc_mxa : __cxc_mxb; })"))
                              "bitand" (fn [[a b]]   (str "((" a ") & (" b "))"))
                              "bitor"  (fn [[a b]]   (str "((" a ") | (" b "))"))
                              "bitxor" (fn [[a b]]   (str "((" a ") ^ (" b "))"))
                              "shl"    (fn [[a b]]   (str "((" a ") << (" b "))"))
                              "shr"    (fn [[a b]]   (str "((" a ") >> (" b "))")))
                  opt-c     (optional-type-name
                             (type-kw->cxc-name-str target-ty))
                  target-emit (if envelope-target? target-lo0 target-lo)]
              {:node      :ffi-call
               :name      (str "cxc_int_" method-name)
               :args      (into [target-emit] arg-exprs)
               :emit-c-fn (if envelope-target?
                            (case method-name
                              "abs" (fn [[n]]
                                      (str "({ __auto_type __cxc_a = (" n "); "
                                           "__cxc_a.present "
                                           "? (" opt-c "){.present = 1, .value = "
                                           (base-emit ["__cxc_a.value"]) "} "
                                           ": (" opt-c "){.present = 0}; })"))
                              (fn [[a b]]
                                (str "({ __auto_type __cxc_al = (" a "); "
                                     "__auto_type __cxc_bl = (" b "); "
                                     "(__cxc_al.present && __cxc_bl.present) "
                                     "? (" opt-c "){.present = 1, .value = "
                                     (base-emit ["__cxc_al.value" "__cxc_bl.value"]) "} "
                                     ": (" opt-c "){.present = 0}; })")))
                            base-emit)}))

          ;; hickey-cycle-296 — `Bool.to_int()` — true → 1, false → 0.
          ;; Non-envelope input only; nullable Bool must unwrap via
          ;; `?? false` first. Bool storage is already BOOL (0 or 1
          ;; in ObjC), so the cast is zero-cost at the C level.
          (and (= :bool target-ty)
               (= "to_int" method-name))
          (do (when-not (zero? (count arg-exprs))
                (fail-user! (str "Bool.to_int() takes no args, got "
                                 (count arg-exprs))
                            call-node))
              (when envelope-target?
                (fail-user! (str "Bool.to_int() on a nullable Bool — unwrap "
                                 "with `?? false` first; cxc does not "
                                 "silently coerce nil to 0.")
                            call-node))
              {:node      :ffi-call
               :name      "cxc_bool_to_int"
               :args      [target-lo]
               :emit-c-fn (fn [[b]]
                            (str "((int64_t)(" b "))"))})

          ;; 2026-09-03 — `Bool.to_string()` — literal "true"/"false".
          (and (= :bool target-ty)
               (= "to_string" method-name))
          (do (when-not (zero? (count arg-exprs))
                (fail-user! (str "Bool.to_string() takes no args, got "
                                 (count arg-exprs))
                            call-node))
              ;; 2026-09-04 Gap 6 — sentinel-aware. `-1` (nil) renders
              ;; as "nil", `1` (true) as "true", `0` (false) as "false".
              ;; Pre-Gap-6 emit assumed 0/1 storage and used C's raw
              ;; truthiness, which would silently render nil-Bool as
              ;; "true" (since -1 is truthy in C).
              ;;
              ;; 2026-09-04 Path 1 slice 7 — envelope target routes
              ;; to `.present ? (.value ? "true" : "false") : "nil"`.
              {:node      :ffi-call
               :name      "cxc_bool_to_string"
               :args      [(if envelope-target? target-lo0 target-lo)]
               :emit-c-fn (fn [[b]]
                            (if envelope-target?
                              (str "({ __auto_type __cxc_bs = (" b "); "
                                   "__cxc_bs.present "
                                   "? (__cxc_bs.value ? @\"true\" : @\"false\") "
                                   ": @\"nil\"; })")
                              (str "({ int __cxc_b = (" b "); "
                                   "(__cxc_b == -1) ? @\"nil\" "
                                   ": ((__cxc_b) ? @\"true\" : @\"false\"); })")))})

          ;; hickey-cycle-303 — `Float.to_string()`. `+[NSString
          ;; stringWithFormat:@"%f", (double)v]`. Zero-arg. Enables
          ;; universal to_string() wrapping for the print →
          ;; console.write rewrite.
          (and (float-family? target-ty)
               (= "to_string" method-name))
          (do (when-not (zero? (count arg-exprs))
                (fail-user! (str "Float.to_string() takes no args, got "
                                 (count arg-exprs))
                            call-node))
              {:node      :ffi-call
               :name      "cxc_float_to_string"
               :args      [target-lo]
               :emit-c-fn (fn [[v]]
                            (str "[NSString stringWithFormat:@\"%f\", "
                                 "(double)(" v ")]"))})

          ;; 2026-09-03 — String helpers. All zero- or one-arg; nil-
          ;; tolerant via ObjC nil-messaging on the receiver (nil recv
          ;; yields 0/NO/nil per the method's return type).
          (and (= :string target-ty)
               (contains? #{"length" "contains" "starts_with" "ends_with"
                            "substring" "index_of" "trim" "replace"
                            "to_int_or" "to_bool_or" "to_double_or"
                            "uppercase" "lowercase" "to_bytes"
                            "path_join" "basename" "dirname" "extension"
                            "trim_prefix" "trim_suffix"
                            "repeat" "pad_left" "pad_right"
                            "split" "code_at" "compare_to"
                            "from_base64" "from_hex"
                            "not_empty" "to_string"}
                          method-name))
          (let [want-args (case method-name
                            ("length" "trim" "uppercase" "lowercase" "to_bytes"
                             "basename" "dirname" "extension"
                             "from_base64" "from_hex"
                             "not_empty" "to_string") 0
                            ("substring" "replace" "pad_left" "pad_right") 2
                            1)]
            (when-not (= want-args (count arg-exprs))
              (fail-user! (str "String." method-name " takes "
                               want-args " arg(s), got " (count arg-exprs))
                          call-node))
            (case method-name
              "length"
              {:node :ffi-call :name "cxc_string_length"
               :args [target-lo]
               :emit-c-fn (fn [[s]] (str "((int64_t)[(" s ") length])"))}
              "contains"
              {:node :ffi-call :name "cxc_string_contains"
               :args [target-lo (first arg-exprs)]
               :emit-c-fn (fn [[s sub]]
                            (str "([(" s ") containsString:(" sub ")])"))}
              "starts_with"
              {:node :ffi-call :name "cxc_string_starts_with"
               :args [target-lo (first arg-exprs)]
               :emit-c-fn (fn [[s pre]]
                            (str "([(" s ") hasPrefix:(" pre ")])"))}
              "ends_with"
              {:node :ffi-call :name "cxc_string_ends_with"
               :args [target-lo (first arg-exprs)]
               :emit-c-fn (fn [[s suf]]
                            (str "([(" s ") hasSuffix:(" suf ")])"))}
              "substring"
              {:node :ffi-call :name "cxc_string_substring"
               :args (into [target-lo] arg-exprs)
               :emit-c-fn (fn [[s start len]]
                            (str "({ NSString *__s = (" s "); "
                                 "NSUInteger __st = (NSUInteger)(" start "); "
                                 "NSUInteger __ln = (NSUInteger)(" len "); "
                                 "NSString *__r = nil; "
                                 "if (__s && __st + __ln <= __s.length) { "
                                 "__r = [__s substringWithRange:"
                                 "NSMakeRange(__st, __ln)]; } "
                                 "__r; })"))}
              "index_of"
              {:node :ffi-call :name "cxc_string_index_of"
               :args [target-lo (first arg-exprs)]
               :emit-c-fn (fn [[s sub]]
                            ;; NSNotFound → -1 (NSNotFound is
                            ;; NSUIntegerMax which would truncate to
                            ;; -1 when cast to int64_t, but the
                            ;; explicit branch is clearer).
                            (str "({ NSRange __r = [(" s ") rangeOfString:(" sub ")]; "
                                 "(__r.location == NSNotFound) ? (int64_t)-1 "
                                 ": (int64_t)__r.location; })"))}
              "trim"
              {:node :ffi-call :name "cxc_string_trim"
               :args [target-lo]
               :emit-c-fn (fn [[s]]
                            (str "[(" s ") "
                                 "stringByTrimmingCharactersInSet:"
                                 "[NSCharacterSet whitespaceAndNewlineCharacterSet]]"))}
              ;; hickey-cycle-293 (2026-11-23) — `.not_empty()` returns
              ;; the receiver when length > 0, else nil. Names the
              ;; empty→absent conversion explicitly so `combined.not_
              ;; empty() ?? fallback` reads as "value or default" with
              ;; only existing primitives. nil-receiver returns nil
              ;; via ObjC nil-messaging (`[nil length]` is 0, ? falls
              ;; to else, yielding nil) — safe by construction.
              "not_empty"
              {:node :ffi-call :name "cxc_string_not_empty"
               :args [target-lo]
               :emit-c-fn (fn [[s]]
                            (str "({ NSString *__s = (" s "); "
                                 "([__s length] > 0) ? __s : (NSString *)nil; })"))}
              ;; hickey-cycle-303 (2026-11-24) — `.to_string()` on String
              ;; is identity. Lets the mass print(x) → console.write(x
              ;; .to_string()) migration land universally without having
              ;; to branch per arg type at the call-site. Zero-cost at
              ;; runtime (NSString reference pass-through).
              "to_string"
              {:node :ffi-call :name "cxc_string_to_string_identity"
               :args [target-lo]
               :emit-c-fn (fn [[s]] (str "(" s ")"))}
              "replace"
              {:node :ffi-call :name "cxc_string_replace"
               :args (into [target-lo] arg-exprs)
               :emit-c-fn (fn [[s from to]]
                            (str "[(" s ") "
                                 "stringByReplacingOccurrencesOfString:(" from ") "
                                 "withString:(" to ")]"))}
              "uppercase"
              {:node :ffi-call :name "cxc_string_uppercase"
               :args [target-lo]
               :emit-c-fn (fn [[s]] (str "[(" s ") uppercaseString]"))}
              "lowercase"
              {:node :ffi-call :name "cxc_string_lowercase"
               :args [target-lo]
               :emit-c-fn (fn [[s]] (str "[(" s ") lowercaseString]"))}
              "to_bytes"
              {:node :ffi-call :name "cxc_string_to_bytes"
               :args [target-lo]
               :emit-c-fn (fn [[s]]
                            (str "({ NSString *__s = (" s "); "
                                 "NSMutableData *__r = nil; "
                                 "if (__s) { "
                                 "NSData *__d = [__s dataUsingEncoding:"
                                 "NSUTF8StringEncoding]; "
                                 "if (__d) __r = [__d mutableCopy]; } "
                                 "__r; })"))}
              "path_join"
              {:node :ffi-call :name "cxc_string_path_join"
               :args (into [target-lo] arg-exprs)
               :emit-c-fn (fn [[s sub]]
                            (str "[(" s ") stringByAppendingPathComponent:("
                                 sub ")]"))}
              "basename"
              {:node :ffi-call :name "cxc_string_basename"
               :args [target-lo]
               :emit-c-fn (fn [[s]] (str "[(" s ") lastPathComponent]"))}
              "dirname"
              {:node :ffi-call :name "cxc_string_dirname"
               :args [target-lo]
               :emit-c-fn (fn [[s]]
                            (str "[(" s ") stringByDeletingLastPathComponent]"))}
              "extension"
              {:node :ffi-call :name "cxc_string_extension"
               :args [target-lo]
               :emit-c-fn (fn [[s]] (str "[(" s ") pathExtension]"))}
              "to_int_or"
              (let [fb (primitive-raw-c-arg
                         (first arg-exprs)
                         (:value (first ordered-args))
                         ctx
                         "primitive method `string.to_int_or` arg"
                         "fallback")]
                {:node :ffi-call :name "cxc_string_to_int_or"
                 :args [target-lo fb]
                 :emit-c-fn (fn [[s fb]]
                              (str "({ NSString *__s = (" s "); "
                                   "int64_t __fb = (int64_t)(" fb "); "
                                   "int64_t __r = __fb; "
                                   "if (__s) { "
                                   "NSScanner *__sc = [NSScanner scannerWithString:__s]; "
                                   "long long __v = 0; "
                                   "if ([__sc scanLongLong:&__v] && [__sc isAtEnd]) "
                                   "{ __r = (int64_t)__v; } } "
                                   "__r; })"))})
              "to_bool_or"
              (let [fb (primitive-raw-c-arg
                         (first arg-exprs)
                         (:value (first ordered-args))
                         ctx
                         "primitive method `string.to_bool_or` arg"
                         "fallback")]
                {:node :ffi-call :name "cxc_string_to_bool_or"
                 :args [target-lo fb]
                 :emit-c-fn (fn [[s fb]]
                              (str "({ NSString *__s = (" s "); "
                                   "BOOL __fb = (BOOL)(" fb "); "
                                   "BOOL __r = __fb; "
                                   "if (__s) { "
                                   "NSString *__l = [__s lowercaseString]; "
                                   "if ([__l isEqualToString:@\"true\"] "
                                   "|| [__l isEqualToString:@\"yes\"] "
                                   "|| [__l isEqualToString:@\"1\"] "
                                   "|| [__l isEqualToString:@\"on\"]) __r = YES; "
                                   "else if ([__l isEqualToString:@\"false\"] "
                                   "|| [__l isEqualToString:@\"no\"] "
                                   "|| [__l isEqualToString:@\"0\"] "
                                   "|| [__l isEqualToString:@\"off\"]) __r = NO; } "
                                   "__r; })"))})
              "to_double_or"
              ;; 2026-10-04 — mirrors `.to_int_or` shape. Parses the
              ;; receiver as a strict Double (NSScanner + `isAtEnd`
              ;; discipline) and returns the fallback when parsing
              ;; fails or when any trailing characters remain. nil
              ;; receiver returns the fallback. The strict-end check
              ;; keeps `"1.5x"` from being accepted as 1.5 (matches
              ;; Clojure's `(Double/parseDouble)` which throws on
              ;; trailing garbage).
              (let [fb (primitive-raw-c-arg
                         (first arg-exprs)
                         (:value (first ordered-args))
                         ctx
                         "primitive method `string.to_double_or` arg"
                         "fallback")]
                {:node :ffi-call :name "cxc_string_to_double_or"
                 :args [target-lo fb]
                 :emit-c-fn (fn [[s fb]]
                              (str "({ NSString *__s = (" s "); "
                                   "double __fb = (double)(" fb "); "
                                   "double __r = __fb; "
                                   "if (__s) { "
                                   "NSScanner *__sc = [NSScanner scannerWithString:__s]; "
                                   "double __v = 0; "
                                   "if ([__sc scanDouble:&__v] && [__sc isAtEnd]) "
                                   "{ __r = __v; } } "
                                   "__r; })"))})
              "trim_prefix"
              {:node :ffi-call :name "cxc_string_trim_prefix"
               :args [target-lo (first arg-exprs)]
               :emit-c-fn (fn [[s pre]]
                            (str "({ NSString *__s = (" s "); "
                                 "NSString *__p = (" pre "); "
                                 "(__s && __p && [__s hasPrefix:__p]) "
                                 "? [__s substringFromIndex:__p.length] "
                                 ": __s; })"))}
              "trim_suffix"
              {:node :ffi-call :name "cxc_string_trim_suffix"
               :args [target-lo (first arg-exprs)]
               :emit-c-fn (fn [[s suf]]
                            (str "({ NSString *__s = (" s "); "
                                 "NSString *__q = (" suf "); "
                                 "(__s && __q && [__s hasSuffix:__q]) "
                                 "? [__s substringToIndex:(__s.length - __q.length)] "
                                 ": __s; })"))}
              "repeat"
              {:node :ffi-call :name "cxc_string_repeat"
               :args [target-lo (first arg-exprs)]
               :emit-c-fn (fn [[s n]]
                            (str "({ NSString *__s = (" s "); "
                                 "int64_t __n = (int64_t)(" n "); "
                                 "NSMutableString *__r = [NSMutableString string]; "
                                 "if (__s && __n > 0) { "
                                 "for (int64_t __i = 0; __i < __n; ++__i) "
                                 "[__r appendString:__s]; } "
                                 "(NSString *)__r; })"))}
              "pad_left"
              {:node :ffi-call :name "cxc_string_pad_left"
               :args (into [target-lo] arg-exprs)
               :emit-c-fn (fn [[s n ch]]
                            (str "({ NSString *__s = (" s "); "
                                 "int64_t __n = (int64_t)(" n "); "
                                 "NSString *__c = (" ch "); "
                                 "if (__s && __c && __c.length > 0 && "
                                 "(int64_t)__s.length < __n) { "
                                 "NSUInteger __pad = (NSUInteger)(__n - (int64_t)__s.length); "
                                 "NSMutableString *__r = [NSMutableString string]; "
                                 "for (NSUInteger __i = 0; __i < __pad; ++__i) "
                                 "[__r appendString:[__c substringToIndex:1]]; "
                                 "[__r appendString:__s]; __s = (NSString *)__r; } "
                                 "__s; })"))}
              "pad_right"
              {:node :ffi-call :name "cxc_string_pad_right"
               :args (into [target-lo] arg-exprs)
               :emit-c-fn (fn [[s n ch]]
                            (str "({ NSString *__s = (" s "); "
                                 "int64_t __n = (int64_t)(" n "); "
                                 "NSString *__c = (" ch "); "
                                 "if (__s && __c && __c.length > 0 && "
                                 "(int64_t)__s.length < __n) { "
                                 "NSUInteger __pad = (NSUInteger)(__n - (int64_t)__s.length); "
                                 "NSMutableString *__r = [NSMutableString stringWithString:__s]; "
                                 "for (NSUInteger __i = 0; __i < __pad; ++__i) "
                                 "[__r appendString:[__c substringToIndex:1]]; "
                                 "__s = (NSString *)__r; } "
                                 "__s; })"))}
              ;; 2026-10-04 — `.code_at(i) -> Int`, ASCII-safe. Returns
              ;; the UTF-16 code unit at index i widened to Int, which
              ;; coincides with the raw byte for inputs in 0 to 127. Not
              ;; a general code-point reader, non-ASCII inputs return the
              ;; UTF-16 code unit which differs from the UTF-8 bytes.
              ;; Returns -1 for a nil receiver or an out-of-range index so
              ;; callers can short-circuit without crashing on NSException.
              ;; One fewer NSData allocation per iteration vs
              ;; `.to_bytes().at(cursor)`, roughly a 10x speedup on the
              ;; chapter 4 atom-loop slices on long inputs.
              "code_at"
              {:node :ffi-call :name "cxc_string_code_at"
               :args [target-lo (first arg-exprs)]
               :emit-c-fn (fn [[s i]]
                            (str "({ NSString *__s = (" s "); "
                                 "int64_t __i = (int64_t)(" i "); "
                                 "int64_t __r = (int64_t)-1; "
                                 "if (__s && __i >= 0 && "
                                 "__i < (int64_t)__s.length) { "
                                 "__r = (int64_t)[__s "
                                 "characterAtIndex:(NSUInteger)__i]; } "
                                 "__r; })"))}
              ;; 2026-10-04 — `.split(sep) -> String`, interim surface.
              ;; Returns a newline-joined String of the components,
              ;; matching the pattern used by `native_fs_list_dir` until
              ;; List-of-T from native lands. Nil receiver or nil sep
              ;; yields the empty string. Empty sep yields the receiver
              ;; verbatim (NSString raises on empty separator so we
              ;; short-circuit). Edge case, the component boundary at
              ;; a `\n` inside receiver or sep is lossy under this
              ;; interim encoding, documented and accepted until the
              ;; real List return lands.
              "split"
              {:node :ffi-call :name "cxc_string_split"
               :args [target-lo (first arg-exprs)]
               :emit-c-fn (fn [[s sep]]
                            (str "({ NSString *__s = (" s "); "
                                 "NSString *__sep = (" sep "); "
                                 "NSString *__r = @\"\"; "
                                 "if (__s && __sep) { "
                                 "if (__sep.length == 0) { __r = __s; } "
                                 "else { NSArray *__a = [__s "
                                 "componentsSeparatedByString:__sep]; "
                                 "__r = [__a componentsJoinedByString:@\"\\n\"]; "
                                 "} } "
                                 "__r; })"))}
              ;; 2026-10-04 — `.compare_to(other) -> Int`, strcmp
              ;; shape on UTF-8 byte order. Negative when self sorts
              ;; before other, 0 when equal, positive after. Uses
              ;; `strcmp` on `-UTF8String` buffers so the ordering is
              ;; byte-wise identical to C's strcmp — ASCII-sort-safe
              ;; without pulling in locale-aware collation.
              ;; Nil-tolerant: nil self sorts first (-1), nil other
              ;; sorts last (1), both nil equal (0).
              "compare_to"
              {:node :ffi-call :name "cxc_string_compare_to"
               :args [target-lo (first arg-exprs)]
               :emit-c-fn (fn [[a b]]
                            (str "({ NSString *__a = (" a "); "
                                 "NSString *__b = (" b "); "
                                 "int64_t __r = 0; "
                                 "if (__a == __b) { __r = 0; } "
                                 "else if (!__a) { __r = -1; } "
                                 "else if (!__b) { __r = 1; } "
                                 "else { int __c = strcmp("
                                 "__a.UTF8String, __b.UTF8String); "
                                 "__r = (int64_t)(__c < 0 ? -1 : "
                                 "(__c > 0 ? 1 : 0)); } "
                                 "__r; })"))}
              ;; BOARD-27 (hickey-cycle-261 2026-11-14) — base64
              ;; decode on String. Backed by Foundation's
              ;; -initWithBase64EncodedString:options:, which returns
              ;; nil on invalid input (characters outside the base64
              ;; alphabet, bad padding). Returns nullable Bytes
              ;; (NSMutableData) so the caller can fence the failure
              ;; at the boundary via `?? fallback`.
              "from_base64"
              {:node :ffi-call :name "cxc_string_from_base64"
               :args [target-lo]
               :emit-c-fn (fn [[s]]
                            (str "({ NSString *__s = (" s "); "
                                 "NSMutableData *__r = nil; "
                                 "if (__s) { "
                                 "NSData *__d = [[NSData alloc] "
                                 "initWithBase64EncodedString:__s "
                                 "options:0]; "
                                 "if (__d) __r = [__d mutableCopy]; } "
                                 "__r; })"))}
              ;; BOARD-27 — hex decode on String. Accepts even-length
              ;; strings of [0-9a-fA-F]+; anything else yields nil.
              ;; Pair with `.length == expected` at the call site when
              ;; a fixed-width hex (colour code, uuid tail, etc.) is
              ;; required.
              "from_hex"
              {:node :ffi-call :name "cxc_string_from_hex"
               :args [target-lo]
               :emit-c-fn (fn [[s]]
                            (str "({ NSString *__s = (" s "); "
                                 "NSMutableData *__r = nil; "
                                 "if (__s) { "
                                 "NSUInteger __n = __s.length; "
                                 "if ((__n % 2) == 0) { "
                                 "NSMutableData *__d = "
                                 "[NSMutableData dataWithCapacity:(__n / 2)]; "
                                 "BOOL __ok = YES; "
                                 "for (NSUInteger __i = 0; "
                                 "__i < __n && __ok; __i += 2) { "
                                 "unichar __h = [__s characterAtIndex:__i]; "
                                 "unichar __l = [__s characterAtIndex:(__i + 1)]; "
                                 "int __hi = (__h >= '0' && __h <= '9') "
                                 "? (int)(__h - '0') : "
                                 "(__h >= 'a' && __h <= 'f') "
                                 "? (int)(__h - 'a' + 10) : "
                                 "(__h >= 'A' && __h <= 'F') "
                                 "? (int)(__h - 'A' + 10) : -1; "
                                 "int __lo = (__l >= '0' && __l <= '9') "
                                 "? (int)(__l - '0') : "
                                 "(__l >= 'a' && __l <= 'f') "
                                 "? (int)(__l - 'a' + 10) : "
                                 "(__l >= 'A' && __l <= 'F') "
                                 "? (int)(__l - 'A' + 10) : -1; "
                                 "if (__hi < 0 || __lo < 0) { "
                                 "__ok = NO; break; } "
                                 "uint8_t __byte = "
                                 "(uint8_t)((__hi << 4) | __lo); "
                                 "[__d appendBytes:&__byte length:1]; } "
                                 "if (__ok) __r = __d; } } "
                                 "__r; })"))}))

          ;; F37 L6a — `Bytes.slice(start: Int, length: Int) -> Bytes`.
          ;; Emits `[(NSMutableData *)[bytes subdataWithRange:NSMakeRange(start, length)] mutableCopy]`
          ;; — Foundation's -subdataWithRange returns an immutable
          ;; NSData; -mutableCopy up-converts to NSMutableData so the
          ;; result keeps the same C-level type as Bytes elsewhere.
          ;; One allocation per call. Two-positional-arg shape is the
          ;; interim MVP surface — Range grammar hasn't landed yet.
          (and (keyword? target-ty) (= :bytes target-ty)
               (= "slice" method-name))
          (do (when-not (= 2 (count arg-exprs))
                (fail-user! (str "F37 L6a: `Bytes.slice` expects exactly two "
                                 "args (start, length), got " (count arg-exprs))
                            call-node))
              {:node      :ffi-call
               :name      "cxc_bytes_slice"
               :args      (into [target-lo] arg-exprs)
               :emit-c-fn (fn [[b s l]]
                            (str "[[" b " subdataWithRange:NSMakeRange("
                                 s ", " l ")] mutableCopy]"))})

          ;; 2026-09-03 — `Bytes.to_string() -> String`. UTF-8-decode
          ;; the NSData into an NSString. Nil bytes → nil String;
          ;; non-UTF-8 sequences also return nil (Foundation's
          ;; -initWithData:encoding: contract). Round-trips
          ;; `String.to_bytes()`.
          (and (keyword? target-ty) (= :bytes target-ty)
               (= "to_string" method-name))
          (do (when-not (zero? (count arg-exprs))
                (fail-user! (str "Bytes.to_string() takes no args, got "
                                 (count arg-exprs))
                            call-node))
              {:node      :ffi-call
               :name      "cxc_bytes_to_string"
               :args      [target-lo]
               :emit-c-fn (fn [[b]]
                            (str "({ NSMutableData *__b = (" b "); "
                                 "NSString *__r = nil; "
                                 "if (__b) { __r = [[NSString alloc] "
                                 "initWithData:(NSData *)__b "
                                 "encoding:NSUTF8StringEncoding]; } "
                                 "__r; })"))})

          ;; BOARD-27 (hickey-cycle-261 2026-11-14) — base64 encode
          ;; on Bytes. Foundation's -base64EncodedStringWithOptions:
          ;; never fails on a non-nil receiver; nil Bytes yields nil
          ;; String.
          (and (keyword? target-ty) (= :bytes target-ty)
               (= "base64" method-name))
          (do (when-not (zero? (count arg-exprs))
                (fail-user! (str "Bytes.base64() takes no args, got "
                                 (count arg-exprs))
                            call-node))
              {:node      :ffi-call
               :name      "cxc_bytes_base64"
               :args      [target-lo]
               :emit-c-fn (fn [[b]]
                            (str "({ NSMutableData *__b = (" b "); "
                                 "NSString *__r = nil; "
                                 "if (__b) { __r = [(NSData *)__b "
                                 "base64EncodedStringWithOptions:0]; } "
                                 "__r; })"))})

          ;; BOARD-27 — hex encode on Bytes. Emits lowercase hex,
          ;; two chars per byte, no separator, no `0x` prefix. nil
          ;; Bytes yields nil String. Pair with the inverse on
          ;; String: `s.from_hex() ?? Bytes.default()`.
          (and (keyword? target-ty) (= :bytes target-ty)
               (= "to_hex" method-name))
          (do (when-not (zero? (count arg-exprs))
                (fail-user! (str "Bytes.to_hex() takes no args, got "
                                 (count arg-exprs))
                            call-node))
              {:node      :ffi-call
               :name      "cxc_bytes_to_hex"
               :args      [target-lo]
               :emit-c-fn (fn [[b]]
                            (str "({ NSMutableData *__b = (" b "); "
                                 "NSString *__r = nil; "
                                 "if (__b) { "
                                 "NSUInteger __n = __b.length; "
                                 "const uint8_t *__p = "
                                 "(const uint8_t *)[__b bytes]; "
                                 "NSMutableString *__s = "
                                 "[NSMutableString stringWithCapacity:(__n * 2)]; "
                                 "for (NSUInteger __i = 0; __i < __n; ++__i) "
                                 "[__s appendFormat:@\"%02x\", __p[__i]]; "
                                 "__r = __s; } "
                                 "__r; })"))})

          (and (map? target-ty) (:atom target-ty))
          (let [atom-name   (:atom target-ty)
                atom-entry  (env/env-lookup ctx :atom-env atom-name)
                m           (get-in atom-entry [:method-index method-name])
                o           (get-in atom-entry [:observable-index method-name])
                _           (when (and (nil? m) (nil? o))
                              (let [list?   (= :list-container (:kind atom-entry))
                                    ;; hickey-cycle-312 Phase 2 — Seq
                                    ;; receivers also surface min_by /
                                    ;; max_by / first via `.to_list()`
                                    ;; delegation; mirror the hint so
                                    ;; typos on Seq read the same
                                    ;; available-methods list as List.
                                    seq?    (= :seq-container (:kind atom-entry))
                                    base    (concat (keys (:method-index atom-entry))
                                                    (keys (:observable-index atom-entry)))
                                    sugars  (when (or list? seq?) ["min_by" "max_by" "first"])
                                    methods (sort (distinct (concat base sugars)))
                                    ;; DIS-020 — method-name matches a lifecycle
                                    ;; message trigger. User tried to dispatch
                                    ;; a transition via `.` syntax (common in
                                    ;; List callbacks). Name the mode distinction
                                    ;; and the two valid dispatch forms. Found
                                    ;; via mapgen project 2026-10-21.
                                    transition-msg? (contains? (:message-index atom-entry) method-name)
                                    hint    (cond
                                              transition-msg?
                                              (str " — `" method-name "` is a lifecycle "
                                                   "message, not a method. Dispatch it "
                                                   "with `|> <receiver>." method-name
                                                   "(…)` from inside a `then:` body "
                                                   "(sync send), or `<receiver> :> "
                                                   method-name "(…)` for an async send. "
                                                   "Method dispatch (`.` syntax inside "
                                                   "callbacks and expressions) resolves "
                                                   "only observations and methods.")
                                              (seq methods)
                                              (str " — available: "
                                                   (str/join ", " methods)))]
                                (fail-user! (str "method/observable `" method-name "` on atom `"
                                                atom-name "`" hint) call-node)))
                ;; F67 L2: parametric observables carry `:params`; a call
                ;; with args must supply exactly those params.
                _           (when (and o (seq arg-exprs)
                                       (not= (count arg-exprs) (count (:params o))))
                              (fail-user! (str "observable `" method-name "` called with "
                                              (count arg-exprs) " args but declares "
                                              (count (:params o)) " params")
                                         call-node))
                param-names (cond
                              m (mapv :name (rest (:params m)))
                              (and o (seq (:params o))) (mapv :name (:params o))
                              :else [])
                msg-send    {:node     :objc-msg
                             :recv     target-lo
                             :selector (objc-method-selector method-name param-names)
                             :args     arg-exprs}
                ;; F39 L8 (spec §4.10.9) — nil-receiver fallback dispatch.
                ;; If the callee atom declares an `on_nil:` entry for this
                ;; method, wrap the message send in a guarded ternary:
                ;;   (recv != nil) ? [recv msg...] : <fallback>
                ;; Eval-once discipline on `recv` via a GNU stmt-expr in
                ;; the emit shape (:c-on-nil-dispatch), matching L6-ref
                ;; and L5b-ii-d's single-eval patterns for side-effecting
                ;; receivers (`Counter().other.method()` chains).
                on-nil-expr (get-in atom-entry [:on-nil-entries method-name])
                ;; 2026-09-05 slice 10 — the sentinel-fallback dispatch
                ;; for primitive-returning nullable-receiver calls is
                ;; retired. Bare-T primitive returns are envelope now,
                ;; and ObjC nil-messaging returns a zero-init envelope
                ;; struct (`{present=0}`) which is *exactly* nil at the
                ;; envelope semantics — no wrapper required.
                ;; Method info stores raw `:cxc-return-ty-node`; observables
                ;; store the raw type as `:return-type` on `o` (parser sets
                ;; it whenever `:- T` is present). Both preserve the
                ;; `:type-nonnil` wrap needed to decide the T!-return
                ;; branch below.
                ret-node    (or (:cxc-return-ty-node m)
                                (:return-type o)
                                (when-let [ty-name (:cxc-return-ty m)]
                                  {:node :type-ref :name ty-name}))
                ret-nonnil? (= :type-nonnil (:node ret-node))
                recv-nonnil? (expr-nonnil? (:target dot) ctx)
                ;; 2026-09-04 Gap 2 — a `T!` primitive return on a
                ;; nullable receiver is a spec §3.6.1 nonnil contract
                ;; violation: ObjC nil-messaging would silently return
                ;; 0/false/0.0 for the sentinel primitive types, but
                ;; the `!` promises never-nil. Emit a runtime check
                ;; that fires `cxc_nonnil_violation` when receiver is
                ;; nil. Only for sentinel-lifted primitives (Int/Bool/
                ;; Float/Double + widths) — non-primitive `!` returns
                ;; already have their own runtime-binding checks.
                t-bang-primitive-ret?
                ;; 2026-09-05 slice 10 — swapped from `primitive-nil-
                ;; sentinel` to `primitive-envelope-eligible?` so UInt
                ;; families are also covered. The property we need is
                ;; "ObjC nil-messaging returns silent 0 for this
                ;; primitive C type," which applies uniformly to all
                ;; scalar families (int/uint/bool/float), not the
                ;; narrower sentinel-having subset.
                (and (or m o) ret-nonnil?
                     (let [inner (:inner ret-node)
                           ty    (case (:node inner)
                                   :type-ref (:name inner)
                                   nil)]
                       (and ty
                            (try
                              (primitive-envelope-eligible?
                                (cxc-type->type-kw ty ctx call-node))
                              (catch Exception _ nil)))))]
            (cond
              on-nil-expr
              {:node     :c-on-nil-dispatch
               :recv     target-lo
               :send     msg-send
               :fallback (lower-expr on-nil-expr ctx)}

              (and t-bang-primitive-ret? (not recv-nonnil?))
              {:node       :c-nonnil-return-guard
               :recv       target-lo
               :send       msg-send
               :site-label (str "atom `" atom-name "` method `"
                                method-name "` non-null primitive return "
                                "called on nullable receiver")}

              :else msg-send))

          :else
          (fail-user! "method call on non-record/non-atom target" call-node)))))))))))))))))))

(def ^:private statement-node-kinds
  #{:expr-stmt :emit :break-stmt :continue-stmt :while-stmt
    :let-stmt :if-stmt :block})

(defn- lambda-body-stmts
  "Extract the sequence of body statements from a lambda AST node.
   `body` may be:
   - a `:block` wrapping multi-statement form → return its stmts
   - a `:do-block-expr` (from `l => def: <indent-block>` per the
     2026-09-20 multi-stmt lambda landing) → return its stmts
     directly; wrapping as `:expr-stmt` would round-trip through
     lower-expr's `:c-stmt-expr` which the emitter doesn't accept
     as a stmt
   - a bare statement node → wrap in a single-element vector
   - a bare expression (post-F20 REJECTED: `xs.for_each(e =>
     print(e))` gives lambda body as raw `:call`) → wrap in
     `:expr-stmt` so downstream stmt-lowering works uniformly"
  [lambda-node]
  (let [body (:body lambda-node)]
    (cond
      (nil? body) []
      (and (map? body) (= :block (:node body))) (:stmts body)
      (and (map? body) (= :do-block-expr (:node body))) (:stmts body)
      (and (map? body) (contains? statement-node-kinds (:node body))) [body]
      :else [{:node :expr-stmt :expr body}])))

(defn- unbox-prelude-for-element
  "Given the block's raw id-typed parameter name (`_cxc_e`) and the
   user-declared lambda param name + element type, produce zero or
   one prelude statements that bind the user name at the correct
   primitive/pointer type inside the block body.

   - :int   → `int64_t <name> = [<raw> longLongValue];`
   - :float → `double <name> = [<raw> doubleValue];`
   - width variants: use the picked C type + NSNumber accessor
   - atom   → `<AtomType> *<name> = (<AtomType> *)<raw>;`
   - id/other → no prelude; user name is bound directly to raw id"
  [raw-name user-name element-type-kw]
  (cond
    (int-family? element-type-kw)
    (let [c-ty     (type-kw->c-type element-type-kw nil)
          nsnum-fn (case (int (int-bit-width element-type-kw))
                     8  "charValue"
                     16 "shortValue"
                     32 "intValue"
                     "longLongValue")]
      [{:node :raw-c
        :text (str c-ty " " user-name " = [" raw-name " " nsnum-fn "];")}])

    (float-family? element-type-kw)
    (let [c-ty     (type-kw->c-type element-type-kw nil)
          nsnum-fn (if (= [:float 32] element-type-kw)
                     "floatValue"
                     "doubleValue")]
      [{:node :raw-c
        :text (str c-ty " " user-name " = [" raw-name " " nsnum-fn "];")}])

    (and (map? element-type-kw) (:atom element-type-kw))
    [{:node :raw-c
      :text (str (:atom element-type-kw) " *" user-name
                 " = (" (:atom element-type-kw) " *)" raw-name ";")}]

    ;; F65 — String is NSString *; bind with the correct static type
    ;; so downstream reads/methods see NSString, not id.
    (= :string element-type-kw)
    [{:node :raw-c
      :text (str "NSString *" user-name " = (NSString *)" raw-name ";")}]

    ;; 2026-09-03 — Bool: NSNumber (@YES/@NO) → BOOL via -boolValue.
    ;; Without this branch, the raw id-typed param falls through to
    ;; the else clause and every element reads as truthy (any non-nil
    ;; id is truthy in ObjC), silently swallowing the actual value.
    (= :bool element-type-kw)
    [{:node :raw-c
      :text (str "BOOL " user-name " = [" raw-name " boolValue];")}]

    ;; 2026-09-03 — Bytes: raw NSMutableData * cast so downstream
    ;; `.length` / `.slice(...)` / `.to_string()` see the correct
    ;; type. Same shape as the atom-typed branch above but with
    ;; the primitive class name.
    (= :bytes element-type-kw)
    [{:node :raw-c
      :text (str "NSMutableData *" user-name " = (NSMutableData *)"
                 raw-name ";")}]

    ;; 2026-09-16 — Record: unwrap the NSValue by copying bytes into a
    ;; fresh stack-local struct. `-getValue:size:` (macOS 10.13+) is
    ;; the non-deprecated form and gives a size assertion at runtime.
    ;; Downstream `.field` reads on the user-name resolve as C struct
    ;; member access.
    ;;
    ;; 2026-10-05 — Linux cloud port (chapter 32 follow-up). Copying the
    ;; NSValue bytes straight into a strong-typed struct local bypasses
    ;; ARC's retain on the record's object fields, yet ARC still releases
    ;; them when the local goes out of scope. Every for_each / filter /
    ;; sort_by lambda call over a record element therefore over-released
    ;; its NSString fields (the chapter-16 `.at` bug on the lambda path).
    ;; macOS tolerates it in practice, GNUstep frees the string and the
    ;; heap corrupts. Under `linux?` copy the bytes into an untyped,
    ;; suitably aligned buffer first, then copy-initialize the typed
    ;; local from it. Copy-initialization from an lvalue of a non-trivial
    ;; ARC struct retains every strong field (nested records included),
    ;; so the scope-end release balances. macOS emit is unchanged.
    (and (map? element-type-kw) (:record element-type-kw))
    (let [c-ty (->c-safe (:record element-type-kw))]
      (if (linux?)
        (let [buf (str "__cxc_raw_" user-name)]
          [{:node :raw-c
            :text (str "_Alignas(" c-ty ") unsigned char " buf
                       "[sizeof(" c-ty ")]; "
                       "[(NSValue *)" raw-name " getValue:" buf
                       " size:sizeof(" c-ty ")]; "
                       c-ty " " user-name " = *(" c-ty " *)(void *)" buf ";")}])
        [{:node :raw-c
          :text (str c-ty " " user-name "; "
                     "[(NSValue *)" raw-name " getValue:&" user-name
                     " size:sizeof(" c-ty ")];")}]))

    :else
    ;; id-typed pass-through: just alias user-name to raw
    [{:node :raw-c
      :text (str "id " user-name " = " raw-name ";")}]))

(defn- list-lambda-block-setup
  "Shared setup for List.for_each / filter / sort_by lowering: resolve
   the element type-kw, build the id-to-typed unbox prelude, extend
   ctx with the user's param bound to the element type. Returns
   `{:prelude <stmts> :body-ctx <ctx> :raw-param-name \"_cxc_e\"}`."
  [target-ty lambda-node ctx]
  (let [list-name        (:atom target-ty)
        element-name     (:element-type (env/env-lookup ctx :atom-env list-name))
        element-type-kw  (cxc-type->type-kw element-name ctx lambda-node)
        user-param-name  (get-in lambda-node [:params 0 :name])
        raw-param-name   "_cxc_e"
        prelude          (unbox-prelude-for-element raw-param-name
                                                    (c-safe-id user-param-name)
                                                    element-type-kw)
        body-ctx         (-> ctx
                             (assoc-in [:locals user-param-name] element-type-kw)
                             (update :c-param-names (fnil conj #{}) user-param-name))]
    {:prelude prelude :body-ctx body-ctx :raw-param-name raw-param-name}))

(defn- lower-for-each-call
  "Special-case lowering for `xs.for_each(e => body)` on a List
   container atom. Produces `[xs cxc_for_each:^(id _cxc_e) { <prelude>
   <body-stmts> }]`. Prelude unboxes the id-typed block param into
   the user's declared name at the element's type; body stmts are
   lowered with `e` bound as a local in ctx (so `infer-type` on
   uses of `e` succeeds).

   Free-variable capture: self and any locals from the enclosing
   scope are captured by ObjC's block copy semantics automatically
   (self as strong reference, primitives by value)."
  [target-lo target-ty lambda-node ctx]
  (let [{:keys [prelude body-ctx raw-param-name]}
        (list-lambda-block-setup target-ty lambda-node ctx)
        body-nodes       (lambda-body-stmts lambda-node)
        body-stmts       (lower-body-stmts body-nodes body-ctx)]
    {:node :objc-msg
     :recv target-lo
     :selector "cxc_for_each:"
     :args [{:node :objc-block-literal
             :params [{:name raw-param-name :c-type "id"}]
             :stmts (into (vec prelude) body-stmts)}]}))

(defn- lower-filter-call
  "A5 (2026-09-03) — special-case lowering for `xs.filter(x => body)`
   on a List container atom. Same shape as for_each: build an ObjC
   block from the lambda, unbox the id param to the element type,
   lower the body with `x` bound in ctx. The block RETURNS the body
   expression (BOOL). Class-side -filterWithpred: consumes the block
   and returns a fresh _Cxc_ListOfT."
  [target-lo target-ty lambda-node ctx]
  (let [{:keys [prelude body-ctx raw-param-name]}
        (list-lambda-block-setup target-ty lambda-node ctx)
        body-lo          (lower-expr (:body lambda-node) body-ctx)
        return-stmt      {:node :return :value body-lo}]
    {:node :objc-msg
     :recv target-lo
     :selector "filterWithpred:"
     :args [{:node :objc-block-literal
             :params [{:name raw-param-name :c-type "id"}]
             :return-c-type "BOOL"
             :stmts (into (vec prelude) [return-stmt])}]}))

(defn- lower-sort-by-call
  "2026-09-17 — special-case lowering for `xs.sort_by(x => x.field)`
   on a List container atom. Same shape as filter: build an ObjC
   block from the lambda, unbox the id param to the element type,
   lower the body with `x` bound in ctx. The block returns int64_t
   (a sort key). Class-side -sort_byWithkeyfn: consumes the block and
   returns a fresh sorted _Cxc_ListOfT."
  [target-lo target-ty lambda-node ctx]
  (let [{:keys [prelude body-ctx raw-param-name]}
        (list-lambda-block-setup target-ty lambda-node ctx)
        body-lo          (lower-expr (:body lambda-node) body-ctx)
        return-stmt      {:node :return :value body-lo}]
    {:node :objc-msg
     :recv target-lo
     :selector "sort_byWithkeyfn:"
     :args [{:node :objc-block-literal
             :params [{:name raw-param-name :c-type "id"}]
             :return-c-type "int64_t"
             :stmts (into (vec prelude) [return-stmt])}]}))

(defn- lower-map-call
  "hickey-cycle-294 — `xs.map(x => body)` on a List container atom.
   Shape mirrors filter / sort_by: build an ObjC block from the
   lambda, unbox the id param to the element type, lower the body
   with `x` bound in ctx. The block returns int64_t (the mapped
   element value). Class-side -mapWithfn: consumes the block, boxes
   each result via `@(...)` and collects into a fresh
   _Cxc_ListOfInt.

   hickey-cycle-295 — cross-type return: if the lambda body infers
   to `:string` under the element-bound ctx, dispatch the twin
   selector `-mapStringWithfn:` whose block returns `NSString *`
   and whose output container is `_Cxc_ListOfString`. Same-type
   return (Int → Int) keeps the existing int64_t path.

   hickey-cycle-296 — Bool-receiver support: block returns `BOOL`
   (not `int64_t`) for same-type Bool → Bool, keeps the
   cross-type String path. Scope at this cycle: Int and Bool
   receivers only; other element types fail at method-dispatch
   with the existing `method call on non-record/non-atom target`
   diagnostic since no -mapWithfn: selector is synthesized for
   them."
  [target-lo target-ty lambda-node ctx]
  (let [{:keys [prelude body-ctx raw-param-name]}
        (list-lambda-block-setup target-ty lambda-node ctx)
        body-lo     (lower-expr (:body lambda-node) body-ctx)
        body-tk     (infer-type (:body lambda-node) body-ctx)
        element-name (:element-type
                      (env/env-lookup ctx :atom-env (:atom target-ty)))
        is-record?  (contains? (:record-env ctx) element-name)
        return-stmt {:node :return :value body-lo}]
    (cond
      (= :string body-tk)
      {:node :objc-msg
       :recv target-lo
       :selector "mapStringWithfn:"
       :args [{:node :objc-block-literal
               :params [{:name raw-param-name :c-type "id"}]
               :return-c-type "NSString *"
               :stmts (into (vec prelude) [return-stmt])}]}
      ;; hickey-cycle-298 — `List of <Record>.map(o => <int-expr>)`
      ;; dispatches to the record-only `-mapIntWithfn:` selector
      ;; synthesized in list_container.clj. Prelude already unboxes
      ;; the NSValue element to a typed record local via
      ;; `list-lambda-block-setup`; block body is the same int64_t
      ;; return shape as the Int → Int same-type path.
      (and is-record? (= :int body-tk))
      {:node :objc-msg
       :recv target-lo
       :selector "mapIntWithfn:"
       :args [{:node :objc-block-literal
               :params [{:name raw-param-name :c-type "id"}]
               :return-c-type "int64_t"
               :stmts (into (vec prelude) [return-stmt])}]}
      (= "Bool" element-name)
      {:node :objc-msg
       :recv target-lo
       :selector "mapWithfn:"
       :args [{:node :objc-block-literal
               :params [{:name raw-param-name :c-type "id"}]
               :return-c-type "BOOL"
               :stmts (into (vec prelude) [return-stmt])}]}
      :else
      {:node :objc-msg
       :recv target-lo
       :selector "mapWithfn:"
       :args [{:node :objc-block-literal
               :params [{:name raw-param-name :c-type "id"}]
               :return-c-type "int64_t"
               :stmts (into (vec prelude) [return-stmt])}]})))

(defn- lower-map-indexed-call
  "hickey-cycle-294 — `xs.map_indexed((v, i) => body)` on a List
   container atom. Two-arg lambda: v unboxed to element type like
   filter/map, i bound as int64_t from the NSUInteger block param.
   Block returns int64_t (mapped element value). Class-side
   -map_indexedWithfn: iterates with `enumerateObjectsUsingBlock:`,
   boxes each result via `@(...)` and collects into a fresh
   _Cxc_ListOfInt.

   hickey-cycle-296 — Bool-receiver support: block returns `BOOL`
   when the element type is Bool (same-type Bool → Bool). No
   cross-type `.map_indexed` variant at this cycle; `.map` handles
   cross-type cases (Int→String, Bool→String)."
  [target-lo target-ty lambda-node ctx]
  (let [list-name       (:atom target-ty)
        element-name    (:element-type (env/env-lookup ctx :atom-env list-name))
        element-type-kw (cxc-type->type-kw element-name ctx lambda-node)
        param-0-name    (get-in lambda-node [:params 0 :name])
        param-1-name    (get-in lambda-node [:params 1 :name])
        raw-elem-name   "_cxc_e"
        raw-idx-name    "_cxc_i"
        elem-prelude    (unbox-prelude-for-element raw-elem-name
                                                   (c-safe-id param-0-name)
                                                   element-type-kw)
        idx-prelude     [{:node :raw-c
                          :text (str "int64_t " (c-safe-id param-1-name)
                                     " = (int64_t)" raw-idx-name ";")}]
        prelude         (into (vec elem-prelude) idx-prelude)
        body-ctx        (-> ctx
                            (assoc-in [:locals param-0-name] element-type-kw)
                            (assoc-in [:locals param-1-name] :int)
                            (update :c-param-names (fnil into #{})
                                    [param-0-name param-1-name]))
        body-lo         (lower-expr (:body lambda-node) body-ctx)
        return-stmt     {:node :return :value body-lo}
        block-return-c  (if (= "Bool" element-name) "BOOL" "int64_t")]
    {:node :objc-msg
     :recv target-lo
     :selector "map_indexedWithfn:"
     :args [{:node :objc-block-literal
             :params [{:name raw-elem-name :c-type "id"}
                      {:name raw-idx-name :c-type "NSUInteger"}]
             :return-c-type block-return-c
             :stmts (into (vec prelude) [return-stmt])}]}))

(defn- seq-element-box-expr
  "hickey-cycle-307a / 307b — wrap a raw-typed value expression in
   the id-compatible form the Seq backing NSMutableArray expects.
   Mirrors `map-set-containers/map-box-expr` but takes a lowered
   ObjC expression instead of a bare C identifier.

   Int / Bool → @(<expr>) NSNumber box.
   String      → pass-through (already NSString *).
   Record      → NSValue-box via `:objc-nsvalue-box` — cycle 307b
                 (2026-11-25) addition. Same recipe List-literal
                 record elements use (`[NSValue valueWithBytes:
                 &((Record){...}) objCType:@encode(Record)]`); the
                 Seq's unbox prelude on the consumer side
                 (`unbox-prelude-for-element`) already handles
                 NSValue-wrapped records.
   Other       → pass-through (id-compatible already)."
  [element-name expr-lo ctx]
  (cond
    (= "Int"    element-name) {:node :objc-num-lit :kind :int  :expr expr-lo}
    (= "Bool"   element-name) {:node :objc-num-lit :kind :bool :expr expr-lo}
    (= "String" element-name) expr-lo
    (contains? (:record-env ctx) element-name)
    {:node :objc-nsvalue-box :inner expr-lo :c-type (->c-safe element-name)}
    :else expr-lo))

(defn- lower-seq-map-call
  "hickey-cycle-307a — `s.map(e => expr)` on a Seq container. Build
   an ObjC block that unboxes the element to T, evaluates the user's
   expression, then re-boxes the result into id. Same-type at 307a:
   the lambda's return type must equal the Seq's element type, so
   the boxing recipe is a single `(case element-name ...)`.

   Cross-type U lands at 307b with a co-synthesised `_Cxc_SeqOf<U>`
   available at call-site. For now the method entry types the return
   as the receiver's own class name (same-type contract).

   Caveat: expr is lowered inside the block's ctx so references to
   the user-named lambda param dispatch through the typed local."
  [target-lo target-ty lambda-node ctx]
  (let [{:keys [prelude body-ctx raw-param-name]}
        (list-lambda-block-setup target-ty lambda-node ctx)
        element-name (:element-type (env/env-lookup ctx :atom-env
                                                    (:atom target-ty)))
        body-lo      (lower-expr (:body lambda-node) body-ctx)
        boxed-lo     (seq-element-box-expr element-name body-lo ctx)
        return-stmt  {:node :return :value boxed-lo}]
    {:node :objc-msg
     :recv target-lo
     :selector "mapWithfn:"
     :args [{:node :objc-block-literal
             :params [{:name raw-param-name :c-type "id"}]
             :return-c-type "id"
             :stmts (into (vec prelude) [return-stmt])}]}))

(defn- lower-seq-flat-map-call
  "hickey-cycle-307a — `s.flat_map(e => expr)` on a Seq container.
   Block return type is `id`, carrying a `_Cxc_SeqOf<T>` instance
   that the synthesized `-flat_mapWithfn:` method downcasts and
   concatenates into a fresh backing array. Same-type contract
   enforced at 307a; cross-type U is 307b.

   The user's lambda body must evaluate to a Seq-of-element-type
   instance. The method-info entry types it as such so infer-type
   on the body expression surfaces the mismatch at the call site
   rather than at clang."
  [target-lo target-ty lambda-node ctx]
  (let [{:keys [prelude body-ctx raw-param-name]}
        (list-lambda-block-setup target-ty lambda-node ctx)
        body-lo      (lower-expr (:body lambda-node) body-ctx)
        return-stmt  {:node :return :value body-lo}]
    {:node :objc-msg
     :recv target-lo
     :selector "flat_mapWithfn:"
     :args [{:node :objc-block-literal
             :params [{:name raw-param-name :c-type "id"}]
             :return-c-type "id"
             :stmts (into (vec prelude) [return-stmt])}]}))

;; hickey-cycle-307a — `lower-seq-reduce-call` deferred to 307b, now
;; landed as `.fold` at hickey-cycle-312 Phase 1. Multi-param lambda
;; grammar `(acc, elem) => body` is live (hickey-cycle-294 parser
;; extension); accumulator type U is inferred from the `init` arg
;; and threaded as a mutable C local. Surface stays functional:
;; the body sees `acc` as a value-shaped let-local, `acc + 1` reads
;; the pre-iteration accumulator exactly like a lambda arg.

(defn- lower-seq-fold-call
  "hickey-cycle-312 Phase 1 — `s.fold(init, (acc, elem) => body)` on a
   Seq container. Lowers inline as a GNU statement-expression that
   walks the receiver's backing NSMutableArray with a mutable local
   accumulator. The accumulator type U is `(infer-type init)`; the
   element type is the Seq's declared T, unboxed per
   `unbox-prelude-for-element` the same way `.map` / `.filter` do.

   Shape chosen over a synthesized ObjC method (`-foldFrom:combine:`)
   so U does not require a co-synthesized `_Cxc_SeqOf<U>` class — the
   accumulator can be any representable type-kw (primitive, record,
   atom-ref). The stmt-expr yields the accumulator as its final
   value.

   Surface stays functional: the body reads `acc` as a let-local of
   type U. Imperative `acc = <expr>` is not expressible in Corvid
   (no assignment form on a lambda param); the only way `acc`
   mutates is via the compiler-controlled assign in the loop tail,
   which is why `fold` is a primitive rather than a prelude function."
  [target-lo target-ty init-arg lambda-node ctx]
  (let [seq-name        (:atom target-ty)
        atom-entry      (env/env-lookup ctx :atom-env seq-name)
        element-name    (:element-type atom-entry)
        element-type-kw (cxc-type->type-kw element-name ctx lambda-node)
        acc-name        (get-in lambda-node [:params 0 :name])
        elem-name       (get-in lambda-node [:params 1 :name])
        acc-safe        (c-safe-id acc-name)
        elem-safe       (c-safe-id elem-name)
        ;; init-tk drives U. Infer FIRST so both init-lo and body-lo
        ;; see the same type; the body-ctx needs `acc`'s type-kw to
        ;; infer `acc`-derived subexpressions correctly.
        init-tk         (infer-type init-arg ctx)
        acc-c-type      (type-kw->c-type init-tk lambda-node)
        init-lo         (lower-expr init-arg ctx)
        raw-elem-name   "_cxc_e"
        elem-prelude    (unbox-prelude-for-element raw-elem-name
                                                   elem-safe
                                                   element-type-kw)
        body-ctx        (-> ctx
                            (assoc-in [:locals acc-name] init-tk)
                            (assoc-in [:locals elem-name] element-type-kw)
                            (update :c-param-names (fnil into #{})
                                    [acc-name elem-name]))
        body-lo         (lower-expr (:body lambda-node) body-ctx)
        seq-c-type      (str (->c-safe seq-name) " *")]
    {:node  :c-stmt-expr
     :stmts (concat
              [{:node   :var-decl
                :c-type seq-c-type
                :name   "__cxc_fold_seq"
                :rhs    target-lo}
               {:node   :var-decl
                :c-type acc-c-type
                :name   acc-safe
                :rhs    init-lo}
               {:node :raw-c
                :text (str "for (id " raw-elem-name
                           " in [__cxc_fold_seq elements]) {")}]
              elem-prelude
              [{:node :assign
                :lhs  {:node :name :sym acc-safe}
                :rhs  body-lo}
               {:node :raw-c :text "}"}
               {:node :c-expr-stmt
                :expr {:node :name :sym acc-safe}}])}))

(defn- print-format-string [arg-type]
  (cond
    (= :string arg-type)                    "%s\n"
    ;; Phase D F36a Landing 1b — signed int family → `%lld` + cast to
    ;; long long; unsigned int family → `%llu` + cast to unsigned long
    ;; long; float family → `%f` + cast to double (varargs already
    ;; promote float→double so cast is safe for :float 32).
    (and (int-family? arg-type)
         (or (= :int arg-type)
             (= :int (first arg-type))))    "%lld\n"
    (and (int-family? arg-type)
         (= :uint (first arg-type)))        "%llu\n"
    (= :bool arg-type)                      "%d\n"
    (float-family? arg-type)                "%f\n"
    (and (map? arg-type) (:enum arg-type))  "%d\n"    ; enums are int-backed
    :else (fail-nyi! (str "print of type " (pr-str arg-type)) {:type arg-type})))

(defn- lower-print [call ctx]
  ;; hickey-cycle-303 (2026-11-24) — `print(x)` surface stays but is
  ;; deprecated in the user path. build.clj's `rewrite-print-to-
  ;; console-write` pre-pass rewrites every user-code `print(x)` into
  ;; `console.write(x.to_string())` before lower sees it. This arm
  ;; remains for `cxc.lower/lower` callers that bypass build.clj
  ;; (compiler unit tests in lower_test.clj, REPL probes) — they keep
  ;; the pre-cycle-303 printf-based emission so fixture assertions
  ;; (`print(true)` → "1\n", `print(enum)` → integer tag, etc.) stay
  ;; stable without each test prepending the prelude to get Console in
  ;; scope.
  (let [arg-expr (:value (first (:args call)))
        arg-ty   (infer-type arg-expr ctx)]
    (if (optional-tk? arg-ty)
      (let [inner (unwrap-tk arg-ty)]
        {:node          :c-print-optional
         :arg           (lower-expr arg-expr ctx)
         :inner-arg-type inner
         :inner-fmt     (print-format-string inner)})
      {:node :call
       :fn   "printf"
       :printf-arg-type arg-ty
       :args [{:node :str :value (print-format-string arg-ty)}
              (lower-expr arg-expr ctx)]})))

(defn- lower-expr [node ctx]
  (case (:node node)
    ;; F65 §3.10.5 — String is NSString *. String literals emit as
    ;; `@"..."` (NSString literal) instead of `"..."` (const char *).
    ;; :objc-str already exists as an emit-node kind for this shape.
    :lit-string {:node :objc-str :value (:value node)}
    :lit-int    {:node :int   :value (:value node)}
    :lit-float  {:node :float :value (:value node)}
    :lit-nil    {:node :nil}
    ;; F17 L1 companion — `true` / `false` literal exprs (spec §3.1
    ;; Bool primitive). Emits as C `1` / `0` (Bool is a value type
    ;; mapped to an integer per F36 L1). Callers that need actual
    ;; `_Bool` typing get the correct type-kw via infer-type below.
    :lit-bool   {:node :int :value (if (:value node) 1 0)}
    :lambda     (if (empty? (:params node))
                  ;; Layer 6 Step 12 — zero-arg lambda `() => <expr>`
                  ;; lowers to an ObjC block literal `^{ <stmt>; }`.
                  ;; Body lowers as an expression; emit-stmt on `:call`
                  ;; / `:objc-msg` already produces `<expr>;`, so no
                  ;; extra wrapper needed. Non-zero-arg lambdas remain
                  ;; consumer-dispatched (for_each etc); this branch is
                  ;; escaping-block only at MVP.
                  {:node :objc-block-literal
                   :params []
                   :stmts  [(lower-expr (:body node) ctx)]}
                  (fail-nyi! (str "lambda expression with " (count (:params node))
                                  " params — needs a consumer to invoke "
                                  "through (Layer 5 collection methods "
                                  "`.map`/`.for_each`; will lower to ObjC "
                                  "blocks)")
                             node))
    :ident      (let [n    (:name node)
                      fsub (get (:field-substitutions ctx) n)
                      sf   (get (:self-fields ctx) n)]
                  (cond
                    ;; F49 Landing A: pre-store invariant check substitutes
                    ;; field references with an already-lowered expression
                    ;; that reads the value which WILL BE stored (ctor
                    ;; param via `{:node :name :sym ...}`, or a default
                    ;; expression pre-lowered by the caller). Emit the
                    ;; substitution verbatim — do NOT re-lower through
                    ;; this branch (that recurses on the same name).
                    fsub
                    fsub

                    (contains? (:locals ctx) n)
                    {:node :name
                     :sym (if (contains? (:c-param-names ctx) n)
                            (c-safe-id n)
                            n)}

                    (:expr sf)
                    ;; Observable — dispatch through the synthesized getter.
                    ;; `self.name` in emitted C is an ObjC message send.
                    {:node :field
                     :target {:node :name :sym "self"}
                     :field  n}

                    sf
                    ;; Real data-field. F33 L2.c: inside a receive-glyph
                    ;; branch body (ctx `:snapshot-name` set), reroute
                    ;; to the transition-entry snapshot so cross-field
                    ;; reads see a consistent pre-transition state and
                    ;; a `then:` update to field A can't leak into a
                    ;; subsequent read of field A in the same body.
                    ;; Absent the ctx entry (init bodies, invariant
                    ;; sites, etc.), fall back to raw ivar access —
                    ;; matches how writes go via `_field = value;` in
                    ;; `lower-then-update`.
                    (if-let [snap (:snapshot-name ctx)]
                      ;; Snapshot struct fields carry the same underscore-
                      ;; prefixed names as the ivars they mirror (see
                      ;; `state-struct-field-line` in emit.clj), so the
                      ;; field selector is `_<n>`, not `<n>`.
                      {:node :field
                       :target {:node :name :sym snap}
                       :field  (str "_" n)}
                      {:node :name :sym (str "_" n)})

                    :else
                    {:node :name :sym n}))
    :self       {:node :name  :sym "self"}
    :binop      (cond
                  (= "in" (:op node))
                  (fail-nyi! "`in` membership operator" node)

                  ;; A3 (2026-09-03) — `x is <variant-pattern>`.
                  ;; RHS is `.case[(bindings)]` or `Enum.case[(bindings)]`.
                  ;; Resolves the enum from either the explicit name
                  ;; on the RHS or (leading-dot) the LHS's inferred
                  ;; type-kw; emits `:is-check` with a tag-eq gate and
                  ;; payload bindings the caller (arm-head proposition
                  ;; lowerer) splices into the arm body.
                  (and (= "is" (:op node))
                       (= :variant-pattern (:node (:right node))))
                  (let [pat        (:right node)
                        lhs-lo     (lower-expr (:left node) ctx)
                        lhs-tk-raw (infer-type (:left node) ctx)
                        lhs-tk     (unwrap-tk lhs-tk-raw)
                        enum-name  (or (:enum-name pat)
                                       (when (and (map? lhs-tk) (:enum lhs-tk))
                                         (:enum lhs-tk))
                                       (fail-user!
                                        (str "A3: `is .` leading-dot pattern requires "
                                             "an enum-typed LHS; got " (pr-str lhs-tk-raw))
                                        node))
                        en-info    (env/env-lookup ctx :enum-env enum-name)
                        _          (when-not en-info
                                     (fail-user!
                                      (str "A3: `is` pattern references enum `"
                                           enum-name "` which is not declared")
                                      node))
                        case-nm    (:case-name pat)
                        payload    (get-in en-info [:payload-index case-nm])
                        _          (when-not (contains? (:payload-index en-info) case-nm)
                                     (fail-user!
                                      (str "A3: enum `" enum-name "` has no case `"
                                           case-nm "` — known cases: "
                                           (pr-str (:cases en-info)))
                                      node))
                        ;; A3 — if the LHS is Optional-typed (nullable
                        ;; field storage), unwrap through `.value` and
                        ;; short-circuit on `.present` so a nil scrutinee
                        ;; produces `false` rather than dereferencing
                        ;; garbage. Non-Optional LHS uses the raw lhs-lo.
                        lhs-opt?   (optional-tk? lhs-tk-raw)
                        field-idx  (by-name payload)
                        tag-eq     {:node :binop
                                    :op   "=="
                                    :left {:node      :c-tag-access
                                           :inner     lhs-lo
                                           :optional? lhs-opt?}
                                    :right {:node :name
                                            :sym  (str (->c-safe enum-name) "_Tag_" case-nm)}}
                        gate       (if lhs-opt?
                                     {:node :binop :op "&&"
                                      :left  {:node :c-optional-present
                                              :inner lhs-lo}
                                      :right tag-eq}
                                     tag-eq)
                        ;; A3 — positional binding auto-names against
                        ;; the single-field case (`is .shell(let cmd)`
                        ;; where `cmd` is the sole payload field). When
                        ;; the payload has multiple fields, positional
                        ;; is ambiguous and the diagnostic requires
                        ;; explicit `<field>: let name` form.
                        single-field-name
                        (when (= 1 (count payload))
                          (:name (first payload)))
                        binding-decls
                        (mapv (fn [b]
                                (let [fnm    (or (:field b)
                                                 single-field-name
                                                 (fail-user!
                                                  (str "A3: positional binding `let "
                                                       (:as b) "` in `is " case-nm
                                                       "(...)` — payload has "
                                                       (count payload) " fields, so "
                                                       "positional is ambiguous. Use "
                                                       "`<field>: let " (:as b) "`.")
                                                  node))
                                      fld    (get field-idx fnm)
                                      _      (when-not fld
                                               (fail-user!
                                                (str "A3: unknown payload field `"
                                                     fnm "` on `" enum-name "."
                                                     case-nm "` — declared fields: "
                                                     (pr-str (mapv :name payload)))
                                                node))]
                                  {:name    (:as b)
                                   :c-type  (or (:c-type fld)
                                                (cxc-type->c (:type fld) ctx))
                                   :type-kw (cxc-type->type-kw
                                             (base-type-name (:type fld))
                                             ctx
                                             (:type fld))
                                   :init    {:node       :c-payload-access
                                             :inner      lhs-lo
                                             :optional?  lhs-opt?
                                             :case-name  case-nm
                                             :field-name fnm}}))
                              (:bindings pat))]
                    {:node     :is-check
                     :gate     gate
                     :bindings binding-decls
                     :enum-name enum-name
                     :case-name case-nm})

                  ;; F39 L6 — `??` coalesce. Three modes today:
                  ;;   :optional  — envelope LHS (`_Cxc_Optional_*`);
                  ;;                guard is `.present`, unwrap is `.value`.
                  ;;   :reference — pointer / id / class instance / NSString;
                  ;;                guard is `t != nil`.
                  ;;   :identity  — 2026-09-14. Bare primitive LHS (int64_t
                  ;;                from a native FFI call, bool from a
                  ;;                compare, etc.). Nil-punning: a value that
                  ;;                can't be nil at the C level survives `??`
                  ;;                as-is; the fallback branch is dead code
                  ;;                and never emitted. Prevents the old
                  ;;                `(int64_t != nil) → (v != 0)` mis-fire
                  ;;                where a legitimate success return of 0
                  ;;                fell through to the fallback and cascaded
                  ;;                broken values into guard chains.
                  (= "??" (:op node))
                  (let [lt (infer-type (:left node) ctx)]
                    (cond
                      (optional-tk? lt)
                      {:node  :c-coalesce
                       :mode  :optional
                       :left  (lower-expr (:left node)  ctx)
                       :right (lower-expr (:right node) ctx)}

                      ;; 2026-09-14 — bare primitive can't be nil; `??` is
                      ;; identity. Still lower the RHS so it's type-checked
                      ;; (dead-but-well-typed), then emit picks LHS only.
                      (primitive-envelope-eligible? lt)
                      {:node  :c-coalesce
                       :mode  :identity
                       :left  (lower-expr (:left node)  ctx)
                       :right (lower-expr (:right node) ctx)}

                      :else
                      {:node  :c-coalesce
                       :mode  :reference
                       :left  (lower-expr (:left node)  ctx)
                       :right (lower-expr (:right node) ctx)}))

                  ;; 2026-09-02 — `String + String` concatenation.
                  ;; Emits `[(left ?: @"") stringByAppendingString:
                  ;; (right ?: @"")]`. Both sides coalesced to empty
                  ;; on nil: recv-side because a nil recv yields nil
                  ;; (would cascade further concats to nil), arg-side
                  ;; because stringByAppendingString: throws on nil
                  ;; arg. Sits ABOVE the Optional/eq/arith branches so
                  ;; `"a" + "b"` never falls into numeric widening.
                  (and (= "+" (:op node))
                       (= :string (unwrap-tk (infer-type (:left node) ctx)))
                       (= :string (unwrap-tk (infer-type (:right node) ctx))))
                  {:node     :objc-msg
                   :recv     {:node :c-coalesce
                              :mode :reference
                              :left  (lower-expr (:left node) ctx)
                              :right {:node :objc-str :value ""}}
                   :selector "stringByAppendingString:"
                   :args     [{:node :c-coalesce
                               :mode :reference
                               :left  (lower-expr (:right node) ctx)
                               :right {:node :objc-str :value ""}}]}

                  ;; F39 L5b-ii-c (Sub-H) — presence check on Optional.
                  ;; `x is nil` / `x == nil` / `x != nil` (or symmetric)
                  ;; where x is Optional → :c-optional-nil-check. Returns
                  ;; pure Bool (presence is a terminating query, not a
                  ;; propagating operation). Dead until Sub-P.
                  (let [op (:op node)
                        lt (infer-type (:left node)  ctx)
                        rt (infer-type (:right node) ctx)
                        left-nil?  (= :nil lt)
                        right-nil? (= :nil rt)]
                    (and (contains? #{"is" "==" "!="} op)
                         (or (and (optional-tk? lt) right-nil?)
                             (and (optional-tk? rt) left-nil?))))
                  (let [op (:op node)
                        lt (infer-type (:left node) ctx)
                        opt-side (if (optional-tk? lt) (:left node) (:right node))
                        negate?  (= "!=" op)]
                    {:node    :c-optional-nil-check
                     :inner   (lower-expr opt-side ctx)
                     :negate? negate?})

                  ;; 2026-09-06 Path 1 post-landing — raw-primitive
                  ;; `x == nil` is a static type mismatch. Under Path 1
                  ;; nullable primitives are envelope (routed through
                  ;; `:c-optional-nil-check` above); a raw primitive
                  ;; reaching this branch is `T!` or a raw literal
                  ;; (`0 == nil`), neither of which can be nil at the
                  ;; type level. Old slice-10 handling silently folded
                  ;; the comparison to `false` / `true`, which hid
                  ;; misuse (`if r == nil:` on `r: Int!`). Now fail
                  ;; with a user error naming both operand types so
                  ;; the source of the mismatch is obvious.
                  (let [op (:op node)
                        lt (infer-type (:left node)  ctx)
                        rt (infer-type (:right node) ctx)
                        left-nil?  (= :nil lt)
                        right-nil? (= :nil rt)
                        prim-side? #(or (int-family? %) (float-family? %)
                                        (= :bool %))]
                    (and (contains? #{"is" "==" "!="} op)
                         (or (and (prim-side? lt) right-nil?)
                             (and (prim-side? rt) left-nil?))))
                  (let [op (:op node)
                        lt (infer-type (:left node)  ctx)
                        rt (infer-type (:right node) ctx)
                        prim-ty (if (= :nil rt) lt rt)]
                    (fail-user!
                      (str "binop `" op "` between non-nullable primitive `"
                           (pr-str prim-ty) "` and nil — the left side is a "
                           "raw primitive value (either a `T!` or a literal), "
                           "so it cannot be nil at the type level. Drop the "
                           "`" op " nil` check, or declare the operand as a "
                           "bare-`T` nullable primitive so it stores as an "
                           "envelope (`_Cxc_Optional_<T>`) that can carry nil.")
                      node))

                  ;; F39 L5b-ii-c (Sub-C) — Optional-binop dispatch.
                  ;; If either operand's inferred type is [:optional _],
                  ;; route to :c-optional-binop. Kinds:
                  ;;   :arith → propagates Optional value with widened
                  ;;            inner arithmetic
                  ;;   :ord   → propagates Optional<Bool>
                  ;;   :eq/:neq → collapses to Bool (nil-aware eq)
                  ;; Dead until Sub-P flips the storage flag — no
                  ;; expression today infers as Optional.
                  (let [lt (infer-type (:left node) ctx)
                        rt (infer-type (:right node) ctx)
                        op (:op node)
                        any-opt? (or (optional-tk? lt) (optional-tk? rt))]
                    (and any-opt?
                         (contains? #{"+" "-" "*" "/" "%"
                                      "<" "<=" ">" ">="
                                      "==" "!="} op)))
                  (let [lt (infer-type (:left node) ctx)
                        rt (infer-type (:right node) ctx)
                        op (:op node)
                        result-tk    (infer-binop-type node ctx)
                        result-inner (when (optional-tk? result-tk)
                                       (unwrap-tk result-tk))
                        result-opt-c (when result-inner
                                       (optional-type-name
                                        (type-kw->cxc-name-str result-inner)))
                        kind (cond
                               (contains? #{"+" "-" "*" "/" "%"} op) :arith
                               (contains? #{"<" "<=" ">" ">="} op)   :ord
                               (= "==" op)                            :eq
                               (= "!=" op)                            :neq)]
                    {:node               :c-optional-binop
                     :op                 (if (= "%" op) "%" op)
                     :left               (lower-expr (:left node) ctx)
                     :right              (lower-expr (:right node) ctx)
                     :left-opt?          (optional-tk? lt)
                     :right-opt?         (optional-tk? rt)
                     :result-kind        kind
                     :result-opt-c-type  result-opt-c})

                  ;; 2026-09-05 Path 1 slice 10 — raw-primitive nil-
                  ;; propagating arith/ord branch removed. Same-type
                  ;; nullable-primitive arithmetic (`x + y` under
                  ;; sentinel storage) no longer exists: bare-T
                  ;; nullable primitives are envelope, routed through
                  ;; the `:c-optional-binop` branch above. Raw `T!`
                  ;; primitives are non-nil, so the `not both-nonnil?`
                  ;; gate would always be false anyway.

                  ;; F37: record-typed `==` / `!=` reroutes through the
                  ;; synthesized `<Record>_cxc_equals` free function.
                  ;; Raw C `struct1 == struct2` is not valid C — this
                  ;; is a correctness fix, not an optimization.
                  :else
                  (let [cmp?     (contains? #{"==" "!="} (:op node))
                        lt       (when cmp? (infer-type (:left node)  ctx))
                        rt       (when cmp? (infer-type (:right node) ctx))
                        rec-name (when cmp?
                                   (when (and (map? lt) (:record lt)
                                              (map? rt) (:record rt)
                                              (= (:record lt) (:record rt)))
                                     (:record lt)))
                        ;; F37b L1 — `Bytes` == `Bytes` reroutes to
                        ;; `-isEqualToData:` (NSData's value-eq for
                        ;; byte content). Raw C `==` on two NSData
                        ;; pointers is pointer-eq, which is almost
                        ;; never what the user wrote.
                        bytes-eq? (and cmp? (= :bytes lt) (= :bytes rt))
                        ;; 2026-09-03 — `String == String` reroutes to
                        ;; `-isEqualToString:` for content-equality.
                        ;; Raw C `==` on two NSString pointers is
                        ;; pointer-eq, which happens to hold for
                        ;; identical string literals (compiler pools
                        ;; them) but silently fails for equal-content
                        ;; strings from different sources (e.g. a
                        ;; literal vs. a getenv result). Nil-tolerant
                        ;; via a leading `(a == b) ||` short-circuit
                        ;; so `nil == nil` still equals true.
                        string-eq? (and cmp? (= :string lt) (= :string rt))]
                    (cond
                      rec-name
                      (let [call {:node :call
                                  :fn   (record-synth-equals-name rec-name)
                                  :args [(lower-expr (:left node)  ctx)
                                         (lower-expr (:right node) ctx)]}]
                        (if (= "==" (:op node))
                          call
                          {:node :unary :op "!" :expr call}))
                      bytes-eq?
                      (let [msg {:node :objc-msg
                                 :recv (lower-expr (:left node) ctx)
                                 :selector "isEqualToData:"
                                 :args [(lower-expr (:right node) ctx)]}]
                        (if (= "==" (:op node))
                          msg
                          {:node :unary :op "!" :expr msg}))
                      string-eq?
                      ;; BOARD-5 (2026-11-13) — former lowering emitted
                      ;; `(a == b) || [a isEqualToString:b]` to short-
                      ;; circuit on pointer-eq. Clang's
                      ;; `-Wobjc-string-compare` flags the `a == b` leg,
                      ;; producing ~9 warnings per non-trivial module.
                      ;; New shape: `(!a && !b) || [a isEqualToString:b]`.
                      ;; Preserves the nil==nil → true semantics the
                      ;; original pointer compare was there for;
                      ;; `[nil isEqualToString:x]` returns NO (Objective-
                      ;; C nil messaging) so nil==non-nil falls through
                      ;; the second leg and still returns false.
                      ;;
                      ;; 2026-11-19 — when either side is provably non-
                      ;; nil at compile time (literal, T! field, T!
                      ;; local), the nil-nil leg is dead — drop it so
                      ;; clang doesn't fire `-Wobjc-literal-conversion`
                      ;; on `(!@"literal")`.
                      (let [l         (lower-expr (:left node) ctx)
                            r         (lower-expr (:right node) ctx)
                            l-nonnil? (expr-nonnil? (:left node)  ctx)
                            r-nonnil? (expr-nonnil? (:right node) ctx)
                            either-nonnil? (or l-nonnil? r-nonnil?)
                            msg {:node :objc-msg
                                 :recv l
                                 :selector "isEqualToString:"
                                 :args [r]}
                            eq (if either-nonnil?
                                 msg
                                 {:node :binop :op "||"
                                  :left  {:node :binop :op "&&"
                                          :left  {:node :unary :op "!" :expr l}
                                          :right {:node :unary :op "!" :expr r}}
                                  :right msg})]
                        (if (= "==" (:op node))
                          eq
                          {:node :unary :op "!" :expr eq}))
                      ;; 2026-09-04 Gap 6 — `and`/`or` on nullable
                      ;; Bool operands lowers to a Kleene 3-valued
                      ;; short-circuit expression. Truth tables:
                      ;;   unknown AND true    = unknown
                      ;;   unknown AND false   = false
                      ;;   unknown AND unknown = unknown
                      ;;   unknown OR  true    = true
                      ;;   unknown OR  false   = unknown
                      ;;   unknown OR  unknown = unknown
                      ;; Consistent with arithmetic nil-propagation:
                      ;; sentinel flows through the operator unless the
                      ;; short-circuit dominant value fires. Both sides
                      ;; proven non-null? skip Kleene and use raw C
                      ;; `&&` / `||` (no wrap, no perf cost). `lt` / `rt`
                      ;; in the enclosing `:else` binding are set only
                      ;; for cmp?; recompute here for bool-op.
                      (and (contains? #{"and" "or"} (:op node))
                           (let [andor-lt (infer-type (:left node)  ctx)
                                 andor-rt (infer-type (:right node) ctx)]
                             (and (= :bool andor-lt) (= :bool andor-rt)
                                  (not (and (expr-nonnil? (:left node)  ctx)
                                            (expr-nonnil? (:right node) ctx))))))
                      {:node  :c-kleene-bool-op
                       :op    (:op node)
                       :left  (lower-expr (:left node)  ctx)
                       :right (lower-expr (:right node) ctx)}

                      ;; 2026-09-04 Path 1 slice 6 — envelope-Bool
                      ;; Kleene `and`/`or`. Either operand envelope
                      ;; routes here; result is envelope-Bool per
                      ;; Kleene truth table (short-circuit on
                      ;; dominant present-value). Dead until slice 2e
                      ;; produces envelope-Bool locals — no expression
                      ;; today infers envelope-Bool at logical-op
                      ;; position.
                      (and (contains? #{"and" "or"} (:op node))
                           (let [lt (infer-type (:left node)  ctx)
                                 rt (infer-type (:right node) ctx)]
                             (and (or (optional-tk? lt) (optional-tk? rt))
                                  (= :bool (unwrap-tk lt))
                                  (= :bool (unwrap-tk rt)))))
                      (let [lt (infer-type (:left node)  ctx)
                            rt (infer-type (:right node) ctx)]
                        {:node      :c-envelope-kleene-op
                         :op        (:op node)
                         :left      (lower-expr (:left node)  ctx)
                         :right     (lower-expr (:right node) ctx)
                         :left-opt?  (optional-tk? lt)
                         :right-opt? (optional-tk? rt)
                         :result-opt-c-type (optional-type-name "Bool")})

                      :else
                      {:node  :binop
                       :op    (case (:op node)
                                "and" "&&"
                                "or"  "||"
                                "is"  "=="            ; pointer-eq for atoms, value-eq for enums/ints
                                (:op node))
                       :left  (lower-expr (:left node)  ctx)
                       :right (lower-expr (:right node) ctx)})))
    :neg        (let [inner-tk (infer-type (:expr node) ctx)]
                  (if (optional-tk? inner-tk)
                    ;; F39 L5b-ii-c (Sub-D) — Optional propagation.
                    ;; Dead until Sub-P flips storage.
                    {:node :c-optional-unary
                     :op   "-"
                     :inner (lower-expr (:expr node) ctx)
                     :result-opt-c-type
                     (optional-type-name (type-kw->cxc-name-str (unwrap-tk inner-tk)))}
                    {:node :unary :op "-"
                     :expr (lower-expr (:expr node) ctx)}))
    :not        (let [inner-tk (infer-type (:expr node) ctx)]
                  (if (optional-tk? inner-tk)
                    ;; F39 L5b-ii-c (Sub-D) — Optional propagation.
                    ;; Dead until Sub-P flips storage.
                    {:node :c-optional-unary
                     :op   "!"
                     :inner (lower-expr (:expr node) ctx)
                     :result-opt-c-type
                     (optional-type-name (type-kw->cxc-name-str (unwrap-tk inner-tk)))}
                    {:node :unary :op "!"
                     :expr (lower-expr (:expr node) ctx)}))
    ;; F27 semantic once-only: bind each interior operand to a
    ;; `__typeof__` local via GNU statement-expression, then chain
    ;; comparisons over the bound locals. Emit renders the
    ;; statement-expression from the operand + op vectors.
    :chained-cmp
    (let [op-tks    (mapv #(infer-type % ctx) (:operands node))
          opts?     (mapv optional-tk? op-tks)
          any-opt?  (some true? opts?)
          lowered   (mapv #(lower-expr % ctx) (:operands node))
          ops       (mapv (fn [op]
                            (case op "<" "<" "<=" "<=" ">" ">" ">=" ">="))
                          (:ops node))]
      (if any-opt?
        ;; F39 L5b-ii-c (Sub-F) — Optional-propagating chained-cmp
        ;; returns Optional<Bool>. Dead until Sub-P flips storage.
        {:node :c-optional-chained-cmp
         :operands          lowered
         :operand-opts?     opts?
         :ops               ops
         :result-opt-c-type (optional-type-name "Bool")}
        {:node :chained-cmp
         :operands lowered
         :ops      ops}))
    :dot        (let [enum-case (enum-case-access? node ctx)]
                  (cond
                    ;; hickey-cycle-309 Phase 1 — bare `.is_nil` predicate
                    ;; on a nullable receiver, no parens. Fires above the
                    ;; observation/field branches but BELOW the enum-case
                    ;; access check (`Signal.red` targets an enum-name
                    ;; ident whose infer-type raises; evaluating the
                    ;; target type here would eat that diagnostic). Shape
                    ;; dispatch mirrors the call-form in
                    ;; `lower-method-call`.
                    (and (= "is_nil" (:field node))
                         (nil? enum-case)
                         (let [tty (infer-type (:target node) ctx)]
                           (or (optional-tk? tty)
                               (reference-tk? tty))))
                    (let [tty (infer-type (:target node) ctx)]
                      (cond
                        (optional-tk? tty)
                        {:node    :c-optional-nil-check
                         :inner   (lower-expr (:target node) ctx)
                         :negate? false}

                        :else
                        {:node :binop
                         :op   "=="
                         :left  (lower-expr (:target node) ctx)
                         :right {:node :nil}}))

                    ;; F16 L1 — tagged enums require a compound literal
                    ;; even for bare cases (the C type is a struct, not
                    ;; an integer). Value-only enums keep the pre-F16
                    ;; `E_case` C constant. M7 — predicate returns a
                    ;; structured `{:name :case :info …}` so the caller
                    ;; destructures instead of re-fetching from ctx.
                    (some? enum-case)
                    (let [{en :name cs :case info :info} enum-case]
                      (if (:tagged? info)
                        {:node :c-tagged-init :enum-name (->c-safe en) :case-name cs
                         :fields []}
                        {:node :name :sym (str (->c-safe en) "_" cs)}))

                  ;; F67 L4a — zero-arg observable on a record. `V(...).mag`
                  ;; is really `V_mag(V(...))` — a C function call, not
                  ;; struct-field access. Detect by looking up the field
                  ;; name in the record's `:observable-index` (populated
                  ;; by `infer-observables-in-record-env`). Field-index
                  ;; hits still emit struct access as before.
                  (let [target-ty (infer-type (:target node) ctx)]
                    (and (map? target-ty) (:record target-ty)
                         (get-in (:record-env ctx)
                                 [(:record target-ty) :observable-index (:field node)])
                         (not (get-in (:record-env ctx)
                                      [(:record target-ty) :field-index (:field node)]))))
                  {:node :call
                   :fn   (c-method-name (:record (infer-type (:target node) ctx))
                                        (:field node))
                   :args [(lower-expr (:target node) ctx)]}

                  ;; 2026-10-02 — zero-arg observable on an atom via bare
                  ;; `self.obs_name` (no parens). Without this branch the
                  ;; `:else` fall-through at line ~4483 reroutes `self.X`
                  ;; through `:snapshot-name`, emitting `__cxc_snap._X` —
                  ;; which is a nonexistent instance var when X is an
                  ;; observation, not a field. Dispatch to the ObjC
                  ;; message selector instead, same path as the explicit
                  ;; call form `self.obs_name()`. Only fires when obs
                  ;; declares zero params; a bare `self.parametric_obs`
                  ;; without parens is a user error caught upstream.
                  (let [target-ty (infer-type (:target node) ctx)]
                    (and (map? target-ty) (:atom target-ty)
                         (let [o (get-in (:atom-env ctx)
                                         [(:atom target-ty)
                                          :observable-index (:field node)])]
                           (and o (empty? (:params o))))))
                  {:node     :objc-msg
                   :recv     (lower-expr (:target node) ctx)
                   :selector (objc-method-selector (:field node) [])
                   :args     []}

                  :else
                  (let [target-ty (infer-type (:target node) ctx)]
                    ;; F33 Landing 1 — reject cross-atom `data:` field
                    ;; reads. infer-type triggers field-type-for-owner
                    ;; which owns the diagnostic; call it here so a bare
                    ;; `.field` in a stmt context (where lower-expr
                    ;; doesn't otherwise type-check) still catches it.
                    (field-type-for-owner target-ty ctx (:field node) node)
                    (cond
                      ;; F39 L5b-ii-c (Sub-E) — dot on Optional record.
                      ;; `x.field` where x is [:optional {:record R}]
                      ;; propagates Optional. Two shapes:
                      ;;   inner-field scalar   → wrap `.value.field`
                      ;;                          into `_Cxc_Optional_<T>`
                      ;;   inner-field Optional → the inner `.value.field`
                      ;;                          is ALREADY Optional; the
                      ;;                          outer just gates presence
                      ;;                          → propagate the inner
                      ;;                          Optional as-is when
                      ;;                          present, nil otherwise
                      (and (optional-tk? target-ty)
                           (let [inner (unwrap-tk target-ty)]
                             (and (map? inner) (:record inner))))
                      (let [inner-rec (:record (unwrap-tk target-ty))
                            f-info    (get-in (:record-env ctx)
                                              [inner-rec :field-index (:field node)])
                            ;; 2026-09-27 — observation-on-Optional-record.
                            ;; If `.field` isn't a struct field, check
                            ;; whether it's an observation. `x.n` where
                            ;; x: Record? and Record has `n :- ...` lowers
                            ;; to `if x.present then Optional{Record_n(x.value)}
                            ;; else Optional{0}`. Without this branch the
                            ;; :c-optional-dot path emits `(){...}` compound
                            ;; literals with no type (bug found via mimo-2).
                            obs-info  (when-not f-info
                                        (get-in (:record-env ctx)
                                                [inner-rec :observable-index (:field node)]))
                            inner-opt? (:optional? f-info)
                            field-tk  (when f-info
                                        (cxc-type->type-kw (:cxc-ty f-info) ctx node))
                            obs-tk    (when obs-info
                                        (or (:type-kw obs-info)
                                            (when-let [ct (:cxc-ty obs-info)]
                                              (cxc-type->type-kw ct ctx node))))
                            tk        (or field-tk obs-tk)
                            ;; BOARD-11 (2026-11-13) — unwrap optional
                            ;; before mangling. An observation whose
                            ;; body infers [:optional :bool] (envelope-
                            ;; propagating body on nullable operand)
                            ;; produces a nil `type-kw->cxc-name-str`
                            ;; for the raw vector, which collapses
                            ;; `optional-type-name` to the bare
                            ;; `_Cxc_Optional_` prefix (clang then
                            ;; rejects the compound literal).
                            tk-unwrap (unwrap-tk tk)
                            opt-c     (when tk-unwrap
                                        (optional-type-name
                                         (type-kw->cxc-name-str tk-unwrap)))]
                        (cond
                          obs-info
                          {:node               :c-optional-obs-call
                           :target             (lower-expr (:target node) ctx)
                           :method-c-name      (c-method-name inner-rec (:field node))
                           :result-opt-c-type  opt-c
                           :inner-already-opt? (optional-tk? tk)}

                          f-info
                          {:node               :c-optional-dot
                           :target             (lower-expr (:target node) ctx)
                           :field              (:field node)
                           :inner-already-opt? inner-opt?
                           :result-opt-c-type  opt-c}

                          :else
                          (fail-user!
                           (str "no field or observation `" (:field node)
                                "` on record `" inner-rec "` (accessed via"
                                " nullable receiver)")
                           {:record inner-rec :field (:field node)})))

                      :else
                      (let [target-lo (lower-expr (:target node) ctx)
                            atom-nm   (when (and (map? target-ty) (:atom target-ty))
                                        (:atom target-ty))
                            on-nil-expr (when atom-nm
                                          (get-in ctx
                                                  [:atom-env atom-nm
                                                   :on-nil-entries (:field node)]))]
                        (if on-nil-expr
                          ;; F39 L8 — nil-receiver fallback dispatch on
                          ;; a zero-arg observable read (bare `.count`).
                          ;; The plain `:field` access lowers to ObjC
                          ;; property syntax which nil-messages naturally,
                          ;; but the runtime return would be raw zero /
                          ;; nil, not the declared fallback. Wrap in
                          ;; :c-on-nil-dispatch so the ternary picks the
                          ;; explicit fallback when receiver is nil.
                          {:node     :c-on-nil-dispatch
                           :recv     target-lo
                           :send     (cond-> {:node   :field
                                              :target target-lo
                                              :field  (:field node)}
                                       ;; F32 L4.d.β.β — see below.
                                       (and atom-nm
                                            (not= :self (:node (:target node))))
                                       (assoc :cross-atom-cls-name
                                              (class-name-for-atom atom-nm)))
                           :fallback (lower-expr on-nil-expr ctx)}
                          ;; F32 L4.d.β.β (2026-08-24) — cross-atom
                          ;; `.field` reads carry a `:cross-atom-cls-name`
                          ;; marker so the emit-side routes them through
                          ;; `_cxc_atom_state_ptr(&target->_state)` under
                          ;; `!CXC_SINGLE_MAIN_QUEUE`. Under the default
                          ;; preprocessor flag the marker is harmless:
                          ;; emit-side falls back to plain property access.
                          ;;
                          ;; F32 L4.e.β.1 (2026-08-24) — self-reads
                          ;; (`self.field` from a source `:self` node)
                          ;; inside a receive-glyph body (ctx
                          ;; `:snapshot-name` set) reroute to the
                          ;; transition-entry snapshot bag, parallel to
                          ;; L2.c's bare-ident reroute (line 4423).
                          ;; Semantics-equivalent under the default flag
                          ;; per F33 L3.b (self writes stay in
                          ;; `__cxc_next` until commit-next-state fires
                          ;; at end of body, so the ivar during-body has
                          ;; the same pre-transition value the snapshot
                          ;; carries). Substrate for L4.e.β proper —
                          ;; under concurrent mode with L4.e.α's snapshot-
                          ;; from-`_state` seed, self reads route through
                          ;; committed state, closing the self-side of
                          ;; the ivar-reader gap so per-field ivar writes
                          ;; can safely retire at commit-next-state.
                          ;; Absent `:snapshot-name` (init bodies,
                          ;; invariant sites, observable bodies) self-
                          ;; reads stay on the ivar path unchanged.
                          (cond
                            (and (= :self (:node (:target node)))
                                 (:snapshot-name ctx))
                            {:node   :field
                             :target {:node :name :sym (:snapshot-name ctx)}
                             :field  (str "_" (:field node))}

                            :else
                            (cond-> {:node   :field
                                     :target target-lo
                                     :field  (:field node)}
                              (and atom-nm
                                   (not= :self (:node (:target node))))
                              (assoc :cross-atom-cls-name
                                     (class-name-for-atom atom-nm))))))))))
    ;; F19 L2 — String[i] lowers to `(int64_t)[str characterAtIndex:i]`.
    ;; Other container types still fail-nyi (see infer-type site for the
    ;; F42/F43 dependency rationale).
    :subscript  (let [target-ty (infer-type (:target node) ctx)]
                  (cond
                    (= target-ty :string)
                    {:node   :objc-cast
                     :c-type "int64_t"
                     :expr   {:node     :objc-msg
                              :recv     (lower-expr (:target node) ctx)
                              :selector "characterAtIndex"
                              :args     [(lower-expr (:index node) ctx)]}}

                    :else
                    (fail-user! (str "subscript `expr[i]` on target of type "
                                    (pr-str target-ty)
                                    " — F19 L2 handles `String[i]` only. "
                                    "List / Map indexing waits on F42 "
                                    "(from_literal) + F43 (container-as-"
                                    "atom); use `.get`/`.contains` for now.")
                               node)))
    :call
    (let [callee (:callee node)]
      (case (:node callee)
        ;; FL-3 (2026-09-02) — `plugin.get(LIT)(args...)`. FL-1 already
        ;; rewrote the inner `plugin.get(LIT)` to a `:foreign-ref` node
        ;; carrying `{:library :symbol :signature :sig-kind}`. The outer
        ;; `:call` reaches lower with that ref as its callee; emit as a
        ;; free C function call using the symbol name verbatim. The
        ;; `:emit-c-fn` closure inlines args via `,`-join, matching the
        ;; existing `:ffi-call` shape emit already understands.
        ;;
        ;; FL-6 (2026-09-02) — String args in a foreign signature marshal
        ;; to `const char *` via `[expr UTF8String]` so calls like
        ;; `plugin.get("puts")("hi")` cross the NSString ↔ C-string
        ;; boundary correctly instead of passing the NSString pointer
        ;; verbatim (which clang warns on and produces garbage output).
        :foreign-ref
        (let [sym       (:symbol callee)
              arg-tys   (foreign-signature-arg-types (:signature callee))
              _         (check-foreign-call-arity! arg-tys (:args node) node
                                                   "plugin.get() call" sym)
              arg-exprs (mapv (fn [i a]
                                (marshal-foreign-arg
                                  (lower-expr (:value a) ctx)
                                  (nth arg-tys i nil)))
                              (range (count (:args node)))
                              (:args node))]
          ;; Effect confinement B+C (2026-12-01) — tag plugin-get-sourced
          ;; ffi-calls as capability invocations so the emit layer can
          ;; wrap them with a scope check + trace event tagged with the
          ;; originating atom. Other `:ffi-call` producers (stdlib
          ;; helpers like cxc_string_length) do not carry this flag and
          ;; stay unchecked. See docs/design/trace-as-runtime-artifact.md.
          {:node       :ffi-call
           :name       sym
           :args       arg-exprs
           :capability? true
           :emit-c-fn  (fn [rendered]
                         (str sym "(" (clojure.string/join ", " rendered) ")"))})

        :ident
        (let [callee-name (:name callee)]
          (cond
            (contains? (:record-env ctx) callee-name)
            (lower-record-ctor callee (:args node) ctx)

            (contains? (:atom-env ctx) callee-name)
            (lower-atom-ctor callee (:args node) ctx)

            (= "print" callee-name)
            (lower-print node ctx)

            ;; F31/F35 Landing 2 — `panic(msg)` writes `msg` + backtrace
            ;; to stderr and traps. Uncatchable: bypasses `@try/@catch`
            ;; wrappers (which stay for BEAM-style transition isolation
            ;; on ObjC-level faults). MVP accepts a single string arg.
            ;; See plans/g4-actor-integrity/f31-f35-concurrency.md L2.
            (= "panic" callee-name)
            (let [args (:args node)
                  _    (when-not (= 1 (count args))
                         (fail-user! (str "panic() expects exactly one string "
                                          "arg, got " (count args))
                                     node))
                  msg-expr (:value (first args))
                  _    (when-not (= :lit-string (:node msg-expr))
                         (fail-user! (str "panic() arg must be a string literal "
                                          "for MVP (spec §3.5.4). Domain-error "
                                          "payload waits on Result infra.")
                                     node))
                  ;; L-panic-cap (2026-08-26) — require the enclosing
                  ;; atom to declare `use panic: SystemPanic`. Panic
                  ;; is the process-terminal escape hatch; the `use:`
                  ;; is the compile-time "you're on your own" contract.
                  self-info (get-in ctx [:locals "self"])
                  self-atom (and (map? self-info) (:atom self-info))
                  atom-info (when self-atom (env/env-lookup ctx :atom-env self-atom))
                  has-panic-cap?
                  ;; Accept both the mangled prelude name (real
                  ;; user-facing shape) and the un-mangled name (used
                  ;; by unit tests that skip the prelude rewrite pass).
                  (some #(phantom-atom-name? (:type-name %))
                        (:use-caps atom-info))
                  _    (when-not has-panic-cap?
                         (fail-compile!
                          :cxc-panic-requires-use-cap
                          (str "panic(...) requires the enclosing atom to "
                               "declare `use panic: SystemPanic`. Panic is "
                               "the process-terminal escape hatch (F31/F35 "
                               "L2 semantics unchanged); the `use:` is the "
                               "compile-time \"you're on your own\" contract. "
                               "Add `use panic: SystemPanic` to atom `"
                               (or self-atom "<unknown>") "`.")
                          node))]
              {:node :ffi-call
               :name "panic"
               :args [(lower-expr msg-expr ctx)]
               :emit-c-fn (fn [rendered]
                            (let [[m] rendered]
                              ;; Inline the backtrace loop so panic works
                              ;; in programs that don't otherwise pull in
                              ;; the runtime-helpers block (needs-runtime?
                              ;; is atom-gated).
                              (str "({ fprintf(stderr, \"panic: %s\\n\", ["
                                   m " UTF8String]); "
                                   "void *__cxc_frs[32]; "
                                   "int __cxc_n = backtrace(__cxc_frs, 32); "
                                   "char **__cxc_sy = backtrace_symbols(__cxc_frs, __cxc_n); "
                                   "if (__cxc_sy) { "
                                   "for (int __cxc_i = 0; __cxc_i < __cxc_n; __cxc_i++) "
                                   "fprintf(stderr, \"    %s\\n\", __cxc_sy[__cxc_i]); "
                                   "free(__cxc_sy); } "
                                   "__builtin_trap(); "
                                   "(void)0; })")))})

            (= "stackalloc" callee-name)
            ;; FL-16 (2026-09-02) — stack-allocated fixed-size array,
            ;; produced as a `T *`. Emits a GNU stmt-expr:
            ;;   ({ T __arr[N] = {0}; (T *)__arr; })
            ;; The array lives for the surrounding block; storing the
            ;; pointer past scope is UB and the caller's problem —
            ;; consistent with `Ptr of T` being a raw C pointer.
            ;; Shape validation is shared with the infer-type branch
            ;; via `validate-stackalloc-args`.
            (let [{:keys [n inner-c]} (validate-stackalloc-args node ctx)]
              {:node      :ffi-call
               :name      "stackalloc"
               :args      []
               :emit-c-fn (fn [_]
                            (str "({ " inner-c " __cxc_sa[" n "] = {0}; "
                                 "(" inner-c " *)__cxc_sa; })"))})

            (= "clamp" callee-name)
            ;; Polymorphic numeric clamp. F46: bind each arg to a
            ;; local via GNU statement-expression + `__auto_type`, so
            ;; side-effectful expressions fire once each. Prior
            ;; emit rendered x three times, lo twice, hi twice —
            ;; visible to `clamp(counter.next(), 0, 100)` and
            ;; friends.
            (let [args (:args node)
                  [x-arg lo-arg hi-arg] (map :value args)]
              {:node :ffi-call
               :name "clamp"
               :args [(lower-expr x-arg ctx)
                      (lower-expr lo-arg ctx)
                      (lower-expr hi-arg ctx)]
               :emit-c-fn (fn [rendered]
                            (let [[x lo hi] rendered]
                              (str "({ "
                                   "__auto_type __cxc_cv = (" x "); "
                                   "__auto_type __cxc_clo = (" lo "); "
                                   "__auto_type __cxc_chi = (" hi "); "
                                   "__cxc_cv < __cxc_clo ? __cxc_clo : "
                                   "(__cxc_cv > __cxc_chi ? __cxc_chi : "
                                   "__cxc_cv); })")))})

            (= "range" callee-name)
            ;; hickey-cycle-298 — build a `_Cxc_ListOfInt *` via a
            ;; GNU statement-expression that materializes `[0, end)`
            ;; (1-arg) or `[start, end)` (2-arg) into an NSMutableArray
            ;; then wraps it in an alloc init. Validation (arg count
            ;; + Int-typed args) ran at infer time via the
            ;; `(= "range" nm)` branch above.
            (let [args (:args node)
                  [start-lo end-lo]
                  (if (= 1 (count args))
                    [{:node :int :value 0}
                     (lower-expr (:value (first args)) ctx)]
                    [(lower-expr (:value (first args)) ctx)
                     (lower-expr (:value (second args)) ctx)])]
              {:node :ffi-call
               :name "range"
               :args [start-lo end-lo]
               :emit-c-fn
               (fn [rendered]
                 (let [[s e] rendered]
                   (str "({ NSMutableArray *__cxc_rb = "
                        "[NSMutableArray array]; "
                        "for (int64_t __cxc_i = (" s "); "
                        "__cxc_i < (" e "); __cxc_i++) "
                        "[__cxc_rb addObject:@(__cxc_i)]; "
                        "[[_Cxc_ListOfInt alloc] "
                        "initWithelements:__cxc_rb]; })")))})

            (ffi-builtin? callee-name)
            (let [spec (get ffi-builtins callee-name)
                  args (:args node)
                  ;; BOARD-19 (2026-11-13) — wrap side-effecting FFI
                  ;; builtins (subprocess, http, fs mutation) with a
                  ;; CXC_TRACE_EX("cap_call", nil, nil, <name>, "") so
                  ;; coverage + residuality tooling sees the boundary.
                  ;; Pure ops (int ops, string ops, reflection) skip
                  ;; the wrap. Zero cost under !CXC_TRACE_ENABLED
                  ;; (macro expands to ((void)0)).
                  ;; hickey-cycle-257: effect classification lives on
                  ;; `cap-call-builtin?` (a set of exact names), not
                  ;; a prefix classifier — cycle 250 prefix
                  ;; `native_fs_delete_` silently missed `fs_remove`
                  ;; / `fs_copy` / `fs_rename` / `fs_mkdirs`.
                  traced?    (cap-call-builtin? callee-name)]
              (when-not (= (:arity spec) (count args))
                (fail-nyi! (str "FFI builtin `" callee-name
                                "` expects " (:arity spec)
                                " arg(s), got " (count args))
                           node))
              ;; The emit-c template runs against arg strings, but at
              ;; lower time we only have lowered arg NODES — emit renders
              ;; nodes. We carry the template through unchanged and hand
              ;; it emit-side placeholders {0}, {1}, ... that emit-expr
              ;; substitutes with each argument's rendered form.
              ;;
              ;; FFI slots always expect raw primitives (parser auto-
              ;; `T!` wrap). Method params are envelope, so callers-of-
              ;; FFI inside prelude wrappers (e.g. `below(n) :- native_
              ;; random_below(n)` where n is now envelope) must unwrap
              ;; envelope→raw at the FFI boundary.
              {:node :ffi-call
               :name callee-name
               :args (mapv (fn [a]
                             (primitive-raw-c-arg
                               (lower-expr (:value a) ctx)
                               (:value a)
                               ctx
                               (str "FFI builtin `" callee-name "` arg")
                               (or (:name a) "arg")))
                           args)
               ;; The final emit template — arg positions replaced with
               ;; already-rendered strings from emit-expr. Precomputed
               ;; here so emit stays registry-free.
               :emit-c-fn (if traced?
                            (let [inner (:emit-c spec)]
                              (fn [c-args]
                                (str "({ CXC_TRACE_EX(\"cap_call\", nil, nil, \""
                                     callee-name "\", \"\"); "
                                     (inner c-args) "; })")))
                            (:emit-c spec))})

            ;; Layer 6 Step 12 — bare call on a Block-typed self-field.
            ;; `cb()` lowers to `_cb()` — a nil-safe check would be
            ;; nice, but ObjC blocks are ARC-managed pointers; invoking
            ;; a nil block crashes. Users must nil-check via `if cb` or
            ;; ensure installation before invocation.
            (and (get-in ctx [:self-fields callee-name])
                 (= "Block" (:cxc-ty (get-in ctx [:self-fields callee-name]))))
            (do
              (when (seq (:args node))
                (fail-nyi! (str "block invocation `" callee-name
                                "(...)` with args — Layer 6 Step 12 MVP "
                                "supports zero-arg void-return `Block` "
                                "only")
                           node))
              ;; Uses the generic :call emit path — fn-name is the
              ;; block ivar (`_cb`), args empty for MVP.
              {:node :call :fn (str "_" callee-name) :args []})

            ;; hickey-cycle-310 Phase 1 — bare obs(args) in expression
            ;; position resolves to self.obs(args) when the name names an
            ;; observable on the enclosing self-scope and nothing in the
            ;; local scope shadows it. Locals / params / caps all live in
            ;; `:locals`, so a shadow check against that map is enough to
            ;; preserve the memo's resolution order. The ident-callee is
            ;; rewritten to a `:dot` on self and dispatched through
            ;; `lower-method-call`, which already handles record / atom
            ;; observable dispatch via `infer-method-call-type`.
            (and (not (contains? (:locals ctx) callee-name))
                 (self-field-ns/self-observation-info callee-name ctx))
            (lower-method-call
             (assoc node :callee {:node :dot
                                  :target {:node :self}
                                  :field callee-name})
             ctx)

            :else
            (fail-user! (str "call to `" callee-name "`") node)))

        :dot   (if-let [enum-payload (enum-payload-call? node ctx)]
                 (lower-enum-payload-ctor (:name enum-payload) node ctx)
                 (if-let [record-from (record-from-bytes-call? node ctx)]
                   ;; F37 L6 — `<Record>.from(source: b)` (class function,
                   ;; spec §3.4.6). Dispatch to
                   ;; `<Record>_cxc_from_bytes(b)`. Non-eligible receivers
                   ;; (String / nested-record / enum / Optional fields)
                   ;; get a targeted fail-nyi naming the offending
                   ;; field + type, pointing at the follow-on sub-landings.
                   ;; M7 — predicate returns `{:name :info …}` so no
                   ;; re-lookup of `info` needed here.
                   (let [rn   (:name record-from)
                         info (:info record-from)
                         args (:args node)
                         _    (when-not (= 1 (count args))
                                (fail-nyi!
                                 (str "F37 L6: `" rn ".from(...)` expects "
                                      "exactly one arg (`source: Bytes`), "
                                      "got " (count args) ".")
                                 node))
                         _    (when-not (record-eligible-for-from-bytes-synthesis?
                                         info (:record-env ctx) (:enum-env ctx))
                                (let [bad (first (remove #(f37-decode-eligible-field?
                                                           % (:record-env ctx) (:enum-env ctx))
                                                         (:fields info)))]
                                  (fail-nyi!
                                   (str "F37 L6: cannot synthesize `.from(Bytes)"
                                        " -> DecodeOutcome<" rn ">` — field `"
                                        (:name bad) "` has type `" (:cxc-ty bad)
                                        "`, which isn't decode-eligible yet "
                                        "(primitives Bool/sized-int/Int/Float/Double, "
                                        "`String!`, and fixed-size nested records "
                                        "ship at L6; variable-length nested records "
                                        "/ Optional / enum land in follow-on sub-"
                                        "landings). Reshape the record or wait "
                                        "for the extension.")
                                   node)))
                         arg-expr (lower-expr (:value (first args)) ctx)]
                     ;; ABI updated 2026-08-27 for F37 L6 variable-length
                     ;; nested-record support — pass `start_off = 0`
                     ;; and `consumed_out = NULL` for the whole-buffer
                     ;; entry point behavior. Nested-record decode
                     ;; helpers use non-zero start_off + non-NULL
                     ;; consumed_out to walk variable-length inner.
                     {:node :call
                      :fn   (record-synth-from-bytes-name rn)
                      :args [arg-expr
                             {:node :raw-c-expr :text "0"}
                             {:node :raw-c-expr :text "NULL"}]})
                   (lower-method-call node ctx)))

        (fail-nyi! (str "call with " (:node callee) " callee") node)))

    ;; F69 L4b — dispatch at expression position (embedded inside a
    ;; let-init / function arg / etc.) needs block-as-expression (F18)
    ;; to yield a value. Statement-position dispatch lowers via
    ;; lower-stmt :dispatch directly; only value-yielding embedding
    ;; hits this branch. Reject with a targeted diagnostic pointing
    ;; at the missing dependency.
    :dispatch
    (fail-nyi!
     (str "F69 L4b: `<:` dispatch at expression position needs F18 "
          "(block-as-expression) — not yet landed. Use dispatch at "
          "statement position for now (top-level in a `do:` / method "
          "body / branch body).")
     node)

    ;; K5 L1 — `if` at expression position (spec §3.8.1). Lowers to a
    ;; C ternary `(cond ? then : else)` for the single-expression
    ;; branch form. `else if` chains lowered as nested :c-ternary via

    ;; R6 (2026-08-31, decisions-frozen-2026-08-31-glyphs) — expression-
    ;; position multi-arm dispatch `||: g1 : b1 ||: g2 : b2 ||: else : bN`.
    ;; Lowers right-to-left into nested :c-ternary chains so evaluation
    ;; short-circuits on the first truthy guard. The `else` guard emits
    ;; the arm body directly (no ternary layer). A chain without an else
    ;; arm falls through to a runtime abort — matches four-position `|:`
    ;; proposition semantics. For MVP, we require the terminal arm to be
    ;; `else` (compile error otherwise); relaxation to "no-else = raise"
    ;; is a future refinement gated on a `MultiArmNoMatch` exception type.
    :multi-arm-dispatch
    (let [arms (:arms node)
          _ (when (empty? arms)
              (fail-nyi! "empty :multi-arm-dispatch chain" node))
          _ (when-not (= :else-marker (get-in arms [(dec (count arms)) :guard :node]))
              (fail-nyi! (str "R6 MVP: `||:` chain must terminate with an "
                              "`||: else : <body>` arm — no-else fallthrough "
                              "requires MultiArmNoMatch runtime type (deferred)")
                         node))
          ;; 2026-09-27 — pre-lower type-check: arms of a `||:` chain
          ;; must all return the same concrete kind. Without this check
          ;; the emit produces `?:` on incompatible C types (e.g.
          ;; `_Cxc_ListOfInt *` vs `Filt`) that fails cryptically at
          ;; the C-compiler stage. Bug uncovered by mimo-2 on Filt.
          ;; Compare arm-to-arm so we don't reach outside the chain
          ;; (an outer method's return type may differ from the chain's
          ;; own let-declared type). Optional-wrapping is a legitimate
          ;; mismatch (raw T vs Optional T merge to Optional T), so
          ;; tolerate that pair by stripping.
          strip-opt (fn [t]
                      (if (and (vector? t) (= :optional (first t)))
                        (second t)
                        t))
          kind-of   (fn [t]
                      (when (map? t)
                        (cond (:record t) :record
                              (:atom t)   :atom
                              (:list t)   :list
                              (:map t)    :map
                              (:set t)    :set
                              (:enum t)   :enum
                              :else       nil)))
          arm-kinds (map-indexed
                     (fn [i arm]
                       (let [tk (try (infer-type (:body arm) ctx)
                                     (catch Exception _ nil))]
                         [i tk (kind-of (strip-opt tk))]))
                     arms)
          concrete  (filter (fn [[_ _ k]] (some? k)) arm-kinds)
          _ (when (> (count (set (map #(nth % 2) concrete))) 1)
              (let [[i0 tk0 k0] (first concrete)
                    [i1 tk1 _] (first (filter (fn [[_ _ k]] (not= k k0))
                                              (rest concrete)))]
                (fail-user!
                 (str "type mismatch in `||:` chain: arm " i0
                      " body returns " (pr-str (strip-opt tk0))
                      " but arm " i1 " body returns "
                      (pr-str (strip-opt tk1))
                      ". Every arm must return the same type"
                      " (Optional-wrapping is OK).")
                 {:arm-a i0 :type-a (strip-opt tk0)
                  :arm-b i1 :type-b (strip-opt tk1)})))]
      (loop [i    (- (count arms) 2)
             else (lower-expr (get-in arms [(dec (count arms)) :body]) ctx)]
        (if (neg? i)
          else
          (let [then-lowered (lower-expr (get-in arms [i :body]) ctx)
                ;; D1(ii) 2026-09-09 — `raise T(...)` in a `||:` arm body
                ;; lowers to a stmt-expr whose trailing value is `nil`;
                ;; ARC rejects the enclosing ternary when the raise arm
                ;; and the value arm have incompatible types. Attach the
                ;; peer arm's lowered expression as `:peer-typeof-expr`
                ;; so emit can render `((__typeof__(<peer>))nil)` as the
                ;; trailing slot. `__typeof__` doesn't evaluate its
                ;; argument — safe with side-effecting peers.
                ;; 2026-11-17 — propagate through nested `:c-ternary`
                ;; leaves too. When the current arm is a nested dispatch
                ;; whose own leaves all raise, the inner `:raise-emit`
                ;; nodes would otherwise peer against sibling raises
                ;; (also typed `id` via the trailing nil), poisoning the
                ;; outer ternary with `void *`/`int32_t` mismatch under
                ;; `-Wconditional-type-mismatch`. Walking into `:c-ternary`
                ;; pushes the outer concrete peer down to the leaf raises.
                attach-peer
                (fn attach-peer [arm peer]
                  (case (:node arm)
                    :raise-emit (assoc arm :peer-typeof-expr peer)
                    :c-ternary  (-> arm
                                    (update :then attach-peer peer)
                                    (update :else attach-peer peer))
                    arm))
                then-adj (attach-peer then-lowered else)
                else-adj (attach-peer else       then-lowered)]
            (recur (dec i)
                   (let [elab (elaborate-cond (get-in arms [i :guard])
                                              ctx "`||:` arm guard")]
                     {:node :c-ternary
                      :cond (:lo elab)
                      :cond-envelope? (:envelope? elab)
                      :then then-adj
                      :else else-adj}))))))

    ;; F18 L2 — `do:` at expression position. Lower statements uniformly
    ;; via lower-body-stmts (already threads `let`-binding ctx). Wrap any
    ;; naked expression node (from lower-expr on an :expr-stmt) as
    ;; :c-expr-stmt so emit-stmt's dispatch is total. GNU stmt-expr
    ;; treats the last :c-expr-stmt as the block's value; empty body or
    ;; last-is-decl yields void per open-Q3 ratified decision.
    :do-block-expr
    (let [lowered (lower-body-stmts (:stmts node) ctx)
          stmt-kinds #{:var-decl :c-while :c-break :c-continue :c-scope
                       :c-if-chain :return :assign :call :objc-msg
                       :ffi-call :c-print-optional :c-on-nil-dispatch
                       :c-expr-stmt
                       ;; A4-adjacent (2026-09-03) — :raise-emit is
                       ;; statement-shaped (@throw block); treat as
                       ;; a stmt when it appears in a stmt-expr body
                       ;; rather than wrapping in :c-expr-stmt.
                       :raise-emit
                       ;; 2026-11-19 — :let-with-catch is the A4
                       ;; `let x = expr or T(): body` lowering. It
                       ;; emits a decl + @try/@catch block (see
                       ;; emit.clj:1112). Recognize as a stmt so the
                       ;; stmt-expr wrapper doesn't try to render it
                       ;; through emit-expr (which has no such branch).
                       :let-with-catch}
          wrapped (mapv (fn [n]
                          (if (stmt-kinds (:node n))
                            n
                            {:node :c-expr-stmt :expr n}))
                        lowered)]
      {:node :c-stmt-expr :stmts wrapped})

    :foreign-ref
    ;; FL-3 (2026-09-02) — bare `:foreign-ref` in expression position
    ;; (not immediately called). Storage as a function-pointer field
    ;; would need function-typed slot support in the record env plus
    ;; a real signature-aware C typedef; deferred until a fixture asks
    ;; for it. Actionable diagnostic points at the supported call form.
    (fail-nyi!
      (str "FL-3: `plugin.get(\"" (:symbol node) "\")` used as a value "
           "(not immediately called). MVP FFI lowering only supports the "
           "call form `plugin.get(\"" (:symbol node) "\")(args...)`; "
           "storing the resolved symbol as a function pointer waits on a "
           "follow-on landing.")
      node)

    ;; FL-13 (2026-09-02) — instance-selector call. Lower the receiver
    ;; and each positional arg, marshal args per the signature's arg
    ;; slots (reuses FL-6/FL-10 marshaling), then emit a plain
    ;; `:objc-msg` — the existing emit interleaves selector parts with
    ;; args for `[recv sel1:arg1 sel2:arg2]` form.
    :foreign-selector-call
    (let [arg-tys   (foreign-signature-arg-types (:signature node))
          _         (check-foreign-call-arity! arg-tys (:args node) node
                                               "foreign selector call"
                                               (:selector node))
          arg-exprs (mapv (fn [i a]
                            (marshal-foreign-arg
                              (lower-expr (:value a) ctx)
                              (nth arg-tys i nil)))
                          (range (count (:args node)))
                          (:args node))]
      {:node     :objc-msg
       :recv     (lower-expr (:receiver node) ctx)
       :selector (:selector node)
       :args     arg-exprs})

    ;; FL-14 (2026-09-02) — class-selector call. Same shape as FL-13
    ;; but the receiver is the manifest-provided ObjC class name,
    ;; rendered as a bare identifier: `[NSDate date]`, `[NSString
    ;; stringWithUTF8String:s]`.
    :foreign-class-selector-call
    (let [arg-tys   (foreign-signature-arg-types (:signature node))
          _         (check-foreign-call-arity! arg-tys (:args node) node
                                               "foreign class-selector call"
                                               (:selector node))
          arg-exprs (mapv (fn [i a]
                            (marshal-foreign-arg
                              (lower-expr (:value a) ctx)
                              (nth arg-tys i nil)))
                          (range (count (:args node)))
                          (:args node))]
      {:node     :objc-msg
       :recv     {:node :name :sym (:cls node)}
       :selector (:selector node)
       :args     arg-exprs})

    ;; 2d-iii (2026-09-02) — `raise <TypeName>(<args>)`. Builds a
    ;; struct-literal payload for the reason record (fields resolved
    ;; via `resolve-args-against-params` — same discipline as
    ;; `lower-record-ctor`, but bypassing that helper's strict
    ;; `:resolves-to` attribution requirement since the `raise` node
    ;; carries the TypeName ident directly). Emits `:raise-emit`:
    ;; emit boxes the struct into `_Cxc_R_<TypeName>` and @throws
    ;; NSException with `userInfo[@"reason"]` pointing at the box —
    ;; identical shape to the Track A/4 `|: cond as T(...)` throw
    ;; (see emit.clj:597), so existing L12c end-catch-wrap and
    ;; `sync-send-with-recovery` recovery paths catch these raises
    ;; with no new machinery.
    :raise
    (let [type-name  (:type-name node)
          rec        (env/env-lookup ctx :record-env type-name)
          _          (when-not rec
                       (fail-user!
                        (str "raise: unknown record type `" type-name
                             "` — raise requires a declared record type. "
                             "Declare it with `def " type-name ":` and give "
                             "it fields (`msg: String!` etc.), then `raise "
                             type-name "(msg: \"...\")` boxes an instance "
                             "into the compiler-synthesized `_Cxc_R_"
                             (->c-safe type-name) "` reason class and throws.")
                        node))
          field-recs (:fields rec)
          params     (mapv (fn [f] {:name (:name f) :default (:default f)})
                           field-recs)
          resolved   (resolve-args-against-params
                      (str "raise `" type-name "` ctor")
                      params (:args node))
          fields     (mapv (fn [{:keys [name value]}]
                             {:name  name
                              :value (lower-expr value ctx)})
                           resolved)
          box-name   (reason-box-name (->c-safe type-name))]
      {:node        :raise-emit
       :box-name    box-name
       :type-name   type-name
       :record-ctor {:node :struct-lit
                     :type (->c-safe type-name)
                     :fields fields}
       :label       (str "raise " type-name)})

    (fail-nyi! (str "expression " (:node node)) node)))

;; ---------------------------------------------------------------------------
;; Statement lowering
;; ---------------------------------------------------------------------------

(defn- lower-stream-emit
  "Lower an untargeted `:>` — stream emission from the enclosing atom.
   The stream must have been discovered during build-atom-env (i.e. the
   atom has some `:>` site declaring this stream, which this call is
   one of). Payload args are marshalled by name against the emit-site's
   declared payload shape; the enclosing atom is identified via
   `self` in ctx locals (set by lower-atom / lower-message-triggered-
   transitions before descending into body clauses). Lowers to
   `[self cxc_emit_<stream>[With<k>:...]]` — the synthesized emit
   method (see stream-methods-for-atom) owns fan-out."
  [node ctx]
  (let [self-info (get-in ctx [:locals "self"])
        _         (when-not (and (map? self-info) (:atom self-info))
                    (fail-user! (str "untargeted `:> " (:msg node)
                                    "` outside a def-atom transition body "
                                    "(no `self` in scope)")
                               node))
        atom-name (:atom self-info)
        stream    (get-in (env/env-lookup ctx :atom-env atom-name)
                          [:stream-index (:msg node)])
        _         (when-not stream
                    ;; Shouldn't happen — collect-stream-shapes registered
                    ;; every emit site — but guard against ctx drift.
                    (fail-user! (str "atom `" atom-name "` has no `:> "
                                    (:msg node) "` emit registered "
                                    "(stream-index missed it)")
                               node))
        declared-params (mapv (fn [p] {:name (:name p) :default nil})
                              (:payload stream))
        resolved  (resolve-args-against-params
                   (str "stream emit `:> " (:msg node) "` on `" atom-name "`")
                   declared-params
                   (:args node))
        arg-exprs (mapv (fn [{:keys [value]}] (lower-expr value ctx)) resolved)
        param-names (mapv :name (:payload stream))
        selector  (objc-method-selector (str "cxc_emit_" (:msg node)) param-names)
        direct-send {:node :objc-msg
                     :recv {:node :name :sym "self"}
                     :selector selector
                     :args arg-exprs}]
    (if (:async? node)
      ;; Truly async — defer the emit itself to self's own_queue.
      ;; Fanout still runs synchronously WITHIN the deferred block
      ;; (one cxc_send_async per subscriber). Critical for the
      ;; "atom's initial-phase do: emits before anyone subscribed"
      ;; problem: the block sits on own_queue until dispatch_main
      ;; starts, by which point subscribers hooked up in other
      ;; atoms' init/runtimeBinding phases are present.
      {:node :call
       :fn "cxc_send_async"
       :args [{:node :name :sym "self"}
              {:node :str :value (str "self.cxc_emit_" (:msg node))}
              {:node :objc-block-literal
               :params []
               :stmts [direct-send]}]}
      ;; `|> foo` sync emit — direct call, no queue hop.
      direct-send)))

(defn- lower-or-arm
  "Enrich one parsed `or:` recovery arm with type-resolved bindings so
   emit can generate the runtime dispatch without re-querying record-env.

   Bare (`:pattern nil`) and bind (`:kind :bind`) arms carry no
   isKindOfClass check; typed (`:kind :case`) arms carry:
     :box-name   — `_Cxc_R_<TypeName>` wrapper class (isKindOfClass target)
     :bindings   — vector of `{:name S :c-type S :init raw-c-expr-node}`
                    ready to splice as `:var-decl` nodes into the body
   All arms' `:body` is lowered eagerly under a ctx enriched with the
   arm's locals so downstream lookups (name → type-kw) resolve inside
   the body's own scope.

   Rejects unreachable arms: any arm following a catchall (bare or
   bind) is dead — the earlier arm would always match first. Emitted
   as a targeted diagnostic pointing at the unreachable arm's pattern
   shape so the fix is obvious (delete or reorder)."
  [arm ctx enclosing-node]
  (let [pat (:pattern arm)
        body (:body arm)]
    (cond
      ;; bare arm — no bindings
      (nil? pat)
      {:pattern nil
       :body    (mapv (fn [s] (lower-stmt s ctx)) body)}

      ;; bind arm — the bound name aliases the id-typed reason
      (= :bind (:kind pat))
      (let [nm       (:name pat)
            arm-ctx  (update ctx :locals conj [nm :any])
            body-lo  (mapv (fn [s] (lower-stmt s arm-ctx)) body)]
        {:pattern pat
         :bind-name nm
         :body    (into [{:node :var-decl :name nm :c-type "id"
                          :rhs {:node :raw-c-expr
                                :text "__cxc_reason"}}]
                        body-lo)})

      ;; typed case arm — resolve the record and its bindings
      (= :case (:kind pat))
      (let [case-nm    (:name pat)
            rec        (env/env-lookup ctx :record-env case-nm)
            _          (when-not rec
                         (fail-nyi!
                          (str "Track B/3: `or " case-nm "(...):` arm references "
                               "type `" case-nm "` which is not a declared record. "
                               "Recovery arms match reason records (declared via `def "
                               case-nm ": ...` and thrown by `|: cond as "
                               case-nm "(...)` on the target).")
                          enclosing-node))
            field-idx  (by-name (:fields rec))
            box-name   (reason-box-name (->c-safe case-nm))
            binding-decls
            (mapv (fn [b]
                    (let [_       (when (nil? (:field b))
                                    (fail-nyi!
                                     (str "Track B/3: positional binding `let "
                                          (:as b) "` in `or " case-nm
                                          "(...)` — reason payloads are "
                                          "named-only. Use `<field>: let "
                                          (:as b) "`.")
                                     enclosing-node))
                          f       (get field-idx (:field b))
                          _       (when-not f
                                    (fail-nyi!
                                     (str "Track B/3: unknown payload field `"
                                          (:field b) "` on reason record `"
                                          case-nm "` — declared fields are "
                                          (pr-str (mapv :name (:fields rec)))
                                          ".")
                                     enclosing-node))
                          ty-node (:type f)
                          {:keys [tk c-ty]} (resolve-payload-binding-type ty-node ctx)]
                      {:name    (:as b)
                       :type-kw tk
                       :c-type  c-ty
                       :init    {:node :raw-c-expr
                                 :text (str "((" box-name " *)__cxc_reason)->value."
                                            (:field b))}}))
                  (:bindings pat))
            arm-ctx    (reduce (fn [c bd] (update c :locals conj [(:name bd) (:type-kw bd)]))
                               ctx binding-decls)
            body-lo    (mapv (fn [s] (lower-stmt s arm-ctx)) body)
            var-decls  (mapv (fn [bd]
                               {:node :var-decl :name (:name bd)
                                :c-type (:c-type bd) :rhs (:init bd)})
                             binding-decls)]
        {:pattern    pat
         :box-name   box-name
         :body       (into var-decls body-lo)}))))

(defn- rewrite-arm-body-last-as-assign
  "A4 (2026-09-03) — for `let x = expr or T(...): body`, the arm body's
   terminal expression is the fallback value assigned to `x`. Rewrite
   the last raw stmt (must be `:expr-stmt`) into an :assign-stmt shape
   the arm-lowerer can pass through `lower-stmt`. Non-terminal stmts
   are untouched."
  [body target-name enclosing-node]
  (let [n (count body)]
    (if (zero? n)
      (fail-user!
       (str "A4: `or ...:` arm body is empty — needs at least one "
            "expression to assign to `" target-name "`.")
       enclosing-node)
      (let [last-stmt (nth body (dec n))]
        (if (not= :expr-stmt (:node last-stmt))
          (fail-user!
           (str "A4: last statement of an `or ...:` arm body must be a "
                "value-yielding expression assignable to `" target-name
                "` (got `" (:node last-stmt) "`).")
           last-stmt)
          (conj (subvec body 0 (dec n))
                {:node :assign-stmt
                 :target target-name
                 :expr   (:expr last-stmt)}))))))

(defn- lower-or-arms
  "Lower a full `or:` arm chain. Rejects unreachable arms: a catchall
   arm (bare or bind) shadows every subsequent arm. Returns the enriched
   arms vector for emit consumption."
  [arms ctx enclosing-node]
  (loop [out [] remaining arms saw-catchall? false]
    (if (empty? remaining)
      out
      (let [arm (first remaining)
            pat (:pattern arm)
            _   (when saw-catchall?
                  (fail-nyi!
                   (str "Track B/3: unreachable `or:` arm — a preceding "
                        "catchall (`or:` bare or `or <ident>:` bind) already "
                        "matches every thrown reason, so this arm can never "
                        "fire. Remove it, or move the catchall to the end "
                        "of the chain.")
                   enclosing-node))
            catchall? (or (nil? pat) (= :bind (:kind pat)))]
        (recur (conj out (lower-or-arm arm ctx enclosing-node))
               (rest remaining)
               (or saw-catchall? catchall?))))))

(defn- lower-send
  "Lower a targeted `:emit` node to a `cxc_send_async` /
   `cxc_wait_for_processing` runtime helper call. Untargeted `:>` fans
   out through the enclosing atom's synthesized stream emit method
   (Step 13). Payload args are matched by name against the receiver's
   declared `msg{...}` payload shape (design §9/§12) — arg order in the
   sender may differ from receiver declaration order.

   F31/F35 L1 — sync send lowers to `cxc_wait_for_processing`
   (spec framing: `|>` is a processing barrier, not send-with-reply).
   Under Layer 4 single-main-queue, the helper is a nil-guarded direct
   call with a debug-build queue-invariant assertion. F32 flips it to
   `dispatch_sync` onto the target's queue — the emit site is the sole
   substitution point. See plans/g4-actor-integrity/f31-f35-concurrency.md L1."
  [node ctx]
  (if (nil? (:target node))
    ;; hickey-cycle-311 Phase 1 — bare `:> X(args)` with no explicit
    ;; target resolves against the enclosing atom's surface:
    ;;   X is a self-handler (in :message-index) → self-send
    ;;   X is a self-stream  (in :stream-index)  → stream emit
    ;;   NEITHER                                 → hard error
    ;;   BOTH is unreachable — rejected at declaration time in
    ;;   `build-atom-env` (see the `clojure.set/intersection` check);
    ;;   guarded here with a fail-compile! as a defensive backstop.
    ;; Self-check (atom-in-scope) stays required for either branch;
    ;; records never carry handlers or streams.
    (let [self-info (get-in ctx [:locals "self"])
          _         (when-not (and (map? self-info) (:atom self-info))
                      (fail-user! (str "untargeted `:> " (:msg node)
                                       "` outside a def-atom transition body "
                                       "(no `self` in scope)")
                                  node))
          msg-name  (:msg node)
          hdl-info  (self-field-ns/self-handler-info msg-name ctx)
          strm-info (self-field-ns/self-stream-info  msg-name ctx)
          atom-name (:atom self-info)]
      (cond
        (and hdl-info strm-info)
        (fail-compile!
         :cxc-hc311-stream-handler-collision-slipped-through
         (str "atom `" atom-name "` has a stream-vs-handler collision on "
              "`" msg-name "` that should have been rejected by the "
              "declaration-time check in `build-atom-env` but reached "
              "lower-send. This is a compiler bug — the two indexes "
              "disagree with the declaration-time intersection scan.")
         {:atom atom-name :msg msg-name})

        hdl-info
        ;; Self-send: route through the targeted branch with `self` as
        ;; the receiver. Everything downstream (bounded-queue routing,
        ;; arg snapshotting, cxc_send_async dispatch) is unchanged
        ;; from today's `self :> X(args)` lowering because the AST
        ;; shape fed in is byte-identical.
        (recur (assoc node :target {:node :self}) ctx)

        strm-info
        (lower-stream-emit node ctx)

        :else
        (fail-user!
         (str "untargeted `:> " msg-name "` on `" atom-name
              "` resolves to neither a stream emit site nor a message "
              "handler of that name. Declare `<: " msg-name "(...)` as "
              "a handler on some phase, or add a `:> " msg-name "(...)` "
              "emit site somewhere in the atom body to make it a stream.")
         node)))
  (let [target-lo (lower-expr (:target node) ctx)
        target-ty (infer-type (:target node) ctx)
        _         (when-not (and (map? target-ty) (:atom target-ty))
                    (fail-user! (str "send target must resolve to an atom-typed "
                                     "expression (got " (pr-str target-ty) ")")
                                node))
        atom-name (:atom target-ty)
        atom-info (env/env-lookup ctx :atom-env atom-name)
        _         (when-not atom-info
                    (fail-user! (str "unknown atom type `" atom-name "` on send target") node))
        msg-name  (:msg node)
        ;; Cross-atom shape check (Step 10 formalizes diagnostic).
        msg-shape (get-in atom-info [:message-index msg-name])
        _         (when-not msg-shape
                    (fail-user! (str "atom `" atom-name "` has no `<: " msg-name
                                    "` message-triggered transition — cannot send")
                               node))
        declared-params (mapv (fn [p] {:name    (:name p)
                                       :default nil})
                              (:payload msg-shape))
        ;; Match sender's args (named/positional) against declared payload.
        resolved  (resolve-args-against-params
                   (str "send `" msg-name "` to `" atom-name "`")
                   declared-params
                   (:args node))
        arg-exprs (mapv (fn [{:keys [value]}] (lower-expr value ctx)) resolved)
        param-names (mapv :name (:payload msg-shape))
        selector  (objc-method-selector msg-name param-names)
        ;; Q2 (2026-08-26) — bounded(N) target routing. When target
        ;; class carries `:queue-config {:kind :bounded ...}`, switch
        ;; to the bounded runtime helper variants and prepend the
        ;; target's `cxc_mailbox_sem` accessor. Unbounded (default)
        ;; targets keep the pre-Q2 shape — zero cost.
        bounded-target? (= :bounded (get-in atom-info [:queue-config :kind]))
        helper    (cond
                    (and bounded-target? (:async? node)) "cxc_send_async_bounded"
                    bounded-target?                       "cxc_wait_for_processing_bounded"
                    (:async? node)                        "cxc_send_async"
                    :else                                 "cxc_wait_for_processing")
        sem-arg   (when bounded-target?
                    {:node :objc-msg
                     :recv target-lo
                     :selector "cxc_mailbox_sem"
                     :args []})
        msg-name-arg {:node :str
                      :value (str atom-name "." msg-name)}
        ;; hickey-cycle-279 (2026-11-21) — round 2 finding #6. Pre-cycle,
        ;; emit's `:call` renderer recognized async sends by function
        ;; name AND the block's shape (exactly one :objc-msg stmt with
        ;; non-empty args), then injected `__cxc_snap<i>` locals via
        ;; string assembly. Any code injecting a second stmt into the
        ;; block silently turned off arg-snapshotting — delivery-time
        ;; evaluation of mutable field reads then diverged from
        ;; enqueue-time semantics. Shape-dependent correctness.
        ;;
        ;; Fix at the seam: when an async send has args, lower emits an
        ;; explicit :c-stmt-expr containing the snap :var-decls AND the
        ;; :call. The block refers to the snap locals via :raw-c-expr.
        ;; Emit no longer shape-matches; the snapshot is in the AST.
        ;; Sync sends and arg-less async sends retain the direct :call
        ;; shape (no snapshotting needed — delivery runs synchronously
        ;; or has no args to capture).
        build-call (fn [block-args]
                     {:node :call
                      :fn   helper
                      :args (cond-> [target-lo]
                              bounded-target? (conj sem-arg)
                              :always (conj msg-name-arg)
                              :always (conj {:node :objc-block-literal
                                             :stmts [{:node :objc-msg
                                                      :recv target-lo
                                                      :selector selector
                                                      :args block-args}]}))})
        send-call (if (and (:async? node) (seq arg-exprs))
                    (let [snap-names (mapv #(str "__cxc_snap" %)
                                           (range (count arg-exprs)))
                          snap-decls (mapv (fn [nm expr]
                                             {:node   :var-decl
                                              :c-type "__auto_type"
                                              :name   nm
                                              :rhs    expr})
                                           snap-names arg-exprs)
                          block-refs (mapv (fn [nm]
                                             {:node :raw-c-expr :text nm})
                                           snap-names)]
                      {:node  :c-stmt-expr
                       :stmts (conj snap-decls (build-call block-refs))})
                    (build-call arg-exprs))
        ;; L9 (2026-08-26) — `or:` continuation attaches a failure-
        ;; recovery body. Applies to sync sends only (async is
        ;; fire-and-forget: no completion the caller can observe).
        ;;
        ;; Track B/1-B/3 (2026-08-26): parser delivers `:arms` — an
        ;; ordered vector of `{:pattern p :body stmts}` maps where `p`
        ;; is nil (bare), `{:kind :bind :name S}`, or `{:kind :case
        ;; :name T :bindings [...]}`. Lower enriches each arm with
        ;; type-resolved binding info (see `lower-or-arm`) so emit can
        ;; generate the runtime isKindOfClass chain without re-reading
        ;; record-env. Emit reads `:arms` directly and handles
        ;; unmatched via `@throw` (re-raises the caught exception).
        arms      (:arms node)
        _         (when (and (seq arms) (:async? node))
                    (fail-nyi!
                     (str "L9: `or:` continuation on an async `:>` send — "
                          "async is fire-and-forget so recovery has "
                          "no defined caller frame to run in. Use sync "
                          "`|>` for recoverable sends.")
                     node))
        lowered-arms (when (seq arms) (lower-or-arms arms ctx node))]
    (cond
      (seq lowered-arms)
      {:node       :sync-send-with-recovery
       :send-call  send-call
       :arms       lowered-arms}

      ;; Q1 (2026-08-26) — bare sync `|>` captures the target's
      ;; re-raised NSException (post-Q1 the helper returns one) and
      ;; re-throws it so the sender's own F48 wrap catches. Without
      ;; the explicit re-throw the target's failure would be silently
      ;; swallowed at the call site (helper returns non-nil; nobody
      ;; reads it). Async `:>` returns the raw send-call; cxc_send_async
      ;; returns void and its swallow-with-log wrapper handles unhandled
      ;; exceptions on the receiver's queue worker.
      (not (:async? node))
      {:node :sync-send-checked :send-call send-call}

      :else
      send-call))))

;; ---------------------------------------------------------------------------
;; F69 L4b — Lower `<:` dispatch to inline tag-check chain.
;;
;; L4b scope: statement-position dispatch on tagged-variant (enum-typed)
;; scrutinees with case + wildcard patterns only. Payload bindings
;; (`<: name(let x):`) are parse-accepted but rejected at lower-time
;; until F16 (enum payloads) lands. Expression-position dispatch is
;; L4c (requires block-as-expression, F18).
;; ---------------------------------------------------------------------------

(defn- lower-dispatch-pattern-cond
  "Lower a single pattern into a boolean condition against `scrut-tmp`.
   Returns nil for the wildcard (its caller collapses the entire arm
   into a bare `else` branch). Rejects case patterns with payload
   bindings until F16 lands. `scrut-ty` is the scrutinee's inferred
   type — enum-only for case patterns; int/bool for literal patterns."
  [scrut-ty scrut-tmp pattern ctx]
  (case (:kind pattern)
    :wildcard nil

    :literal
    (let [lit-ty (:lit-type pattern)]
      (case lit-ty
        :int  (when-not (= :int scrut-ty)
                (fail-nyi!
                 (str "F69 L4c4: integer literal pattern requires an Int "
                      "scrutinee — got " (pr-str scrut-ty) ".")
                 pattern))
        :bool (when-not (= :bool scrut-ty)
                (fail-nyi!
                 (str "F69 L4c4: bool literal pattern requires a Bool "
                      "scrutinee — got " (pr-str scrut-ty) ".")
                 pattern)))
      {:node :binop :op "=="
       :left  {:node :name :sym scrut-tmp}
       :right (case lit-ty
                :int  {:node :int :value (:value pattern)}
                :bool {:node :int :value (if (:value pattern) 1 0)})})

    :case
    (cond
      ;; Track A/2.b (2026-08-26) — id-typed scrutinee dispatch.
      ;; Pattern name is a record (or Uncaught) name; condition is
      ;; `[scrut isKindOfClass:[_Cxc_R_<T> class]]`. Payload bindings
      ;; are validated here + lowered by `lower-dispatch-arm` against
      ;; the record's field-index.
      (= :any scrut-ty)
      (let [case-nm    (:name pattern)
            rec        (env/env-lookup ctx :record-env case-nm)]
        (when-not rec
          (fail-nyi!
           (str "F69 L4b: case pattern `<: " case-nm ":` on id-typed "
                "scrutinee requires a record name — `" case-nm "` is "
                "not a declared record. Declare it via `def " case-nm
                ":` at top level (spec §3.4).")
           pattern))
        (when (seq (:bindings pattern))
          (doseq [b (:bindings pattern)]
            (cond
              (nil? (:field b))
              (fail-nyi!
               (str "F16 L1: positional payload binding `let " (:as b)
                    "` in `<: " case-nm "(...)` — record payloads are "
                    "named-only. Use `<field>: let " (:as b) "`.")
               pattern)

              (not (some #(= (:field b) (:name %)) (:fields rec)))
              (fail-nyi!
               (str "F16 L1: unknown payload field `" (:field b) "` on "
                    "record `" case-nm "` — declared fields are "
                    (pr-str (mapv :name (:fields rec))) ".")
               pattern))))
        {:node     :objc-msg
         :recv     {:node :name :sym scrut-tmp}
         :selector "isKindOfClass:"
         :args     [{:node     :objc-msg
                     :recv     {:node :name
                                :sym  (reason-box-name (->c-safe case-nm))}
                     :selector "class"
                     :args     []}]})

      (not (and (map? scrut-ty) (:enum scrut-ty)))
      (fail-nyi!
       (str "F69 L4b: case pattern `<: " (:name pattern) ":` requires "
            "a tagged-variant (enum) scrutinee or an id-typed "
            "(companion-reason) scrutinee — got " (pr-str scrut-ty) ".")
       pattern)

      :else
      (let [enum-name (:enum scrut-ty)
            case-nm   (:name pattern)
            info      (env/env-lookup ctx :enum-env enum-name)
            cases     (:case-index info)
            tagged?   (:tagged? info)
            payload   (get-in info [:payload-index case-nm])]
        (when-not (contains? cases case-nm)
          (fail-nyi!
           (str "F69 L4b: unknown case `" case-nm "` in `<:` dispatch on "
                "enum `" enum-name "` — declared cases are "
                (pr-str (vec (keys cases))) ".")
           pattern))
        (when (and (seq (:bindings pattern)) (not tagged?))
          (fail-nyi!
           (str "F69 L4b: `<: " case-nm "(let ...):` payload bindings on "
                "value-only enum `" enum-name "` — the case declares no "
                "payload (add `case " case-nm "(field: Type)` to the enum "
                "declaration, or drop the bindings).")
           pattern))
        (when (and (seq (:bindings pattern)) (empty? payload))
          (fail-nyi!
           (str "F69 L4b: `<: " case-nm "(let ...):` payload bindings — "
                "case `" case-nm "` on enum `" enum-name "` is bare (no "
                "payload). Drop the bindings.")
           pattern))
        (when (seq (:bindings pattern))
          ;; F16 L1 — reject positional bindings and unknown field names;
          ;; enum payloads are named-only per §3.7.1. `parse-dispatch-
          ;; payload-binding` marks positional bindings with `:field nil`.
          (doseq [b (:bindings pattern)]
            (cond
              (nil? (:field b))
              (fail-nyi!
               (str "F16 L1: positional payload binding `let " (:as b)
                    "` in `<: " case-nm "(...)` — enum payloads are named-"
                    "only per §3.7.1. Use `<field>: let " (:as b) "`.")
               pattern)

              (not (some #(= (:field b) (:name %)) payload))
              (fail-nyi!
               (str "F16 L1: unknown payload field `" (:field b) "` on "
                    "case `" case-nm "` of enum `" enum-name "` — declared "
                    "fields are "
                    (pr-str (mapv :name payload)) ".")
               pattern))))
        (if tagged?
          {:node :binop :op "=="
           :left  {:node :field :target {:node :name :sym scrut-tmp} :field "tag"}
           :right {:node :name  :sym    (str (->c-safe enum-name) "_Tag_" case-nm)}}
          {:node :binop :op "=="
           :left  {:node :name :sym scrut-tmp}
           :right {:node :name :sym (str (->c-safe enum-name) "_" case-nm)}})))))

(defn- lower-dispatch-arm
  "Lower one dispatch arm into a `:c-if-chain` branch.

   Single-pattern arms produce `{:cond <tag-eq> :body ...}`
   (or `{:cond nil ...}` for the wildcard).

   F69 L4c2 — multi-pattern arms (`<: red, orange, yellow: ...`)
   OR the lowered conditions into a chained `||` expression. A
   wildcard in a multi-pattern arm collapses the pattern condition
   to nil (matches everything).

   F69 L4c3 — guards (`<: pattern if <cond>:`) AND-compose with the
   pattern condition. A guarded wildcard becomes `else if (guard)`
   rather than a bare `else`."
  [scrut-ty scrut-tmp arm ctx]
  (let [{:keys [body guard]} arm
        ;; fall back to :pattern for arms that pre-date L4c2
        patterns   (or (:patterns arm) [(:pattern arm)])
        ;; F16 L1 — collect payload bindings on this arm's pattern.
        ;; Multi-pattern arms (L4c2) with bindings would need bindings
        ;; that overlap across patterns; disallowed here — bindings
        ;; only make sense on single-pattern arms. Bindings apply to
        ;; the arm body only, wrapped in :c-scope with generated var-
        ;; decls.
        payload-bindings
        (cond
          ;; F16 L1 — enum-scrutinee tagged-payload bindings. Init reads
          ;; from `<tmp>.data.<case>.<field>` (tagged-union storage).
          (and (= 1 (count patterns))
               (= :case (:kind (first patterns)))
               (seq (:bindings (first patterns)))
               (map? scrut-ty) (:enum scrut-ty)
               (seq (get-in (env/env-lookup ctx :enum-env (:enum scrut-ty))
                            [:payload-index (:name (first patterns))])))
          (let [pat        (first patterns)
                enum-name  (:enum scrut-ty)
                case-nm    (:name pat)
                info       (env/env-lookup ctx :enum-env enum-name)
                payload    (get-in info [:payload-index case-nm])
                field-idx  (by-name payload)]
            ;; 2026-10-22 — container type-nodes (`List of T` /
            ;; `Map of (K,V)` / `Set of T`) carry their element info
            ;; under :outer/:inner, not :name; resolve-payload-binding-type
            ;; funnels through `base-type-name` which handles both
            ;; :type-ref and :type-of, returning the mangled container
            ;; class name for the latter.
            (mapv (fn [b]
                    (let [f       (get field-idx (:field b))
                          ty-node (:type f)
                          {:keys [tk c-ty]} (resolve-payload-binding-type ty-node ctx)]
                      {:name (:as b) :type-kw tk :c-type c-ty
                       :init {:node :field
                              :target {:node :field
                                       :target {:node :field
                                                :target {:node :name :sym scrut-tmp}
                                                :field "data"}
                                       :field case-nm}
                              :field (:field b)}}))
                  (:bindings pat)))

          ;; Track A/2.b (2026-08-26) — id-typed scrutinee, record
          ;; pattern with bindings. Init reads from
          ;; `((_Cxc_R_<T> *)<tmp>)->value.<field>`. Field type comes
          ;; from the record's declared field list (record-env).
          (and (= 1 (count patterns))
               (= :case (:kind (first patterns)))
               (seq (:bindings (first patterns)))
               (= :any scrut-ty))
          (let [pat        (first patterns)
                case-nm    (:name pat)
                rec        (env/env-lookup ctx :record-env case-nm)
                field-idx  (by-name (:fields rec))
                box-name   (reason-box-name (->c-safe case-nm))]
            (mapv (fn [b]
                    (let [;; Validate before destructuring; nil-field
                          ;; would NPE in base-type-name otherwise.
                          _       (when (nil? (:field b))
                                    (fail-nyi!
                                     (str "F16 L1: positional payload binding "
                                          "`let " (:as b) "` in `<: " case-nm
                                          "(...)` — record payloads are "
                                          "named-only. Use `<field>: let "
                                          (:as b) "`.")
                                     pat))
                          f       (get field-idx (:field b))
                          _       (when-not f
                                    (fail-nyi!
                                     (str "F16 L1: unknown payload field `"
                                          (:field b) "` on record `" case-nm
                                          "` — declared fields are "
                                          (pr-str (mapv :name (:fields rec)))
                                          ".")
                                     pat))
                          ty-node (:type f)
                          {:keys [tk c-ty]} (resolve-payload-binding-type ty-node ctx)]
                      {:name (:as b) :type-kw tk :c-type c-ty
                       :init {:node :raw-c-expr
                              :text (str "((" box-name " *)" scrut-tmp
                                         ")->value." (:field b))}}))
                  (:bindings pat))))
        arm-ctx    (if payload-bindings
                     (update ctx :locals into
                             (map (juxt :name :type-kw) payload-bindings))
                     ctx)
        body-stmts
        (cond
          (= :block (:node body))
          (lower-body-stmts (:stmts body) arm-ctx)

          :else
          [(lower-expr body arm-ctx)])
        ;; Prepend var-decls for payload bindings inside the arm body.
        ;; Emit as :var-decl nodes so the scope of the binding matches
        ;; the arm branch (each `if`/`else if` block gets its own
        ;; scope, so bindings from one case can't leak into another).
        body-stmts
        (if payload-bindings
          (into (mapv (fn [b]
                        {:node :var-decl :name (:name b)
                         :c-type (:c-type b) :rhs (:init b)})
                      payload-bindings)
                body-stmts)
          body-stmts)
        conds      (mapv #(lower-dispatch-pattern-cond scrut-ty scrut-tmp % ctx)
                         patterns)
        pattern-cond
        (cond
          ;; any pattern is a wildcard — pattern-cond collapses to nil
          (some nil? conds) nil

          ;; single pattern — direct cond
          (= 1 (count conds)) (first conds)

          ;; multi-pattern — OR-chain via right-associative binops.
          ;; Emit-ready `||` (post-lower); the `or → ||` translation in
          ;; lower-expr:binop only runs on user-source binops.
          :else
          (reduce (fn [acc c] {:node :binop :op "||" :left c :right acc})
                  (last conds)
                  (reverse (butlast conds))))
        ;; hickey-cycle-275 — shared elaborate-cond for the single-
        ;; guard case. The envelope-Bool unwrap stays local because
        ;; this site combines the lowered guard with pattern-cond via
        ;; `&&` (raw `:binop` needs a raw-int left/right, not an
        ;; envelope struct). Path 1 slice 5c wrap holds.
        guard-elab  (when guard
                      (elaborate-cond guard ctx "dispatch guard `if`"))
        guard-lo'   (when guard-elab
                      (if (:envelope? guard-elab)
                        {:node :c-optional-truthy :inner (:lo guard-elab)}
                        (:lo guard-elab)))
        final-cond
        (cond
          (and pattern-cond guard-lo')
          {:node :binop :op "&&" :left pattern-cond :right guard-lo'}

          pattern-cond pattern-cond
          guard-lo'    guard-lo'
          :else        nil)]
    ;; guard-lo' is already truthy-wrapped when guard-envelope?, so
    ;; final-cond is always a raw int expr — no envelope flag needed
    ;; on the branch.
    {:cond final-cond
     :body body-stmts}))

;; M1c — arm-patterns / check-dispatch-exhaustiveness! /
;; scrut-ty->c-type / dispatch-scrutinee-supported? moved to
;; cxc.lower.dispatch-helpers.

(defn- lower-dispatch-stmt
  "Statement-position `<:` dispatch. Binds the scrutinee to a local
   temporary and emits an `if / else if / else` chain over the arms.

   L4b substrate: tagged-variant (enum) scrutinees.
   L4c4 substrate: Int / Bool primitives (for literal patterns).
   Structural / agent scrutinees remain L4d.

   L4c1 exhaustiveness applies only to tagged-variant scrutinees;
   primitive scrutinees require a `<: *:` wildcard tail (open type)."
  [node ctx]
  (let [scrut-ty-raw (infer-type (:scrutinee node) ctx)
        ;; 2026-09-04 Path 1 slice 3 — envelope-transparency at
        ;; `<:` dispatch scrutinee. When the scrutinee infers as
        ;; `[:optional inner]`, unwrap for pattern matching. The
        ;; scrutinee binding stores raw `.value` so pattern conds
        ;; compare against the unwrapped scalar. Nil scrutinee →
        ;; wildcard tail fires (semantic match for open types).
        envelope-scrut? (optional-tk? scrut-ty-raw)
        scrut-ty (unwrap-tk scrut-ty-raw)]
    (when-not (dispatch-scrutinee-supported? scrut-ty)
      (fail-nyi!
       (str "F69 L4b: `<:` dispatch scrutinee must be tagged-variant "
            "(enum), a primitive supporting literal patterns (Int / "
            "Bool), or an id-typed value (companion reason) — got "
            (pr-str scrut-ty) ". Structural + agent scrutinees land "
            "in L4d.")
       node))
    (let [enum?     (and (map? scrut-ty) (:enum scrut-ty))
          ;; Track A/2.c (2026-08-26) — companion-reason exhaustiveness.
          ;; When the id-typed scrutinee IS the reason binding of a
          ;; companion receive-arm (per `:companion-receive` in ctx),
          ;; the sum is closed against the target's declared reason-
          ;; types. Arms covering every typed T satisfy exhaustiveness
          ;; without a wildcard. Bare-`|:` (`:invariant-violation`)
          ;; entries in the union map to Uncaught (Track A/6) — until
          ;; that lands, we still require a wildcard whenever any
          ;; bare `|:` failure is possible on the target.
          companion (:companion-receive ctx)
          any-scrut-is-companion-reason?
          (and (= :any scrut-ty) companion
               (= :ident (get-in node [:scrutinee :node]))
               (= (:payload-nm companion)
                  (get-in node [:scrutinee :name])))
          _         (when enum?
                      (let [enum-name  (:enum scrut-ty)
                            enum-cases (:cases (env/env-lookup ctx :enum-env enum-name))]
                        (check-dispatch-exhaustiveness! enum-name enum-cases
                                                        (:arms node) node)))
          _         (when (and (not enum?) any-scrut-is-companion-reason?)
                      ;; Track A/2.c (2026-08-26) — the closed sum is the
                      ;; set of typed reason record types declared on the
                      ;; target atom's `|: as T` clauses. Subscribers
                      ;; must cover every declared type OR add a wildcard.
                      ;;
                      ;; Track A/6 (2026-08-26) — Uncaught is a possible
                      ;; runtime reason from any `then:`/`do:` body that
                      ;; can throw (which is effectively any method call),
                      ;; but the L12c catch synthesizes it opportunistically
                      ;; and the receiver's `<:` dispatch is silent-by-
                      ;; default: subscribers who don't add an
                      ;; `<: Uncaught(msg: ...):` arm just let those
                      ;; catches drop through the arm chain. This keeps
                      ;; companion subscriptions ergonomic when the atom
                      ;; only cares about declared reasons; Uncaught
                      ;; handling is opt-in (or wildcard-covered).
                      (let [reason-tys   (:reason-types companion)
                            typed-set    (into #{}
                                               (comp (filter #(= :typed (:kind %)))
                                                     (map :type-name))
                                               reason-tys)
                            arm-pats     (mapcat arm-patterns (:arms node))
                            has-wildcard? (some #(= :wildcard (:kind %)) arm-pats)
                            covered      (into #{}
                                               (keep #(when (= :case (:kind %))
                                                        (:name %)))
                                               arm-pats)
                            missing      (clojure.set/difference typed-set covered)]
                        (cond
                          has-wildcard? nil

                          (seq missing)
                          (fail-nyi!
                           (str "F69 L4c1: non-exhaustive `<:` dispatch on "
                                "companion reason for `" (:target-atom companion)
                                "." (:companion companion) "` — missing arm(s) "
                                "for reason record(s) " (pr-str (sort (vec missing)))
                                ". Add an arm per missing record, or a `<: *:` "
                                "wildcard tail. Reason universe declared by "
                                "`|: as <Record>` clauses on the target atom.")
                           node))))
          _         (when (and (not enum?) (not any-scrut-is-companion-reason?))
                      ;; Non-enum scrutinees are open at compile time
                      ;; (primitives; id-typed values that aren't a
                      ;; recognized companion reason). Spec §3.7 requires
                      ;; a `<: *:` wildcard tail.
                      (when-not (some #(= :wildcard (:kind %))
                                      (mapcat arm-patterns (:arms node)))
                        (fail-nyi!
                         (str "F69 L4c4: non-exhaustive `<:` dispatch on "
                              (if (= :any scrut-ty)
                                (str "id-typed scrutinee (not a recognized "
                                     "companion reason) — add a `<: *:` "
                                     "wildcard tail.")
                                (str "primitive `" (pr-str scrut-ty) "` — "
                                     "primitive scrutinees require a `<: *:` "
                                     "wildcard tail (spec §3.7 exhaustiveness "
                                     "— primitives are open types).")))
                         node)))
          scrut-tmp  "_cxc_scrut"
          scrut-lo0  (lower-expr (:scrutinee node) ctx)
          ;; Path 1 slice 3 — unwrap envelope to its `.value` so the
          ;; scrutinee tmp holds the raw scalar (pattern conds
          ;; compare against literals). A nil scrutinee (present=0)
          ;; falls through to the wildcard tail via the primitive-
          ;; open-type exhaustiveness policy already enforced above.
          scrut-lo   (if envelope-scrut?
                       {:node :c-optional-unwrap-value :inner scrut-lo0}
                       scrut-lo0)
          scrut-ct   (scrut-ty->c-type scrut-ty (:scrutinee node))
          arms       (mapv #(lower-dispatch-arm scrut-ty scrut-tmp % ctx)
                           (:arms node))
          scrut-decl {:node :var-decl :name scrut-tmp
                      :c-type scrut-ct :rhs scrut-lo}
          if-chain   {:node :c-if-chain :branches arms}]
      {:node :c-scope
       :stmts [scrut-decl if-chain]})))

;; M1c — reference-tk? moved to cxc.lower.dispatch-helpers.

(defn- lower-if-let-stmt
  "F39 L7 (spec §3.6.1 lines 3693-3705) — lower `if let x = expr : then
   [else: else]` to a scoped C block. Each binding's RHS lowers to a
   fresh temporary; the temporary's presence gates a nested `if`; when
   present, the user-visible local binds the unwrapped value inside the
   true-branch scope. Multi-binding nests left-to-right; because C's `if`
   already short-circuits, later bindings' RHS aren't evaluated until
   earlier ones pass their guard. The else-block is textually
   duplicated once per binding depth — semantic impact is nil (only ONE
   fail-path fires per invocation), code-size impact scales as N * |else|.

   Two source shapes per binding, dispatched on the RHS's inferred
   type-kw:
     - reference-nullable (`Foo`, `String`, `Bytes`, `Any`, `Block`) →
       guard is `(tmp != nil)`; unwrapped local is a same-typed pointer.
     - Optional-boxed value (`[:optional inner]`) → guard is `tmp.present`;
       unwrapped local is the inner raw `T`.

   Reject at lower-time when the RHS isn't nullable — a straight scalar
   or `T!` reference has no nil case to unwrap, so `if let` is a
   category error. Diagnostic points at `??` or a plain conditional."
  [node ctx]
  (let [bindings (:bindings node)
        _        (when (empty? bindings)
                   (fail-compile! :cxc-f39-if-let-no-bindings
                                  "F39 L7: `if let` requires at least one binding."
                                  node))
        else-blk (:else node)
        ;; Lower each binding: [{name type-annot expr}] →
        ;;   {name tmp-name tk c-inner-type guard-src bind-src}
        prepare
        (fn [i b]
          (let [expr    (:expr b)
                ann     (:type b)
                ann-kw  (when ann (ty-node->type-kw ann ctx ann))
                inferred (infer-type expr ctx)
                tk      (or ann-kw inferred)
                ref?    (reference-tk? tk)
                opt?    (optional-tk? tk)]
            (when-not (or ref? opt?)
              (fail-compile!
               :cxc-f39-if-let-non-nullable-rhs
               (str "F39 L7: `if let " (:name b) " = <expr>` requires a nullable "
                    "RHS (reference type — atom, String, Bytes, Any, Block — or "
                    "an Optional-boxed value type via bare `T`). Got `"
                    (pr-str tk) "`. Fix: for a scalar `T!` value use `let " (:name b)
                    " = <expr>` (plain binding, no guard); to force a fallback on a "
                    "nullable, use `<expr> ?? <default>`. See spec §3.6.1 lines 3693-3705.")
               b))
            (let [tmp     (str "__cxc_ifl_" i)
                  tmp-c   (type-kw->c-type tk expr)
                  inner-c (if opt?
                            (type-kw->c-type (unwrap-tk tk) expr)
                            tmp-c)
                  local-tk (if opt? (unwrap-tk tk) tk)]
              {:name    (:name b)
               :tmp     tmp
               :tk      tk
               :tmp-c   tmp-c
               :inner-c inner-c
               :opt?    opt?
               :ref?    ref?
               :local-tk local-tk
               :rhs-lo  (lower-expr expr ctx)})))
        prepped  (map-indexed prepare bindings)
        ;; Bind the unwrapped locals into ctx for the then-block lowering.
        then-ctx (reduce (fn [c p]
                           (assoc-in c [:locals (:name p)] (:local-tk p)))
                         ctx prepped)
        then-lo  (lower-body-stmts (:stmts (:then node)) then-ctx)
        else-lo  (when else-blk
                   (lower-body-stmts (:stmts else-blk) ctx))
        ;; Build the nested-if structure bottom-up. Innermost then-body
        ;; is the lowered user-then; each layer wraps with `if (guard) {
        ;; bind; INNER } else { <else-lo> }`. When there is no else, we
        ;; omit the else branch (no else-block at all — falls through
        ;; silently, per plan L7 test "positive no-else").
        make-guard
        (fn [p]
          (if (:opt? p)
            {:node :field
             :target {:node :name :sym (:tmp p)}
             :field  "present"}
            {:node :binop
             :op    "!="
             :left  {:node :name :sym (:tmp p)}
             :right {:node :nil}}))
        make-bind
        (fn [p]
          {:node   :var-decl
           :name   (:name p)
           :c-type (:inner-c p)
           :rhs    (if (:opt? p)
                     {:node :field
                      :target {:node :name :sym (:tmp p)}
                      :field  "value"}
                     {:node :name :sym (:tmp p)})})
        ;; Layer each binding's temp-decl inside the previous guard so
        ;; later RHS aren't evaluated when an earlier binding is nil
        ;; (short-circuit — plan L7 "Positive short-circuit" test).
        wrap-layer
        (fn [inner-body p]
          (let [branches (cond-> [{:cond (make-guard p)
                                   :body (into [(make-bind p)] inner-body)}]
                           else-lo (conj {:cond nil :body else-lo}))
                if-stmt  {:node :c-if-chain :branches branches}
                tmp-decl {:node :var-decl
                          :name (:tmp p) :c-type (:tmp-c p) :rhs (:rhs-lo p)}]
            ;; Wrap tmp-decl + if in a fresh scope so the temp is
            ;; hidden from sibling stmts.
            [{:node :c-scope :stmts [tmp-decl if-stmt]}]))
        nested-stmts (reduce wrap-layer then-lo (reverse prepped))]
    ;; nested-stmts is a one-element vector holding the outermost :c-scope.
    (first nested-stmts)))

(defn- lower-stmt [node ctx]
  (case (:node node)
    :expr-stmt (lower-expr (:expr node) ctx)
    :emit      (lower-send node ctx)
    :return    (let [expected-tk (:expected-return-tk ctx)
                     rhs-tk       (when (optional-tk? expected-tk)
                                    (try (infer-type (:expr node) ctx)
                                         (catch Exception _ nil)))
                     value-lo     (lower-expr (:expr node) ctx)]
                 ;; 2026-09-05 Path 1 slice 1-wider full — when the
                 ;; enclosing method's return type is envelope but the
                 ;; return expression is a raw scalar (`return 42` inside
                 ;; a bare-T primitive return), wrap the value into
                 ;; `:c-envelope-lit` so the C return-stmt matches the
                 ;; declared envelope C sig. Envelope-typed return
                 ;; expressions (`:c-optional-*` node results, envelope
                 ;; ident reads, nil lit → `:c-envelope-nil`) pass
                 ;; through unchanged. Detection uses `infer-type` on
                 ;; the raw AST rather than a lowered-node predicate so
                 ;; every envelope-producing shape is covered uniformly.
                 (if (and (optional-tk? expected-tk)
                          (not (optional-tk? rhs-tk)))
                   {:node :return
                    :value {:node   :c-envelope-lit
                            :c-type (type-kw->c-type expected-tk nil)
                            :value  value-lo}}
                   {:node :return :value value-lo}))
    :dispatch  (lower-dispatch-stmt node ctx)
    ;; A4 (2026-09-03) — synthetic node produced by
    ;; `rewrite-arm-body-last-as-assign` so each `or ...:` arm body's
    ;; terminal expression assigns into the `let x = ... or ...` target.
    ;; Emit as `:assign` with :lhs a bare name ref.
    :assign-stmt
    ;; 2026-09-04 Path 1 slice 2e — when the target local is envelope-
    ;; typed (`let x: T = ...` on a nullable primitive), a raw RHS
    ;; (`x = 42` in an `or:` recovery arm) needs to be wrapped as an
    ;; envelope literal; a nil RHS becomes `{.present = 0}`; an
    ;; already-envelope RHS passes through.
    (let [target-tk (get (:locals ctx) (:target node))
          target-envelope? (optional-tk? target-tk)
          rhs-lo0   (lower-expr (:expr node) ctx)
          rhs-tk    (infer-type (:expr node) ctx)
          ct        (when target-envelope?
                      (optional-type-name
                       (type-kw->cxc-name-str (unwrap-tk target-tk))))
          rhs-lo    (cond
                      (and target-envelope?
                           (= :nil (:node rhs-lo0)))
                      {:node :c-envelope-nil :c-type ct}

                      (and target-envelope? (optional-tk? rhs-tk))
                      rhs-lo0

                      target-envelope?
                      {:node :c-envelope-lit :c-type ct :value rhs-lo0}

                      :else rhs-lo0)]
      {:node :assign
       :lhs  {:node :name :sym (:target node)}
       :rhs  rhs-lo})

    :if-let    (lower-if-let-stmt node ctx)

    ;; 2026-10-01 — bare `if <cond>: <then> [else: <else>]` statement.
    ;; Pure branching; nil-unwrap stays on `if let`. Reuses :c-if-chain
    ;; (also emitted by `if let`).
    ;;
    ;; hickey-cycle-275 (2026-11-20) — cond goes through elaborate-cond
    ;; so `if <Bool?>: ...` asserts non-naked-Optional and sets the
    ;; envelope flag the same way `while` has since 2026-09-04. Before
    ;; this cycle, `if` lowered the raw envelope struct into a C bool
    ;; position and always fired.
    :if-stmt
    (let [elab     (elaborate-cond (:cond node) ctx "`if` cond")
          then-lo  (lower-body-stmts (:stmts (:then node)) ctx)
          else-blk (:else node)
          else-lo  (when else-blk
                     (lower-body-stmts (:stmts else-blk) ctx))
          branches (cond-> [{:cond          (:lo elab)
                             :cond-envelope? (:envelope? elab)
                             :body          then-lo}]
                     else-lo (conj {:cond nil :body else-lo}))]
      {:node :c-if-chain :branches branches})

    ;; F17 L1 — statement-position `while <cond>: <body>`. Body lowers
    ;; as a stmt sequence via `lower-body-stmts` so nested `let`
    ;; bindings inside the loop scope through the reduce. Loop-depth
    ;; is stamped on ctx as `:in-loop?` for the recursive lowering so
    ;; break/continue can validate they're inside a loop.
    :while-stmt
    (let [body-ctx (assoc ctx :in-loop? true)
          elab     (elaborate-cond (:cond node) ctx "`while` cond")
          body-stmts (lower-body-stmts (:stmts (:body node)) body-ctx)]
      {:node :c-while
       :cond (:lo elab)
       :cond-envelope? (:envelope? elab)
       :body body-stmts})

    :break-stmt
    (do (when-not (:in-loop? ctx)
          (fail-nyi!
           "F17 L1: `break` outside a `while` body — legal only inside a loop."
           node))
        {:node :c-break})

    :continue-stmt
    (do (when-not (:in-loop? ctx)
          (fail-nyi!
           "F17 L1: `continue` outside a `while` body — legal only inside a loop."
           node))
        {:node :c-continue})

    (fail-nyi! (str "statement " (:node node)) node)))

(declare lower-let-stmt-non-transducer)

(defn- lower-let-stmt
  "F18 L1 — lower a `let <name> [: <type>] = <expr>` statement into a
   C `:var-decl`. If a type annotation is present, use it authoritatively
   (its type-kw / c-type override inference on the RHS); otherwise infer
   from the RHS expression. Returns `[decl ctx']` where `ctx'` has the
   new local bound so subsequent statements resolve the name.

   A4 (2026-09-03) — when the let carries `:arms` (an `or T(...): body`
   recovery chain from `parse-or-arms`), emit `:let-with-catch` instead
   of `:var-decl`: an uninitialized declaration plus `@try/@catch` that
   assigns the binding from either the successful RHS or the matching
   arm's body-terminal expression. Reuses `lower-or-arms` for the arm
   dispatch shape (same as `:sync-send-with-recovery`).

   hickey-cycle-316 Phase B2 (2026-12-03) — transducer-let detection.
   `let xf = <leading-dot-chain>` binds xf as a compile-time alias
   whose middle-descriptor vec sits in ctx `:transducer-lets`; a
   later `xs.transduce(xf).count()` resolves xf via `peel-middles`
   and fuses as if the chain were written inline. No C declaration
   is emitted — returns `[nil ctx']` and `lower-body-stmts` elides
   the nil entry. Type annotations (`let xf: Transducer of Int =
   ...`) are post-v1.0; B2 requires the annotation-free form."
  [node ctx]
  (if-let [xf-middles (and (nil? (:type node))
                           (expr->xf-middles (:expr node) ctx))]
    [nil (update ctx :transducer-lets
                 (fnil assoc {})
                 (:name node)
                 xf-middles)]
    (lower-let-stmt-non-transducer node ctx)))

(defn- lower-let-stmt-non-transducer
  "Non-transducer path for `let` lowering. Split off from `lower-let-
   stmt` so the B2 transducer-let fast path returns before the var-
   decl emission work."
  [node ctx]
  (let [;; hickey-cycle-310 Phase 1 — warn when a `let` deliberately
        ;; shadows a self-field or observation. Non-fatal: the let
        ;; local still wins per lexical scoping (step 1 beats step
        ;; 4-5 in the memo's resolution order).
        _       (when-let [member (self-field-ns/self-member-info (:name node) ctx)]
                  (eprintln
                   (str "warning: let `" (:name node)
                        "` shadows self-"
                        (case (:kind member) :field "field" :observation "observation")
                        " `" (:name node)
                        "`; use `self." (:name node)
                        "` to refer to the atom member explicitly")))
        expr    (:expr node)
        ann     (:type node)
        ann-nonnil? (and ann (= :type-nonnil (:node ann)))
        ann-kw  (when ann (ty-node->type-kw ann ctx ann))
        rhs-lo0 (lower-expr expr ctx)
        rhs-tk-inferred (infer-type expr ctx)
        ;; D1 2026-10-02 — Optional-leak-into-nonnil-let diagnostic.
        ;; `let v: Int! = xs.at(0)` where `.at` returns `Int?` leaks an
        ;; Optional into a non-nil slot; clang would emit an "initializing
        ;; int64_t with _Cxc_Optional_Int64" error pointing at the lowered
        ;; `[__cxc_snap._xs atWithi:0LL]`. Catch at type-check with the
        ;; standard `?? default` fix in the message.
        _ (when (and ann-nonnil?
                     ann-kw
                     rhs-tk-inferred
                     (optional-tk? rhs-tk-inferred)
                     (not (optional-tk? ann-kw)))
            (let [cxc-ty (type-kw->cxc-name-str ann-kw)]
              (fail-user!
                (str "`let " (:name node) ": " cxc-ty "!` is non-nullable, "
                     "but the right-hand side returns a nullable "
                     cxc-ty "?. "
                     "Fix: `let " (:name node) ": " cxc-ty
                     "! = <rhs> ?? <default>` to unwrap with a fallback, "
                     "or declare `" (:name node) ": " cxc-ty
                     "` to keep it nullable.")
                node)))
        ;; 2026-09-04 Path 1 slice 2d/2e — envelope-storage flip for
        ;; every nullable-primitive local. `let n: T = ...` on a
        ;; nullable primitive always lifts to `_Cxc_Optional_<T>`
        ;; storage regardless of RHS shape:
        ;;   RHS is bare `nil`      -> `{.present = 0}`
        ;;   RHS infers envelope    -> pass-through
        ;;   RHS infers raw scalar  -> `{.present = 1, .value = <raw>}`
        ;; `T!` stays raw (opts out of the envelope per spec §3.6.1).
        ;;
        ;; 2026-09-04 Path 1 slice 12 — widen from `primitive-nil-
        ;; sentinel` (which excludes UInt: UInt has no natural
        ;; sentinel) to `primitive-envelope-eligible?`, so UInt-family
        ;; locals join Int/Bool/Float/Double under envelope storage.
        ;; Envelope encoding does not need a magic value; the presence
        ;; byte carries nil out-of-band.
        envelope? (and ann (not ann-nonnil?)
                       (primitive-envelope-eligible? ann-kw))
        tk      (cond
                  envelope? [:optional ann-kw]
                  ann-kw    ann-kw
                  :else     rhs-tk-inferred)
        ct      (cond
                  envelope?
                  (optional-type-name (type-kw->cxc-name-str ann-kw))
                  ann
                  (cxc-type->c ann ctx)
                  :else
                  (type-kw->c-type tk expr))
        rhs-lo  (cond
                  (and envelope? (= :nil (:node rhs-lo0)))
                  {:node :c-envelope-nil :c-type ct}

                  ;; RHS already envelope (method return, another
                  ;; envelope local) — pass through.
                  (and envelope? (optional-tk? rhs-tk-inferred))
                  rhs-lo0

                  ;; RHS is raw scalar — wrap as present envelope.
                  envelope?
                  {:node :c-envelope-lit :c-type ct :value rhs-lo0}

                  ;; 2026-09-05 slice 10 — the raw-primitive `= nil`
                  ;; sentinel-lifting fallback is gone. Every bare-T
                  ;; nullable primitive now hits `envelope?` above; a
                  ;; raw-primitive local with an explicit nil RHS is a
                  ;; type mismatch caught elsewhere.

                  :else rhs-lo0)
        arms    (:arms node)
        arms'   (when (seq arms)
                  (mapv (fn [arm]
                          (update arm :body
                                  rewrite-arm-body-last-as-assign
                                  (:name node) node))
                        arms))
        ;; 2026-09-04 Path 1 slice 2d/2e — thread `x`'s type-kw into
        ;; ctx before lowering `or:` arms so `:assign-stmt` inside
        ;; each arm sees the envelope type and can wrap raw RHS.
        arm-ctx (update ctx :locals assoc (:name node) tk)
        decl    (if (seq arms)
                  {:node   :let-with-catch
                   :name   (:name node)
                   :c-type ct
                   :rhs    rhs-lo
                   :arms   (lower-or-arms arms' arm-ctx node)}
                  {:node :var-decl :name (:name node) :c-type ct :rhs rhs-lo})]
    [decl (cond-> (update ctx :locals assoc (:name node) tk)
            ;; 2026-09-04 — track `let x: T! = ...` so downstream
            ;; nil-propagation knows `x` is guaranteed non-null and
            ;; skips the nil-guard wrapper in arithmetic that touches
            ;; it. Bare `T` (nullable) doesn't add to the set.
            (and ann (= :type-nonnil (:node ann)))
            (update :locals-nonnil? (fnil conj #{}) (:name node)))]))

(defn- lower-alias-stmt
  "Local alias binding: `alias <name> :- <expr>` — evaluate `expr` once
   at declaration point, bind `name` for the enclosing block, treat as
   a name for a pure named computation (not assignment; not
   re-targetable). Semantics-equivalent to Clojure `let`; naming
   avoids the Algol/JS/Rust `let-is-mutable` prior.

   Lowered as `:var-decl` with type taken directly from RHS inference
   (no envelope-storage flip — the alias's type IS the RHS's type).
   Bound in ctx `:locals` so subsequent statements resolve the name;
   registered in `:alias-names` so a downstream `=>` target check can
   reject attempts to write through the alias slot.

   RHS is expression-position only (`parse-alias-statement` gates on
   `parse-expr`, so sends and other statement-only forms don't get
   here); the inferred type-kw + C-type must be non-nil for the decl
   to compile (a void-typed RHS would produce nonsense)."
  [node ctx]
  (let [nm      (:name node)
        _       (when (contains? (:alias-names ctx) nm)
                  (fail-nyi!
                   (str "`alias " nm "` is already bound in this scope. "
                        "Aliases are hoist-once names, not reassignable "
                        "bindings — pick a different name.")
                   node))
        _       (when (contains? (:locals ctx) nm)
                  (fail-nyi!
                   (str "`alias " nm "` shadows an existing local `" nm
                        "` (param/let/enclosing bind). Aliases must not "
                        "shadow to keep source-level lookup unambiguous.")
                   node))
        ;; hickey-cycle-310 Phase 1 — warn when an alias deliberately
        ;; shadows a self-field or observation. Non-fatal: the alias
        ;; binding still wins per lexical scoping (step 1 beats step
        ;; 4-5 in the memo's resolution order). The warning points at
        ;; `self.<name>` as the explicit escape when the shadow was
        ;; unintentional.
        _       (when-let [member (self-field-ns/self-member-info nm ctx)]
                  (eprintln
                   (str "warning: alias `" nm
                        "` shadows self-"
                        (case (:kind member) :field "field" :observation "observation")
                        " `" nm
                        "`; use `self." nm
                        "` to refer to the atom member explicitly")))
        expr    (:expr node)]
    (if (or (and (= :lambda (:node expr)) (seq (:params expr)))
            (and (= :ident (:node expr))
                 (contains? (:deferred-lambdas ctx) (:name expr))))
      ;; Q9 Gap B — multi-param lambda held by an alias defers
      ;; materialization. The lambda has no standalone type until a
      ;; consumer (sort_by/filter/map/for_each/fold) frames the block
      ;; signature. Register in ctx so the consumer call-site can
      ;; resolve the ident back to the lambda node. A re-alias
      ;; (`alias b :- a` where `a` is already deferred) extends the
      ;; chain without materializing. Emit no decl.
      (let [stored (if (= :lambda (:node expr))
                     {:lambda expr}
                     (get-in ctx [:deferred-lambdas (:name expr)]))
            ctx' (-> ctx
                     (assoc-in [:deferred-lambdas nm] stored)
                     (update :alias-names (fnil conj #{}) nm))]
        [nil ctx'])
      (let [rhs-lo  (lower-expr expr ctx)
            rhs-tk  (infer-type expr ctx)
            ct      (type-kw->c-type rhs-tk expr)
            decl    {:node :var-decl :name nm :c-type ct :rhs rhs-lo}
            ctx'    (-> ctx
                        (update :locals assoc nm rhs-tk)
                        (update :alias-names (fnil conj #{}) nm))]
        [decl ctx']))))

(defn- lower-body-stmts
  "Lower a sequence of statements, threading ctx so an F18 L1
   `:let-stmt` mid-sequence becomes visible to subsequent stmts.
   Shared by lower-do-clause and method-body / lambda-body lowering
   so `let` is uniformly available anywhere a statement is.

   `:alias-stmt` uses the same threading path — the alias name binds
   in ctx and later statements resolve it.

   hickey-cycle-316 Phase B2 (2026-12-03) — a transducer-let (`let xf
   = <leading-dot-chain>`) returns `[nil ctx']` from lower-let-stmt,
   the `:let-stmt` branch now skips the nil entry so the C-level
   statement list stays well-formed."
  [stmts ctx]
  (first
   (reduce (fn [[acc c] node]
             (case (:node node)
               :let-stmt
               (let [[decl c'] (lower-let-stmt node c)]
                 [(cond-> acc decl (conj decl)) c'])
               :alias-stmt
               (let [[decl c'] (lower-alias-stmt node c)]
                 [(cond-> acc decl (conj decl)) c'])
               [(conj acc (lower-stmt node c)) c]))
           [[] ctx]
           stmts)))

(defn- lower-do-clause [clause ctx]
  (lower-body-stmts (:stmts clause) ctx))

(declare lower-then-update lower-invariant-check)

(defn- lower-then-clause-with-aliases
  "F70 I3 — lower a `:then-clause` with `:alias-stmt`s hoisted into
   ctx. Returns the updated `out` vector; the enclosing fold's ctx
   stays unchanged across clauses (aliases bind only within the
   clause). Pre-registers typed `:let-stmt` locals before `:updates`
   lowering so `field => <expr-using-let>` can infer the local's
   type (fixes muse-v3-1 `lowering not yet implemented: type-of
   identifier`).

   BOARD-3 (2026-11-13) — former contract required aliases at the
   head; a non-alias stmt before an alias was rejected. Aliases
   are `:- <pure-expr>` by spec, so their binding doesn't observe
   side effects, and the head-only rule only barred data-driven
   loops (`list.for_each(...)` before a block of aliases). Now all
   aliases in the clause hoist to the top of lowered output in
   source-order; non-alias stmts stay in their source positions.

   Shared by `lower-transition-body` and `lower-on-enter-body` —
   the two single-clause callers of this exact pipeline."
  [out clause c]
  (let [stmts0      (:stmts clause)
        alias-stmts (filter #(= :alias-stmt (:node %)) stmts0)
        rest-stmts  (remove #(= :alias-stmt (:node %)) stmts0)
        [alias-decls c-alias]
        (reduce (fn [[decls ctx-acc] node]
                  (let [[decl ctx'] (lower-alias-stmt node ctx-acc)]
                    [(cond-> decls decl (conj decl)) ctx']))
                [[] c]
                alias-stmts)
        c-alias
        (reduce (fn [ctx-acc node]
                  (if (and (= :let-stmt (:node node))
                           (:type node)
                           (:name node))
                    (update ctx-acc :locals assoc (:name node)
                            (ty-node->type-kw (:type node)
                                              ctx-acc (:type node)))
                    ctx-acc))
                c-alias
                rest-stmts)]
    (-> out
        (into alias-decls)
        ;; Lower stmts BEFORE updates: `let`-declared locals are
        ;; then in scope for updates referencing them, and stmt
        ;; side effects sequence before the `__cxc_next` commit
        ;; block. Updates still commit at end via `__cxc_next`
        ;; staging.
        (into (lower-body-stmts rest-stmts c-alias))
        (into (mapcat #(lower-then-update % c-alias) (:updates clause))))))

(defn- lower-transition-body [clauses ctx]
  (let [[stmts _]
        (reduce
          (fn [[out c] clause]
            (case (:node clause)
              :do-clause
              [(into out (lower-do-clause clause c)) c]

              ;; Layer 6 Step 12 — `then:` on general transitions
              ;; (previously restricted to on-enter-body paths).
              ;; F70 I3 — `:then-clause` now carries both `:updates`
              ;; (field commits — assignments) and `:stmts`
              ;; (side-effect stmts — same shape as retired `do:`).
              ;; Emit updates first, then stmts (updates are "state
              ;; changes"; stmts are "side effects").
              ;;
              ;; `alias <name> :- <expr>` at the head of `:stmts` hoists
              ;; into ctx BEFORE `:updates` lowering so `=> rhs` may
              ;; reference the alias. Aliases must appear at head (no
              ;; alias after a non-alias stmt) — the pure-syntactic
              ;; contract makes ordering interleaving confusing.
              :then-clause
              [(lower-then-clause-with-aliases out clause c) c]

              ;; `:let-clause` retired (F18 L1' Landing 2, 2026-08-24).
              ;; The parser can no longer produce it — statement-form
              ;; `let x = expr` inside a `then:` clause's `:stmts` is
              ;; the successor and lowers via `lower-body-stmts`.

              (fail-nyi! (str "transition body clause " (:node clause)) clause)))
          [[] ctx]
          clauses)]
    stmts))

;; M1c — `capitalize-first` moved to cxc.lower.util.

;; M1c — field-needs-slot-setter? / field-nonnil? / self-field-info
;; moved to cxc.lower.self-field.

(defn- lower-then-update
  "`then: field => expr` → `_field = <expr>;` for the common case.
   For atom-typed subscription-root fields (Layer 4b nullable-slot
   dynamic subscription), routes through the synthesized slot setter
   `-set<Field>:` so it can (un)register subscriptions on old/new
   source values.

   Audit F44 retirement — the former `xs => xs + e` / `xs => xs - e`
   pattern-match on List-typed fields (which silently mutated in
   place from inside `then:`) is retired. Container mutation belongs
   in `do:` as an ordinary method call: `do: xs.add(e)` / `do: xs.remove(e)`.
   Spec §3.9 uses `+`/`-` for arithmetic only; §1.11 keeps `then:` as
   pure state updates and puts side-effecting method sends in `do:`.

   F39 L3 — for a `T!` field, appends a post-store nonnil-check reading
   the just-assigned ivar. Post-store is safe (warning-grade, no abort)
   and sidesteps eval-once discipline on the RHS expression. Returns
   a vector of stmts so callers `mapcat` naturally over each update.

   F8 L3a (setter-error diagnostic) — computed fields (observables
   introduced via `computed:` or declared at class body top level)
   are read-only: writes have no storage backing and would emit a
   dead `__cxc_next._<name>` assignment. Reject with a targeted
   diagnostic naming the field, its owning atom, and the read-only
   nature (spec §4.10.4.1)."
  [update ctx]
  (let [;; F8 L3a — reject writes to observable (computed) fields
        ;; before they emit dead assignments. Check happens first
        ;; so the diagnostic wins over any downstream nil-friendly
        ;; behavior.
        self-info (get-in ctx [:locals "self"])
        atom-name (and (map? self-info) (:atom self-info))
        atom-entry (when atom-name (env/env-lookup ctx :atom-env atom-name))
        obs-info  (when atom-name
                    (get-in atom-entry [:observable-index (:field update)]))
        field-in-atom-index (when atom-name
                              (get-in atom-entry [:field-index (:field update)]))
        _         (when (and obs-info (not field-in-atom-index))
                    (fail-nyi!
                     (str "F8 L3a: `" (:field update) "` is a computed "
                          "field (observable) on atom `" atom-name
                          "` — writes not allowed (spec §4.10.4.1 read-"
                          "only Computed contract). Move the derivation "
                          "to `data:` if you need a storage-backed field, "
                          "or remove the assignment.")
                     update))
        ;; D3 2026-10-02 — `=>` with unknown LHS. Common cause: user
        ;; writes `let x = 5` then `x => 42` thinking the let binding is
        ;; writable; `=>` only stages atom fields. Clang previously said
        ;; `no member named '_x' in '<Atom>_State'` pointing at the
        ;; synthesized next-bag field. Catch at type-check with the
        ;; actual atom's field list in the message.
        _         (when (and atom-name atom-entry
                              (not obs-info)
                              (not field-in-atom-index))
                    (let [known-fields (vec (sort (keys (:field-index atom-entry))))
                          field-list   (if (seq known-fields)
                                         (str/join ", " known-fields)
                                         "(none)")]
                      (fail-user!
                        (str "`=>` can only stage fields declared on atom `"
                             atom-name "`, got `" (:field update) "`. "
                             (if (seq known-fields)
                               (str "Known fields: " field-list ". ")
                               "This atom has no stageable fields. ")
                             "If `" (:field update) "` is a `let`-local, "
                             "note that locals are not staged across "
                             "transitions, see "
                             "[[corvid-transition-arrow-one-shot]].")
                        update)))
        ;; F39 L5b-ii-c (Sub-K) — when the target field's storage is
        ;; Optional-boxed, wrap a scalar RHS in `{present:1, .value:x}`.
        ;; If RHS is already Optional-typed, pass through unchanged
        ;; (Optional-to-Optional assign is a struct copy). If RHS is a
        ;; nil literal, emit `{present:0}` instead. Dead until Sub-P.
        f-info    (self-field-info (:field update) ctx)
        wrap?     (:optional? f-info)
        rhs-expr  (:expr update)
        ;; F39 L5b-ii-d — inspect RHS type unconditionally so we can
        ;; also fire runtime unwrap-check when the field is `T!` value-
        ;; typed (`nonnil?` true, `:optional?` false) but the RHS is
        ;; Optional. The check runs pre-store since the field storage
        ;; is scalar and can't hold the Optional envelope.
        ;; 2026-10-22 — `xs => [10, 20, 30]` on a `xs: List of T` field.
        ;; Expression-position list literal has no element-type context
        ;; from the AST, so `infer-type` NYI'd. The LHS field DOES carry
        ;; the type context: route through `lower-list-literal-init`
        ;; here, parallel to the record-ctor-arg path (lower.clj L2616)
        ;; and the field-default path (L8525). mapgen (micro-rts-roguelite)
        ;; 2026-10-21 flagged this. The staging commit still goes through
        ;; the common `primary` assign below.
        ;;
        ;; hickey-cycle-314 (2026-11-30, D1): extend to empty List and to
        ;; empty/non-empty Set. `(seq ...)` filter dropped — empty literals
        ;; take the field-type context the same way; `lower-{list,set}-
        ;; literal-init` box an empty items vec into `@[]` cleanly.
        list-staged? (and (map? rhs-expr) (= :list (:node rhs-expr))
                          f-info (field-is-list-of? f-info))
        set-staged?  (and (map? rhs-expr) (= :list (:node rhs-expr))
                          f-info (field-is-set-of? f-info))
        rhs-tk        (cond
                        list-staged?
                        {:atom (list-container-class-name
                                 (field-list-element-name f-info))}
                        set-staged?
                        {:atom (str "_Cxc_SetOf"
                                    (field-set-element-name f-info))}
                        :else
                        (infer-type rhs-expr ctx))
        rhs-nil?      (= :nil rhs-tk)
        rhs-opt?      (optional-tk? rhs-tk)
        ;; D4 2026-10-02 — type-mismatched `=>` RHS. When field tk is a
        ;; concrete primitive and RHS tk is a different concrete
        ;; primitive, clang would say "incompatible pointer to integer
        ;; conversion assigning to int64_t from NSString *". Catch at
        ;; type-check with field name, declared type, and RHS type.
        ;; Skip when either side is Optional (L5b-ii-d handles unwrap),
        ;; nil (nil-to-nullable is defined), or non-primitive (records /
        ;; atoms / containers have their own compatibility rules).
        _ (let [field-tk (when (:cxc-ty f-info)
                           (try (type-kw-of (:cxc-ty f-info) ctx (:type f-info))
                                (catch Exception _ nil)))
                ;; Primitive categories. Within a category, assignment
                ;; is allowed (Int ← Int32, Bool ← Int, etc. — matches
                ;; the C integer-coercion semantics the backend already
                ;; emits). Cross-category assignment is a hard error
                ;; because clang's error is unreadable: category = the
                ;; shape of the C storage, not the cxc type name.
                category   (fn [tk]
                             (cond
                               (#{:int :int32 :uint :uint32 :uint64
                                  :bool :float :double} tk) :numeric
                               (= :string tk)               :string
                               :else                        nil))
                f-cat (category field-tk)
                r-cat (category rhs-tk)]
            (when (and f-cat r-cat
                       (not rhs-nil?)
                       (not rhs-opt?)
                       (not (optional-tk? field-tk))
                       (not= f-cat r-cat))
              (let [self-info (get-in ctx [:locals "self"])
                    atom-name (or (and (map? self-info) (:atom self-info)) "?")]
                (fail-user!
                  (str "field `" (:field update) "` on atom `" atom-name
                       "` is " (type-kw->cxc-name-str field-tk)
                       (if (:nonnil? f-info) "!" "")
                       ", cannot stage " (type-kw->cxc-name-str rhs-tk)
                       " value.")
                  update))))
        lowered       (cond
                        list-staged?
                        (:rhs (lower-list-literal-init
                                f-info
                                (field-list-element-name f-info)
                                (:items rhs-expr)
                                ctx))
                        set-staged?
                        (:rhs (lower-set-literal-init
                                f-info
                                (field-set-element-name f-info)
                                (:items rhs-expr)
                                ctx))
                        :else
                        (lower-expr rhs-expr ctx))
        value-nonnil? (and (:nonnil? f-info)
                           (not (:optional? f-info))
                           rhs-opt?)
        self-info     (get-in ctx [:locals "self"])
        atom-name     (or (and (map? self-info) (:atom self-info)) "?")
        ;; F39 L5b-ii-d — when RHS is Optional feeding a T! value field,
        ;; unwrap with a runtime presence check via GNU stmt-expr. Same
        ;; warning-grade nonnil-violation as the reference `T!` path;
        ;; runtime helper writes to stderr and returns (does NOT abort),
        ;; matching L3's post-store discipline.
        unwrap-src    (when value-nonnil?
                        {:node :c-value-nonnil-unwrap
                         :inner lowered
                         :site  (str "def-atom `" atom-name
                                     "` field write (value-typed T!)")
                         :name  (:field update)})
        rhs-final (cond
                    value-nonnil? unwrap-src
                    (not wrap?)   lowered
                    rhs-opt?      lowered
                    rhs-nil?      {:node :struct-lit
                                   :type (:c-type f-info)
                                   :fields [{:name "present"
                                             :value {:node :int :value 0}}]}
                    :else         {:node :struct-lit
                                   :type (:c-type f-info)
                                   :fields [{:name "present"
                                             :value {:node :int :value 1}}
                                            {:name "value"
                                             :value lowered}]})
        ;; F33 L3.b — when `:snapshot-name` is in ctx (i.e. we're
        ;; inside a receive-glyph transition body) AND the atom has
        ;; the bag prelude, redirect ivar writes to `__cxc_next
        ;; ._<field>`. A trailing commit sequence (added by
        ;; `lower-transition-branch` for non-slot-setter fields)
        ;; copies the bag back to ivars at the end of the body,
        ;; producing the same observable ivar state atomically at
        ;; commit rather than field-by-field during the body.
        ;; Slot-setter path is unchanged: subscription lifecycle
        ;; needs the ivar written NOW, and it manages its own atomic
        ;; swap on the affected ivar.
        bag-write? (and (:snapshot-name ctx)
                        (not (field-needs-slot-setter? (:field update) ctx)))
        primary (cond
                  (field-needs-slot-setter? (:field update) ctx)
                  {:node :objc-msg
                   :recv {:node :name :sym "self"}
                   :selector (str "set" (capitalize-first (:field update)) ":")
                   :args [rhs-final]}

                  bag-write?
                  {:node :assign
                   :lhs  {:node :field
                          :target {:node :name :sym "__cxc_next"}
                          :field  (str "_" (:field update))}
                   :rhs  rhs-final}

                  :else
                  {:node :assign
                   :lhs  {:node :name :sym (str "_" (:field update))}
                   :rhs  rhs-final})]
    (if (field-nonnil? (:field update) ctx)
      (let [self-info (get-in ctx [:locals "self"])
            atom-name (or (and (map? self-info) (:atom self-info)) "?")
            ;; 2026-09-17 — value-typed fields (primitives, records,
            ;; enums) lower to C structs / scalars which can never
            ;; hold nil. The `if (_f == nil)` post-store check makes
            ;; sense only for pointer-typed storage (id / NSObject *);
            ;; comparing a struct to nil is a compile error, and
            ;; comparing a scalar (int64_t / BOOL / double) to nil
            ;; emits a `-Wpointer-integer-compare` warning. Same class
            ;; of bug as the pre-2026-09-14 nullcoalesce-on-natives
            ;; fix and the ctor-param T! check skip. Skip here — the
            ;; storage type itself guarantees non-nilness by construction.
            value-typed? (field-storage-value-typed? f-info ctx)
            ;; The nonnil check needs to see the value we just wrote.
            ;; Under L3.b bag-writes, the ivar is stale until commit —
            ;; read the bag field so the check reflects the intended
            ;; new value. Slot-setter and legacy raw-ivar writes read
            ;; the ivar (its value is the just-written one).
            checked-expr (if bag-write?
                           (str "__cxc_next._" (:field update))
                           (str "_" (:field update)))]
        (if value-typed?
          [primary]
          [primary
           (nonnil-check-stmt checked-expr
                              (str "def-atom `" atom-name "` field write")
                              (:field update))]))
      [primary])))

(defn- lower-on-enter-body
  "Body of a wildcard on-enter transition when inlined into init.
   Same shape as a general transition body: `:then-clause` carries
   both `:updates` (field commits) and `:stmts` (side effects); the
   `:let-clause` sub-block retired at F18 L1' Landing 2 (2026-08-24),
   `:do-clause` retired at F70 I3.

   hickey-cycle-299 — aliases hoist across ALL clauses (mirroring
   `lower-transition-body`) so an alias declared in one implicit-then
   clause is in scope for a later clause's update/stmt. Before 299 a
   single keyword `then:` block always collapsed into one clause and
   this question didn't arise; the keyword-less form can produce
   multiple clauses per source body so cross-clause alias visibility
   matters."
  [clauses ctx]
  (let [then-clauses  (filter #(= :then-clause (:node %)) clauses)
        _unknown      (doseq [c clauses]
                        (when-not (= :then-clause (:node c))
                          (fail-nyi! (str "on-enter body clause " (:node c)) c)))
        head-of       (fn [c]
                        (take-while #(= :alias-stmt (:node %)) (:stmts c)))
        tail-of       (fn [c]
                        (drop (count (head-of c)) (:stmts c)))
        _stray-check  (doseq [c then-clauses
                              :let [stray (some #(when (= :alias-stmt (:node %)) %)
                                                 (tail-of c))]]
                        (when stray
                          (fail-nyi!
                           (str "`alias " (:name stray) " :- ...` must appear at "
                                "the head of the transition body, before any "
                                "non-alias stmt")
                           stray)))
        [alias-decls ctx-hoisted]
        (reduce (fn [[decls ctx-acc] node]
                  (let [[decl ctx'] (lower-alias-stmt node ctx-acc)]
                    [(cond-> decls decl (conj decl)) ctx']))
                [[] ctx]
                (mapcat head-of then-clauses))
        stripped-clauses
        (mapv (fn [c] (assoc c :stmts (vec (tail-of c)))) then-clauses)
        [stmts _]
        (reduce
          (fn [[out c] clause]
            [(lower-then-clause-with-aliases out clause c) c])
          [(vec alias-decls) ctx-hoisted]
          stripped-clauses)]
    stmts))

;; M1c — phase/transition helpers (initial-phase-for, collect-phase-
;; names, phase-constant-name, wildcard-on-enter?, message-triggered?,
;; transition-{trigger-kind,msg-name,display-name}) moved to
;; cxc.lower.phase-helpers.

;; M1c — stream-selector / stream-emit-selector moved to cxc.lower.selectors.

;; M1c — wildcards-by-target-phase moved to cxc.lower.phase-helpers.

(defn- inline-wildcard-then-stmts
  "Then-clauses from all wildcards targeting phase X, in order. Fires
   BEFORE the specific transition's then: so the specific can override
   (design §6 emit ordering: wildcard defaults, then specific overrides)."
  [wildcards ctx]
  (vec (mapcat (fn [w]
                 (mapcat (fn [c] (mapcat #(lower-then-update % ctx) (:updates c)))
                         (filter #(= :then-clause (:node %)) (:body w))))
               wildcards)))

(defn- inline-wildcard-do-stmts
  "Post-commit side-effect stmts from all wildcards targeting phase
   X, in order. Fires BEFORE the specific transition's post-commit
   stmts — wildcard's side effects establish invariants of the
   phase, then the specific transition layers its own on top.

   F70 I3 — collects side-effect stmts from BOTH `:do-clause` bodies
   (legacy) and `:then-clause` `:stmts` (I3 unified). Walks
   wildcard body-clauses in source order so ordering across the
   two kinds is preserved."
  [wildcards ctx]
  (vec (mapcat (fn [w]
                 (mapcat (fn [c]
                           (case (:node c)
                             :do-clause   (lower-do-clause c ctx)
                             :then-clause (lower-body-stmts (:stmts c) ctx)
                             nil))
                         (:body w)))
               wildcards)))

(defn- lower-transition-branch
  "Lower one transition into a `:transition-branch` — an `if` block on
   the source phase (+ combined arm-head `|:` propositions) that runs
   the transition's body and returns. Multiple transitions on the same
   selector are stacked in first-match order inside one method (design
   §12: first-match dispatch).

   Emit order per §6:
     1. wildcard then: (for target phase)   \\
     2. specific then:                        }-- state changes
     3. phase update (source → target)      /
     4. wildcard do:  (for target phase)    \\
     5. specific do:                          }-- side effects
     6. post-transition invariants (Step 14)

   Payload names in `msg{k: T}` bind as locals visible in `|:`/then:/do:
   (design §12). Their type-kws land in the ctx locals so infer-type
   resolves references, and lower-expr emits them as `{:node :name :sym k}`."
  [atom-name t ctx wildcards-by-phase]
  (when-not (contains? #{:phase :wildcard} (get-in t [:source :kind]))
    (fail-nyi! (str "message-triggered transition on def-atom `" atom-name
                    "` must have an explicit source phase or `*` wildcard "
                    "(got " (get-in t [:source :kind]) ")")
               t))
  (let [wildcard-source? (= :wildcard (get-in t [:source :kind]))
        source-name  (get-in t [:source :name])
        target       (:target t)
        msg          (get-in t [:receive :msg])
        payload      (or (:payload msg) [])
        payload-locals (into {} (map (fn [p]
                                       [(:name p)
                                        (ty-node->type-kw (:type p) ctx p)])
                                     payload))
        ;; Track A/2.c (2026-08-26) — detect companion-reason subscription
        ;; so id-typed `<:` dispatch on the reason payload can close its
        ;; sum against the target's `:companion-index :reason-types` ∪
        ;; Uncaught (closed exhaustiveness, no wildcard required). Detection
        ;; mirrors `collect-companion-demand`: msg source is `<field>.
        ;; <msg>_failed`, where <field> is on the enclosing atom and
        ;; <msg>_failed is in the target's companion-index.
        src           (:source msg)
        companion-info
        (when (and (map? src)
                   (= :dot (:node src))
                   (= :ident (get-in src [:target :node])))
          (let [field-name  (get-in src [:target :name])
                info        (env/env-lookup ctx :atom-env atom-name)
                field-info  (get-in info [:field-index field-name])
                target-atom (some-> field-info :type base-type-name)
                companion-nm (:field src)
                target-info (env/env-lookup ctx :atom-env target-atom)
                comp-entry  (get-in target-info [:companion-index companion-nm])]
            (when (and target-info comp-entry (= 1 (count payload)))
              {:target-atom target-atom
               :companion   companion-nm
               :payload-nm  (:name (first payload))
               :reason-types (:reason-types comp-entry)})))
        ;; `self` + payload names in the branch body — infer-type needs
        ;; them for guard/then/do expressions that reference payload.
        ctx'         (cond-> (assoc ctx :c-param-names (set (map :name payload))
                                    :locals
                                    (merge (:locals ctx)
                                           payload-locals
                                           {"self" {:atom atom-name}}))
                       companion-info (assoc :companion-receive companion-info))
        body-clauses (:body t)
        then-clauses (filter #(= :then-clause (:node %)) body-clauses)
        propositions (filter #(= :proposition (:node %)) body-clauses)
        ;; F18 L1' Landing 2 (2026-08-24) — the transition `let:`
        ;; sub-block retired; statement-form `let x = expr` inside a
        ;; `then:` clause's `:stmts` is the successor. No pre-body
        ;; local-decls anymore — let-statements lower via
        ;; `lower-body-stmts` at the position they appear.
        let-decls    []
        ctx'         ctx'
        guard-exprs  (mapv :predicate propositions)
        _            (doseq [g guard-exprs]
                       (assert-not-optional-guard! g (infer-type g ctx')
                                                   "arm-head `|:` proposition" g))
        ;; A3 (2026-09-03) — lower each guard; when the result is an
        ;; `:is-check` (from `x is .case(let f, ...)`), extract its
        ;; payload bindings so they can be spliced into the arm body
        ;; below. The gate stays in the guard chain unchanged; bindings
        ;; are var-decl stmts prepended to the arm body so subsequent
        ;; then/do stmts can reference them.
        lowered-guards (mapv #(lower-expr % ctx') guard-exprs)
        is-check-bindings
        (vec (mapcat (fn [g]
                       (when (= :is-check (:node g))
                         (:bindings g)))
                     lowered-guards))
        gate-of        (fn [g] (if (= :is-check (:node g)) (:gate g) g))
        guard-lo     (when (seq lowered-guards)
                       (reduce (fn [acc g]
                                 {:node :binop :op "&&"
                                  :left acc :right (gate-of g)})
                               (gate-of (first lowered-guards))
                               (rest lowered-guards)))
        ;; 2026-09-27 — arm-head guards whose inferred type is
        ;; Optional<Bool> (e.g. `|: x < limit` on nullable numeric fields)
        ;; get unwrapped as `.present && .value` at emit — nil-degrades
        ;; to false so the guard fails safely instead of leaking an
        ;; Optional_Bool into a raw BOOL context (compile error). Same
        ;; convention as `:c-if-chain-branch` and `:c-while` control-
        ;; flow guards under 2026-09-04 Path 1 slice 5.
        guard-cond-envelope?
        (boolean (some #(optional-bool-guard? (infer-type % ctx'))
                       guard-exprs))
        ;; Extend ctx' with the is-check-bound locals so downstream
        ;; then:/do: expression inference resolves the binding names.
        ctx'         (reduce (fn [c bd]
                               (update c :locals assoc (:name bd)
                                       (:type-kw bd)))
                             ctx'
                             is-check-bindings)
        binding-decls (mapv (fn [bd]
                              {:node   :var-decl
                               :name   (:name bd)
                               :c-type (:c-type bd)
                               :rhs    (:init bd)})
                            is-check-bindings)
        ;; `alias <name> :- <expr>` at the head of a `then:` `:stmts`
        ;; hoists into ctx BEFORE update RHS + do-stmt lowering so the
        ;; alias name is visible in `=> rhs`, sync/async sends, and
        ;; subsequent side-effect stmts. Aliases must appear at head
        ;; (before any non-alias stmt) — the pure-syntactic contract
        ;; makes interleaved ordering confusing.
        alias-heads (mapv (fn [tc]
                            (let [head (take-while #(= :alias-stmt (:node %))
                                                   (:stmts tc))
                                  tail (drop (count head) (:stmts tc))]
                              {:tc tc :head head :tail tail}))
                          then-clauses)
        _           (doseq [{:keys [tail]} alias-heads
                            :let [stray (some #(when (= :alias-stmt (:node %)) %)
                                              tail)]]
                      (when stray
                        (fail-nyi!
                         (str "`alias " (:name stray) " :- ...` must appear at the "
                              "head of the `then:` block, before any non-alias stmt")
                         stray)))
        [alias-decls ctx']
        (reduce (fn [[decls ctx-acc] node]
                  (let [[decl ctx-next] (lower-alias-stmt node ctx-acc)]
                    [(cond-> decls decl (conj decl)) ctx-next]))
                [[] ctx']
                (mapcat :head alias-heads))
        then-clauses (mapv (fn [{:keys [tc tail]}]
                             (assoc tc :stmts (vec tail)))
                           alias-heads)
        ;; 2026-09-27 — pre-register typed `:let-stmt` names across all
        ;; then-clause `:stmts` into ctx' BEFORE lowering `:updates`, so
        ;; a `field => <expr-using-let>` can infer the local's type.
        ;; Fixes muse-v3-1 `lowering not yet implemented: type-of
        ;; identifier`. Only pre-registers when the let carries an
        ;; explicit `: T` annotation.
        ctx'         (reduce (fn [ctx-acc node]
                               (if (and (= :let-stmt (:node node))
                                        (:type node)
                                        (:name node))
                                 (update ctx-acc :locals assoc (:name node)
                                         (ty-node->type-kw (:type node)
                                                           ctx-acc (:type node)))
                                 ctx-acc))
                             ctx'
                             (mapcat :stmts then-clauses))
        then-stmts   (vec (mapcat (fn [c] (mapcat #(lower-then-update % ctx')
                                                  (:updates c)))
                                  then-clauses))
        ;; F70 I3 — side-effect stmts come from BOTH `:do-clause`
        ;; bodies (legacy) and `:then-clause` `:stmts` (I3 unified).
        ;; Walk body-clauses in source order so ordering across the
        ;; two kinds is preserved.
        ;;
        ;; F33 L3.d (revised 2026-09-20) — TRANSACTION MODEL: `then:`
        ;; is one atomic step. `=>` updates stage to `__cxc_next` but
        ;; DO NOT commit mid-body; the body's stmts read the same
        ;; pre-transition snapshot the `=>` RHS sees, so the whole
        ;; body observes a consistent pre-image. Commit happens at
        ;; end (see raw-body order below). Keep `:snapshot-name`
        ;; through stmts so bare-ident reads route to `__cxc_snap`
        ;; instead of raw (unchanged) ivars — same value, but
        ;; consistent with `=>` RHS reads and with the intended
        ;; declarative semantics of `=>` ("next-state value is X",
        ;; not "assign X now"). Prior mid-commit behavior surprised
        ;; users mixing `hand => filter` with `|> lane.place(top_hero())`
        ;; because top_hero read post-commit ivars (see the cards.cxc
        ;; Phase 4 case).
        ;;
        ;; Wildcard-on-enter `do:` stmts are conceptually a separate
        ;; unit that fires at phase entry — they run AFTER commit +
        ;; phase-update and should observe the newly-committed state,
        ;; so their ctx drops `:snapshot-name` (kept as ctx-post-commit
        ;; below).
        ctx-post-commit (dissoc ctx' :snapshot-name)
        ;; Replace each original :then-clause with its alias-stripped
        ;; variant so do-stmts doesn't re-emit the head-aliases we
        ;; already hoisted above.
        stripped-then-by-orig (zipmap (map :tc alias-heads) then-clauses)
        do-stmts     (vec (mapcat (fn [c]
                                    (case (:node c)
                                      :do-clause   (lower-do-clause c ctx')
                                      :then-clause (lower-body-stmts
                                                    (:stmts (get stripped-then-by-orig c c))
                                                    ctx')
                                      nil))
                                  body-clauses))
        ;; Audit F24: `-> self` means self-transition, no phase change
        ;; (spec §1.11 line 1312 — *"target phase. May be a phase name,
        ;; `self` (self-transition, no phase change), or `end`
        ;; (deconstruct)"*). Prior code treated `self` as a literal
        ;; phase name and generated `k<Atom>_phase_self`, causing a
        ;; bogus phase change. Now `self` is treated the same as
        ;; source-name for both phase-update suppression and wildcard
        ;; inlining.
        self-target? (= target "self")
        phase-update (when (and (not self-target?) (not= target source-name))
                       {:node :assign
                        :lhs {:node :name :sym "_phase"}
                        :rhs {:node :name
                              :sym (phase-constant-name atom-name target)}})
        ;; Wildcards inline only when the transition actually CHANGES
        ;; phase (target != source). Self-loops (both `-> <source>` and
        ;; `-> self`) don't count as "entering" the phase — the atom
        ;; was already there — so a wildcard's `do:` doesn't rerun on
        ;; every message that keeps the phase the same. Without this,
        ;; `-> alive do: self |> bump` combined with `alive <: bump ->
        ;; alive` (or `-> self`) would recurse infinitely.
        target-wildcards (if (or self-target? (= target source-name))
                           []
                           (get wildcards-by-phase target []))
        w-then-stmts (inline-wildcard-then-stmts target-wildcards ctx')
        ;; F33 L3.d — wildcard do: (inlined here) runs post-commit
        ;; alongside the specific do: stmts; reads should see live
        ;; ivars (drop `:snapshot-name`).
        w-do-stmts   (inline-wildcard-do-stmts   target-wildcards ctx-post-commit)
        ;; target=end routes through -transitionToEnd (design §7.3);
        ;; that method owns phase-set, `-> end` wildcard, cascade,
        ;; parent notify. Audit F26: spec §1.11 line 1281 —
        ;; *"`end` transitions may have arm propositions and `do:` blocks;
        ;; `then:` in an `end` transition is meaningless (the atom's
        ;; state is being discarded) and is a compile error."* Prior
        ;; behaviour rejected BOTH `then:` and `do:` on target=end;
        ;; corrected to reject only `then:` and to run `do:` stmts
        ;; before `-transitionToEnd` (they must fire while the atom
        ;; is still in the origin phase — sibling atoms still see the
        ;; source state during the emission).
        end-target?  (= "end" target)
        _            (when (and end-target? (seq then-stmts))
                       (fail-compile!
                        :cxc-end-target-then-clause
                        (str "`then:` on a target=`end` transition "
                             "(atom `" atom-name "`, trigger `"
                             (transition-display-name t)
                             "`) is a compile error — the atom's state "
                             "is about to be discarded, so field updates "
                             "are meaningless. See spec §1.11.")
                        t))
        ;; Post-transition invariant check (design §14). Skipped for
        ;; target=end — the transitionToEnd path owns invariant checks
        ;; on its own trajectory. Under F33 L3.c, this call is
        ;; suppressed when the branch runs the pre-commit inline
        ;; checks below (snapshot active); the atom's `checkInvariants`
        ;; method still exists and is still called from
        ;; `cxc_runtimeBinding` (construction) + F49 method wrappers.
        check-invariants-stmt {:node :objc-msg
                               :recv {:node :name :sym "self"}
                               :selector "checkInvariants"
                               :args []}
        ;; F33 L3.b — commit the next-state bag to ivars atomically
        ;; after all `then:` writes, before phase update and side
        ;; effects. Slot-setter fields are excluded (they wrote
        ;; through the setter directly in `lower-then-update` and
        ;; would be clobbered here). Emitted only when the branch is
        ;; inside a snapshotted transition (ctx `:snapshot-name`
        ;; set — same predicate as the prelude emission) AND the
        ;; atom has data-fields to commit.
        data-fields    (:fields (env/env-lookup ctx :atom-env atom-name))
        commit-fields  (when (:snapshot-name ctx)
                         (filterv (fn [f]
                                    (not (field-needs-slot-setter?
                                           (:name f) ctx')))
                                  data-fields))
        commit-stmt    (when (seq commit-fields)
                         {:node         :commit-next-state
                          ;; F32 L4.c uses this for `sizeof(<Cls>_State)`
                          ;; under `!CXC_SINGLE_MAIN_QUEUE`; the state
                          ;; struct is named after the emitted ObjC class,
                          ;; which is `CxcMain` for `def main` (not
                          ;; `main`, which would collide with C's main()).
                          ;; Pass the class name explicitly so main atom's
                          ;; concurrent-mode commit references the correct
                          ;; typedef.
                          :atom-name    atom-name
                          :class-name   (class-name-for-atom atom-name)
                          :data-fields  commit-fields})
        ;; F33 L3.c — pre-commit invariant check on the `__cxc_next`
        ;; bag (decisions-frozen §8). Re-lower the atom's invariants
        ;; with `:snapshot-name` bound to `"__cxc_next"` so bare
        ;; field-name reads route to the bag (`__cxc_next._<field>`)
        ;; rather than the pre-transition snapshot (`__cxc_snap.…`) or
        ;; live ivars. Placed BEFORE the commit sequence so a failing
        ;; invariant aborts before any ivar write is visible —
        ;; matches F49 pre-store abort semantics: atom stays in the
        ;; pre-transition state on invariant failure. The post-commit
        ;; `[self checkInvariants]` call is suppressed for
        ;; snapshotted branches because the inline pre-commit check
        ;; covers the same contract with correct rollback semantics.
        ;; Only fires when the branch is snapshotted (data-fields
        ;; exist) AND the atom has invariants; atoms without
        ;; snapshots keep the old post-commit `checkInvariants` call.
        pre-commit-invariants
        (when (and (:snapshot-name ctx)
                   (seq (:invariants (env/env-lookup ctx :atom-env atom-name))))
          (let [invs    (:invariants (env/env-lookup ctx :atom-env atom-name))
                bag-ctx (assoc ctx :snapshot-name "__cxc_next")]
            (vec (map-indexed
                  (fn [i p]
                    (lower-invariant-check atom-name i p bag-ctx))
                  invs))))
        raw-body     (cond-> []
                       ;; F23 — let: bindings sit at the top of the
                       ;; body so they're in scope for propositions+then+do.
                       (seq let-decls)    (into let-decls)
                       ;; A3 (2026-09-03) — `x is .case(let f, ...)`
                       ;; payload bindings surface as var-decls at the
                       ;; top of the arm body (after let: decls; before
                       ;; wildcard/then/do stmts) so subsequent stmts
                       ;; can reference the bound names.
                       (seq binding-decls) (into binding-decls)
                       ;; Alias hoists sit above the wildcard/then/do
                       ;; stmts so their names resolve for all of them
                       ;; (see `alias-heads` computation above).
                       (seq alias-decls)  (into alias-decls)
                       (seq w-then-stmts) (into w-then-stmts)
                       ;; 2026-09-27 — do-stmts (then-clause `:stmts`)
                       ;; emit BEFORE then-stmts (`:updates`) so typed
                       ;; `let x: T = ...` locals declared in stmts are
                       ;; in C-level scope for update RHSes staged into
                       ;; `__cxc_next`. Both read `__cxc_snap` (pre-image),
                       ;; so external observable state under transaction
                       ;; semantics is unchanged. Verified byte-identical
                       ;; on reference cards.cxc across seeds 1/42/100.
                       (seq do-stmts)     (into do-stmts)
                       ;; F33 L3.d (revised 2026-09-20) — TRANSACTION
                       ;; ORDER: `=>` staged; body's own `do:` /
                       ;; then-clause `:stmts` execute against the
                       ;; snapshot (pre-image); THEN pre-commit
                       ;; invariants on the bag; THEN commit; THEN
                       ;; phase-update + wildcard on-enter do:. This
                       ;; makes `then:` one atomic step — external
                       ;; observers never see a partially-mutated
                       ;; atom, and a stmt calling `top_hero()` after
                       ;; a `hand => filter` in the same body sees the
                       ;; pre-image hand consistently.
                       (seq then-stmts)   (into then-stmts)
                       ;; F33 L3.c: invariant check on bag before commit.
                       (seq pre-commit-invariants) (into pre-commit-invariants)
                       commit-stmt        (conj commit-stmt)
                       phase-update       (conj phase-update)
                       (seq w-do-stmts)   (into w-do-stmts)
                       ;; F33 L3.c: post-commit `[self checkInvariants]`
                       ;; only when no snapshot (atoms without
                       ;; data-fields fall back to the old path; the
                       ;; call is a no-op there when no invariants
                       ;; exist, and a safety net when they do).
                       (not (:snapshot-name ctx))
                       (conj check-invariants-stmt))
        ;; BEAM-style @try/@catch (design §20 / Step 15). Wraps the
        ;; body so any runtime exception routes the atom into
        ;; -transitionToEnd, leaving the parent slot to nil and the
        ;; process running. End-target branches don't need wrapping —
        ;; they're just `[self transitionToEnd]`, and transitionToEnd
        ;; owns its own catch (loop-guard variant).
        ;; hickey-cycle-278 (2026-11-21) — stamp the companion selector
        ;; on `:end-catch-wrap` at lower time so emit renders it as
        ;; data instead of reconstructing it from `_cmd` via a
        ;; "With"-split regex at runtime. Bare-ident messages dispatch
        ;; to `cxc_emit_<msg>_failedWithreason:`; dot-sourced receives
        ;; (field.event stream subscriptions) have no companion
        ;; convention and leave this nil so emit skips the dispatch
        ;; entirely. Pre-cycle, the regex coincidentally produced the
        ;; same selector for bare-ident but also constructed garbage
        ;; selectors for dot-msg that `respondsToSelector:` silently
        ;; rejected — the "always no-op in that case" was accidental,
        ;; not stated.
        companion-selector
        (when (and (map? src) (= :ident (:node src)))
          (str "cxc_emit_" (:name src) "_failedWithreason:"))
        body         (if end-target?
                       ;; Audit F26: run the transition's `do:` stmts
                       ;; while still in the source phase, then hand
                       ;; off to -transitionToEnd for phase-set +
                       ;; `-> end` wildcard + cascade + parent notify.
                       (into (vec do-stmts)
                             [{:node :objc-msg
                               :recv {:node :name :sym "self"}
                               :selector "transitionToEnd"
                               :args []}])
                       [{:node :end-catch-wrap
                         :body raw-body
                         :companion-selector companion-selector}])]
    {:node        :transition-branch
     :source-phase-const (when-not wildcard-source?
                           (phase-constant-name atom-name source-name))
     :wildcard-source? wildcard-source?
     :guard       guard-lo
     :guard-cond-envelope? guard-cond-envelope?
     :src-line    (:src-line t)
     :body        body}))

(defn- resolve-stream-source
  "The receive-glyph's source is `source.event` (a :dot node). Walk
   the target to determine which atom class emits the stream; must
   be an atom-typed data-field / cap on the enclosing atom. Nullable
   slots are supported at Layer 4b via slot setters that re-register
   subscriptions on assignment. Returns `{:source-class C
   :source-field F}` when legal, else fails.

   2026-10-26 — the field miss path now distinguishes an observation-
   named source from an unknown name. Receive-glyph sources must be
   STORAGE fields so the slot setter can (un)register subscriptions
   on assignment; an observation re-derives its value every read and
   has no storable identity for the subscription machinery to attach
   to. Flagged by mapgen (micro-rts-roguelite) 2026-10-22 prefab-road-
   distance pass. REF-010."
  [atom-name enclosing-fields atom-entry dot-src]
  (let [target (:target dot-src)
        _      (when-not (= :ident (:node target))
                 (fail-user! (str "receive-glyph source `" (:field dot-src)
                                 "` must be `<field>." (:field dot-src)
                                 "` where <field> names a data-field / cap "
                                 "on the enclosing atom (got "
                                 (:node target) ")")
                            dot-src))
        fname  (:name target)
        obs?   (get-in atom-entry [:observable-index fname])
        field  (get enclosing-fields fname)
        _      (when (or (not field) obs?)
                 (fail-user!
                   (if obs?
                     (str "receive-glyph source `" fname "." (:field dot-src)
                          "` — `" fname "` is an observation on atom `"
                          atom-name "`, not a storage field. Observations "
                          "re-derive their value each read and have no "
                          "subscription-stable identity, so they can't be "
                          "receive-glyph sources. Promote `" fname "` to a "
                          "data field (`" fname ": <AtomType>!`) populated "
                          "in the ctor, or receive on the storage field "
                          "that holds the atom. [REF-010]")
                     (str "receive-glyph source `" fname "." (:field dot-src)
                          "` — no data-field / cap named `" fname
                          "` on atom `" atom-name "`"))
                   dot-src))
        cxc-ty (:cxc-ty field)]
    {:source-class cxc-ty
     :source-field fname}))

(defn- validate-stream-subscribe
  "Cross-check a stream subscription against the source atom's
   stream-index: source class must exist, stream must be declared
   (i.e. source atom has some `:>` emit for it), payload keys AND
   inferred types must match the subscriber's declared payload.
   Fail-nyi with a diagnostic naming the mismatch — parallels the
   cross-atom message shape check at Step 10."
  [atom-name t {:keys [source-class]} ctx]
  (let [msg          (get-in t [:receive :msg])
        stream-name  (get-in msg [:source :field])
        source-field (get-in msg [:source :target :name])
        payload      (or (:payload msg) [])
        source-info  (env/env-lookup ctx :atom-env source-class)
        _            (when-not source-info
                       (fail-user! (str "receive-glyph source `" source-class
                                       "` is not a def-atom in the program")
                                  t))
        stream       (get-in source-info [:stream-index stream-name])
        companion    (when-not stream
                       (get-in source-info [:companion-index stream-name]))
        _            (when-not (or stream companion)
                       (fail-user! (str "atom `" source-class "` emits no `:> "
                                       stream-name "` stream and has no "
                                       "`" stream-name "` companion message — "
                                       "receive-glyph `" source-field "."
                                       stream-name "` on `" atom-name
                                       "` has no source")
                                  t))
        ;; L12b — companion demand-driven augmentation runs before
        ;; class synthesis, so subscribed companions appear in
        ;; :stream-index (`stream` truthy). The companion-index
        ;; fallthrough above stays for the miss-diagnostic only:
        ;; unsubscribed companions never land in stream-index, so an
        ;; isolated `<: field.msg_failed(...)` with no matching
        ;; declaration on the target still reports "no stream and no
        ;; companion" cleanly.
        expected-keys (mapv :name (:payload stream))
        got-keys      (mapv :name payload)
        ;; cycle-317 payload-discard: an empty subscriber-declared
        ;; payload explicitly discards whatever the source emits. The
        ;; shape-mismatch check applies only when the subscriber bound
        ;; names, so `[w, t].died.first()` composes with heterogeneous
        ;; sources whose `died` payloads differ.
        _            (when (and (seq got-keys)
                                (not= expected-keys got-keys))
                       (fail-user! (str "receive-glyph payload shape on atom `"
                                       atom-name "` subscribing to `"
                                       source-class "." stream-name
                                       "` differs from source-side emit shape: "
                                       "declared " got-keys ", source emits "
                                       expected-keys)
                                  t))
        ;; Type check: subscriber's declared types vs source's inferred.
        ;; F39 L5b-ii-c — subscriber-declared bare `T` matches source
        ;; that emits `[:optional T]`: bare T is nullable by design, and
        ;; Optional<T> is bare T's post-flip storage. Compare inner shape
        ;; after normalizing away Optional-wrapping on either side.
        source-typed (get-in source-info [:stream-payload-index stream-name])
        _            (when (seq payload)
                       (doseq [[sub-p src-p] (map vector payload source-typed)]
                         (let [sub-ty (ty-node->type-kw (:type sub-p) ctx sub-p)
                               src-ty (:type-kw src-p)]
                           (when (and (not= sub-ty src-ty)
                                      (not= (unwrap-tk sub-ty)
                                            (unwrap-tk src-ty)))
                             (fail-nyi!
                              (str "receive-glyph payload key `" (:name sub-p)
                                   "` on atom `" atom-name "` subscribing to `"
                                   source-class "." stream-name
                                   "` declared as " (pr-str sub-ty)
                                   ", but source emits it as " (pr-str src-ty))
                              t)))))]
    {:source-class source-class
     :stream-name  stream-name
     :payload      payload
     ;; cycle-317: expose the source's full payload shape so the
     ;; selector / method signature can match the source's emit when
     ;; the subscriber discards the payload (empty `payload`).
     :source-payload (:payload stream)}))

(defn- lower-receive-glyph-transitions
  "Lower every receive-glyph transition on this atom, grouping by
   selector so `alive <: bump ...` and `dying <: bump ...` collapse
   into one ObjC method with two first-match branches (design §12).
   Handles both discriminants of receive-glyph source (Step 13):
     - :message — bare-ident (`bump`), receiver selector = `<msg>[With...]`
     - :stream  — dot expression (`source.beep`), receiver selector =
       `cxc_stream_<stream>_from_<Source>[With...]`, plus a
       subscription tuple registered later in cxc_runtimeBinding.
   Returns `{:methods [...], :stream-subscriptions [...]}`. The
   subscription vector carries `{:source-field :source-class
   :stream-name}` per unique subscription (dedup'd, so multiple
   receive sites on the same source-class.stream register once)."
  [atom-name transitions ctx]
  (let [receive-txns (filter #(and (:receive %)
                                   (contains? #{"<:" "<|"}
                                              (get-in % [:receive :glyph])))
                             transitions)
        ;; Under Layer 4's single-thread model (queues target main),
        ;; `<:` and `<|` are functionally equivalent: the atom's serial
        ;; queue already ensures "no other transition runs meanwhile"
        ;; that spec §11 attributes to `<|`. Blocks dispatched via
        ;; cxc_send_async run in the enqueue order; cxc_send_sync
        ;; already runs the block synchronously. Layer 4c multi-thread
        ;; will need actual dispatch_semaphore rendezvous for `<|` to
        ;; distinguish from `<:` semantically.
        wildcards-by-phase (wildcards-by-target-phase transitions)
        enclosing-fields (get-in ctx [:self-fields])
        ;; Descriptor per transition: {:kind :group-key :source-selector-info}.
        descs      (mapv
                    (fn [t]
                      (case (transition-trigger-kind t)
                        :message
                        (let [msg-name (transition-msg-name t)
                              payload  (or (get-in t [:receive :msg :payload]) [])
                              param-names (mapv :name payload)]
                          {:kind        :message
                           :txn         t
                           :group-key   [:message msg-name]
                           :selector    (objc-method-selector msg-name param-names)
                           :payload     payload})
                        :stream
                        (let [src-info (resolve-stream-source
                                        atom-name enclosing-fields
                                        (env/env-lookup ctx :atom-env atom-name)
                                        (transition-source t))
                              validated (validate-stream-subscribe
                                         atom-name t src-info ctx)
                              stream-name (:stream-name validated)
                              source-class (:source-class validated)
                              payload    (:payload validated)
                              ;; cycle-317: when the subscriber discards
                              ;; the payload (empty `payload`), the arm
                              ;; still has to register for the source's
                              ;; actual selector. Synthesize entries
                              ;; carrying the source's names + typed-kw
                              ;; so selector generation + method
                              ;; signature both line up with the
                              ;; source's emit shape; the arm body
                              ;; simply doesn't reference them.
                              source-typed-idx (get-in (env/env-lookup
                                                        ctx :atom-env source-class)
                                                       [:stream-payload-index stream-name])
                              selector-payload (if (and (empty? payload)
                                                        (seq (:source-payload validated)))
                                                 (mapv (fn [p st]
                                                         {:name (:name p)
                                                          :type-kw (:type-kw st)
                                                          :discarded? true})
                                                       (:source-payload validated)
                                                       source-typed-idx)
                                                 payload)
                              param-names (mapv :name selector-payload)]
                          {:kind          :stream
                           :txn           t
                           :group-key     [:stream source-class stream-name]
                           :selector      (stream-selector source-class stream-name param-names)
                           :payload       selector-payload
                           :source-class  source-class
                           :source-field  (:source-field src-info)
                           :stream-name   stream-name
                           :source-typed  (get-in (env/env-lookup
                                                   ctx :atom-env source-class)
                                                  [:stream-payload-index stream-name])})

                        :method-stream
                        ;; Layer 6 Step 1: source is `<field>.<method>(args)`.
                        ;; The method must be declared on the source-class atom
                        ;; and return `Stream of T`. Payload type comes from
                        ;; the method's return-type node's `:inner` (T), NOT
                        ;; a compiler-side registry — this retires the
                        ;; Layer 5c `method-stream-payload-shapes` shim.
                        ;;
                        ;; Wire-side selector key is fixed as `value:` for the
                        ;; single-payload case. The receive site declares its
                        ;; own local name for the payload (`{whatever: T}`) —
                        ;; that name becomes the ObjC method param name; the
                        ;; selector part stays `value:`. Different receivers
                        ;; can bind different local names without producing
                        ;; different selectors.
                        (let [src        (transition-source t)
                              dot        (:callee src)
                              target     (:target dot)
                              method-nm  (:field dot)
                              _          (when-not (= :ident (:node target))
                                           (fail-nyi!
                                            (str "receive-glyph method-stream source "
                                                 "must be `<field>." method-nm "(args)`; "
                                                 "got a nested expression as receiver")
                                            src))
                              field-nm   (:name target)
                              field      (get enclosing-fields field-nm)
                              _          (when-not field
                                           (fail-nyi!
                                            (str "receive-glyph method-stream source `"
                                                 field-nm "." method-nm
                                                 "()` — no data-field / cap named `"
                                                 field-nm "` on atom `" atom-name "`")
                                            src))
                              source-class (:cxc-ty field)
                              source-info  (env/env-lookup ctx :atom-env source-class)
                              _            (when-not source-info
                                             (fail-nyi!
                                              (str "method-stream source `" source-class
                                                   "` is not a def-atom in the program")
                                              src))
                              ;; F67 L4b — receive-glyph method-stream source
                              ;; may be either a method (legacy) or an
                              ;; observable. Observables that wrap a bare
                              ;; ffi-builtin call (e.g. Clock.every wrapping
                              ;; native_clock_every) inherit the
                              ;; parametric `Stream of T` structure from
                              ;; the ffi-builtin table's `:return-type-node`
                              ;; entry — no annotation on the observable
                              ;; header needed.
                              method-info  (get-in source-info [:method-index method-nm])
                              obs-node     (when-not method-info
                                             (first (filter #(= method-nm (:name %))
                                                            (:observables source-info))))
                              obs-native-ret-node
                              (when obs-node
                                (let [body (:expr obs-node)]
                                  (when (and body
                                             (= :call (:node body))
                                             (= :ident (:node (:callee body)))
                                             (ffi-builtin? (:name (:callee body))))
                                    (:return-type-node
                                     (get ffi-builtins (:name (:callee body)))))))
                              _            (when-not (or method-info
                                                         obs-native-ret-node)
                                             (fail-nyi!
                                              (str "atom `" source-class "` has no `"
                                                   method-nm "()` method or observable "
                                                   "with a resolvable `Stream of T` "
                                                   "return type — receive-glyph `"
                                                   field-nm "." method-nm "()` on `"
                                                   atom-name "` has no source. "
                                                   "Observable-body must be a bare call "
                                                   "to a `Stream`-returning ffi-builtin "
                                                   "for the receive-glyph resolver to "
                                                   "derive the payload type.")
                                              src))
                              return-node  (or (:cxc-return-ty-node method-info)
                                               obs-native-ret-node)
                              return-ty    (or (:cxc-return-ty method-info)
                                               (case (:node return-node)
                                                 :type-ref      (:name return-node)
                                                 :type-of       (:outer return-node)
                                                 nil))
                              _            (when-not (= "CxcStream" return-ty)
                                             (fail-nyi!
                                              (str "method `" source-class "."
                                                   method-nm "()` returns `"
                                                   return-ty "`, but receive-glyph "
                                                   "requires a `Stream` return type")
                                              src))
                              ;; Extract T from `Stream of T`. `:type-of` node
                              ;; carries :inner as another type node.
                              inner-node   (:inner return-node)
                              payload-cxc-ty (when (and inner-node
                                                        (contains? #{:type-ref :type-nullable}
                                                                   (:node inner-node)))
                                               (base-type-name inner-node))
                              declared     (or (:payload (get-in t [:receive :msg]))
                                               [])
                              expects-payload? (some? payload-cxc-ty)
                              _            (cond
                                             ;; Bare `Stream` without `of T` and receiver declared payload — mismatch.
                                             (and (not expects-payload?) (seq declared))
                                             (fail-nyi!
                                              (str "method `" source-class "."
                                                   method-nm "()` returns bare `Stream`, "
                                                   "but receive declares payload "
                                                   (mapv :name declared))
                                              src)
                                             ;; `Stream of T` with no receive-declared payload — need one.
                                             (and expects-payload? (empty? declared))
                                             (fail-nyi!
                                              (str "method `" source-class "."
                                                   method-nm "()` returns `Stream of "
                                                   payload-cxc-ty
                                                   "` — receive must declare `{name: "
                                                   payload-cxc-ty "}` to bind the "
                                                   "payload locally")
                                              src)
                                             ;; Multi-key declared payload — Layer 6 single-key only for now.
                                             (and expects-payload? (> (count declared) 1))
                                             (fail-nyi!
                                              (str "method-stream `" field-nm "."
                                                   method-nm "()` payload has "
                                                   (count declared) " keys; Layer 6 "
                                                   "supports single-key payload "
                                                   "(`Stream of T` shape)")
                                              src)
                                             ;; Type check the single declared payload against T.
                                             (and expects-payload?
                                                  (= 1 (count declared))
                                                  (not= payload-cxc-ty
                                                        (base-type-name (:type (first declared)))))
                                             (fail-nyi!
                                              (str "method-stream `" field-nm "."
                                                   method-nm "()` payload key `"
                                                   (:name (first declared))
                                                   "` declared as `"
                                                   (base-type-name (:type (first declared)))
                                                   "`, but source emits `Stream of "
                                                   payload-cxc-ty "`")
                                              src))
                              payload      declared
                              ;; Wire selector uses fixed `value:` key part so
                              ;; all subscribers to the same method-stream get
                              ;; the same selector regardless of their local
                              ;; binding name. Empty payload → no key parts.
                              wire-keys    (if expects-payload? ["value"] [])]
                          {:kind          :method-stream
                           :txn           t
                           :group-key     [:method-stream source-class method-nm]
                           :selector      (stream-selector source-class method-nm wire-keys)
                           :payload       payload
                           :source-class  source-class
                           :source-field  field-nm
                           :method-name   method-nm
                           :method-args   (:args src)})))
                    receive-txns)
        by-key    (reduce (fn [acc d] (update acc (:group-key d) (fnil conj []) d))
                          {}
                          descs)
        key-order (distinct (mapv :group-key descs))
        methods   (mapv
                   (fn [k]
                     (let [group (get by-key k)
                           first-d (first group)
                           payload (:payload first-d)
                           user-params (mapv
                                        (fn [p]
                                          {:name   (c-safe-id (:name p))
                                           ;; cycle-317: discarded
                                           ;; payload entries carry
                                           ;; :type-kw (pulled from
                                           ;; source's stream-payload
                                           ;; index); user-declared
                                           ;; entries carry :type
                                           ;; (parsed type node).
                                           :c-type (if (:type p)
                                                     (cxc-type->c (:type p) ctx)
                                                     (type-kw->c-type (:type-kw p) ctx))
                                           ;; F15 L2.c.iii.c.δ — preserve raw :type
                                           ;; so `collect-shapes` on the lowered
                                           ;; :classes discovers any :type-named-tuple
                                           ;; at a receive-payload param position.
                                           :type   (:type p)})
                                        payload)
                           ;; Layer 5b Step 6b: stream receives carry a
                           ;; leading sender:(id) param matching the
                           ;; source's fanout-side arg. Applies to both
                           ;; static streams (Step 13) and method-returned
                           ;; streams (Step 8) — CxcStream's cxc_emit fills
                           ;; sender from its `source` property. Message
                           ;; receives (`:message` kind) skip it — same-atom
                           ;; self-sends don't need sender identity.
                           method-params (if (contains? #{:stream :method-stream}
                                                        (:kind first-d))
                                           (into [{:name "sender" :c-type "id"}]
                                                 user-params)
                                           user-params)
                           ;; F33 L2.b/c — snapshot init at method entry
                           ;; + reroute of data-field reads through the
                           ;; snapshot. L2.b emits the init prelude;
                           ;; L2.c flips `_field` reads to `__cxc_snap
                           ;; ._field` inside branch bodies by threading
                           ;; `:snapshot-name` in the ctx passed to
                           ;; `lower-transition-branch`. Writes still go
                           ;; through raw `_field` (unchanged path in
                           ;; `lower-then-update`). No snapshot ctx when
                           ;; the atom has no user data-fields — the
                           ;; struct type doesn't exist to reference.
                           data-fields (:fields (env/env-lookup ctx :atom-env atom-name))
                           snap-stmt   (when (seq data-fields)
                                         {:node        :state-snapshot-init
                                          :atom-name   atom-name
                                          :class-name  (class-name-for-atom atom-name)
                                          :data-fields data-fields})
                           ;; F33 L3.a — next-state bag init (dead code
                           ;; at L3.a). Lives alongside the snapshot in
                           ;; the prelude; L3.b flips `then:` writes to
                           ;; target `__cxc_next._<field>` and inserts
                           ;; a commit sequence, and L3.c/d layer on
                           ;; the invariant + do-clause changes.
                           next-stmt   (when (seq data-fields)
                                         {:node       :next-state-init
                                          :atom-name  atom-name
                                          :class-name (class-name-for-atom atom-name)})
                           branch-ctx  (cond-> ctx
                                         snap-stmt (assoc :snapshot-name "__cxc_snap"))
                           raw-branches (mapv #(lower-transition-branch
                                                atom-name (:txn %) branch-ctx
                                                wildcards-by-phase)
                                              group)
                           ;; L10.b (2026-08-25) — sort branches so
                           ;; concrete-source arms precede wildcard-source
                           ;; arms. Preserves declaration order within
                           ;; each partition (stable sort). First-match
                           ;; dispatch then honors concrete-over-*
                           ;; precedence.
                           branches
                           (vec (concat
                                 (filterv (complement :wildcard-source?) raw-branches)
                                 (filterv :wildcard-source? raw-branches)))
                           has-wildcard-source? (some :wildcard-source? branches)
                           ;; L13 (2026-08-25) — coverage tail-abort per
                           ;; source-phase. For every phase that has at
                           ;; least one branch AND every branch in that
                           ;; phase carries a `:guard`, append a synthetic
                           ;; guardless branch that runs after the guarded
                           ;; ones and panics with a coverage diagnostic.
                           ;; Prevents the silent-drop behavior inherited
                           ;; from the retired `when:` guards (L2c). If a
                           ;; phase already has a guardless arm, that arm
                           ;; fires first — no tail-abort needed for it.
                           ;;
                           ;; L10.b interaction: when a wildcard-source
                           ;; arm exists on this dispatch, it fires in
                           ;; any phase not caught by concrete arms — the
                           ;; wildcard itself is the coverage floor, so
                           ;; suppress the per-phase tail-abort. Coverage
                           ;; on the wildcard arm's own `|:` (if any)
                           ;; still applies at the tail via a global
                           ;; abort, added below.
                           coverage-tails
                           (let [by-phase (group-by :source-phase-const branches)
                                 msg-name (get-in first-d [:selector])]
                             (cond
                               has-wildcard-source?
                               ;; Wildcard covers concrete-phase gaps; if
                               ;; the wildcard arm itself has a `|:`, add
                               ;; ONE final abort to catch the miss.
                               (let [wild-branches (filterv :wildcard-source? branches)]
                                 (if (every? :guard wild-branches)
                                   [{:node               :transition-branch
                                     :source-phase-const nil
                                     :wildcard-source?   true
                                     :guard              nil
                                     :body               [{:node        :coverage-abort
                                                           :msg-selector msg-name
                                                           :phase-const  "any"}]}]
                                   []))
                               :else
                               (vec (mapcat
                                     (fn [[phase-const phase-branches]]
                                       (when (and phase-const
                                                  (seq phase-branches)
                                                  (every? :guard phase-branches))
                                         [{:node               :transition-branch
                                           :source-phase-const phase-const
                                           :guard              nil
                                           :body               [{:node        :coverage-abort
                                                                 :msg-selector msg-name
                                                                 :phase-const  phase-const}]}]))
                                     by-phase))))
                           branches (into branches coverage-tails)]
                       (cond-> {:node        :objc-method
                                :selector    (:selector first-d)
                                :return-type "void"
                                :params      method-params
                                :body        branches}
                         snap-stmt (assoc :prelude
                                          (cond-> [snap-stmt]
                                            next-stmt (conj next-stmt))))))
                   key-order)
        ;; Dedup stream subscriptions by (source-field, stream-name):
        ;; multiple receive-glyphs on the same source.stream on THIS
        ;; atom register only once (the ObjC method holds all branches).
        ;; hickey-cycle-315 — combinator chains travel with the
        ;; subscription. Multiple arms on the same (source,stream) must
        ;; agree on the chain (the subscription has exactly one
        ;; registered transducer); mismatch is a user error.
        stream-descs (filter #(= :stream (:kind %)) descs)
        subs
        (let [by-key (group-by (fn [d] [(:source-field d) (:stream-name d)])
                               stream-descs)]
          (mapv (fn [[[sf sn] group]]
                  (let [source-class (:source-class (first group))
                        source-typed (:source-typed (first group))
                        all-chains (mapv #(get-in % [:txn :receive :msg
                                                     :combinator-chain])
                                         group)
                        distinct-chains (distinct all-chains)]
                    (when (> (count distinct-chains) 1)
                      (fail-user!
                       (str "hickey-cycle-315: receive arms on `"
                            sf "." sn "` carry conflicting combinator "
                            "chains — a subscription holds exactly one "
                            "transducer. Every arm on the same source "
                            "stream must share the same combinator chain "
                            "(or all omit combinators).")
                       (first group)))
                    {:source-field sf
                     :source-class source-class
                     :stream-name  sn
                     :source-typed source-typed
                     :combinator-chain (first distinct-chains)}))
                by-key))
        ;; Method-returned stream subscriptions (Layer 5c Step 8) run a
        ;; different registration path: at cxc_runtimeBinding, call the
        ;; method to get a CxcStream, then -cxc_addSubscriber:self. We
        ;; keep the original AST call args so lowering happens against
        ;; the correct ctx at runtimeBinding-emit time.
        method-subs (->> descs
                         (filter #(= :method-stream (:kind %)))
                         (map (fn [d] (select-keys d [:source-field :source-class
                                                      :method-name :method-args])))
                         distinct
                         vec)]
    {:methods                methods
     :stream-subscriptions   subs
     :method-stream-subs     method-subs}))

(defn- transition-payload-locals
  "Locals a receive-glyph transition body sees, keyed by payload name →
   inferred :type-kw. Used to build ctx for stream emit type inference
   inside receive-glyph bodies (design §9/§12 payload binding).

   Track A/1 (2026-08-26) — bareword payload entries (`reason:` without
   a type) are materialized at parse time as `{:type {:node :type-ref
   :name \"Any\"}}`, which resolves here to id at the wire — no branch
   needed. Companion subscribers use this to unpack via a `<:` case-
   pattern block in the body instead of a declared type."
  [t ctx]
  (let [payload (or (get-in t [:receive :msg :payload]) [])]
    (into {} (map (fn [p]
                    [(:name p)
                     (cxc-type->type-kw (base-type-name (:type p)) ctx p)])
                  payload))))

(defn- infer-streams-in-atom-env
  "Second pass over atom-env: for every atom, walk every emit site in
   the ctx that would exist at that site's textual position and infer
   each named arg's :type-kw + :c-type. Group by stream name; every
   emit of the same stream must agree on each key's type
   (subscriber-side selector encodes types into a single signature).

   Ctx per site (mirrors the lowering ctx):
   - wildcard-on-enter targeting the initial phase → self-fields +
     ctor-params (matches ctx-in-init)
   - wildcard-on-enter targeting a non-initial phase → self-fields
     only. Non-initial wildcards inline at multiple transition sites
     with different payload bindings; picking one arbitrarily would
     miscompile — so payload-consuming emits inside such wildcards
     fail during infer-type on the unknown local (users move them
     to the specific transition's `do:`).
   - receive-glyph transition → self-fields + payload locals

   Populates :stream-payload-index on each atom-env entry:
     {stream-name [{:name :type-kw :c-type} ...]}
   Must run AFTER infer-observables-in-atom-env because emit args
   may reference observables (typed on that pass).

   `ctx` is `{:record-env :enum-env}` — the shared non-atom-env bundle
   threaded through the finalize-atom-env-inference chain."
  [atom-env {:keys [record-env enum-env]}]
  (reduce-kv
   (fn [env atom-name info]
     ;; 2026-09-20 — skip synthesized container entries. Their
     ;; `:stream-payload-index` is populated by
     ;; `synthesize-list-container-entries` with fan-in (`e:` prepended
     ;; to element's payload); walking them here would replace that
     ;; hand-crafted index with `{}` (no user transitions on a
     ;; container atom) and break downstream emit-selector synth.
     (if (contains? #{:list-container :map-container :set-container
                      :seq-container}
                    (:kind info))
       env
       (let [self-fields (into {} (map (juxt :name identity) (:fields info)))
           self-plus-obs (into self-fields
                               (map (juxt :name identity)
                                    (:observables-typed info)))
           base-ctx    {:record-env record-env :atom-env atom-env
                        :enum-env enum-env
                        :self-fields self-plus-obs}
           ctor-locals (into {} (map (fn [p]
                                       [(:name p)
                                        (cxc-type->type-kw (:cxc-ty p) base-ctx p)])
                                     (:ctor-params info)))
           self-local  {"self" {:atom atom-name}}
           initial-phase (initial-phase-for (:transitions info))
           ctx-for
           (fn [t]
             (cond
               (and (wildcard-on-enter? t) (= initial-phase (:target t)))
               (assoc base-ctx :locals (merge ctor-locals self-local))

               (wildcard-on-enter? t)
               (assoc base-ctx :locals self-local)

               :else
               (assoc base-ctx :locals
                      (merge self-local
                             (transition-payload-locals t base-ctx)))))
           ;; Fold alias-stmts at the head of each `then:` clause into
           ;; ctx BEFORE walking emit sites so `:> foo(x: alias-name)`
           ;; can infer alias-name's type at env-build time. Mirrors
           ;; the alias-hoist done in lower-transition-branch.
           ;;
           ;; Alias RHS type inference may fail on this pass when the
           ;; RHS calls a container method (`.at`/`.count`/`.filter`)
           ;; on a synthesized List/Map/Set atom — those methods are
           ;; typed after container synth. Swallow the throw and skip
           ;; folding; the emit site's arg-infer then yields nil for
           ;; the alias ref and the whole site defers to the re-run
           ;; per the DEFER comment below.
           fold-alias-heads
           (fn [t ctx]
             (reduce
              (fn [c clause]
                (if (= :then-clause (:node clause))
                  (reduce (fn [c2 s]
                            (if (= :alias-stmt (:node s))
                              (let [tk (try (infer-type (:expr s) c2)
                                            (catch Exception _ nil))]
                                (if tk
                                  (update c2 :locals assoc (:name s) tk)
                                  c2))
                              (reduced c2)))
                          c
                          (:stmts clause))
                  c))
              ctx
              (:body t)))
           sites (mapcat
                  (fn [t]
                    (let [ctx (fold-alias-heads t (ctx-for t))]
                      (keep (fn [e]
                              ;; 2026-09-20 — DEFER emit sites whose args
                              ;; reference an observable whose body isn't
                              ;; typed yet (container-method NYI on this
                              ;; pass; typed after synth). Original code
                              ;; relied on silent nil; extended 2026-09-20
                              ;; (alias landing) to also treat any thrown
                              ;; NYI as "defer" so an alias whose RHS
                              ;; hasn't been typable this pass propagates
                              ;; through as nil rather than aborting the
                              ;; whole env-build. Deferred sites are picked
                              ;; up by the re-run of this pass after obs
                              ;; re-inference (see caller in `lower`).
                              (let [args (mapv (fn [a]
                                                 {:name (:name a)
                                                  :type-kw (try
                                                             (infer-type (:value a) ctx)
                                                             (catch Exception _ nil))})
                                               (:args e))]
                                (when (every? (fn [a] (some? (:type-kw a)))
                                              args)
                                  {:stream (:msg e) :emit e :args args})))
                           (emit-nodes-in [t]))))
                  (:transitions info))
           typed (reduce
                  (fn [acc {:keys [stream args emit]}]
                    (if-let [existing (get acc stream)]
                      (do (doseq [[i {:keys [name type-kw]}]
                                  (map-indexed vector args)]
                            (let [prev (get-in existing [i :type-kw])]
                              (when (not= prev type-kw)
                                (fail-nyi!
                                 (str "def-atom `" atom-name
                                      "` emits stream `" stream
                                      "` with inconsistent type on key `"
                                      name "`: previously " (pr-str prev)
                                      ", here " (pr-str type-kw)
                                      "; every emit of the same stream must "
                                      "agree on payload key types")
                                 emit))))
                          acc)
                      (assoc acc stream
                             (mapv (fn [{:keys [name type-kw]}]
                                     {:name    name
                                      :type-kw type-kw
                                      :c-type  (type-kw->c-type type-kw emit)})
                                   args))))
                  {}
                  sites)]
       (assoc env atom-name
              (assoc info :stream-payload-index typed)))))
   atom-env atom-env))

;; M1c — stream-source-methods + stream-subscribers-{ivar-name,prop}
;; moved to cxc.lower.selectors.
;; ---------------------------------------------------------------------------
;; Top-level lowering — records, methods, atoms, main
;; ---------------------------------------------------------------------------

(defn- lower-record-struct [record-node ctx]
  (let [rec (env/env-lookup ctx :record-env (:name record-node))]
    {:node   :c-struct
     :name   (->c-safe (:name record-node))
     :fields (mapv (fn [f] {:name (:name f) :c-type (:c-type f)}) (:fields rec))}))

;; ---------------------------------------------------------------------------
;; Track A/2.a (2026-08-26) — reason-box wrapper class per user record.
;;
;; Records lower as C structs (value semantics; unchanged). Companion
;; reason dispatch (`<msg>_failed(reason:) …  <: reason: <: MyError(…): …`)
;; needs a runtime-identity carrier so `isKindOfClass:` can discriminate.
;; This lands the minimum machinery: one `_Cxc_R_<Record>` @interface +
;; @implementation per user-declared record, holding the struct as a
;; public ivar. Later tracks:
;;
;;   A/4 boxes at the `|:`-failure site + throws NSException carrying
;;       the wrapper in `userInfo[@"reason"]`.
;;   A/5 flips the L12c emit to pass the wrapper (not nil) through
;;       `cxc_emit_<msg>_failedWithreason:`.
;;   A/2.b lifts F69 L4b to accept :any scrutinees and emits
;;       `isKindOfClass:` checks against these wrappers.
;;
;; The wrapper is compile-time synthesis only; users never write it
;; and can't reference `_Cxc_R_*` names directly (leading underscore
;; is reserved). Naming uses the C-safe record name (via `->c-safe`,
;; F56 L2+L3) so prelude records get the mangled prefix uniformly
;; (`_Cxc_R__Cxc_Position`).
;; Later tree-shaking (A/7-adjacent) can restrict synthesis to records
;; that actually appear in a `|: as T` clause; for A/2.a we emit
;; unconditionally so the machinery is available whenever a receiver
;; wants to dispatch against a record type.
;; ---------------------------------------------------------------------------

;; M1c — reason-box-name + synth-reason-box moved to
;; cxc.lower.emit-names.

;; M1c — F39 Optional-typedef synth (collect-optional-types,
;; synth-optional-typedef, synth-optional-typedefs) moved to
;; cxc.lower.optional.


(defn- param-envelope-eligible?
  "2026-09-05 Path 1 slice 8-A — true when a method/ctor param normalizes
   to a bare (`:nonnil? false`) primitive whose type-kw is envelope-
   eligible (int/uint/float/bool families). Envelope-eligible params
   flip their C type to `_Cxc_Optional_<T>` at the param slot and are
   locally-typed `[:optional inner]` inside the body — mirroring the
   slice 2e local flip for nullable-primitive `let`s."
  [p ctx]
  (and (not (:nonnil? p))
       (not (:is-self? p))
       (:cxc-ty p)
       (let [tk (try (type-kw-of (:cxc-ty p) ctx p)
                     (catch Exception _ nil))]
         (primitive-envelope-eligible? tk))))

(defn- param-tk
  "Return the type-kw a param binds in the body-lowering ctx. Bare-T
   primitive params (envelope-eligible) get `[:optional inner]`; every
   other shape (T!, non-primitive, self) gets its raw declared type-kw."
  [p ctx]
  (let [raw-tk (type-kw-of (:cxc-ty p) ctx p)]
    (if (param-envelope-eligible? p ctx)
      [:optional raw-tk]
      raw-tk)))

(defn- param-c-type
  "Return the C type string a param declares at the ObjC method /
   free-function signature. Bare-T primitive params (envelope-eligible)
   render as `_Cxc_Optional_<T>`; everything else uses the raw type."
  [p ctx]
  (if (param-envelope-eligible? p ctx)
    (optional-type-name (type-kw->cxc-name-str
                          (type-kw-of (:cxc-ty p) ctx p)))
    (cxc-type->c {:node :type-ref :name (:cxc-ty p)
                  :resolves-to (get (:decl->module ctx) (:cxc-ty p))}
                 ctx)))

(defn- method-return-envelope?
  "2026-09-05 Path 1 slice 1-wider full — true when a method's declared
   return type is a bare-T primitive-envelope-eligible type (not `T!`,
   not a non-primitive, not void). Envelope-return methods emit their
   C sig with `_Cxc_Optional_<T>` and callers infer `[:optional inner]`,
   matching the storage rule for envelope fields/locals so all four
   value channels — storage, params, returns, locals — agree."
  [method ctx]
  (and (:cxc-return-ty method)
       (not (:handler? method))
       (not= :type-nonnil (get-in method [:cxc-return-ty-node :node]))
       (let [raw-tk (try (type-kw-of (:cxc-return-ty method) ctx nil)
                         (catch Exception _ nil))]
         (primitive-envelope-eligible? raw-tk))))

(defn- method-return-tk
  "Return the type-kw a method's declared return type resolves to.
   Bare-T primitive returns lift to `[:optional inner]`; `T!`, void,
   and non-primitive returns pass through."
  [method ctx]
  (when (:cxc-return-ty method)
    (let [raw-tk (type-kw-of (:cxc-return-ty method) ctx nil)]
      (if (method-return-envelope? method ctx)
        [:optional raw-tk]
        raw-tk))))

(defn- method-return-c-type
  "Return the C type string a method emits at its ObjC / free-function
   return-type slot. Bare-T primitive returns render as
   `_Cxc_Optional_<T>`; everything else uses the raw declared type."
  [method ctx]
  (cond
    (nil? (:cxc-return-ty method)) "void"
    (method-return-envelope? method ctx)
    (optional-type-name (type-kw->cxc-name-str
                          (type-kw-of (:cxc-return-ty method) ctx nil)))
    :else
    (cxc-type->c {:node :type-ref :name (:cxc-return-ty method)
                  :resolves-to (get (:decl->module ctx) (:cxc-return-ty method))}
                 ctx)))

(defn- lower-method-fn
  "A record method becomes a free C function. `self` and each typed
   param join the locals env before the body is lowered.

   2026-09-05 Path 1 slice 8-A — bare-T primitive params flip to
   envelope C type + envelope local tk via `param-c-type` /
   `param-tk`. `T!` primitive params stay raw; non-primitive params
   unchanged."
  [record-name method ctx]
  (let [locals   (into {} (map (fn [p] [(:name p) (param-tk p ctx)])
                               (:params method)))
        ret-tk   (method-return-tk method ctx)
        ctx'     (-> ctx
                     (assoc :locals locals)
                     (assoc :c-param-names (set (map :name (:params method))))
                     (assoc :expected-return-tk ret-tk))
        stmts    (lower-body-stmts (:stmts (:body method)) ctx')
        params   (mapv (fn [p]
                         {:name   (c-safe-id (:name p))
                          :c-type (if (= "self" (:name p))
                                    (->c-safe record-name)
                                    (param-c-type p ctx))})
                       (:params method))
        ;; 2026-09-05 Path 1 slice 1-wider full — bare-T primitive
        ;; returns lift to envelope C sig; caller-side inference picks
        ;; up the envelope tk via `method-return-tk` on the dispatch
        ;; path. Return-stmt raw-scalar → envelope-lit wrap happens
        ;; inline at `:return` lowering, driven by
        ;; `:expected-return-tk` on ctx (set above).
        ret-c    (method-return-c-type method ctx)]
    {:node        :c-function
     :name        (c-method-name record-name (:name method))
     :return-type ret-c
     :params      params
     :body        stmts}))

(defn- record-method-functions
  "For every record, lower every one of its methods to a :c-function."
  [ctx]
  (vec (for [[rec-name info] (:record-env ctx)
             m               (:methods info)]
         (lower-method-fn rec-name m ctx))))

(defn- rewrite-self-field-refs
  "Walk an expression and turn bare `:ident` nodes whose name matches
   any of `field-names` into `self.<name>` dot-access nodes. Params
   (in `param-names`) shadow field names — they stay bare so record
   observables mirror the atom-observable scoping rule where args
   shadow self-fields (F67 L2 comment on `lower-observable-method`)."
  [expr field-names param-names]
  (walk/postwalk
   (fn [n]
     (if (and (map? n)
              (= :ident (:node n))
              (contains? field-names (:name n))
              (not (contains? param-names (:name n))))
       {:node :dot
        :target {:node :self}
        :field (:name n)}
       n))
   expr))

(defn- lower-record-observable-fn
  "F67 L4a — a record observable becomes a free C function of self.
   Return type inferred from the expression body; args (if parametric)
   become C params. Same C-function shape as `lower-method-fn`, but
   the body is a single `return <expr>` (observables are pure reads,
   no statements).

   Bare field references in the body are rewritten to `self.<field>`
   so they emit as C struct-pointer access — matching the existing
   record-method convention (which requires explicit `self.x`).

   2026-09-05 Path 1 slice 8-A — bare-T primitive observable params
   flip to envelope C type + envelope local tk via `param-tk` /
   `param-c-type`. Params are normalized through
   `normalize-method-param` first so the same envelope-eligibility
   predicate that `lower-method-fn` uses applies here."
  [record-name obs ctx]
  (let [normed-params (mapv #(method-entry/normalize-method-param record-name %)
                            (:params obs))
        param-locals (into {}
                           (map (fn [p] [(:name p) (param-tk p ctx)]))
                           normed-params)
        rec           (env/env-lookup ctx :record-env record-name)
        self-fields   (into {} (map (juxt :name identity) (:fields rec)))
        field-names   (set (map :name (:fields rec)))
        param-names   (set (map :name (:params obs)))
        rewritten-expr (rewrite-self-field-refs (:expr obs) field-names param-names)
        infer-ctx     {:record-env (:record-env ctx)
                       :atom-env   (:atom-env ctx)
                       :enum-env   (:enum-env ctx)
                       :locals     (assoc param-locals "self" {:record record-name})
                       :self-fields self-fields}
        ret-kw        (infer-type rewritten-expr infer-ctx)
        ret-c         (type-kw->c-type ret-kw obs)
        ;; 2026-09-06 Post-Path-1 #3 — observable body may contain a
        ;; multi-stmt `:do-block-expr` with an explicit `return X`
        ;; inside. Propagate the observable's inferred return-tk into
        ;; body-ctx so `lower-stmt :return` fires its envelope-lit
        ;; wrap on raw-scalar return values, matching what
        ;; `lower-method-fn` / `lower-atom-method` set for method
        ;; bodies. Without this, an observable with envelope ret-kw
        ;; and an inner `return 42` emits raw `int64_t` into a
        ;; `_Cxc_Optional_Int64` C sig — the exact mismatch slice
        ;; 1-wider full fixed for methods.
        body-ctx      (-> ctx
                          (assoc :locals (assoc param-locals "self" {:record record-name}))
                          (assoc :c-param-names param-names)
                          (assoc :expected-return-tk ret-kw))
        params        (into [{:name "self" :c-type (->c-safe record-name)}]
                            (mapv (fn [p raw-p]
                                    {:name   (c-safe-id (:name p))
                                     :c-type (param-c-type p ctx)
                                     ;; F15 L2.c.iii.c.δ — preserve raw :type
                                     ;; so `collect-shapes` on the lowered
                                     ;; :functions discovers any :type-named-tuple
                                     ;; at a record-observable param position.
                                     :type   (:type raw-p)})
                                  normed-params
                                  (:params obs)))]
    {:node        :c-function
     :name        (c-method-name record-name (:name obs))
     :return-type ret-c
     :params      params
     :body        [{:node :return :value (lower-expr rewritten-expr body-ctx)}]}))

(defn- record-observable-functions
  "For every record, lower each of its observables to a :c-function
   of self. Same shape as record methods so they share downstream
   emission and call-site dispatch."
  [ctx]
  (vec (for [[rec-name info] (:record-env ctx)
             o               (:observables info)]
         (lower-record-observable-fn rec-name o ctx))))

;; M1c — record equals/hash synth (field-equals-c-src,
;; field-hash-c-src, synthesize-record-equals-fn,
;; synthesize-record-hash-fn, +helpers) moved to
;; cxc.lower.record-synth.

;; M1c — F37 canonical-bytes synth (record/enum encoders +
;; decoders + eligibility predicates) moved to cxc.lower.f37-bytes.

(defn- lower-list-literal-init
  "Lower `xs: List of T = [e1, e2, ...]` in a data-field default.
   Produces `_xs = [[_Cxc_ListOfT alloc] initWithElements:@[<boxed items>]]`.
   Element boxing follows the element type: primitives → NSNumber
   literal (`@n`); records/atoms/enums land in later steps as
   game-toys forces the shape."
  [field element-name items ctx]
  (let [class-name (list-container-class-name element-name)
        box        (fn [item-node]
                     (let [ty (infer-type item-node ctx)]
                       (cond
                         (int-family? ty)
                         ;; 2026-10-22 — bare `:lit-int` emits as `@42`
                         ;; via `:value`; any other int-typed expression
                         ;; (unary `-`, binop, call, ident, ...) routes
                         ;; through `:expr` so the emitter wraps in the
                         ;; `@(...)` boxing-expression form. Previously
                         ;; `(:value item-node)` returned nil for
                         ;; non-literal expressions (`[-1, 0]` emitted
                         ;; `@[@, @0]` which clang rejected at parse).
                         (if (= :lit-int (:node item-node))
                           {:node :objc-num-lit :kind :int
                            :value (:value item-node)}
                           {:node :objc-num-lit :kind :int
                            :expr (lower-expr item-node ctx)})
                         (float-family? ty)
                         (if (= :lit-float (:node item-node))
                           {:node :objc-num-lit :kind :float
                            :value (:value item-node)}
                           {:node :objc-num-lit :kind :float
                            :expr (lower-expr item-node ctx)})
                         ;; Atom-typed elements: the item's lowered form
                         ;; is already an id-compatible pointer (from an
                         ;; `[[T alloc] initWith...:...]` ctor call), so
                         ;; NSArray literal accepts it directly — no
                         ;; NSNumber/NSValue wrapping needed. Container's
                         ;; `-cxc_for_each:` unboxing prelude in
                         ;; `unbox-prelude-for-element` already casts the
                         ;; block's `id` param back to the atom pointer.
                         (and (map? ty) (:atom ty))
                         (lower-expr item-node ctx)
                         ;; 2026-09-03 — String elements: NSString * is
                         ;; already id-compatible, so the string literal
                         ;; lowers to `@"..."` and drops into the array
                         ;; literal directly. Container's for_each unbox
                         ;; prelude casts the block's `id` back to
                         ;; NSString * per the element-type-derived cast.
                         (= :string ty)
                         (lower-expr item-node ctx)
                         ;; 2026-09-03 — Bool elements box to NSNumber
                         ;; via the ObjC BOOL boxing literal `@YES`/`@NO`.
                         (= :bool ty)
                         {:node :objc-num-lit :kind :bool
                          :value (:value item-node)}
                         ;; 2026-09-03 — Bytes elements: NSMutableData
                         ;; is id-compatible so the item's lowered form
                         ;; drops straight into the array literal.
                         ;; unbox-prelude-for-element casts back at
                         ;; the block-body entry (below).
                         (= :bytes ty)
                         (lower-expr item-node ctx)
                         ;; 2026-09-16 — Record elements: records lower
                         ;; to C typedef structs which aren't id-compatible.
                         ;; Wrap each struct value in an NSValue via the
                         ;; :objc-nsvalue-box emit node (`[NSValue
                         ;; valueWithBytes:&((T){...}) objCType:@encode(T)]`).
                         ;; NSValue copies the bytes, so lifetime of the
                         ;; compound literal is safe. Unboxes at
                         ;; unbox-prelude-for-element via -getValue:size:.
                         (and (map? ty) (:record ty))
                         {:node :objc-nsvalue-box
                          :inner (lower-expr item-node ctx)
                          :c-type (->c-safe (:record ty))}
                         ;; 2026-10-22 — Enum elements. Tagged enums (any
                         ;; case carries a payload) lower to a C struct
                         ;; (`:c-tagged-enum`), same shape class as a
                         ;; record, so route them through NSValue boxing.
                         ;; Bare value-only enums are C ints via `:c-enum`
                         ;; — route through the int-expr `@(...)` form
                         ;; (same path non-literal int elements take),
                         ;; emit renders `@(Direction_up)` which NSNumber
                         ;; boxes as the enum's integer tag.
                         (and (map? ty) (:enum ty))
                         (let [enum-nm (:enum ty)
                               tagged? (:tagged? (env/env-lookup
                                                   ctx :enum-env enum-nm))
                               lowered (lower-expr item-node ctx)]
                           (if tagged?
                             {:node :objc-nsvalue-box
                              :inner lowered
                              :c-type (->c-safe enum-nm)}
                             {:node :objc-num-lit :kind :int
                              :expr lowered}))
                         :else
                         (fail-nyi! (str "List of `" element-name "` literal — "
                                         "element type " (pr-str ty) " not "
                                         "boxable at Layer 5 Step 3")
                                    item-node))))
        boxed      (mapv box items)
        array-lit  {:node :objc-array-literal :items boxed}]
    {:node :assign
     :lhs  {:node :name :sym (str "_" (:name field))}
     :rhs  {:node :objc-init-with
            :class class-name
            :args  [{:name "elements" :value array-lit}]}}))

(defn- lower-set-literal-init
  "hickey-cycle-297b — Lower `s: Set of T = [e1, e2, ...]` in a data-
   field default. Produces `_s = [[_Cxc_SetOfT alloc]
   initWithelements:@[<boxed items>]]`. Delegates boxing to
   `lower-list-literal-init` (same per-element recipe) and swaps the
   container class from List to Set at the outermost alloc-init."
  [field element-name items ctx]
  (let [list-shape (lower-list-literal-init
                     (assoc field :cxc-ty
                            (str "_Cxc_ListOf" element-name))
                     element-name
                     items
                     ctx)
        set-class  (str "_Cxc_SetOf" element-name)]
    (-> list-shape
        (assoc-in [:lhs :sym] (str "_" (:name field)))
        (assoc-in [:rhs :class] set-class))))

;; M1c — field-is-{list,map,set}-of? / field-list-element-name /
;; field-storage-value-typed? moved to cxc.lower.field-preds.

(defn- default-init-stmt-for [field ctx]
  (let [d (:default field)]
    (cond
      ;; List of T with a list literal default: synthesize a
      ;; -initWithElements: call instead of dropping through to
      ;; lower-expr (which doesn't know list-literal nodes).
      (and (field-is-list-of? field)
           (map? d) (= :list (:node d)))
      (lower-list-literal-init field
                               (field-list-element-name field)
                               (:items d)
                               ctx)

      ;; Layer 6 Step 8 — Map of (K, V) auto-initializes to an empty
      ;; container when no explicit default is provided (MVP has no
      ;; map-literal expression grammar). Explicit defaults surface
      ;; a NYI diagnostic — populate via `.add(k, v)` in transitions.
      (field-is-map-of? field)
      (do
        (when d
          (fail-nyi! (str "Map field `" (:name field)
                          "` with explicit default — Layer 6 Step 8 "
                          "MVP has no map-literal grammar; populate "
                          "via `<field>.add(k, v)` in transitions")
                     field))
        {:node :assign
         :lhs  {:node :name :sym (str "_" (:name field))}
         :rhs  {:node :objc-alloc-init :class (:cxc-ty field)}})

      ;; Layer 6 Step 9 — Set of T.
      ;; hickey-cycle-297b — Set accepts list-literal `[e1, e2, e3]`
      ;; defaults; the parser emits a `:list` node (same shape as List
      ;; literal) and the lowering boxes each element through the
      ;; element's recipe and passes the NSArray to Set's
      ;; `initWithelements:` init. The no-default path passes an empty
      ;; NSArray, keeping the init signature uniform with List's.
      (and (field-is-set-of? field)
           (map? d) (= :list (:node d)))
      (lower-set-literal-init field
                              (field-set-element-name field)
                              (:items d)
                              ctx)

      (field-is-set-of? field)
      (do
        (when d
          (fail-nyi! (str "Set field `" (:name field)
                          "` default — only list-literal shape "
                          "`[e1, e2, e3]` accepted at this cycle. "
                          "hickey-cycle-297b covers Int / String / "
                          "POD-record elements; other element types "
                          "need the primitive-boxing recipe extended "
                          "first (same gap as List literal element "
                          "types).")
                     field))
        {:node :assign
         :lhs  {:node :name :sym (str "_" (:name field))}
         :rhs  {:node :objc-init-with
                :class (:cxc-ty field)
                :args  [{:name "elements"
                         :value {:node :objc-array-literal :items []}}]}})

      ;; F39 L5b-ii-c (Sub-J) — Optional field default-init.
      ;; `= nil` OR no-default → `{present:0}`;
      ;; already-Optional default (e.g. `= Counter(...).bump` where
      ;; `.bump` returns Optional) → pass-through struct-copy;
      ;; scalar default → wrap `{present:1, .value:-lowered>}`.
      (:optional? field)
      (let [opt-c (:c-type field)
            nil-default? (or (nil? d)
                             (and (map? d) (= :lit-nil (:node d))))
            rhs-tk (when d (infer-type d ctx))
            already-opt? (and rhs-tk (optional-tk? rhs-tk))
            rhs (cond
                  nil-default?
                  {:node :struct-lit
                   :type opt-c
                   :fields [{:name "present" :value {:node :int :value 0}}]}
                  already-opt?
                  (lower-expr d ctx)
                  :else
                  {:node :struct-lit
                   :type opt-c
                   :fields [{:name "present" :value {:node :int :value 1}}
                            {:name "value"   :value (lower-expr d ctx)}]})]
        {:node :assign
         :lhs  {:node :name :sym (str "_" (:name field))}
         :rhs  rhs})

      :else
      (let [rhs (if d
                  (lower-expr d ctx)
                  (let [cxc-ty (:cxc-ty field)]
                    (cond
                      ;; hickey-cycle-314 T17 — record-typed fields staged
                      ;; via `-> init` get a typed compound-literal zero
                      ;; so clang accepts the pre-staging slot assignment
                      ;; (`_f = 0LL` fails type-check for struct storage).
                      ;; An empty fields vector emits `((T){})`, which
                      ;; clang in C23 / GNU C treats as the all-zeros
                      ;; initializer; equivalent to `(T){0}`.
                      (contains? (:record-env ctx) cxc-ty)
                      {:node :struct-lit :type (:c-type field) :fields []}
                      ;; Scalars, enums, and pointers keep the legacy 0
                      ;; literal; enum ivars are int-shaped under the
                      ;; hood and ARC-pointer ivars accept the implicit
                      ;; conversion from an integer-zero to nil.
                      :else
                      {:node :int :value 0})))]
        {:node :assign
         :lhs  {:node :name :sym (str "_" (:name field))}
         :rhs  rhs}))))

(defn- lower-atom-method
  "A def-atom method becomes an ObjC instance method. `self` and each
   typed param join the locals env before the body is lowered. `self`
   isn't emitted as a formal param — ObjC provides it implicitly. Ivars
   are visible via property syntax (`self.n`) which lowers to a normal
   `.n` field access — the emitted C sees an object with a property.

   F49 Landing C: wraps the body with entry + exit `checkInvariants`
   calls per spec §3.4.2 (\"invariants hold ... before/after each
   method\"). Exit check fires after any straight-line `return <expr>`
   at the tail — the check runs on already-computed final state,
   before the return statement executes. Early returns (inside
   if/switch/loop branches) don't get exit checks in this MVP; that's
   a follow-on landing (single-exit transform or emit-time return
   rewrite). Methods without a trailing return get exit-check
   appended after the last statement."
  [atom-name method ctx]
  (let [self-ty     {:atom atom-name}
        ;; 2026-09-05 Path 1 slice 8-A — bare-T primitive params get
        ;; envelope local type-kw + envelope C signature via `param-tk`
        ;; / `param-c-type` (defined near `lower-method-fn`). Mirrors
        ;; the record method-fn synth's slice-8-A flip.
        locals      (into {}
                          (map (fn [p]
                                 [(:name p)
                                  (if (= "self" (:name p))
                                    self-ty
                                    (param-tk p ctx))]))
                          (:params method))
        ret-tk      (method-return-tk method ctx)
        ctx'        (-> ctx
                        (assoc :locals locals)
                        (assoc :c-param-names (set (map :name (:params method))))
                        (assoc :expected-return-tk ret-tk))
        stmts       (lower-body-stmts (:stmts (:body method)) ctx')
        args        (rest (:params method))            ; drop self
        param-names (mapv :name args)
        objc-params (mapv (fn [p]
                            {:name   (c-safe-id (:name p))
                             :c-type (param-c-type p ctx)})
                          args)
        ;; 2026-09-05 Path 1 slice 1-wider full — envelope return sig
        ;; via `method-return-c-type` (handles bare-T primitive lift).
        ret-c       (method-return-c-type method ctx)
        check-stmt  {:node :objc-msg
                     :recv {:node :name :sym "self"}
                     :selector "checkInvariants"
                     :args []}
        ;; F39 L3 + L5b-ii-d — method-return check for `-> T!`. Rewrite
        ;; the trailing `return <expr>` into a `_Cxc_ret = <expr>; guard;
        ;; return _Cxc_ret;` triple so the returned value is bound once,
        ;; checked, then returned. Two shapes:
        ;;   reference `T!` → pointer-nil check (existing L3 path)
        ;;   value `T!` fed an Optional expression → `.present` check
        ;;     with unwrap via `:c-value-nonnil-unwrap` (L5b-ii-d).
        ;; For value `T!` fed a scalar expression, no check needed —
        ;; the type is already non-nil by construction.
        nonnil-ret?  (= :type-nonnil (get-in method [:cxc-return-ty-node :node]))
        ret-c-value?  (and (string? ret-c)
                           (not (str/ends-with? ret-c "*"))
                           (not= "id" ret-c)
                           (not (.contains ^String ret-c "^")))
        ret-check-stmts
        (fn [ret-stmt]
          (cond
            (not nonnil-ret?)
            [ret-stmt]

            ;; Value-typed `T!` with an Optional return-expression:
            ;; unwrap + presence check inline. Detected on the lowered
            ;; form (already-emitted `:c-optional-*` node, or a `:field`
            ;; read of an Optional-storage self-field). Raw-AST
            ;; `infer-type` doesn't run here — the lowered pipeline has
            ;; already converted user idents into ivars.
            (and ret-c-value?
                 (optional-ret-value? (:value ret-stmt) ctx))
            [{:node :var-decl :name "_Cxc_ret" :c-type ret-c
              :rhs  {:node :c-value-nonnil-unwrap
                     :inner (:value ret-stmt)
                     :site  (str "def-atom `" atom-name "` method `"
                                 (:name method) "` return (value-typed T!)")
                     :name  "return value"}}
             {:node :return :value {:node :name :sym "_Cxc_ret"}}]

            :else
            [{:node :var-decl :name "_Cxc_ret" :c-type ret-c
              :rhs  (:value ret-stmt)}
             (nonnil-check-stmt "_Cxc_ret"
                                (str "def-atom `" atom-name "` method `"
                                     (:name method) "` return")
                                "return value")
             {:node :return :value {:node :name :sym "_Cxc_ret"}}]))
        wrapped     (cond
                      ;; Trailing `return <expr>` — insert exit check
                      ;; before it so state is verified before the
                      ;; return statement runs.
                      (and (seq stmts) (= :return (:node (last stmts))))
                      (-> [check-stmt]
                          (into (pop stmts))
                          (conj check-stmt)
                          (into (ret-check-stmts (last stmts))))
                      ;; Void body or falls-through — entry + append exit.
                      :else
                      (-> [check-stmt] (into stmts) (conj check-stmt)))]
    {:node        :objc-method
     :selector    (objc-method-selector (:name method) param-names)
     :return-type ret-c
     :params      objc-params
     :body        wrapped}))

(defn- lower-observable-method
  "An observable becomes a synthesized method:
     zero-arg   `foo :- expr`         → `-(T)foo { return <expr>; }`
     parametric `foo(a: A) :- expr`   → `-(T)fooWithA:(A)a { return <expr>; }`

   Reads self-fields via ivar direct access (matches init-body). Args
   (if any) are ObjC method params visible in the body expression.
   Only readonly — no setter is emitted. F67 L2 (Proposal G):
   parametric observables replace reader methods, so the shape must
   accept declared params in addition to the pure-read expression body."
  [o ctx atom-name]
  (let [;; 2026-09-05 Path 1 slice 8-A — normalize params through
        ;; `normalize-method-param` first so envelope-eligibility is
        ;; consistent with `lower-method-fn` / `lower-atom-method`.
        normed-params (mapv #(method-entry/normalize-method-param atom-name %)
                            (:params o))
        param-locals (into {}
                           (map (fn [p] [(:name p) (param-tk p ctx)]))
                           normed-params)
        ;; F32 L4.e.β.2.α (2026-08-24) — thread `:snapshot-name` into
        ;; the observable body ctx so field reads route via the
        ;; snapshot bag (parallel to receive-glyph body ctx). Under
        ;; the default flag the snapshot copies from ivars — same
        ;; values; under concurrent mode L4.e.α's guarded shape
        ;; sources from `_state` so observables read committed state.
        ;; 2026-09-06 Post-Path-1 #3 — atom-observable variant of the
        ;; ret-tk propagation shape (see `lower-record-observable-fn`
        ;; for rationale). Read the observable's stored `:type-kw`
        ;; from env-build inference so nested `return X` inside a
        ;; multi-stmt observable body wraps raw scalars into envelope
        ;; when the declared/inferred return is envelope-typed.
        body-ctx     (-> ctx
                         (update :locals #(merge (or % {}) param-locals
                                                 {"self" {:atom atom-name}}))
                         (assoc :c-param-names (set (map :name (:params o))))
                         (assoc :snapshot-name "__cxc_snap")
                         (assoc :expected-return-tk (:type-kw o)))
        objc-params  (mapv (fn [p raw-p]
                             {:name   (c-safe-id (:name p))
                              :c-type (param-c-type p ctx)
                              ;; F15 L2.c.iii.c.δ — preserve raw :type
                              ;; so `collect-shapes` on the lowered
                              ;; :classes discovers any :type-named-tuple
                              ;; at an atom-observable param position.
                              :type   (:type raw-p)})
                           normed-params
                           (:params o))
        ;; F67 L4 — under Proposal G class-body collapse, observables
        ;; are the reader-method surface. Spec §3.4.2 requires
        ;; invariants to hold before/after each method — wrap entry +
        ;; exit checkInvariants around the observable's return the
        ;; same way lower-atom-method does. Only fires when the atom
        ;; declares invariants (empty invariants → wrap is a no-op
        ;; but adds two selfmsg calls; skip when there are none).
        has-invariants? (seq (:invariants (env/env-lookup ctx :atom-env atom-name)))
        check-stmt   {:node :objc-msg
                      :recv {:node :name :sym "self"}
                      :selector "checkInvariants"
                      :args []}
        ;; 2026-10-02 — Optional-leak-into-nonnil-return diagnostic.
        ;; If the body's inferred type is `[:optional T]` but the
        ;; declared return is bare `T!`, clang would otherwise emit a
        ;; 2000-char `__typeof__` chain error pointing at the lowered
        ;; `_Cxc_Optional_T` → `int64_t` initializer. Catch it here
        ;; with a readable diagnostic naming the common cause: a
        ;; nullable param (`x: Int`) in Optional-propagating arithmetic
        ;; (`x * 10`) whose result flows into a non-nil return slot.
        body-inferred-tk (try (infer-type (:expr o) body-ctx)
                              (catch Exception _ nil))
        _ (when (and body-inferred-tk
                     (optional-tk? body-inferred-tk)
                     (:type-kw o)
                     (not (optional-tk? (:type-kw o))))
            (let [nullable-params (filter (fn [p]
                                            (optional-tk? (param-tk p ctx)))
                                          normed-params)]
              (fail-user!
                (str "observation `" (:name o) "` body infers as nullable "
                     "but return type is `" (type-kw->cxc-name-str (:type-kw o))
                     "!` (non-nil). "
                     (if (seq nullable-params)
                       (str "Likely cause: param"
                            (when (> (count nullable-params) 1) "s")
                            " "
                            (str/join ", "
                                      (map #(str "`" (:name %) "`") nullable-params))
                            " declared with nullable type (bare `T`); "
                            "arithmetic or method dispatch on nullable values "
                            "propagates Optional. "
                            "Fix: declare param"
                            (when (> (count nullable-params) 1) "s")
                            " as `T!` (non-nil).")
                       (str "A nullable field or `.at(i)` read in the body is leaking. "
                            "Coalesce with `?? fallback` or hoist via `let`.")))
                o)))
        lowered-body (lower-expr (:expr o) body-ctx)
        ;; A4-adjacent (2026-09-03) — when the observable body is a
        ;; bare `raise` (either directly, or as the sole statement of
        ;; a do-block-expr from A1's multi-line method-body path),
        ;; the body is control-flow-terminating and has no value.
        ;; Emit as a statement rather than wrapping in :return so
        ;; clang doesn't try to compute a value from an @throw.
        raise-emit?  (fn [n] (= :raise-emit (:node n)))
        raise-only?  (or (raise-emit? lowered-body)
                         (and (= :c-stmt-expr (:node lowered-body))
                              (= 1 (count (:stmts lowered-body)))
                              (raise-emit? (first (:stmts lowered-body)))))
        raise-stmt   (when raise-only?
                       (if (raise-emit? lowered-body)
                         lowered-body
                         (first (:stmts lowered-body))))
        return-stmt  (if raise-only?
                       raise-stmt
                       {:node :observable-return
                        :value lowered-body
                        :observable-name (:name o)
                        :c-type (:c-type o)})
        core-stmts   (if has-invariants?
                       [check-stmt check-stmt return-stmt]
                       [return-stmt])
        ;; F32 L4.e.β.2.α — prepend `<Atom>_State __cxc_snap = { ... };`
        ;; when the atom has data-fields. Skipped for zero-data atoms
        ;; (state struct would be empty, snapshot would be a no-op).
        ;; L4.e.α's guarded emit handles the concurrent-mode source
        ;; flip; observable snapshot mirrors receive-glyph snapshot.
        data-fields  (:fields (env/env-lookup ctx :atom-env atom-name))
        snap-stmt    (when (seq data-fields)
                       {:node        :state-snapshot-init
                        :class-name  (class-name-for-atom atom-name)
                        :data-fields data-fields})
        body-stmts   (if snap-stmt
                       (into [snap-stmt] core-stmts)
                       core-stmts)]
    {:node        :objc-method
     :selector    (if (seq objc-params)
                    (objc-method-selector (:name o) (mapv :name (:params o)))
                    (:name o))
     :return-type (:c-type o)
     :params      objc-params
     :body        body-stmts}))

;; M1c — proposition-error-call moved to cxc.lower.proposition-helpers.

(defn- lower-invariant-check
  "One normalized proposition → an :invariant-check init statement. Ctx must carry
   self-fields + init-locals so unqualified names resolve as in init.

   Chained comparisons (`a <= b <= c`) are desugared to
   `(a <= b) and (b <= c)` at the parser layer's
   `desugar-chained-comparisons` pass before lower ever sees them —
   no special handling here.

   F39 L5b-ii-c — when the invariant predicate infers as Optional<Bool>
   (because it reads an Optional field via nil-punning arithmetic /
   ordering), reinterpret the check as \"skip if any operand is nil;
   fail only when present and false\". Wrapped in a `:c-optional-cond`
   marker so emit can produce `(cond.present && !cond.value)` instead
   of `!cond` on a struct.

   Track A/4 (2026-08-26) — for typed `|: cond as T(...)` propositions,
   attach `:reason-box-name` (`_Cxc_R_<T>`) so emit can box the
   constructed record and `@throw` NSException with userInfo[@\"reason\"]
   for the L12c catch to fan out through the companion. Bare `|:`
   (no `as T`) still uses the abort path today; Track A/6 will convert
   it to throw Uncaught instead."
  [atom-name idx proposition ctx]
  (let [pred          (:predicate proposition)
        pred-tk       (infer-type pred ctx)
        cond-lo       (lower-expr pred ctx)
        error-call    (proposition-error-call proposition)
        ;; Track A/7 (2026-08-26) — a typed proposition
        ;; (`|: cond as T(...)`) must reference a def'd RECORD
        ;; (not an enum, atom, or undefined name). Emit a targeted
        ;; diagnostic here before lower-expr's generic "unknown
        ;; call" message fires — the `|:` context lets us point
        ;; users at the correct migration (add `def T:` or fix the
        ;; type name).
        _             (when-let [et (:as-error-type proposition)]
                        (when (= :type-ref (:node et))
                          (let [ty-nm (:name et)
                                is-record? (contains? (:record-env ctx) ty-nm)
                                is-enum?   (contains? (:enum-env ctx) ty-nm)
                                is-atom?   (contains? (:atom-env ctx) ty-nm)]
                            (cond
                              is-record? nil

                              is-enum?
                              (fail-compile!
                               :cxc-a7-reason-not-record
                               (str "Track A/7: `|: ... as " ty-nm "(...)` on "
                                    "atom `" atom-name "` — reason must be a "
                                    "record, but `" ty-nm "` is an enum. Reason "
                                    "records carry per-instance failure data "
                                    "(box + throw semantics); enums don't fit "
                                    "that shape. Declare a `def " ty-nm ":` "
                                    "record with the fields you want to carry.")
                               proposition)

                              is-atom?
                              (fail-compile!
                               :cxc-a7-reason-not-record
                               (str "Track A/7: `|: ... as " ty-nm "(...)` on "
                                    "atom `" atom-name "` — reason must be a "
                                    "record, but `" ty-nm "` is an atom. Atoms "
                                    "are stateful actors; reasons are value-"
                                    "typed records boxed for throw semantics.")
                               proposition)

                              :else
                              (fail-compile!
                               :cxc-a7-reason-not-defined
                               (str "Track A/7: `|: ... as " ty-nm "(...)` on "
                                    "atom `" atom-name "` — reason record `"
                                    ty-nm "` is not defined. Declare it via "
                                    "`def " ty-nm ":` at top level (spec §3.4) "
                                    "with fields matching the constructor call.")
                               proposition)))))
        failure-value (some-> error-call (lower-expr ctx))
        reason-box
        (when-let [et (:as-error-type proposition)]
          (when (= :type-ref (:node et))
            (reason-box-name (->c-safe (:name et)))))]
    (cond->
     {:node  :invariant-check
      :cond  (if (optional-tk? pred-tk)
               {:node :c-optional-cond :inner cond-lo}
               cond-lo)
      ;; Fires from init AND post-transition (Step 14); label stays generic.
      :label (str atom-name " invariant #" idx " failed")}
      failure-value  (assoc :failure-value failure-value)
      reason-box     (assoc :reason-box-name reason-box))))

;; M1c — collect-self-field-refs moved to cxc.lower.proposition-helpers.

(defn- pre-store-invariant-check
  "F49 Landing A: emit the pre-store construction check for a normalized
   proposition when
   every self-field it references has a source-value entry in
   `field-subs` (ctor-param ident or default expression). Returns nil
   if any field reference lacks a source value — those predicates fall
   back to the post-store checkInvariants call from cxc_runtimeBinding,
   which is still correct for non-narrowed storage.

   The label distinguishes pre-store from post-store so a diagnostic on
   a narrowed-field violation names the correct site."
  [atom-name idx proposition ctx field-subs]
  (let [pred (:predicate proposition)
        refs (collect-self-field-refs proposition ctx)
        all-substituted? (every? #(contains? field-subs %) refs)]
    (when all-substituted?
      (let [sub-ctx (assoc ctx :field-substitutions field-subs)
            pred-tk (infer-type pred sub-ctx)
            cond-lo (lower-expr pred sub-ctx)
            failure-value (some-> (proposition-error-call proposition)
                                  (lower-expr sub-ctx))
            reason-box
            (when-let [et (:as-error-type proposition)]
              (when (= :type-ref (:node et))
                (reason-box-name (->c-safe (:name et)))))]
        (cond->
         {:node  :invariant-check
          :cond  (if (optional-tk? pred-tk)
                   {:node :c-optional-cond :inner cond-lo}
                   cond-lo)
          :label (str atom-name " invariant #" idx
                      " failed at construction (source value violates)")}
          failure-value  (assoc :failure-value failure-value)
          reason-box     (assoc :reason-box-name reason-box))))))

;; M1c — class-name-for-atom moved to cxc.lower.emit-names.

(defn- lower-atom [atom-name ctx & {:keys [is-main?]}]
  (let [rec           (env/env-lookup ctx :atom-env atom-name)
        extras        (:extras rec)
        ctor-params   (:ctor-params rec)
        methods       (:methods rec)
        observables   (:observables-typed rec)
        transitions   (:transitions rec)
        initial-phase (initial-phase-for transitions)
        initial-on-enter (first (filter #(and (wildcard-on-enter? %)
                                              (= initial-phase (:target %)))
                                        transitions))
        locals        (into {} (map (fn [p]
                                      [(:name p)
                                       (cxc-type->type-kw (:cxc-ty p) ctx p)])
                                    ctor-params))
        self-fields   (into {} (map (juxt :name identity) (:fields rec)))
        ;; Observables see other observables declared earlier — same
        ;; lookup shape as self-fields but keyed by name → :type-kw entry.
        self-plus-obs (into self-fields
                            (map (juxt :name identity) observables))
        ctx-with-self (assoc ctx :self-fields self-plus-obs)
        ;; `self` visible in on-enter bodies for `self :> foo` / `self.x`.
        ctx-in-init   (assoc ctx-with-self
                             :c-param-names (set (map :name ctor-params))
                             :locals (assoc locals "self" {:atom atom-name}))]
    (when (seq extras)
      (fail-user! (str "def-atom `" atom-name "` has body items beyond `data:`/`methods:`"
                      "/observable/wildcard on-enter transition "
                      "(" (mapv :node extras) ") — use:/invariants/receive-glyphs next up")
                 {:atom atom-name :extras extras}))
    ;; F37 L6b (2026-08-24) — `class function name(...)` bodies parse
    ;; cleanly but F37 L6 (`from(Bytes)` synthesis + call-site
    ;; dispatch) hasn't landed yet, so lower can't consume them. Fire
    ;; a targeted fail-nyi naming the class + function so users know
    ;; the landing that would enable this shape.
    (when-let [cfs (seq (:class-fns rec))]
      (fail-nyi! (str "def-atom `" atom-name "` has `class function` decls "
                      "(" (mapv :name cfs) ") — spec §3.4.6 static-fn shape "
                      "parses at v1.0 but lower/emit consumption lands with "
                      "F37 L6 (`class function from(source: Bytes) -> "
                      "DecodeOutcome<Self>` synthesis + `Type.name(args)` "
                      "call-site dispatch).")
                 {:atom atom-name :class-functions cfs}))
    ;; Message-triggered transitions become instance methods (Step 4/7).
    ;; Wildcard on-enter (implicit source): initial-phase wildcards inline
    ;; into cxc_stateInit; non-initial-phase wildcards inline at each
    ;; message-triggered branch that targets that phase (Step 8). A
    ;; wildcard whose target phase is never entered is dead code — a
    ;; lint concern (Layer 5+), not a hard error here.
    (let [unhandled (remove #(or (message-triggered? %)
                                 (wildcard-on-enter? %))
                            transitions)]
      (when-let [t (first unhandled)]
        ;; Split the pre-2026-09-15 catch-all "Layer 4b" error into
        ;; the actual shapes it was hiding. Under this classifier the
        ;; remaining transitions are all `X -> Y` explicit-source
        ;; with no `<:`/`<|` receive glyph (sync-receive `<|` reaches
        ;; here via message-triggered? and hits a later layer). Two
        ;; sub-cases distinguished by whether `|:` propositions
        ;; (guards) are present.
        (let [src        (or (get-in t [:source :name]) "?")
              tgt        (:target t)
              has-guard? (boolean (some #(= :proposition (:node %)) (:body t)))]
          (if has-guard?
            (fail-nyi!
             (str "def-atom `" atom-name "` has a guard-only state-triggered "
                  "transition `" src " -> " tgt "` with `|:` guards but no "
                  "receive-glyph trigger. State-triggered transitions "
                  "(re-evaluated when the guard's inputs change) aren't "
                  "implemented — that's Layer 4b work. Workaround: give the "
                  "transition an explicit trigger — either receive a message "
                  "(`" src " <: some_msg -> " tgt "`) and self-send from "
                  "wherever the guard's inputs change, or fold the transition "
                  "into a message-triggered branch on the same phase.")
             {:atom atom-name :transition t})
            (fail-user!
             (str "def-atom `" atom-name "` has an unreachable transition "
                  "`" src " -> " tgt "` — no `<:` / `<|` receive-glyph and "
                  "no `|:` guard, so nothing can fire it. Remove the "
                  "transition, add a receive-glyph, or add a `|:` guard.")
             {:atom atom-name :transition t})))))
    (let [phase-names     (collect-phase-names transitions)
          slot-names      (set (:slot-names rec))
          queue-init-stmt {:node :queue-init :ivar "_own_queue"}
          phase-init-stmt {:node :assign
                           :lhs  {:node :name :sym "_phase"}
                           :rhs  {:node :name
                                  :sym  (phase-constant-name atom-name initial-phase)}}
          ;; For nested-slot fields, install this atom as the child's
          ;; parent right after the child is constructed. The install
          ;; setter stashes weak parent + slot name on the child so
          ;; the child's -transitionToEnd can cascade back (design §7.2).
          install-parent-for-slot
          (fn [field]
            (when (contains? slot-names (:name field))
              [{:node :objc-msg
                :recv {:node :name :sym (str "_" (:name field))}
                :selector "cxc_installParent:inSlot:"
                :args [{:node :name :sym "self"}
                       ;; NSString literal, not C string — slotName is
                       ;; typed NSString * in cxc_installParent:inSlot:.
                       {:node :objc-str :value (:name field)}]}]))
          default-stmts   (vec (mapcat (fn [f]
                                         (cons (default-init-stmt-for f ctx-in-init)
                                               (install-parent-for-slot f)))
                                       (:fields rec)))
          on-enter-stmts  (if initial-on-enter
                            (lower-on-enter-body (:body initial-on-enter) ctx-in-init)
                            [])
          ;; The post-store `checkInvariants` method must lower field
          ;; refs to `_field` ivars — not to ctor-param locals. Prior
          ;; to F41 this was moot (ctor params were rare, and their
          ;; names rarely matched field names), but F41 synthesizes
          ;; ctor params from every no-default field, making the name
          ;; collision the default. Post-store lowering uses ctx WITHOUT
          ;; init-locals so bare `value` resolves to `_value` in the
          ;; emitted checkInvariants body.
          ;;
          ;; F32 L4.e.β.3 (2026-08-24) — thread `:snapshot-name` into
          ;; the -checkInvariants lowering ctx so invariant predicates
          ;; read fields via `__cxc_snap._field` instead of raw `_field`
          ;; ivars. Under default flag: semantics-equivalent (snapshot
          ;; copies from ivars — same values). Under concurrent mode:
          ;; L4.e.α's guarded emit sources snapshot from `_state`, so
          ;; -checkInvariants observes committed state. Composes with
          ;; the snapshot-init stmt injected into the method body below.
          ;; Without this, L4.e.β proper (retire per-field ivar writes)
          ;; would leave -checkInvariants observing stale initial-ivar
          ;; values on every observable entry/exit + transitionToEnd
          ;; call.
          ctx-post-store  (assoc ctx-with-self :snapshot-name "__cxc_snap")
          invariant-stmts (vec (map-indexed
                                (fn [i p]
                                  (lower-invariant-check atom-name i p ctx-post-store))
                                (:invariants rec)))
          ;; F49 Landing A — pre-store construction check. Maps each
          ;; field name to an ALREADY-LOWERED expression that reads
          ;; the value which will be stored:
          ;;   - Ctor param: `{:node :name :sym <p>}` — bare-name (the
          ;;     ctor param is in scope inside cxc_stateInit).
          ;;   - Default expression: lowered once against ctx-in-init
          ;;     without field substitutions (defaults that reference
          ;;     other fields will resolve to `_field`, which reads the
          ;;     zero-init value at pre-store time — accepted MVP
          ;;     limitation; simple literal defaults dominate real use).
          ;; The already-lowered form goes straight into the emitted C
          ;; without re-entering :ident lowering, avoiding the recursion
          ;; that would happen if `hp` substituted to another
          ;; :ident-node named `hp`.
          ;; Defaults that lower-expr can safely handle at this site.
          ;; Aggregate literals (`:list`, `:map`, `:set`) use dedicated
          ;; init helpers (`default-init-stmt-for`) that don't route
          ;; through `lower-expr`; skip them from the substitution map —
          ;; the picker never narrows aggregate storage anyway, and the
          ;; post-store checkInvariants covers `xs.count`-style
          ;; invariants correctly (aggregates aren't truncatable).
          lowerable-default? (fn [d]
                               (and (map? d)
                                    (not (contains? #{:list :map :set}
                                                    (:node d)))))
          field-substitutions
          (into {}
                (concat
                 (keep (fn [f]
                         (let [d (:default f)]
                           (when (lowerable-default? d)
                             [(:name f) (lower-expr d ctx-in-init)])))
                       (:fields rec))
                 (map (fn [p]
                        [(:name p) {:node :name :sym (c-safe-id (:name p))}])
                      ctor-params)))
          pre-store-invariant-stmts
          (vec (keep-indexed
                (fn [i p]
                  (pre-store-invariant-check
                   atom-name i p ctx-in-init field-substitutions))
                (:invariants rec)))
          user-methods    (mapv #(lower-atom-method atom-name % ctx-with-self) methods)
          obs-methods     (mapv #(lower-observable-method % ctx-with-self atom-name) observables)
          data-props      (mapv (fn [f]
                                  ;; ARC discipline: object pointers (atom types) → strong;
                                  ;; blocks → copy (ARC needs Block_copy on retain to
                                  ;; move stack blocks to heap); NSString → copy (Cocoa
                                  ;; idiom — defensive against mutable NSStrings; canonical
                                  ;; @"..." literals no-op the copy); scalars/records → assign.
                                  ;; `strong` gives standard owning-reference semantics;
                                  ;; `assign` is right for primitives and copyable values
                                  ;; that ARC ignores.
                                  ;;
                                  ;; F13 L2 — reference modifiers override the default
                                  ;; ownership attr on reference-typed fields:
                                  ;;   `weak T`    → `(nonatomic, weak) T *name`
                                  ;;   `unowned T` → `(nonatomic, unsafe_unretained) T *name`
                                  ;; Modifier presence was already validated in L1 to
                                  ;; be on a reference type; here we just pick the attr.
                                  (let [modifier     (:modifier f)
                                        is-atom-ptr? (contains? (:atom-env ctx) (:cxc-ty f))
                                        is-block?    (= "Block" (:cxc-ty f))
                                        is-string?   (= "String" (:cxc-ty f))  ; F65
                                        ;; hickey-cycle-313 Phase 2 (2026-11-28) —
                                        ;; any other ObjC-pointer field (Bytes,
                                        ;; List/Map/Set of T, future user ObjC
                                        ;; types) needs `strong` or its ivar
                                        ;; becomes `__unsafe_unretained` under
                                        ;; ARC. The `:else` branch's `assign`
                                        ;; was fine for value-type fields (Int,
                                        ;; records, enums) but silently wrong
                                        ;; for ObjC-pointer fields — containers
                                        ;; worked by accident when their source
                                        ;; expressions happened to be
                                        ;; autoreleased (`.append` etc.);
                                        ;; `mutableCopy`-returning sources
                                        ;; (native_fs_read_bytes) crashed on
                                        ;; the next snapshot-init retain. The
                                        ;; _State struct is a non-trivial C
                                        ;; struct under ARC, so bare ObjC
                                        ;; pointer fields default to __strong
                                        ;; and the struct initializer emits
                                        ;; objc_retain on each pointer.
                                        is-objc-ptr? (boolean
                                                      (and (string? (:c-type f))
                                                           (re-find #"^(NS|UI|CA|CF|CG|CxcStream)\w*\s*\*+$"
                                                                    (:c-type f))))]
                                    {:name (:name f)
                                     :c-type (:c-type f)
                                     ;; F33 L5 — data-field @properties
                                     ;; are readonly. External code can
                                     ;; still READ (spec §1.11: reads
                                     ;; are always OK), but no `-set<F>:`
                                     ;; selector is synthesized — the
                                     ;; ObjC bridge can no longer write
                                     ;; to atom state. Internal writes
                                     ;; go through the ivar directly
                                     ;; (`_field = ...`); ObjC allows
                                     ;; that even when the @property
                                     ;; is marked readonly.
                                     :attrs (cond
                                              (= :weak modifier)    ["nonatomic" "readonly" "weak"]
                                              (= :unowned modifier) ["nonatomic" "readonly" "unsafe_unretained"]
                                              is-block?    ["nonatomic" "readonly" "copy"]
                                              is-string?   ["nonatomic" "readonly" "copy"]  ; F65
                                              is-atom-ptr? ["readonly" "strong"]
                                              is-objc-ptr? ["nonatomic" "readonly" "strong"]
                                              :else        ["readonly" "assign"])}))
                                (:fields rec))
          phase-prop      {:name "phase" :c-type "NSString *"
                           :attrs ["nonatomic" "copy"]}
          own-queue-prop  ;; dispatch_queue_t is a toll-free-bridged ObjC object
                          ;; under modern ARC (OS_OBJECT_USE_OBJC=1); `strong`
                          ;; keeps it alive for the atom's lifetime.
                          ;; Linux: libobjc2's retain path segfaults on
                          ;; dispatch objects (see the cxc.emit/linux?
                          ;; comment); fall back to `assign`. The queue
                          ;; leaks at atom dealloc because atoms outlive
                          ;; the process in all practical runs.
                          {:name "own_queue" :c-type "dispatch_queue_t"
                           :attrs (if (linux?)
                                    ["nonatomic" "assign"]
                                    ["nonatomic" "strong"])}
          ;; Layer 5c lifecycle: any resource whose lifetime the atom
          ;; wants to bound (dispatch timers, method-returned
          ;; CxcStreams, etc) is appended here via cxc_own_resource.
          ;; -transitionToEnd calls removeAllObjects, cascading ARC
          ;; release + each element's cleanup. Nil until first own —
          ;; atoms that never spawn anything pay one pointer of
          ;; overhead and no allocation.
          owned-res-prop  {:name "cxc_owned_resources"
                           :c-type "NSMutableArray *"
                           :attrs ["nonatomic" "strong"]}
          ;; Parent back-ref (weak → parent isn't kept alive by children;
          ;; child is removed from parent's slot via nilSlot: on end).
          ;; Slot name is copied — defensive against callers passing
          ;; mutable NSStrings; canonical `@"..."` literals no-op it.
          parent-prop     {:name "parent"           :c-type "id"
                           :attrs ["nonatomic" "weak"]}
          parent-slot-prop {:name "parent_slot_name" :c-type "NSString *"
                            :attrs ["nonatomic" "copy"]}
          ;; Three-part init factoring (design §7.4). Splits responsibility
          ;; so alternate ctors (e.g. -initFromSnapshot: in Layer 6+) can
          ;; substitute :state-init with restore logic while keeping
          ;; structural setup and runtime binding intact. Data defaults
          ;; may reference ctor-param names (`data: stored: Int = v`),
          ;; so cxc_stateInit takes the ctor-params through and threads
          ;; them from -init.
          self-msg-noargs (fn [sel] {:node :objc-msg
                                     :recv {:node :name :sym "self"}
                                     :selector sel :args []})
          param-names     (mapv :name ctor-params)
          state-selector  (objc-method-selector "cxc_stateInit" param-names)
          state-init-msg  {:node :objc-msg
                           :recv {:node :name :sym "self"}
                           :selector state-selector
                           :args (mapv (fn [p]
                                         {:node :name :sym (c-safe-id (:name p))})
                                       ctor-params)}
          ;; Step 13 stream-source infrastructure. Every atom that
          ;; emits any `:>` gets per-stream ivars, a hashtable init in
          ;; structuralSetup, an emit method, per-stream + generic
          ;; subscribe methods. Payload types on the emit method
          ;; signature are inferred across all emit sites in this
          ;; atom (Step 13 follow-up) — see infer-stream-payload-types.
          stream-order    (:stream-order rec)
          typed-payloads  (:stream-payload-index rec)
          stream-parts    (stream-source-methods
                           (class-name-for-atom atom-name)
                           stream-order typed-payloads)
          stream-props        (:properties stream-parts)
          stream-init-stmts   (:init-stmts stream-parts)
          stream-source-mths  (:methods stream-parts)
          ;; Layer 4b: slot setters for atom-typed subscription-root
          ;; fields. Each maps to a `-set<Field>:(<Type>)newValue`
          ;; method that unsubs self from every stream on the old
          ;; source value, assigns the ivar, and subs self to every
          ;; stream on the new source value. Cocoa nil-messaging keeps
          ;; both branches safe on the nil case (start-nil or transition
          ;; -to-nil), so no explicit guards are needed.
          slot-setter-methods
          (let [atom-slot-names (set (:slot-names rec))]
            (mapv (fn [[field-name streams]]
                    (let [field-info (get-in rec [:field-index field-name])
                          c-type     (:c-type field-info)
                          ;; 2026-10-03 — slot-name threads through
                          ;; ONLY for direct atom-typed data fields
                          ;; (members of :slot-names). Container-typed
                          ;; fields (`xs: List of Emitter`) also reach
                          ;; the slot-setter path when they carry
                          ;; stream subscriptions, but containers don't
                          ;; implement cxc_installParent:inSlot: — that
                          ;; is an atom-protocol method. Omitting
                          ;; slot-name on containers skips the
                          ;; parent-install line in emit.
                          atom-slot?  (contains? atom-slot-names field-name)]
                      {:node        :objc-method
                       :selector    (str "set" (capitalize-first field-name) ":")
                       :return-type "void"
                       :params      [{:name "newValue" :c-type c-type}]
                       :body        [(cond-> {:node    :slot-setter-body
                                              :ivar    (str "_" field-name)
                                              :streams streams}
                                       atom-slot? (assoc :slot-name field-name))]}))
                  (:subscription-map rec)))
          ;; Q2 (2026-08-26) — bounded(N) mailbox sem init. Allocated
          ;; in structuralSetup at capacity N; consumed by the bounded
          ;; runtime helpers (cxc_send_async_bounded /
          ;; cxc_wait_for_processing_bounded). Only emitted when the
          ;; def-atom carries `:queue-config {:kind :bounded ...}`;
          ;; unbounded (nil or :unbounded) atoms skip both the ivar
          ;; and the init.
          queue-config    (:queue-config rec)
          bounded?        (= :bounded (:kind queue-config))
          mailbox-sem-init-stmt
          (when bounded?
            {:node :mailbox-sem-init
             :ivar "_cxc_mailbox_sem"
             :capacity (:capacity queue-config)})
          setup-method    {:node :objc-method :selector "cxc_structuralSetup"
                           :return-type "void" :params []
                           :body (cond-> [queue-init-stmt phase-init-stmt]
                                   bounded? (conj mailbox-sem-init-stmt)
                                   :always  (into stream-init-stmts))}
          ;; F39 L3 — `T!` ctor-param bind check. One `if (p == nil)
          ;; cxc_nonnil_violation(...)` guard per param declared with
          ;; the non-nil contract. Runs before invariants so a nil
          ;; passed for a `T!` param logs even if invariants would also
          ;; catch it (they cover different failure modes: `T!` is a
          ;; boundary contract, invariants are a state predicate).
          ;;
          ;; 2026-09-16 — skip the check when the param's storage is a
          ;; C scalar (Int/UInt/Float/Bool families). `x == nil` in C
          ;; is `x == 0`, which fires spuriously on legitimate zero
          ;; values (e.g. `attack: 0` on item cards). Same class of bug
          ;; as the pre-2026-09-14 nullcoalesce-on-natives bug — nil
          ;; isn't representable on these types, so the runtime check
          ;; can't distinguish "the user passed 0" from "nil".
          ;; String / records-as-value-type-via-Optional / atoms /
          ;; other pointer-shaped storage still get the guard.
          scalar-c-nonnil? #{"Int" "Int8" "Int16" "Int32" "Int64"
                             "UInt8" "UInt16" "UInt32" "UInt64"
                             "Float" "Double" "Bool"}
          ;; Also skip records + enums: both lower to C value types
          ;; (struct / int enum), so `x == nil` is invalid C. Same
          ;; class of bug as the pre-2026-09-16 scalar skip. Records
          ;; use envelope-boxing at the nullable-storage layer (F39
          ;; L5b-ii); for T! ctor params the value is unwrapped and
          ;; there's nothing to nil-check.
          nonnil-ctor-check-stmts
          (vec (keep (fn [p]
                       (when (and (:nonnil? p)
                                  (not (scalar-c-nonnil? (:cxc-ty p)))
                                  (not (contains? (:record-env ctx) (:cxc-ty p)))
                                  (not (contains? (:enum-env ctx)   (:cxc-ty p))))
                         (nonnil-check-stmt
                          (c-safe-id (:name p))
                          (str "def-atom `" atom-name "` ctor param")
                          (:name p))))
                     ctor-params))
          ;; F32 L4.d.β.α (2026-08-24) — post-init seed of the
          ;; concurrent-mode `_state` slot from the freshly-populated
          ;; ivars. Only appended when the atom carries data-fields
          ;; (otherwise there's no `<Cls>_State` typedef to sizeof).
          ;; Emits a guarded compound-literal + `_cxc_state_commit`;
          ;; under the default preprocessor flag the whole stmt
          ;; guards out (byte-identical .m modulo the extra
          ;; `#if …#endif` block). L4.d.β.β wires cross-atom reads
          ;; to route through the seeded slot — safe because this
          ;; seed guarantees `_state` is populated before any
          ;; observer can reach it.
          initial-state-commit-stmt
          (when (seq data-props)
            {:node        :initial-state-commit
             :class-name  (class-name-for-atom atom-name)
             :data-fields data-props})
          state-method    {:node :objc-method :selector state-selector
                           :return-type "void"
                           :params (mapv (fn [p]
                                           {:name (c-safe-id (:name p))
                                            :c-type (:c-type p)})
                                         ctor-params)
                           ;; F49 Landing A: pre-store invariant checks
                           ;; run first so ctor-param / default values
                           ;; failing the invariant abort before any
                           ;; narrowing store loses information.
                           :body (cond-> (-> []
                                             (into nonnil-ctor-check-stmts)
                                             (into pre-store-invariant-stmts)
                                             (into default-stmts)
                                             (into on-enter-stmts))
                                   initial-state-commit-stmt
                                   (conj initial-state-commit-stmt))}
          ;; Factor invariants into -checkInvariants (design §14) so
          ;; init AND every message-triggered transition can call it —
          ;; duplication-free, single source of truth. cxc_runtimeBinding
          ;; forwards to it so the check runs at end-of-construction.
          ;;
          ;; F32 L4.e.β.3 (2026-08-24) — prepend a `:state-snapshot-init`
          ;; when the atom has data-fields; combined with `:snapshot-
          ;; name "__cxc_snap"` in ctx-post-store (above), invariant
          ;; predicates read via `__cxc_snap._field` rather than the
          ;; raw `_field` ivar. L4.e.α's guarded snapshot emit sources
          ;; from `_state` under concurrent mode — closes the invariant
          ;; side of the ivar-reader gap. Atoms without data-fields
          ;; skip the snapshot (state struct empty; predicates can
          ;; only reference observables/literals in that case).
          check-invariants-snap (when (and (seq (:fields rec))
                                            (seq (:invariants rec)))
                                  {:node        :state-snapshot-init
                                   :class-name  (class-name-for-atom atom-name)
                                   :data-fields (:fields rec)})
          check-invariants-body (if check-invariants-snap
                                  (into [check-invariants-snap] invariant-stmts)
                                  invariant-stmts)
          check-invariants-method {:node :objc-method
                                   :selector "checkInvariants"
                                   :return-type "void" :params []
                                   :body check-invariants-body}
          txn-result      (lower-receive-glyph-transitions
                           atom-name transitions ctx-with-self)
          txn-methods     (:methods txn-result)
          stream-subs     (:stream-subscriptions txn-result)
          method-subs     (:method-stream-subs txn-result)
          ;; Subscribe registrations run in cxc_runtimeBinding BEFORE
          ;; the invariant check. Timing: this atom's stateInit has
          ;; already run (so nested-slot sources like `_source` exist),
          ;; source atom's own runtimeBinding also ran (see design §7.4).
          ;; Any events source dispatches to its queue during its own
          ;; init will still be picked up because the queue targets main
          ;; and dispatch_main hasn't started yet — by the time it does,
          ;; we're subscribed.
          sub-register-stmts
          (mapv (fn [s]
                  (let [chain        (:combinator-chain s)
                        source-typed (:source-typed s)
                        payload-count (count source-typed)]
                    (if (empty? chain)
                      {:node :objc-msg
                       :recv {:node :name :sym (str "_" (:source-field s))}
                       :selector (str "cxc_addSubscriberFor_"
                                      (:stream-name s) ":")
                       :args [{:node :name :sym "self"}]}
                      (let [lowered-chain
                            (mapv
                             (fn [entry]
                               (let [nm (:name entry)]
                                 (cond
                                   ;; .first / .take — args lower against
                                   ;; init ctx (take(n) evaluates n at
                                   ;; subscribe time).
                                   (contains? #{"first" "take"} nm)
                                   (assoc entry :args
                                          (mapv (fn [a]
                                                  (lower-expr (or (:value a) a)
                                                              ctx-in-init))
                                                (:args entry)))

                                   ;; .filter / .map — one lambda arg.
                                   ;; Lambda body lowers against ctx
                                   ;; extended with the param bound to
                                   ;; the stream's single payload type.
                                   (contains? #{"filter" "map"} nm)
                                   (do
                                     (when (not= 1 payload-count)
                                       (fail-user!
                                        (str "hickey-cycle-315: `." nm
                                             "(...)` on `" (:source-field s)
                                             "." (:stream-name s)
                                             "` requires exactly one "
                                             "non-sender payload arg; "
                                             "this stream has "
                                             payload-count
                                             ". Multi-arg payload "
                                             "transducers are a follow-"
                                             "on cycle.")
                                        s))
                                     (let [lam (or (:value (first (:args entry)))
                                                   (first (:args entry)))
                                           _ (when-not (= :lambda (:node lam))
                                               (fail-user!
                                                (str "hickey-cycle-315: `."
                                                     nm "(...)` expects a "
                                                     "lambda `x => <expr>`, "
                                                     "got " (:node lam))
                                                lam))
                                           param-name (get-in lam [:params 0 :name])
                                           payload-arg (first source-typed)
                                           tk         (:type-kw payload-arg)
                                           c-type     (:c-type payload-arg)
                                           body-ctx   (assoc-in ctx-in-init
                                                                [:locals param-name] tk)
                                           body-lo    (lower-expr (:body lam)
                                                                  body-ctx)]
                                       (assoc entry
                                              :lambda-param    (c-safe-id param-name)
                                              :lambda-body     body-lo
                                              :payload-c-type  c-type
                                              :payload-name    (c-safe-id (:name payload-arg)))))

                                   :else
                                   (fail-user!
                                    (str "hickey-cycle-315: unknown "
                                         "combinator `." nm "(...)`")
                                    entry))))
                             chain)]
                        {:node :raw-xf-stream-subscribe
                         :field       (:source-field s)
                         :stream-name (:stream-name s)
                         :payload-c-types (mapv :c-type source-typed)
                         :payload-names   (mapv (comp c-safe-id :name)
                                                source-typed)
                         :chain       lowered-chain}))))
                stream-subs)
          ;; Layer 5c Step 8: method-returned stream subscription.
          ;; Call the method to get a CxcStream, then -cxc_addSubscriber:.
          ;; Both messages emit as raw C — the method-call args need
          ;; lowering against the atom's init-ctx so unqualified refs
          ;; resolve (e.g. `rate_ms` is a data-field). Wrapping in a
          ;; block scope keeps the CxcStream local; ARC retains it
          ;; through the source atom's own reference (returned stream
          ;; is held by whatever ivar/leak strategy the FFI hatch uses).
          method-sub-stmts
          (mapv (fn [s]
                  (let [method-nm  (:method-name s)
                        source-cls (:source-class s)
                        ;; Method-stream sources include both methods
                        ;; and observables (`every(rate_ms) :- native_
                        ;; clock_every(self, rate_ms)` on Clock is an
                        ;; observable). Consult both indexes so
                        ;; observables' param shape is available for
                        ;; the envelope-wrap decision.
                        m-info     (or (get-in ctx [:atom-env source-cls
                                                    :method-index method-nm])
                                       (get-in ctx [:atom-env source-cls
                                                    :observable-index method-nm]))
                        ;; Observable-index entries carry parser-shape
                        ;; params (`{:name :type :default}`) rather than
                        ;; the normalized method-shape (`{:name :cxc-ty
                        ;; :nonnil?}`). Normalize on demand so
                        ;; `param-envelope-eligible?` can consult
                        ;; `:cxc-ty` / `:nonnil?` uniformly across both
                        ;; index kinds.
                        raw-params (when m-info
                                     (remove #(or (:is-self? %)
                                                  (= "self" (:name %)))
                                             (:params m-info)))
                        u-params (mapv (fn [p]
                                         (if (:cxc-ty p)
                                           p
                                           {:name   (:name p)
                                            :cxc-ty (param-type-name (:type p))
                                            :nonnil? (= :type-nonnil
                                                        (:node (:type p)))}))
                                       raw-params)
                        ;; 2026-09-05 Path 1 slice 8-B alignment —
                        ;; method-stream subscribe site (Layer 5c Step 8)
                        ;; also honors envelope-param callees. Same
                        ;; 4-case matrix as the general call-site.
                        args-lo (mapv (fn [i a]
                                        (let [raw-lo (lower-expr (:value a) ctx-in-init)
                                              p      (nth (vec u-params) i nil)
                                              arg-tk (try (infer-type (:value a) ctx-in-init)
                                                          (catch Exception _ nil))
                                              arg-opt? (optional-tk? arg-tk)
                                              param-env? (and p (param-envelope-eligible? p ctx-in-init))]
                                          (cond
                                            (and param-env? arg-opt?)  raw-lo
                                            param-env?                 {:node   :c-envelope-lit
                                                                        :c-type (param-c-type p ctx-in-init)
                                                                        :value  raw-lo}
                                            arg-opt?                   {:node  :c-value-nonnil-unwrap
                                                                        :inner raw-lo
                                                                        :site  (str "method-stream `" source-cls "." method-nm "` arg")
                                                                        :name  (or (:name a) (str "arg" i))}
                                            :else                      raw-lo)))
                                      (range (count (:method-args s)))
                                      (:method-args s))
                        arg-names (mapv :name (:method-args s))
                        selector  (objc-method-selector method-nm arg-names)]
                    {:node :raw-stream-subscribe
                     :field (:source-field s)
                     :selector selector
                     :args args-lo
                     :arg-names arg-names}))
                method-subs)
          bind-method     {:node :objc-method :selector "cxc_runtimeBinding"
                           :return-type "void" :params []
                           :body (-> []
                                     (into sub-register-stmts)
                                     (into method-sub-stmts)
                                     (conj (self-msg-noargs "checkInvariants")))}
          ;; CB-3 — if this atom is a callback-entry's delivery
          ;; target, append singleton-register + ak_subscribe install
          ;; stmts to init-shell. Returns [] on atoms with no callbacks.
          callback-installs (callback-shims/install-stmts-for-atom
                              atom-name (:top-nodes ctx))
          init-shell      (-> [(self-msg-noargs "cxc_structuralSetup")
                               state-init-msg
                               (self-msg-noargs "cxc_runtimeBinding")]
                              (into callback-installs))
          ;; -cxc_installParent:inSlot: setter. Called by the PARENT
          ;; right after constructing this atom in its cxc_stateInit,
          ;; so this atom can cascade nil back on -> end.
          install-method  {:node :objc-method
                           :selector "cxc_installParent:inSlot:"
                           :return-type "void"
                           :params [{:name "parent"    :c-type "id"}
                                    {:name "slotName"  :c-type "NSString *"}]
                           :body [{:node :assign
                                   :lhs {:node :name :sym "_parent"}
                                   :rhs {:node :name :sym "parent"}}
                                  {:node :assign
                                   :lhs {:node :name :sym "_parent_slot_name"}
                                   :rhs {:node :objc-msg
                                         :recv {:node :name :sym "slotName"}
                                         :selector "copy"
                                         :args []}}]}
          ;; -transitionToEnd (design §7.3). Idempotent; sets phase to
          ;; end constant; runs the `-> end` wildcard (if declared);
          ;; cascades end into every nested-slot child; notifies parent
          ;; (weak back-ref) to nil the slot holding self. Step 16
          ;; layers main-atom cxc_shutdown() on top.
          end-const       (phase-constant-name atom-name "end")
          end-wildcards   (get (wildcards-by-target-phase transitions) "end" [])
          ;; Audit F26: spec §1.11 line 1281 — field updates in an
          ;; `-> end` transition are a compile error (the atom's
          ;; state is about to be discarded, so writes are
          ;; meaningless). F70 I3 migrates this rule from clause-
          ;; level to ENTRY-level: reject only when `:then-clause`
          ;; carries non-empty `:updates`. Non-update entries
          ;; (`:stmts` — prints, sends) inside `then:` on `-> end`
          ;; are allowed and lower as post-commit side effects.
          _               (doseq [w end-wildcards
                                  c (:body w)
                                  :when (and (= :then-clause (:node c))
                                             (seq (:updates c)))]
                            (fail-compile!
                             :cxc-end-wildcard-then-updates
                             (str "`then:` field updates on `-> end` "
                                  "wildcard (atom `" atom-name "`) is a "
                                  "compile error — the atom's state is "
                                  "about to be discarded, so field "
                                  "updates are meaningless. See spec "
                                  "§1.11.")
                             w))
          ;; `-> end` on-enter runs from -transitionToEnd, not from
          ;; cxc_stateInit — so ctor-param locals are OUT of scope
          ;; here. If we leave them in, `lower-expr :ident` prefers
          ;; the local over the F41-mirrored self-field and emits a
          ;; bare `card` reference where the ivar `_card` was meant
          ;; (undeclared-identifier at compile time). Drop them to
          ;; the `self` local only, mirroring `ctx-for` at the
          ;; stream-payload inference pass (line ~6744).
          ctx-in-end       (update ctx-in-init :locals select-keys ["self"])
          end-wildcard-then (inline-wildcard-then-stmts end-wildcards ctx-in-end)
          end-wildcard-do   (inline-wildcard-do-stmts   end-wildcards ctx-in-end)
          cascade-stmts   (mapv (fn [slot-name]
                                  {:node :end-cascade-child :slot-name slot-name})
                                (:slot-names rec))
          end-body        (-> []
                              (into end-wildcard-then)
                              (conj {:node :assign
                                     :lhs {:node :name :sym "_phase"}
                                     :rhs {:node :name :sym end-const}})
                              (into end-wildcard-do)
                              ;; F49 Landing D: pre-destruction invariant
                              ;; check per spec §3.4.2 — invariants hold
                              ;; BEFORE destruction. Runs after user
                              ;; on-end `do:` blocks (which may fix up
                              ;; state to satisfy invariants) but BEFORE
                              ;; resource clear + child cascade tear
                              ;; things down. Prior to Landing D this
                              ;; check fired last, after cascade — a
                              ;; failure at that point named a state the
                              ;; atom was no longer in.
                              (conj {:node :objc-msg
                                     :recv {:node :name :sym "self"}
                                     :selector "checkInvariants"
                                     :args []})
                              ;; F35 L5 (2026-08-23) — post-order sync
                              ;; cascade. Order: user do: blocks (may
                              ;; still need timers) → invariant check
                              ;; (§3.4.2 pre-destruction) → cascade to
                              ;; children (each fully tears down before
                              ;; the next begins) → clear self's owned
                              ;; resources → notify parent. Pre-L5 the
                              ;; resources-clear ran BEFORE the cascade
                              ;; and the cascade was `cxc_send_async`;
                              ;; under sync cascade the child may still
                              ;; observe self-owned shared resources
                              ;; during its own teardown, so self's
                              ;; resources release AFTER all children
                              ;; are fully torn down.
                              (into cascade-stmts)
                              (conj {:node :owned-resources-clear})
                              (conj {:node :end-cascade-parent})
                              ;; Main atom's end shuts down the process
                              ;; (design §19). exit(0) after cascade so
                              ;; children get a chance to run their -> end
                              ;; handlers — best-effort under async cascade
                              ;; (a full sync shutdown needs `<|` in 4b).
                              (cond-> is-main?
                                (conj {:node :call
                                       :fn "cxc_shutdown" :args []})))
          ;; Idempotency guard OUTSIDE the try/catch — a re-entry from
          ;; within a raised catch (e.g. our own cascade or invariant
          ;; check throws) would loop otherwise. Design §20 loop-guard.
          end-method      {:node :objc-method
                           :selector "transitionToEnd"
                           :return-type "void" :params []
                           :body [{:node :phase-guard-eq
                                   :phase-const end-const :ret "return;"}
                                  {:node :end-catch-log-only :body end-body}]}
          ;; -nilSlot: parent-side setter. Compile-time switch on the
          ;; known slot names (`isEqualToString:` — slotName may be a
          ;; child-copied NSString, not pointer-equal to a canonical
          ;; literal).
          slot-clear-stmts
          (mapv (fn [slot-name]
                  {:node :nil-slot-branch :slot-name slot-name})
                (:slot-names rec))
          nil-slot-method {:node :objc-method
                           :selector "nilSlot:"
                           :return-type "void"
                           :params [{:name "slotName" :c-type "NSString *"}]
                           :body slot-clear-stmts}]
      {:node            :objc-class
       :name            (class-name-for-atom atom-name)
       :superclass      "NSObject"
       :phase-constants (mapv (fn [p] {:name (phase-constant-name atom-name p)
                                       :value p}) phase-names)
       ;; F33 L2.a — snapshot-struct source. Only the user's `data:` fields
       ;; (data-props) — never compiler-injected slots (_phase, _own_queue,
       ;; _parent, stream subscribers, owned-resources). Emitted as
       ;; `typedef struct <Atom>_State { <c-type> _<name>; ... } <Atom>_State;`
       ;; alongside `@interface`; dead code at L2.a (no reads route through
       ;; it yet). L2.b–e progressively wire in the snapshot init + read
       ;; reroute.
       :data-fields     data-props
       :properties      (-> [phase-prop own-queue-prop owned-res-prop
                             parent-prop parent-slot-prop]
                            (cond->
                                ;; Q2 (2026-08-26) — bounded(N) atoms
                                ;; carry an extra `_cxc_mailbox_sem`
                                ;; ivar/property backing the semaphore
                                ;; allocated in structuralSetup.
                                bounded?
                              (conj {:name "cxc_mailbox_sem"
                                     :c-type "dispatch_semaphore_t"
                                     :attrs ["nonatomic" "strong"]}))
                            (into data-props)
                            (into stream-props))
       :init-params     (mapv (fn [p]
                                ;; F15 L2.c.iii.c.δ.2 — preserve raw :type on
                                ;; class :init-params so `collect-shapes` postwalk
                                ;; of the lowered :classes discovers named-tuple
                                ;; shapes at ctor-param positions. Extra field is
                                ;; ignored by downstream emit (which projects to
                                ;; :name + :c-type when rendering param lists).
                                (cond-> {:name (:name p) :c-type (:c-type p)}
                                  (:type p) (assoc :type (:type p))))
                              ctor-params)
       :init-body       init-shell
       :methods         (-> [setup-method state-method bind-method
                             check-invariants-method
                             install-method end-method nil-slot-method]
                            (into user-methods)
                            (into obs-methods)
                            (into txn-methods)
                            (into stream-source-mths)
                            (into slot-setter-methods))})))

(defn- main-atom-body [main-node ctx]
  ;; Audit F50: spec §1.11 does not privilege the phase name `running`
  ;; — `def main` is the entry point by naming convention, and its
  ;; initial transition may target any phase name. For the plain-main
  ;; path (no other atoms, no message txns) the target name is
  ;; effectively unused: this path emits the transition body inline
  ;; into C `main()` with no phase-state machinery. Accept any
  ;; initial transition (source implicit — the `-> X` form) rather
  ;; than requiring target == "running".
  (let [transitions (resolve/body-transitions (:body main-node))
        initial-txn (first (filter #(= :implicit (get-in % [:source :kind]))
                                   transitions))]
    (when-not initial-txn
      (fail-user! "`def main` must have an initial transition (e.g. `-> running`)"
                 main-node))
    (lower-transition-body (:body initial-txn) ctx)))

(defn- main-def-atom? [node]
  (and (= :def-atom (:node node)) (= "main" (:name node))))

;; M1c — `lower-enum` moved to cxc.lower.enum.
(defn- infer-observables-in-record-env
  "F67 L4a — mirror of `infer-observables-in-atom-env` for records.
   With record-env built (fields resolved), infer each observable's
   return type. Populates `:observables-typed` and `:observable-index`
   on each record-env entry so call-site dispatch
   (`lower-method-call`) can look up an observable's return type by
   name without recomputing.

   Bare field references get rewritten to `self.<field>` before
   inference so the type walker resolves them as record-field access
   (record-method convention; see `lower-record-observable-fn`).

   2026-09-18 — `defer?` (default true) tolerates container-method-not-
   yet-registered failures on the first pass; the post-container-synth
   re-inference pass drives it false to surface any surviving failure."
  ([record-env atom-env enum-env]
   (infer-observables-in-record-env record-env atom-env enum-env true))
  ([record-env atom-env enum-env defer?]
  (reduce-kv
   (fn [env rec-name info]
     (let [self-fields (into {} (map (juxt :name identity) (:fields info)))
           field-names (set (map :name (:fields info)))
           bare-ctx    {:record-env record-env
                        :atom-env   atom-env
                        :enum-env   enum-env}
           typed (mapv (fn [o]
                         (let [param-locals (envelope-lifted-param-locals
                                             (:params o) bare-ctx)
                               param-names (set (map :name (:params o)))
                               rewritten (rewrite-self-field-refs
                                          (:expr o) field-names param-names)
                               ctx (assoc bare-ctx
                                          :locals (assoc param-locals
                                                         "self" {:record rec-name})
                                          :self-fields self-fields)
                               declared-tk (declared-return-tk (:return-type o)
                                                               bare-ctx)
                               already-tk (:type-kw o)
                               tk  (or already-tk
                                       declared-tk
                                       (try-infer-observation-body
                                        rewritten ctx defer?))]
                           (assoc o :type-kw tk
                                  :c-type  (when tk (type-kw->c-type tk o)))))
                       (or (:observables info) []))]
       (assoc env rec-name
              (assoc info
                     :observables-typed typed
                     :observable-index  (into {} (map (juxt :name identity) typed))))))
   record-env record-env)))

(defn- infer-observables-in-atom-env
  "Second pass: with the atom-env already built (so cross-atom types
   resolve), infer each observable's return type in a ctx where the
   atom's own data-fields are self-fields. Observables are typed in
   declaration order so a later observable may reference earlier ones.
   Populates :observables-typed and :observable-index on each entry.

   F67 L2: parametric observables carry `:params` — each param's name
   becomes a local (its type-kw resolved from the param TypeRef) during
   inference of the body expression. Args shadow self-field names if
   they collide (transient scope; consistent with method-param
   behavior).

   2026-09-18 — `defer?` (default true) tolerates container-method-not-
   yet-registered failures on the first pass; the post-container-synth
   re-inference call passes `defer? false` so any surviving failure
   propagates. Observations that defer keep :type-kw nil until the
   second pass fills them in.

   `ctx` is `{:record-env :enum-env}` — the shared non-atom-env bundle
   threaded through the finalize-atom-env-inference chain."
  ([atom-env ctx]
   (infer-observables-in-atom-env atom-env ctx true))
  ([atom-env {:keys [record-env enum-env]} defer?]
  (reduce-kv
   (fn [env atom-name info]
     ;; 2026-09-18 — skip synthesized container entries. Their observables
     ;; (`count`) live in :observables-typed / :observable-index only,
     ;; not :observables — running the standard reduce over the empty
     ;; :observables would wipe both indexes. Container synth is the
     ;; source of truth for these.
     (if (contains? #{:list-container :map-container :set-container
                      :seq-container}
                    (:kind info))
       env
       (let [self-fields (into {} (map (juxt :name identity) (:fields info)))
           ;; 2026-09-24 — before typing this atom's observables,
           ;; strip any stale `:observables-typed` / `:observable-index`
           ;; entries so a pass 1 → pass 2 re-run rebuilds cleanly
           ;; (the accumulator below is initialised from :fields, not
           ;; from the previous pass's obs index).
           atom-env0 (assoc-in atom-env [atom-name :observable-index] {})
           {:keys [typed]}
           (reduce (fn [{:keys [typed known atom-env-in]} o]
                     (let [bare-ctx {:record-env record-env
                                     :atom-env   atom-env-in
                                     :enum-env   enum-env}
                           param-locals (envelope-lifted-param-locals
                                         (:params o) bare-ctx)
                           ctx    (assoc bare-ctx
                                         :locals (assoc param-locals
                                                        "self" {:atom atom-name})
                                         :self-fields known)
                           declared-tk (declared-return-tk (:return-type o)
                                                           bare-ctx)
                           ;; 2026-09-18 — first pass defers container-
                           ;; method-lookup failures so observation bodies
                           ;; like `top(s: T) :- hand.at(0) ?? s` type-
                           ;; check on the post-container-synth re-pass
                           ;; instead of hard-failing here.
                           already-tk (:type-kw o)
                           tk     (or already-tk
                                      declared-tk
                                      (try-infer-observation-body
                                       (:expr o) ctx defer?))
                           typed' (assoc o :type-kw tk
                                         :c-type   (when tk
                                                     (type-kw->c-type tk o)))]
                       {:typed (conj typed typed')
                        :known (assoc known (:name o) typed')
                        ;; 2026-09-24 — thread the just-typed obs into
                        ;; the atom's `:observable-index` so the NEXT
                        ;; obs body's `self.obs(args)` call resolves via
                        ;; `infer-method-call-type`'s atom-env lookup.
                        ;; The identifier-lookup path already sees it
                        ;; through `:self-fields` above; the method-
                        ;; call path needs the atom-env update.
                        ;;
                        ;; Only install when `:type-kw` is non-nil.
                        ;; A pass 1 defer (container-method-not-yet-
                        ;; registered) leaves `tk` nil; installing that
                        ;; would leak the nil into a later obs body's
                        ;; `.field` access and hit the non-aggregate
                        ;; failure. Leaving it out means the follow-on
                        ;; obs also defers via the same predicate.
                        :atom-env-in
                        (if tk
                          (assoc-in atom-env-in
                                    [atom-name :observable-index (:name o)]
                                    typed')
                          atom-env-in)}))
                   {:typed [] :known self-fields :atom-env-in atom-env0}
                   (:observables info))]
       (assoc env atom-name
              (assoc info
                     :observables-typed typed
                     :observable-index  (into {} (map (juxt :name identity) typed)))))))
   atom-env atom-env)))

;; M1c — names-mentioned-in + reachable-prelude-atoms moved to
;; cxc.lower.tree-shake.

;; M1c — synthesize-list-container-class moved to
;; cxc.lower.list-container.

;; M1c — Layer 6 Steps 8-9 Map/Set container class synthesis
;; (synthesize-map-container-class, synthesize-set-container-class)
;; moved to cxc.lower.map-set-containers.


(defn- finalize-atom-env-inference
  "M6 — collapses the linear post-shake atom-env pipeline into one
   named step so downstream readers don't have to track three
   consecutive `atom-env (…)` rebindings.

   Runs in order (each stage depends on the previous):
     1. `infer-observables-in-atom-env` — types every `name :-
        expr` observable body against the current envs.
     2. `infer-streams-in-atom-env`     — types `name :> …` fanouts;
        depends on observable inference so an observable-of-
        stream chain has the intermediate type.
     3. `augment-atom-env-with-companions` — for each subscribed
        stream, drops a per-companion stream-index entry so per-
        stream synthesis (ivar/hashtable/emit/subscribe) picks
        it up.

   `record-env` must already have its observables inferred at the
   call site — this stage's `atom-env` consumers reach into
   `record-env`'s method/observable indexes."
  [atom-env record-env enum-env]
  (let [ctx {:record-env record-env :enum-env enum-env}]
    (-> atom-env
        (infer-observables-in-atom-env ctx)
        (infer-streams-in-atom-env ctx)
        (augment-atom-env-with-companions ctx))))

(defn- program-uses-range?
  "hickey-cycle-298 — true when `top-nodes` contains at least one
   `range(start:, end:)` ident-call. Used by `synthesize-container-
   entries` to force `_Cxc_ListOfInt` live even when no field
   declaration carries `List of Int` (the intrinsic produces the
   list purely at an expression site)."
  [top-nodes]
  (let [found (volatile! false)]
    (walk/postwalk
      (fn [x]
        (when (and (not @found)
                   (map? x)
                   (= :call (:node x))
                   (= :ident (get-in x [:callee :node]))
                   (= "range" (get-in x [:callee :name])))
          (vreset! found true))
        x)
      top-nodes)
    @found))

(defn- synthesize-container-entries
  "M6 — collapses the L5/L6 container-synthesis pipeline. Scans
   the current atom-env AND record-env AND enum-env for `List/Map/
   Set of T` instantiations and merges the synthesized container
   entries in. Order matters only in that later scans see prior
   additions — but List/Map/Set registrations are keyed by mangled
   container class name (which is a deterministic function of the
   element type) so re-scanning an already-synthesized entry is a
   no-op merge.

   Runs after inference so observables typed as `List/Map/Set of T`
   also participate. Records participate 2026-09-12 — previously
   only atom fields triggered synth, leaving `Record { xs: List of
   Item }` with an undeclared `_Cxc_ListOfItem` at C level. Enum
   payloads participate 2026-10-04 (chapter 9 sub-case 2) — now
   `enum E { case nt(fields: List of NamedField) }` registers
   `_Cxc_ListOfNamedField` the same way record fields do.

   hickey-cycle-298 — `uses-range?` flag forwards the source-AST
   `range(...)` presence check into the list-instantiations
   collector so `_Cxc_ListOfInt` is live even when no field or
   observable carries `List of Int`.

   hickey-cycle-307a — Seq co-synth. Direct `Seq of T` field types
   AND every Seq-supported element from the list/set instantiation
   maps materialise a `_Cxc_SeqOf<T>`. Because Seq's `.to_list()` /
   `.to_set()` dispatch to `_Cxc_ListOf<T>` / `_Cxc_SetOf<T>`, we
   force both counterpart containers into their instantiation maps
   BEFORE running list/set entries synth so the target classes
   always exist at emit time."
  [atom-env record-env enum-env & {:keys [uses-range?]}]
  (let [list-inst-raw (list-instantiations-from-atom-env
                        atom-env record-env enum-env
                        (boolean uses-range?))
        set-inst-raw  (set-instantiations-from-atom-env  atom-env record-env enum-env)
        seq-inst-direct (seq-instantiations-from-atom-env
                          atom-env record-env enum-env
                          list-inst-raw set-inst-raw)
        ;; hickey-cycle-307b (2026-11-25) — if a record flows into
        ;; the Seq instantiation set (via a `Set of Cell` / `List of
        ;; Cell` / direct `Seq of Cell` field), force-pairs will
        ;; inject `_Cxc_ListOf<Record>` into list-inst. That List
        ;; entry triggers cycle-298's `mapIntWithfn` emit which
        ;; references `_Cxc_ListOfInt *`, AND emits a `.seq()`
        ;; method on `_Cxc_ListOfInt` / `_Cxc_ListOfString`
        ;; referencing `_Cxc_SeqOfInt` / `_Cxc_SeqOfString`. All
        ;; four classes must materialise alongside the Seq-of-Record
        ;; class, so pre-expand the Seq / List instantiation sets
        ;; with Int + String before computing the force-pairs cycle.
        extra-record? (some #(contains? record-env %)
                            (keys seq-inst-direct))
        seq-inst      (cond-> seq-inst-direct
                        extra-record?
                        (assoc "Int"    "_Cxc_SeqOfInt"
                               "String" "_Cxc_SeqOfString"))
        force-pairs   (fn [prefix inst]
                        (reduce (fn [acc [elem _]]
                                  (assoc acc elem (str prefix elem)))
                                inst
                                seq-inst))
        list-inst     (cond-> (force-pairs "_Cxc_ListOf" list-inst-raw)
                        extra-record?
                        (assoc "Int"    "_Cxc_ListOfInt"
                               "String" "_Cxc_ListOfString"))
        set-inst      (force-pairs "_Cxc_SetOf"  set-inst-raw)
        ae1 (merge atom-env (synthesize-list-container-entries
                              list-inst
                              atom-env
                              record-env
                              enum-env))
        ae2 (merge ae1     (synthesize-map-container-entries
                              (map-instantiations-from-atom-env ae1 record-env enum-env)))
        ae3 (merge ae2     (synthesize-set-container-entries set-inst record-env))
        ae4 (merge ae3     (synthesize-seq-container-entries seq-inst))]
    ae4))

(defn lower
  "Take parsed top-level nodes and produce an ObjC/C program AST.

   `opts` (optional):
     :default-runtime-shape — fallback runtime-shape when no
                              `def-plugin` sets `runtime_shape:`.
                              Defaults to :dispatch-main so single-
                              arg callers see the pre-S5a behavior.
                              build.clj passes the target spec's
                              `:default-runtime-shape` here so iOS
                              builds default to :uikit and macOS
                              builds default to :dispatch-main."
  ([top-nodes] (lower top-nodes {}))
  ([top-nodes {:keys [default-runtime-shape]
               :or {default-runtime-shape :dispatch-main}}]
  ;; F56 L2+L3 — bind `*decl->module*` so every `->c-safe` call site
  ;; (cxc-type->c, synth-reason-box, class-name-for-atom, ...)
  ;; consults the correct mangling table. F51 L3b(b.ii)-5d Batch 5+6
  ;; retired the parallel `*module-map*` ambient; module-map is now a
  ;; local threaded through builders + carried on ctx maps.
  ;;
  ;; F51 L3b(b.ii)-5d Batch 7 — idempotent enrichment for callers
  ;; that bypass build.clj's `resolve-references` pipeline (unit
  ;; tests, REPL invocations, direct-invocation callers). No-op on
  ;; refs that already carry `:resolves-to` from upstream; single-
  ;; file callers with all-in-`:main` decls resolve against
  ;; own-decls[:main] + prelude-provenance.
  (let [top-nodes  (resolve/ensure-references-enriched top-nodes)
        d->m (env/attribute-modules-to-decls top-nodes)
        module-map (env/module-map-from-attribution d->m)]
   (binding [mangle/*decl->module* d->m]
   (let [;; Prototype A (2026-09-26, runtime-shape landing) — pull the
        ;; `:runtime-shape` off every `def-plugin` in the program BEFORE
        ;; filtering def-plugin nodes out. Same-file plugin+main
        ;; declaration is the prototype-A shape; cross-file propagation
        ;; via `compile-directory-to-file`'s multi-module scan works
        ;; because every module's def-plugin shows up in `top-nodes`
        ;; here.
        ;;
        ;; 2026-09-28 — multi-plugin conflict detection. Multiple
        ;; imported plugins may each declare `runtime_shape`. The rule
        ;; is "at most one non-default runtime_shape per program"; two
        ;; plugins declaring different non-default shapes is a
        ;; compile-time error (the pre-2026-09-28 code silently took
        ;; the first hit — the exact failure mode the design doc
        ;; claimed the manifest approach protected against).
        plugin-runtime-shape
        (fn [n]
          (some (fn [f]
                  (when (and (= "runtime_shape" (:name f))
                             (:default f))
                    (let [d (:default f)]
                      (when (and (= :dot (:node d))
                                 (= "RuntimeShape"
                                    (get-in d [:target :name])))
                        (keyword
                          (clojure.string/replace
                            (:field d) \_ \-))))))
                (:fields n)))
        plugin-declared-name
        (fn [n]
          (some (fn [f]
                  (when (and (= "name" (:name f))
                             (= :lit-string (get-in f [:default :node])))
                    (get-in f [:default :value])))
                (:fields n)))
        plugin-shapes    (->> top-nodes
                              (filter #(= :def-plugin (:node %)))
                              (keep (fn [n]
                                      (when-let [s (plugin-runtime-shape n)]
                                        {:name  (plugin-declared-name n)
                                         :shape s}))))
        non-default      (filter #(not= :dispatch-main (:shape %))
                                 plugin-shapes)
        distinct-shapes  (distinct (map :shape non-default))
        _                (when (> (count distinct-shapes) 1)
                           (fail-compile!
                            :cxc-runtime-shape-conflict
                            (str "conflicting `runtime_shape` declarations "
                                 "across plugins: "
                                 (clojure.string/join
                                   ", "
                                   (map (fn [p]
                                          (str (or (:name p) "<unnamed>")
                                               " → RuntimeShape."
                                               (clojure.string/replace
                                                 (name (:shape p))
                                                 \- \_)))
                                        non-default))
                                 ". At most one non-default runtime_shape "
                                 "is allowed per program; each shape owns "
                                 "the main thread differently and they can "
                                 "not coexist. See design/runtime-shape.md.")
                            nil
                            {:plugins non-default}))
        runtime-shape    (or (first distinct-shapes)
                             default-runtime-shape)
        ;; CB-3 — hold the plugin-inclusive top-nodes before the
        ;; `:def-plugin` strip below. callback-shims needs the
        ;; manifest; the rest of lower treats manifests as compile-
        ;; time-only metadata.
        plugin-top-nodes  top-nodes
        ;; B8 (2026-09-02) — `:def-plugin` markers are compile-time-only
        ;; metadata consumed by cxc.plugin-manifest (B3-B7). Filter them
        ;; before lowering so no emit rule needs to know about them.
        top-nodes         (->> top-nodes
                               (remove #(= :def-plugin (:node %)))
                               vec)
        main-atom  (first (filter main-def-atom? top-nodes))
        _          (when-not main-atom
                     (fail-compile!
                      :cxc-no-def-main
                      "no `def main` entry point found at top level"
                      nil))
        ;; L5 — signature-only defs are registered in the protocol-env;
        ;; conformance validation, dispatch, default inheritance, and
        ;; witness semantics remain unchanged. Other
        ;; kinds (`regular`/`record`/`enum`/`section` via `class`) still
        ;; fail-nyi until L4 opens up extension composition.
        _          (when-let [c (first (filter #(and (= :class (:node %))
                                                     (not= :protocol (:kind %)))
                                                top-nodes))]
                     (fail-nyi! (str "`" (name (:kind c)) " " (:name c) "`: "
                                     "F9 L2 lands `kind: protocol` only; "
                                     "regular/record/enum classes via "
                                     "`class`/`metadata: kind:` land with "
                                     "F9 L4 (single-module composition). "
                                     "See plans/g3-structural-canonical/f9-class-protocol-extension.md.")
                                c))
        protocol-env (build-protocol-env top-nodes)
        ;; F31/F35 L3 — walk the |> send graph and warn on cross-atom
        ;; cycles. Best-effort compile-time detection; spec §1.11 line
        ;; 1523 keeps cycle-avoidance on the user. No runtime scaffolding
        ;; today — under Layer 4 single-main-queue a |> cycle recurses
        ;; until stack overflow (distinct failure mode). Under future
        ;; F32 concurrent queues the emitted `dispatch_sync` would
        ;; deadlock. Warning surfaces both cases before they fire.
        _          (-> top-nodes sync-send-edges warn-sync-send-cycles!)
        enum-env   (build-enum-env top-nodes)
        atom-env   (build-atom-env top-nodes enum-env module-map)
        ;; Layer 5c Step 8: seed CxcStream as a runtime-provided atom
        ;; entry so type-refs like `Stream` (mangled to `CxcStream`)
        ;; resolve during cxc-type->c. Class synthesis skips it because
        ;; it's not in top-nodes; the runtime definition ships in
        ;; cxc.emit/cxc-runtime-helpers.
        atom-env   (assoc atom-env "CxcStream"
                          (merge container-entry-defaults
                                 {:kind :runtime-provided}))
        ;; Prelude tree-shaking: only keep prelude atoms that the
        ;; user program actually references. Prevents compiler errors
        ;; from fanout bodies that message subscriber-side selectors
        ;; on classes no user atom declares. The `def Clock: ...`
        ;; node itself is filtered out before scanning so it doesn't
        ;; count as a self-reference.
        non-prelude-nodes (remove #(and (= :def-atom (:node %))
                                        (contains? prelude/atom-names (:name %)))
                                  top-nodes)
        prelude-atom-nodes (filter #(and (= :def-atom (:node %))
                                         (contains? prelude/atom-names (:name %)))
                                   top-nodes)
        atom-env   (let [kept-prelude (reachable-prelude-atoms
                                       non-prelude-nodes prelude/atom-names
                                       prelude-atom-nodes)]
                     (into {} (filter (fn [[k _]]
                                        (or (not (contains? prelude/atom-names k))
                                            (contains? kept-prelude k)))
                                      atom-env)))
        record-env (build-record-env top-nodes atom-env enum-env module-map)
        ;; F38 — reject records that hold a raw agent-typed field.
        ;; Runs after atom-env is finalized (post-container-synthesis)
        ;; so `user-declared-atom?` can exclude the synthesized
        ;; List/Map/Set container classes, and before record-env is
        ;; used for observable inference / struct emission.
        _          (validate-no-agent-fields-in-records! record-env atom-env)
        record-env (infer-observables-in-record-env record-env atom-env enum-env)
        ;; M6 — three consecutive atom-env rebindings (observables,
        ;; streams, companions) collapsed into one named step. See
        ;; `finalize-atom-env-inference` above for the internal order.
        atom-env   (finalize-atom-env-inference atom-env record-env enum-env)
        ;; M4 — infer-protocol-defaults now takes a full base ctx, so
        ;; the F51 unified symbol table + F15 shape env must be built
        ;; before this call. Both are pure functions of `top-nodes`
        ;; so lifting them here is a no-op on downstream ordering;
        ;; the tail-end `:named-tuple-env` walk on the LOWERED AST
        ;; (below) is unchanged.
        symbol-table    (resolve/build-symbol-table top-nodes)
        _               (resolve/verify-parity!
                          symbol-table
                          ;; Trim atom-env of runtime-provided + synthesized
                          ;; container entries — those aren't in top-nodes
                          ;; (they're added by the passes above) and so
                          ;; can't appear in the symbol table by design.
                          {:record-env record-env
                           :atom-env   (into {}
                                             (remove (fn [[_ v]]
                                                       (env/synthesized-atom-kind?
                                                         (:kind v)))
                                                     atom-env))
                           :enum-env   enum-env})
        ctx-nt-shapes   (named-tuple/collect-shapes top-nodes)
        ;; F67 L4b — infer return types on protocol helper defaults
        ;; (observables with no matching signature) so downstream
        ;; C emission has a concrete return type when the default gets
        ;; inherited into a conforming class.
        protocol-env (infer-protocol-defaults protocol-env
                                              (mk-ctx {:record-env      record-env
                                                       :atom-env        atom-env
                                                       :enum-env        enum-env
                                                       :symbol-table    symbol-table
                                                       :decl->module    d->m
                                                       :module-map      module-map
                                                       :named-tuple-env ctx-nt-shapes}))
        ;; M6 — L5 Step 3 (List) + L6 Step 8 (Map) + L6 Step 9 (Set)
        ;; instantiation-scan pipeline collapsed into one call. See
        ;; `synthesize-container-entries` above.
        atom-env   (synthesize-container-entries
                    atom-env record-env enum-env
                    :uses-range? (program-uses-range? top-nodes))
        ;; 2026-09-18 — re-run observation inference now that synthesized
        ;; container atoms (`_Cxc_ListOfCard.at/count/filter`, Map/Set)
        ;; are registered in atom-env. Both atom-side and record-side
        ;; first passes defer container-method-lookup failures; these
        ;; passes finish typing them, with defer=false so any surviving
        ;; failure surfaces (real user error, not just a pass-ordering
        ;; artifact). Records also participate — an observation body
        ;; can call `.at`/`.count`/`.filter` on a record's container
        ;; field just as an atom body can.
        record-env (infer-observables-in-record-env record-env atom-env enum-env false)
        bare-ctx   {:record-env record-env :enum-env enum-env}
        atom-env   (infer-observables-in-atom-env atom-env bare-ctx false)
        ;; 2026-09-20 — re-run stream-payload inference AFTER the
        ;; post-container-synth observable re-run. The earlier
        ;; `finalize-atom-env-inference` call above types streams
        ;; before observations depending on container methods are
        ;; typed, so a `:> foo(x: self.top_hand(sentinel))` where
        ;; `top_hand :- hand.at(0) ?? sentinel` would hit an
        ;; "unrepresentable observable type nil" NYI because the
        ;; observable's `:type-kw` was still `nil` at first-pass
        ;; stream inference. Re-running once observables are fully
        ;; typed resolves the arg's type-kw + c-type properly, and
        ;; the broadcast-emit callsite compiles. Companion augmentation
        ;; also re-runs to layer companion streams back on top of the
        ;; freshly rebuilt payload index (finalize wiped anything that
        ;; wasn't in its first pass).
        atom-env   (infer-streams-in-atom-env atom-env bare-ctx)
        atom-env   (augment-atom-env-with-companions atom-env bare-ctx)
        ;; F9 L3 — collect extension blocks and validate targets against
        ;; the full symbol table. Composition (merging methods,
        ;; applying `replace`, running §3.3.2 rules 1-7) is L4.
        extension-env (build-extension-env top-nodes record-env atom-env
                                           protocol-env)
        ;; F9 L4 — compose each target's own method table with its
        ;; visible extensions, emit shadowing / replace-without-target
        ;; warnings, and rebuild record-env / atom-env with the
        ;; post-composition tables. Downstream lookups transparently
        ;; see the composed table (no API change).
        record-env (compose-record-env-with-extensions record-env extension-env)
        atom-env   (compose-atom-env-with-extensions   atom-env   extension-env)
        ;; F67 L4 — re-run observable inference on the post-compose record
        ;; env so extension-added observables get typed and land in
        ;; `:observable-index` for call-site dispatch.
        record-env (infer-observables-in-record-env record-env atom-env enum-env)
        ;; F9 L5 — validate explicit `:conforms` declarations against
        ;; the composed method tables. Missing methods, signature
        ;; mismatches, and unknown protocols all fail-compile with
        ;; §3.4.5-pointer diagnostics. Effect-set matching is deferred
        ;; until effects are first-class.
        _          (validate-explicit-conformances! record-env atom-env
                                                    protocol-env)
        ;; F9 L6 — fold protocol defaults into each explicitly-
        ;; conforming class's composed method table. Diamond ambiguity
        ;; (multi-protocol default conflict without an override) fires
        ;; here. Structural-conformance-based default inheritance is
        ;; L6b (per-lookup detection). Runs after L5 so we know every
        ;; :conforms target resolves.
        record-env (inherit-defaults-into-env record-env protocol-env)
        atom-env   (inherit-defaults-into-env atom-env   protocol-env)
        ;; F51 L3b(b.ii)-2 — attribute each user declaration to its
        ;; module (walked at the top of `lower` from raw top-nodes as
        ;; `d->m` / `module-map` above; also `*decl->module*` for F56
        ;; C-id mangling). Reuse the local instead of recomputing.
        ctx        (mk-ctx {:record-env      record-env
                            :atom-env        atom-env
                            :enum-env        enum-env
                            :symbol-table    symbol-table
                            :decl->module    d->m
                            :module-map      module-map
                            :named-tuple-env ctx-nt-shapes
                            :top-nodes       plugin-top-nodes})
        records    (filter #(= :record (:node %)) top-nodes)
        enums      (filter #(= :enum   (:node %)) top-nodes)
        c-enums    (mapv #(lower-enum % ctx) enums)
        ;; F39 L5b-ii-a — collect + synthesize Optional-boxed value-type
        ;; typedefs. Under L5b-ii-a `collect-optional-types` returns the
        ;; empty set unconditionally (dead code); the pipeline is in
        ;; place so L5b-ii-b's flip is a single change to the collection
        ;; function. Optional typedefs precede record structs so their
        ;; `.value` field type is always in scope when a record contains
        ;; a bare-value-typed field lowered as `_Cxc_Optional_<T>`.
        optional-types (collect-optional-types ctx)
        ;; F39 L5b-ii-c — Optional typedefs whose inner is a record
        ;; must appear AFTER that record's struct definition (C requires
        ;; complete-type for a struct field). Split the set: primitive/
        ;; enum-inner typedefs precede records (they don't reference
        ;; record types); record-inner typedefs are emitted per-record
        ;; immediately after the record's own struct definition. This
        ;; assumes records don't cycle by name (spec §3.4 — value-type
        ;; records are trees).
        record-name-set (into #{} (map :name) records)
        ;; T1 — hoist :or defaults so downstream reads don't have to
        ;; re-defend against a missing group. group-by omits the key
        ;; entirely when nothing lands in that bucket.
        {rec-inner-opts true prim-inner-opts false
         :or {rec-inner-opts [] prim-inner-opts []}}
        (group-by #(contains? record-name-set %) optional-types)
        prim-inner-structs (synth-optional-typedefs prim-inner-opts ctx)
        rec-inner-set      (into #{} rec-inner-opts)
        ;; Emit each record struct followed by its own Optional-typedef
        ;; (when present in the set), so a downstream record whose field
        ;; is `_Cxc_Optional_<PrevRec>` sees the typedef declared.
        record-blocks
        (mapv (fn [r]
                (let [rec-name    (:name r)
                      rec-info    (env/env-lookup ctx :record-env rec-name)
                      rec-struct  (lower-record-struct r ctx)
                      opt-struct  (when (contains? rec-inner-set rec-name)
                                    (synth-optional-typedef rec-name ctx))
                      ;; F37 L6 — DecodeOutcome typedef must follow the
                      ;; record's own struct (references <R> by value).
                      ;; Only emitted for primitive-field-eligible records;
                      ;; skipped for records that need String / nested /
                      ;; Optional / enum decoding (follow-on sub-landings).
                      decode-struct (when (and rec-info
                                               (record-eligible-for-from-bytes-synthesis?
                                                rec-info record-env enum-env))
                                      (synthesize-decode-outcome-struct rec-name))]
                  (cond-> [rec-struct]
                    opt-struct    (conj opt-struct)
                    decode-struct (conj decode-struct))))
              records)
        structs    (into (vec prim-inner-structs)
                         (mapcat identity record-blocks))
        ;; Track A/2.a (2026-08-26) — reason-box wrapper class per
        ;; user record. Compiled unconditionally today; later tree-
        ;; shaking can restrict to records referenced by `|: as T`
        ;; (companion reason-types) or by receiver-side `<:` arms.
        ;;
        ;; Track A/6 (2026-08-26) — always synthesize the Uncaught
        ;; box + struct even when the top-nodes don't carry the
        ;; prelude record definition (e.g. bare test-driver calls
        ;; that skip prelude prepending). The L12c end-catch-wrap
        ;; references `_Cxc_R__Cxc_Uncaught` unconditionally on
        ;; non-typed catches; guaranteeing the class exists here
        ;; keeps that reference well-defined without coupling lower
        ;; to the caller's prelude-prepending discipline.
        has-uncaught? (some #(= "Uncaught" (:name %)) records)
        uncaught-struct-node
        (when-not has-uncaught?
          {:node   :c-struct
           :name   "_Cxc_Uncaught"
           :fields [{:name "msg" :c-type "NSString *"}]})
        structs    (cond-> structs
                     uncaught-struct-node (conj uncaught-struct-node))
        reason-boxes (cond-> (mapv synth-reason-box records)
                       (not has-uncaught?)
                       (conj {:node          :reason-box
                              :name          (reason-box-name "_Cxc_Uncaught")
                              :struct-c-type "_Cxc_Uncaught"}))
        functions  (-> (record-method-functions ctx)
                       ;; F67 L4a — record observables (Proposal G
                       ;; class-body collapse: pure-data readers land
                       ;; here as C functions of self).
                       (into (record-observable-functions ctx))
                       ;; F37 — synthesized equals + hash per record
                       (into (synthesized-record-functions ctx)))
        ;; main-as-atom kicks in whenever the atom-env contains main
        ;; (build-atom-env puts it in iff other atoms exist).
        main-as-atom?  (contains? atom-env "main")
        ;; F50 — validate main's ctor-params for auto-provisioning.
        ;; Every ctor-param's type must resolve to an atom in atom-env
        ;; so the compiler can synthesize `[[T alloc] init]` (or
        ;; `initWith...:` with T's own declared defaults) at main
        ;; construction. Non-atom-typed params fail-compile with a
        ;; §1.13 pointer at capability provisioning. Actual construction
        ;; wiring lives in the `main-body` builder below via
        ;; `lower-atom-ctor`.
        _              (when main-as-atom?
                         (doseq [p (get-in atom-env ["main" :ctor-params])
                                 :let [ty-name   (:cxc-ty p)
                                       atom-info (env/env-lookup ctx :atom-env ty-name)
                                       ;; L-panic-cap (2026-08-26) —
                                       ;; phantom capability atoms have
                                       ;; no atom-env entry (no runtime
                                       ;; state); skip provisioning
                                       ;; validation for them.
                                       phantom?  (phantom-atom-name? ty-name)]]
                           (when-not (or atom-info phantom?)
                             (fail-compile!
                              :cxc-f50-non-atom-main-param
                              (str "def main param `" (:name p) ": " ty-name
                                   "` — every ctor-param on `main` must "
                                   "resolve to an atom (capability) so the "
                                   "compiler can auto-provision it at "
                                   "startup. Non-atom types have no "
                                   "provisioning story. See spec §1.13.")
                              p))))
        ;; Split atom-env into real atoms (get lower-atom) and
        ;; container synth-classes (get their own generator). Container
        ;; entries carry `:kind :list-container` and skip the queue /
        ;; phase / transition machinery lower-atom assumes.
        real-atom-names       (remove #(env/synthesized-atom-kind?
                                          (:kind (env/env-lookup ctx :atom-env %)))
                                      (keys atom-env))
        container-atom-names  (filter #(= :list-container
                                          (:kind (env/env-lookup ctx :atom-env %)))
                                      (keys atom-env))
        map-container-names   (filter #(= :map-container
                                          (:kind (env/env-lookup ctx :atom-env %)))
                                      (keys atom-env))
        set-container-names   (filter #(= :set-container
                                          (:kind (env/env-lookup ctx :atom-env %)))
                                      (keys atom-env))
        ;; hickey-cycle-307a — Seq containers surface at the same
        ;; emit split as list/map/set; each name maps 1:1 to one
        ;; synthesized `:objc-class` node emitted below.
        seq-container-names   (filter #(= :seq-container
                                          (:kind (env/env-lookup ctx :atom-env %)))
                                      (keys atom-env))
        real-atom-classes     (mapv (fn [nm]
                                      (lower-atom nm ctx :is-main? (= "main" nm)))
                                    real-atom-names)
        list-container-classes (mapv (fn [nm]
                                       (let [entry     (env/env-lookup ctx :atom-env nm)
                                             elem      (:element-type entry)
                                             is-rec?   (contains? (:record-env ctx) elem)
                                             is-atom?  (contains? atom-env elem)
                                             is-enum?  (contains? (:enum-env ctx) elem)
                                             ;; hickey-cycle-307b — POD eligibility
                                             ;; mirrors Set via `set-supported?`;
                                             ;; drives the `.seq()` method gate so
                                             ;; non-POD records (String / nested
                                             ;; record fields) stay off the Seq
                                             ;; co-synth path.
                                             is-pod?   (and is-rec?
                                                            (map-set-containers/set-supported?
                                                             elem (:record-env ctx)))
                                             rec-fields (when is-rec?
                                                          (mapv (fn [f]
                                                                  {:name (:name f)
                                                                   :c-type (:c-type f)})
                                                                (:fields (get (:record-env ctx) elem))))]
                                         (synthesize-list-container-class
                                          nm
                                          elem
                                          :fanin-streams   (:stream-order entry)
                                          :fanin-payloads  (:stream-payload-index entry)
                                          :is-record?      is-rec?
                                          :is-pod-record?  is-pod?
                                          :is-atom?        is-atom?
                                          :is-enum?        is-enum?
                                          :record-fields   rec-fields)))
                                     container-atom-names)
        map-container-classes (mapv (fn [nm]
                                      (let [entry (env/env-lookup ctx :atom-env nm)]
                                        (synthesize-map-container-class
                                         nm
                                         (:key-type entry)
                                         (:val-type entry)
                                         record-env)))
                                    map-container-names)
        set-container-classes (mapv (fn [nm]
                                      (let [entry (env/env-lookup ctx :atom-env nm)]
                                        (synthesize-set-container-class
                                         nm
                                         (:element-type entry)
                                         record-env)))
                                    set-container-names)
        ;; hickey-cycle-307a — Seq class synth. Threaded with the
        ;; co-synthesized List + Set class names so `.to_list()` /
        ;; `.to_set()` on a Seq emit the correct target ctor.
        seq-container-classes (mapv (fn [nm]
                                      (let [entry (env/env-lookup ctx :atom-env nm)
                                            elem  (:element-type entry)]
                                        (synthesize-seq-container-class
                                         nm
                                         elem
                                         :record-env      record-env
                                         :list-class-name (str "_Cxc_ListOf" elem)
                                         :set-class-name  (str "_Cxc_SetOf"  elem))))
                                    seq-container-names)
        classes    (-> (vec list-container-classes)
                       (into map-container-classes)
                       (into set-container-classes)
                       (into seq-container-classes)
                       (into real-atom-classes))
        ;; F65 — String is NSString * per §3.10.5, so any program
        ;; emitting a string literal (`@"..."`) or calling `-UTF8String`
        ;; needs Foundation. Rather than scanning the whole AST for
        ;; those, we include Foundation whenever the program has
        ;; classes OR uses strings. Detecting the latter is broader
        ;; than needed — string literals appear in almost every program
        ;; except numeric-only smoke tests — so we simply always
        ;; include Foundation. The extra compile-time cost is a few
        ;; hundred ms on modern clang; correctness beats it here.
        needs-foundation? true
        needs-abort?      (boolean (some #(seq (:invariants (second %))) atom-env))
        ;; Runtime helpers (cxc_send_async / cxc_send_sync / cxc_shutdown
        ;; + CXCAtom protocol) are needed by every atom's compiler-inserted
        ;; -transitionToEnd (parent nil-slot cascade uses cxc_send_async
        ;; and casts to id<CXCAtom>). So the presence of any atom class
        ;; means we emit the runtime block.
        needs-runtime?    (boolean (seq classes))
        needs-panic?      (program-uses-panic? non-prelude-nodes)
        ;; dispatch_main() only when the program actually enqueues async
        ;; work (`:>` send). Programs whose only cross-atom talk is sync
        ;; (`|>` — direct call under Layer 4) complete synchronously in
        ;; the constructor and exit normally — no dispatch loop needed,
        ;; no `-> end` termination path required from the user.
        ;; dispatch_main() gated on ANY reachable atom (including kept
        ;; prelude atoms) doing an async send. non-prelude-nodes alone
        ;; would miss prelude-atom self-sends the user reaches into.
        ;; Reachable prelude atoms live in atom-env already (after
        ;; tree-shaking above); scan all their transitions.
        needs-dispatch-loop? (or (program-has-async-sends? non-prelude-nodes)
                                 (some (fn [[nm info]]
                                         (and (contains? prelude/atom-names nm)
                                              (program-has-async-sends?
                                               (:transitions info))))
                                       atom-env))
        ;; Only warn when main actually enters dispatch_main(). Use the
        ;; declared graph, without synthesized end machinery.
        _                 (when (and main-as-atom? needs-dispatch-loop?
                                     (= :dispatch-main runtime-shape))
                            (phase-helpers/warn-unreachable-main-end! main-atom))
        base-includes     (if needs-foundation?
                            ["<Foundation/Foundation.h>"
                             ;; Layer 5c: objc_msgSend / sel_registerName
                             ;; used by FFI builtins that need to invoke
                             ;; arbitrary receiver-side selectors (e.g.
                             ;; Clock.every's typed-payload dispatch).
                             "<objc/message.h>"
                             ;; 2h (2026-09-03) — `_NSGetArgv/_NSGetArgc`
                             ;; declarations for the `native_args_*`
                             ;; intrinsics. Darwin-only header, harmless
                             ;; to always include when we've already
                             ;; committed to Foundation (i.e. macOS).
                             "<crt_externs.h>"
                             ;; 2026-09-03 — `CC_SHA256` (backing
                             ;; `Hash.sha256_hex` and any future
                             ;; digest natives). Foundation doesn't
                             ;; transitively pull CommonCrypto in, so
                             ;; the header must be listed explicitly
                             ;; whenever Foundation is included.
                             ;; libSystem provides the implementation
                             ;; — no separate link flag needed.
                             "<CommonCrypto/CommonDigest.h>"]
                            ["<stdio.h>"])
        ;; F37 Landings 2 + 5 — synthesized `<Record>_cxc_as_bytes` /
        ;; `<Enum>_cxc_as_bytes` use OSSwapHostToBigInt16/32/64.
        ;; Declared in <libkern/OSByteOrder.h>; Foundation transitively
        ;; pulls it in on macOS SDKs today, but add the explicit
        ;; include so a non-macOS backend (F54) or a future SDK change
        ;; doesn't silently break the encode path.
        needs-byteorder?
        (boolean
         (or (some (fn [[_ info]]
                     (and (not (record-has-user-as-method? info))
                          (seq (:fields info))
                          (every? #(f37-bytes-encodable-field? % record-env)
                                  (:fields info))))
                   record-env)
             (some (fn [[_ info]]
                     (enum-eligible-for-as-bytes-synthesis? info record-env))
                   enum-env)))
        includes          (cond-> base-includes
                            needs-abort?     (conj "<stdlib.h>")
                            needs-runtime?   (conj "<stdlib.h>" "<errno.h>")
                            needs-byteorder? (conj "<libkern/OSByteOrder.h>"
                                                    "<string.h>")
                            ;; F31/F35 L2 — panic()'s inline backtrace
                            ;; pulls in execinfo.h + stdlib.h (free()).
                            needs-panic?   (conj "<stdlib.h>" "<execinfo.h>")
                            ;; Prototype A (2026-09-26, runtime-shape landing) —
                            ;; `:main-runloop` shape emits `[NSApp run]` at
                            ;; the tail of main(), which needs Cocoa (AppKit
                            ;; transitively). Foundation alone lacks NSApp.
                            (= :main-runloop runtime-shape)
                            (conj "<Cocoa/Cocoa.h>")
                            ;; `:uikit` shape emits UIApplicationMain + a
                            ;; cxc-generated CxcAppDelegate class. UIKit's
                            ;; umbrella header carries UIApplication,
                            ;; UIWindow, UIResponder, UIScreen, UIColor.
                            (= :uikit runtime-shape)
                            (conj "<UIKit/UIKit.h>"))
        ;; FL-18 (2026-09-02) — foreign-symbol-driven include
        ;; augmentation. `_NSGetArgv`/`_NSGetArgc` (std.args plugin)
        ;; live in `<crt_externs.h>`, outside cxc's default include
        ;; set. Consulted via `foreign-symbol-headers`; grows one
        ;; entry per new plugin draft that references a symbol not
        ;; covered by the base includes.
        includes          (into includes
                                (extra-includes-for-foreign-symbols top-nodes))
        ;; Dedup includes while preserving order.
        includes          (vec (distinct includes))
        main-body         (if main-as-atom?
                            ;; Bootstrap the Main atom. Stored in file-
                            ;; scope static (emit renders both the decl
                            ;; and the alloc/init) so it stays alive
                            ;; across dispatch_main() — the auto-release
                            ;; pool ends before dispatch_main starts;
                            ;; a local would deallocate at pool drain.
                            ;;
                            ;; F50 — when `def main(cap1: T1, cap2: T2, ...)`
                            ;; declares ctor-params, each capability atom is
                            ;; auto-constructed via `lower-atom-ctor` (with
                            ;; empty args, so T's own declared defaults
                            ;; apply) and passed as `initWith<name>:...`
                            ;; parts. Ctor-param types were validated as
                            ;; atoms upstream.
                            (let [main-ctor (get-in atom-env ["main" :ctor-params])]
                              [{:node :main-bootstrap
                                :class-name (class-name-for-atom "main")
                                :cap-args (when (seq main-ctor)
                                            (mapv (fn [p]
                                                    (let [;; F51 b.ii-5d Batch 3 — synthesize the
                                                          ;; ctor-callee reference from the
                                                          ;; preserved raw parsed :type node so
                                                          ;; the resolver's `:resolves-to` hint
                                                          ;; carries through auto-provisioning.
                                                          ;; The base :name lives on :type when
                                                          ;; unwrapped, and on :inner :name when
                                                          ;; :type-nullable/-nonnil wraps it.
                                                          t     (:type p)
                                                          inner (if (contains?
                                                                     #{:type-nullable :type-nonnil}
                                                                     (:node t))
                                                                  (:inner t)
                                                                  t)
                                                          ref-node {:node        :ident
                                                                    :name        (:cxc-ty p)
                                                                    :resolves-to (:resolves-to
                                                                                  inner)}]
                                                      {:name     (:name p)
                                                       :cap-init (lower-atom-ctor
                                                                  ref-node [] ctx)}))
                                                  main-ctor))}])
                            (main-atom-body main-atom ctx))
        ;; F15 L2.c.iii.c.ε.α — shared collect-shapes computation so
        ;; the typedef emit + the :named-tuple-env consumer read
        ;; from the same source of truth. Walks the LOWERED AST
        ;; (structs/classes/functions); ε.β.β (2026-08-24) added a
        ;; separate raw-AST walk earlier (`ctx-nt-shapes`) for the
        ;; lowering-phase ctx.
        nt-shapes             (named-tuple/collect-shapes
                               {:structs   structs
                                :classes   classes
                                :functions functions})]
    {:node                :objc-program
     :includes            includes
     ;; 2026-09-28 — extern decls for non-system foreign symbols so
     ;; the emitted .m compiles without `-Wno-implicit-function-declaration`.
     :foreign-externs     (collect-foreign-externs top-nodes)
     ;; CB-3 — callback-shim block (singleton + extern + static shim),
     ;; one C-source fragment per plugin callback entry. Uses the pre-
     ;; strip view because the manifest is removed from `top-nodes` above.
     :callback-shims      (callback-shims/collect plugin-top-nodes)
     :needs-runtime?      needs-runtime?
     :needs-dispatch-loop? needs-dispatch-loop?
     :runtime-shape       runtime-shape
     :enums               c-enums
     :structs             structs
     ;; Track A/2.a (2026-08-26) — reason-box wrapper classes, one per
     ;; user record. Emit slots them after `:structs` and before any
     ;; class @interface that might reference them (see emit/emit).
     :reason-boxes        reason-boxes
     :functions           functions
     :classes             classes
     ;; F15 L2.c.iii.b — named-tuple typedef block populated by walking
     ;; the LOWERED program AST via `collect-shapes`. Today every
     ;; `:type-named-tuple` node in a source program crashes lower with
     ;; a fail-nyi (no lowering rule handles it), so lowered ASTs never
     ;; contain named-tuple type nodes and this collection is always
     ;; empty. When L2.c.iii.c teaches lower to preserve named-tuple
     ;; type info in the lowered AST, this call surfaces the shapes
     ;; automatically and the emit hook (L2.c.iii.a) renders them into
     ;; the .m file. Zero-cost forward-compat wiring per the storage-
     ;; flip discipline (fan-out sites as guarded dead code before the
     ;; flip).
     :named-tuple-typedefs (named-tuple/emit-typedefs nt-shapes primitive-c-type)
     ;; F15 L2.c.iii.c.ε.α (2026-08-24) — the collected named-tuple
     ;; shape map, keyed by canonical mangled name. Downstream (ε.β+)
     ;; consults this to resolve field types on `.field` access
     ;; against a value with `:named-tuple` type-kw. Empty today for
     ;; every existing program (nothing exercises named-tuple ctor
     ;; params in the suite); populated automatically once a real
     ;; program uses one.
     :named-tuple-env      nt-shapes
     ;; F9 L2 — registration-only for now (no consumer yet). Surfaced
     ;; on the lowered program so tests can assert protocol-env shape
     ;; and downstream L4+ landings can wire dispatch off a single
     ;; source of truth.
     :protocols           protocol-env
     ;; F9 L3 — target-validated `extend class` blocks, keyed by target.
     ;; L4 composition consumes this; no code-gen effect yet.
     :extensions          extension-env
     :main                {:body         (if main-as-atom?
                                           main-body   ; return 0 unreachable after dispatch_main
                                           (conj main-body
                                                 {:node :return :value {:node :int :value 0}}))
                           :autorelease? needs-foundation?}})))))
