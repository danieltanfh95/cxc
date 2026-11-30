(ns cxc.type-kw
  "M1b — cxc type surface: user-facing type name → internal type-kw and
   → emit-ready C type strings. Extracted from cxc.lower.

   Two dictionaries and two directions:

     `cxc-type->c` maps an AST type-node to its C type string. Consumers
     are storage sites (field ivars, ctor params, method returns).

     `cxc-type->type-kw` maps a user-visible cxc type name (`\"Duration\"`)
     to the internal type-kw vocabulary (`:int` / `[:int 32]` /
     `{:record N}` / …). Consumers are inference sites.

     `type-kw->c-type` is the reverse of cxc-type->type-kw for emit —
     inferred observable return types come back as type-kws; this
     converts back to C.

     `type-kw->cxc-name-str` is the reverse of cxc-type->type-kw for
     the user surface — string-comparison against protocol signature
     return types, diagnostic messages.

   Family predicates (`int-family?`, `float-family?`, `numeric-family?`,
   `optional-tk?`) + support helpers (`unwrap-tk`, `int-bit-width`,
   `base-type-name`, `list-container-class-name`, `map-key-val-of`,
   `optional-type-name`) round out the namespace.

   Deps: cxc.env (resolve-decl-lookup, phantom-atom-name?),
         cxc.mangle (->c-safe),
         cxc.diagnostics (fail-nyi!),
         cxc.named-tuple (canonical-named-tuple-name)."
  (:require [clojure.string :as str]
            [cxc.diagnostics :refer [fail-nyi! fail-compile!]]
            [cxc.env :as env]
            [cxc.mangle :refer [->c-safe]]
            [cxc.named-tuple :as named-tuple]))

(set! *warn-on-reflection* true)

(def primitive-c-type
  ;; Phase D F36a — spec §3.1 primitive substrate.
  ;;
  ;; `Int` is a prelude alias for `Int64` — 64-bit signed always. Users
  ;; who want tighter storage write a domain atom (see §3.1.2) or reach
  ;; for a sized atom directly.
  ;;
  ;; `Float` = 32-bit IEEE 754 (fixes v0.11 lowering bug — was `double`).
  ;; `Double` = 64-bit IEEE 754.
  ;;
  ;; Sized atoms (UInt8..UInt64, Int8..Int64) pin exact widths for
  ;; interop, wire formats, and explicit-width contexts.
  ;;
  ;; Precision-preservation across arithmetic + observables (a full
  ;; type-kw split into `:int-N` / `:float-N` variants) is Landing 1b —
  ;; currently all integer widths share `:int`, all float widths share
  ;; `:float`. Storage widths on FIELDS are correct.
  {"Int"     "int64_t"      ; §3.1: Int aliased to Int64
   "Int8"    "int8_t"
   "Int16"   "int16_t"
   "Int32"   "int32_t"
   "Int64"   "int64_t"
   "UInt8"   "uint8_t"
   "UInt16"  "uint16_t"
   "UInt32"  "uint32_t"
   "UInt64"  "uint64_t"
   "Float"   "float"        ; §3.1: 32-bit IEEE 754
   "Double"  "double"       ; §3.1: 64-bit IEEE 754
   ;; F65 — String is NSString * per spec §3.10.5 (`kind: regular`,
   ;; toll-free bridged to NSString). Reference-shaped: ARC handles
   ;; retain/release, nullable at C level (like any ObjC object
   ;; pointer). Full grapheme-native method surface per §3.10.5
   ;; (grapheme_count, first_grapheme, substring, ...) is a separate
   ;; follow-on landing.
   "String"  "NSString *"
   "Bool"    "int"
   ;; Phase D F36a Landing 3a — spec §3.1 non-numeric substrate.
   ;;
   ;; Unit: the type with exactly one value, `()`. Return-position only for
   ;; MVP; usage as field/param yields a clang-visible `void field;` error.
   ;; `()` literal syntax + typed use in expression position is a follow-on.
   ;;
   ;; Never: divergent return. Emitted as `void` for MVP; `_Noreturn`
   ;; attribute wiring depends on flow analysis and lands separately.
   ;;
   ;; Any: dynamic type per §3.1.3. Ships as ObjC `id` — nil-allowable
   ;; at C level, which matches the runtime-typed nature. Method dispatch
   ;; on Any values (runtime lookup, fail-if-no-selector) is a follow-on.
   ;;
   ;; Bytes: mutable byte buffer, reference-shaped per §3.10.4. Ships as
   ;; NSMutableData *. Method surface (append/read/slice/length/...) is a
   ;; follow-on Bytes-methods landing.
   "Unit"    "void"
   "Never"   "void"
   "Any"     "id"
   "Bytes"   "NSMutableData *"
   ;; Layer 6 Step 12 — escaping-block field type. MVP is zero-arg
   ;; void return only; a future landing generalizes to
   ;; `Block[(params) -> R]` grammar with full signature support.
   "Block"   "void (^)(void)"
   ;; FL-2 (2026-09-02) — FFI-primitive aliases for `foreign "...":`
   ;; signatures. `Byte` = raw byte (uint8_t alias for foreign-boundary
   ;; use); `SizeT` / `SsizeT` = size_t / ssize_t for libc-style
   ;; length + return-code slots. Deliberately distinct from UInt8 so
   ;; the source reads FFI-purposed rather than sized-int-arithmetic.
   ;; `Ptr of T` parametric container is deferred until a fixture
   ;; needs it.
   "Byte"    "uint8_t"
   "SizeT"   "size_t"
   "SsizeT"  "ssize_t"
   ;; FL-8 (2026-09-02) — explicit C-string type for foreign signature
   ;; positions where the boundary type is `const char *` and the user
   ;; wants it distinct from cxc `String` (NSString *). std.env's
   ;; `getenv(name: CString) -> CString` uses this. FL-6 auto-marshals
   ;; String literals into CString slots via `[UTF8String]`; users
   ;; passing an already-`char *`-typed value pass through unchanged.
   ;; Reverse marshaling (`const char *` return → NSString) is deferred
   ;; until a fixture asks — for now CString return values are opaque
   ;; `const char *` at cxc surface (usable in further FFI calls).
   "CString" "const char *"})

(declare optional-type-name type-kw->cxc-name-str base-type-name)

(def ^:private single-inner-container-prefix
  ;; Single-inner-type container mangling. `base-type-name` mints
  ;; `<prefix><inner-name>` for each; `list-container-class-name`
  ;; delegates to the "List" entry so forward (type-ref → mangled) and
  ;; backward (mangled → recognized atom) sides share one source of
  ;; truth. `Map of (K, V)` has two-arg shape and stays explicit in
  ;; base-type-name's :type-of branch.
  ;;
  ;; List: deterministic function of the element type; the container
  ;; class is a synthesized atom in atom-env (built by build-atom-env).
  ;; Set (Layer 6 Step 9): same shape as List, distinct backing
  ;; (NSMutableSet).
  ;; Ptr (FL-7, 2026-09-02): FFI pointer. No cxc class exists; the
  ;; synthetic `_Cxc_Ptr_<inner>` name keeps downstream env `contains?`
  ;; checks well-defined without colliding with user decls.
  {"List" "_Cxc_ListOf"
   "Set"  "_Cxc_SetOf"
   ;; hickey-cycle-307a (2026-11-25) — `Seq of T` is the universal
   ;; factory for container conversion and composable transformers.
   ;; Backed by NSMutableArray (strict/eager), supports .map / .filter /
   ;; .flat_map / .reduce / .to_list / .to_set. Mangled prefix shares
   ;; the single-inner recipe with List and Set.
   "Seq"  "_Cxc_SeqOf"
   ;; hickey-cycle-315 (2026-11-30) — `Stream of T` surfaces the
   ;; existing internal stream machinery (`:>` emit, `<: other.event`
   ;; subscribe, `collect-stream-shapes`) as a first-class value type.
   ;; Backed by an ObjC wrapper class holding a per-source subscription
   ;; and a payload queue; terminates when the source atom reaches
   ;; `end` or the stream's `.take_until` predicate fires. `.map`,
   ;; `.filter`, `.take_while`, `.take_until`, `.reduce` compose at
   ;; the stream layer; the compiler fuses chains into a single
   ;; per-event arm at lowering.
   "Stream" "_Cxc_StreamOf"
   "Ptr"  "_Cxc_Ptr_"})

(defn cxc-type->c
  "Primitives → C type name; records → own struct name (value); atoms →
   `<name> *` (pointer, already nullable in ObjC); enums → own typedef
   name (int-backed).

   Nullability (spec §3.6.1, unified rule 2026-08-20; L5a landed
   same day): bare `T` is nil-allowed at every position; `T!` is the
   non-nil contract on every shape; `T?` is BANNED for all shapes,
   fires `:cxc-f39-nullable-suffix-banned`. `T!` accepts on every
   shape and emits raw `T` (value types opt out of the Optional
   envelope; L3 runtime nonnil-check fires regardless). L5b lands
   the bare-`T` value-typed → Optional-boxed C-level flip.

   F51 L3b(b.ii)-5d Batch 5 — `module-map` is passed explicitly
   rather than read from the ambient `*module-map*`. Retires the
   ambient at Batch 6. Callers that have a ctx map pass
   `(:module-map ctx)`; bootstrap paths (build-atom-env,
   build-record-env) thread it through their own signatures."
  [ty-node {:keys [record-env atom-env enum-env module-map] :as ctx}]
  (case (:node ty-node)
    :type-nullable
    ;; F39 Landing 5a (2026-08-20) — unified rule: `T?` is BANNED at
    ;; every position (reference, value, container, tuple). Bare `T`
    ;; is nil-allowed universally; `T!` is the non-nil contract.
    ;; Single diagnostic `:cxc-f39-nullable-suffix-banned` fires for
    ;; every inner shape (subsumes L1's `:cxc-f39-nullable-on-
    ;; reference` and the value-typed `fail-nyi!` that pointed at L5).
    (let [inner    (:inner ty-node)
          inner-nm (case (:node inner)
                     :type-ref (:name inner)
                     :type-of  (str (:outer inner) " of ...")
                     :type-tuple "(...)"
                     :type-named-tuple "(name: T, ...)"
                     (str "<" (name (:node inner)) ">"))]
      (fail-compile!
       :cxc-f39-nullable-suffix-banned
       (str "`" inner-nm "?` — the `?` suffix is banned universally "
            "(spec §3.6.1 unified rule 2026-08-20). Fix: use bare `"
            inner-nm "` for the nullable form (nil-allowed by default) "
            "or `" inner-nm "!` for the non-nil contract.")
       ty-node))
    :type-nonnil
    ;; F39 Landing 5a (2026-08-20) — `T!` is the non-nil contract on
    ;; every shape. Under the unified rule, bare `T` is nil-allowed
    ;; (references: nil pointer; values: Optional-boxed at C level
    ;; post-L5b), so `T!` is meaningful for value types too: it opts
    ;; OUT of the Optional envelope and lowers to raw `T`. Runtime
    ;; enforcement at the three observation points (ctor bind, then:
    ;; write, method return) fires via F39 L3 regardless of shape.
    ;; Pre-L5a diagnostic `:cxc-f39-nonnil-on-value` retired — see
    ;; plans/g3-structural-canonical/f39-nullability.md L5 companion changes.
    (let [inner (:inner ty-node)]
      (case (:node inner)
        :type-ref
        (let [nm  (:name inner)
              hit (:resolves-to inner)]
          (cond
            (env/resolve-decl-lookup atom-env module-map nm hit)
            (str (->c-safe nm) " *")
            (contains? primitive-c-type nm) (primitive-c-type nm)
            (env/resolve-decl-lookup record-env module-map nm hit)
            (->c-safe nm)
            (env/resolve-decl-lookup enum-env module-map nm hit)
            (->c-safe nm)
            :else
            ;; Bootstrap: build-atom-env resolves ctor-param / data-
            ;; field types with record-env={} because records haven't
            ;; been built yet. If T isn't yet resolvable, treat as a
            ;; value-shaped user type — same as bare `T` fallback.
            ;; A genuine typo surfaces later at the bare `T` :type-ref
            ;; site as "unknown type".
            (->c-safe nm)))
        (fail-nyi! (str "cxc-type->c: `!` on unknown inner " (:node inner))
                   ty-node)))
    :type-ref
    ;; F39 L5b-ii-b (2026-08-21) — `cxc-type->c` intentionally stays
    ;; raw for `:type-ref` at this landing. The Optional-boxed flip
    ;; applies to FIELD STORAGE only, done in `fields-from-data-
    ;; section` where the field's `:nonnil?` flag is in scope and the
    ;; POSITION (field vs param vs return) is unambiguous. Applying
    ;; the flip here would cascade into ctor params + method params +
    ;; return types, requiring call-site adaptation for every value-
    ;; typed argument — a much larger surface than the field-storage
    ;; landing. Params + returns get Optional-boxed in a follow-on
    ;; sub-landing that pairs with call-site wrapping (L5b-ii-b* /
    ;; L5b-ii-c).
    (let [nm  (:name ty-node)
          hit (:resolves-to ty-node)]
      (cond
        (contains? primitive-c-type nm) (primitive-c-type nm)
        (env/resolve-decl-lookup record-env module-map nm hit)
        (->c-safe nm)
        (env/resolve-decl-lookup atom-env module-map nm hit)
        (str (->c-safe nm) " *")
        (env/resolve-decl-lookup enum-env module-map nm hit)
        (->c-safe nm)
        ;; L-panic-cap (2026-08-26) — phantom capability atom types
        ;; render as atom pointers (never actually referenced at
        ;; runtime; the capability is compile-time only).
        (env/phantom-atom-name? nm)
        (str (->c-safe nm) " *")
        ;; BOARD-10 (2026-11-13) — mangled container-class names
        ;; (`_Cxc_ListOf*` / `_Cxc_MapOf*` / `_Cxc_SetOf*`) appear here
        ;; as bare `:type-ref` nodes without `:resolves-to`, minted by
        ;; `base-type-name` at observable/handler param sites. The
        ;; cxc-type->type-kw branch (lines 420-424) already recognizes
        ;; these as atom pointers; mirror the prefix check here so
        ;; parametric observables / handlers whose params are `List of
        ;; T` lower to `_Cxc_ListOfT *`. `_Cxc_Ptr_*` from FL-7 is
        ;; included for the same reason; its inner T handling already
        ;; sits in the `:type-of` branch, so this prefix only fires
        ;; when something else (observable param inference) already
        ;; collapsed it to a type-ref string.
        (or (clojure.string/starts-with? nm "_Cxc_ListOf")
            (clojure.string/starts-with? nm "_Cxc_MapOf")
            (clojure.string/starts-with? nm "_Cxc_SetOf")
            ;; hickey-cycle-307b — mangled `_Cxc_SeqOf<T>` strings
            ;; that reached this branch via `base-type-name` on an
            ;; observable / handler param site render as atom
            ;; pointers, same shape as List/Map/Set.
            (clojure.string/starts-with? nm "_Cxc_SeqOf"))
        (str (->c-safe nm) " *")
        :else
        (fail-compile!
         :cxc-f51-unresolved-type-name
         (str "unresolved type name `" nm "`. The type does not match "
              "any primitive, record, atom, enum, or phantom-atom name "
              "in scope. Check spelling and import visibility.")
         ty-node)))
    :type-named-tuple
    ;; F15 L2.c.iii.c.α — a named-tuple param type lowers to a reference
    ;; to its canonical mangled struct name, consistent with L2.c.ii-b's
    ;; field-side convention. Consumed by lower.clj ctor-params and
    ;; method-params lowering paths.
    (named-tuple/canonical-named-tuple-name ty-node)

    :type-of
    (cond
      ;; Compiler-synthesized List/Map/Set container classes —
      ;; reference-typed, mangled class name + pointer at C. K/V/elem
      ;; validity checked at atom-env registration.
      ;; hickey-cycle-307a / 307b — Seq joins List/Map/Set as a
       ;; mangled container-class name at the C level. Pre-307b the
       ;; type surfaced only through `.seq()` call sites; 307b adds
       ;; direct `Seq of T` field declarations (and observable /
       ;; handler params) so this branch has to render the pointer
       ;; type the same way the parallel branches do.
      (contains? #{"List" "Map" "Set" "Seq" "Stream"} (:outer ty-node))
      (str (base-type-name ty-node) " *")

      (= "Ptr" (:outer ty-node))
      ;; FL-7 (2026-09-02) — FFI-only pointer type. `Ptr of T` lowers
      ;; to `<C-type of T> *` — a raw C pointer, no ObjC / ARC / boxing
      ;; involved. Meant strictly for `foreign "..."` signature slots
      ;; and pointer-typed FFI locals; not for ordinary storage. The
      ;; inner element type must render on its own (primitive, CString,
      ;; or nested Ptr of T for `Ptr of CString` = `char **`).
      (str (cxc-type->c (:inner ty-node) ctx) " *")

      :else
      (fail-nyi! (str "cxc-type->c: `" (:outer ty-node)
                      " of ...` unsupported")
                 ty-node))
    (fail-nyi! (str "cxc-type->c: unknown type-node " (:node ty-node)) ty-node)))

(defn base-type-name
  "Extract the underlying type name from either a :type-ref or a
   :type-nullable wrapper. Used to key the type env regardless of
   nullability, since nullability is orthogonal to which env the type
   lives in.

   F15 L2.c.iii.c.β — `:type-named-tuple` returns the canonical
   mangled name (D4-consistent reference), matching `cxc-type->c`'s
   L2.c.iii.c.α branch."
  [ty-node]
  (case (:node ty-node)
    :type-ref      (:name ty-node)
    :type-nullable (base-type-name (:inner ty-node))
    :type-nonnil   (base-type-name (:inner ty-node))
    :type-named-tuple (named-tuple/canonical-named-tuple-name ty-node)
    :type-of       (let [outer (:outer ty-node)]
                     (cond
                       (single-inner-container-prefix outer)
                       (str (single-inner-container-prefix outer)
                            (base-type-name (:inner ty-node)))

                       (= "Map" outer)
                       (let [tuple (:inner ty-node)
                             _ (when-not (and (= :type-tuple (:node tuple))
                                              (= 2 (count (:types tuple))))
                                 (fail-compile!
                                  :cxc-map-arity
                                  (str "Map of ... expects (K, V), got "
                                       (pr-str tuple))
                                  ty-node))
                             [k v] (:types tuple)]
                         (str "_Cxc_MapOf"
                              (base-type-name k) (base-type-name v)))

                       :else
                       (fail-nyi! (str "base-type-name: `" outer
                                       " of ...` — only `List of T`, "
                                       "`Map of (K, V)`, `Set of T`, "
                                       "`Stream of T`, and "
                                       "`Ptr of T` (FFI) supported")
                                  ty-node)))
    (fail-nyi! (str "base-type-name: unknown type-node " (:node ty-node)) ty-node)))

(defn list-container-class-name
  "Mangled ObjC class name for `List of <element-name>`. Shares the
   prefix with base-type-name's :type-of branch via
   `single-inner-container-prefix`."
  [element-name]
  (str (single-inner-container-prefix "List") element-name))

(defn cxc-type->type-kw
  "Map a cxc type-ref name to the type-keyword vocab used by infer-type.
   Primitive names → :int/:float/:string/:bool (family markers, possibly
   width-carrying). Aggregate names → {:record N}, {:atom N}, or
   {:enum N} depending on which env they resolve in.

   Phase D F36a — sized numeric atoms carry their C storage width in
   metadata on the type-kw so downstream `type-kw->c-type` can preserve
   the width without a full type-kw split. `:int` (default, Int/Int64)
   and `:float` (default, Double) stay as the bare kw for existing
   pattern matches; width variants attach `:cxc-c-type` metadata.

   Width preservation across observables + arithmetic + typed payloads
   flows through the metadata-carrying `type-kw->c-type` — narrower
   variants preserve their C type in emission, same-width family
   arithmetic still works via bare-kw pattern matches."
  [cxc-name {:keys [record-env atom-env enum-env]} node]
  (case cxc-name
    "Int"    :int
    "Int8"   ^{:cxc-c-type "int8_t"}   [:int 8]
    "Int16"  ^{:cxc-c-type "int16_t"}  [:int 16]
    "Int32"  ^{:cxc-c-type "int32_t"}  [:int 32]
    "Int64"  ^{:cxc-c-type "int64_t"}  [:int 64]
    "UInt8"  ^{:cxc-c-type "uint8_t"}  [:uint 8]
    "UInt16" ^{:cxc-c-type "uint16_t"} [:uint 16]
    "UInt32" ^{:cxc-c-type "uint32_t"} [:uint 32]
    "UInt64" ^{:cxc-c-type "uint64_t"} [:uint 64]
    "Float"  ^{:cxc-c-type "float"}    [:float 32]
    "Double" :float
    "String" :string
    "Bool"   :bool
    ;; Phase D F36a Landing 3a — non-numeric substrate. Each gets a
    ;; distinct type-kw so infer-type can reject arithmetic on them
    ;; (Unit/Never/Any/Bytes are not numeric family) and so downstream
    ;; type-kw->c-type resolves them to the correct C type.
    "Unit"   :unit
    "Never"  :never
    "Any"    :any
    "Bytes"  :bytes
    ;; Layer 6 Step 12 — Block is a first-class type at the type-kw
    ;; level so infer-call-type / lower-expr can dispatch on it when
    ;; a self-field-typed callee gets invoked.
    "Block"  :block
    ;; FL-2 — FFI-primitive aliases. Each carries the target C-type in
    ;; metadata so `type-kw->c-type`'s width-variants branch recovers it
    ;; on the emit side.
    "Byte"   ^{:cxc-c-type "uint8_t"} [:uint 8]
    "SizeT"  ^{:cxc-c-type "size_t"}  [:uint 64]
    "SsizeT" ^{:cxc-c-type "ssize_t"} [:int 64]
    ;; FL-8 — CString as its own type-kw so infer-type can distinguish
    ;; a CString return from a String return; the `:cxc-c-type` metadata
    ;; surfaces at type-kw->c-type so downstream storage/emit renders
    ;; `const char *`. Distinct kw prevents accidental NSString-selector
    ;; dispatch on it.
    "CString" ^{:cxc-c-type "const char *"} [:cstring]
    (cond
      ;; 2026-10-01 — guard nil cxc-name. Reached when an upstream pass
      ;; (observation param, container-of-record scan) produces a
      ;; type-ref node whose name is unresolved. Pre-guard NPE'd at the
      ;; `str/starts-with?` call below. Opus-v26p3 interrogation flagged
      ;; this; the symptom was "daemon NPE on observation taking a
      ;; `List of Int` param".
      (nil? cxc-name)
      (fail-nyi! (str "unresolved type name `nil`; the type-ref node "
                      "is missing or wasn't resolved by an earlier pass. "
                      "Common cause: `List of <Atom>` as a `def Atom(args):` "
                      "constructor param (not yet supported).")
                 node)
      (contains? record-env cxc-name) {:record cxc-name}
      (contains? atom-env   cxc-name) {:atom   cxc-name}
      (contains? enum-env   cxc-name) {:enum   cxc-name}
      ;; L-panic-cap (2026-08-26) — phantom capability atoms are
      ;; compiler-known types. Recognized here so type resolution
      ;; passes even when no user def exists.
      (env/phantom-atom-name? cxc-name)
      {:atom cxc-name}
      ;; F15 L2.c.iii.c.γ.α — mangled named-tuple names (D4-reserved
      ;; `_Cxc_NT` prefix, per named-tuple/reserved-type-name-prefix?)
      ;; resolve to a `:named-tuple` type-kw without a separate env
      ;; lookup. Prefix check matches L2.a's reserved-prefix guarantee:
      ;; the compiler owns every `_Cxc_NT`-prefixed name.
      (str/starts-with? cxc-name "_Cxc_NT")
      {:named-tuple cxc-name}

      ;; Mangled container-class names (List/Map/Set of T) land as
      ;; atoms in atom-env by the time transitions get lowered, but a
      ;; raw `List of Card` type node at a transition-param site passes
      ;; through `base-type-name` which produces the `_Cxc_ListOfCard`
      ;; mangled form. The container class IS a synthesized atom, so
      ;; treat these prefixes as atom types. `_Cxc_Ptr_` from FL-7's
      ;; FFI pointer landing is included so the forward and recognizer
      ;; sides share the full prefix set that `base-type-name` mints.
      (or (str/starts-with? cxc-name "_Cxc_ListOf")
          (str/starts-with? cxc-name "_Cxc_MapOf")
          (str/starts-with? cxc-name "_Cxc_SetOf")
          ;; hickey-cycle-307a (2026-11-25) — `_Cxc_SeqOf<T>` mangled
          ;; prefix for the Seq universal-factory container. Same
          ;; routing as List/Set/Map: the container IS a synthesized
          ;; atom in atom-env by build-container-env time.
          (str/starts-with? cxc-name "_Cxc_SeqOf")
          (str/starts-with? cxc-name "_Cxc_Ptr_"))
      {:atom cxc-name}

      :else
      (fail-compile!
       :cxc-f51-unresolved-type-name
       (str "unresolved type name `" cxc-name "`. The type does not "
            "match any primitive, record, atom, enum, phantom-atom, "
            "named-tuple, or container-class name in scope. Check "
            "spelling and import visibility.")
       node))))

(defn int-family?
  "True when tk is any integer type-kw: bare `:int` or a `[:int N]`/`[:uint N]` variant."
  [tk]
  (or (= :int tk)
      (and (vector? tk) (contains? #{:int :uint} (first tk)))))

(defn float-family?
  "True when tk is any float type-kw: bare `:float` or a `[:float N]` variant."
  [tk]
  (or (= :float tk)
      (and (vector? tk) (= :float (first tk)))))

(defn numeric-family?
  "True when tk is any numeric type-kw (int or float family)."
  [tk]
  (or (int-family? tk) (float-family? tk)))

(defn int-bit-width
  "Width in bits of an integer type-kw. Bare `:int` = 64 (Int alias)."
  [tk]
  (cond
    (= :int tk)                              64
    (and (vector? tk) (int-family? tk))      (second tk)
    :else                                    nil))

(defn primitive-envelope-eligible?
  "Predicate for Path 1 envelope storage eligibility: every primitive
   value-type (Int/UInt/Bool/Float families and their sized variants).
   Callers deciding whether to lift a nullable-primitive slot to
   envelope storage consult this. 2026-09-05 slice 10 retired the
   pre-envelope `primitive-nil-sentinel` and `primitive-nil-check`
   helpers alongside their emit-time macros — this is the sole
   primitive-nullability predicate at v1.0."
  [tk]
  (or (= :bool tk) (numeric-family? tk)))

(defn type-kw->c-type
  "Reverse of cxc-type->type-kw for the C emit side. Observable return
   types are inferred as type-kws directly; this converts them back to
   emit-ready C type strings.

   Phase D F36a Landing 1b — width variants like `[:int 32]` and
   `[:float 32]` carry their C type in `:cxc-c-type` metadata (set by
   `cxc-type->type-kw`); this fn reads that metadata. Bare `:int` (Int
   alias for Int64) and bare `:float` (Double) fall back to `int64_t`
   and `double`."
  [tk node]
  (cond
    (keyword? tk)
    (case tk
      :int    "int64_t"
      :float  "double"
      :string "NSString *"                ; F65 §3.10.5
      :bool   "int"
      :unit   "void"
      :never  "void"
      :any    "id"
      :bytes  "NSMutableData *"
      :block  "void (^)(void)"
      (fail-nyi! (str "unrepresentable observable type " (pr-str tk))
                 node))
    ;; Width variants carry their C type in metadata (Landing 1b).
    (and (vector? tk) (:cxc-c-type (meta tk))) (:cxc-c-type (meta tk))
    ;; F39 L5b-ii-c — Optional propagation. `[:optional inner]` renders
    ;; as the synthesized `_Cxc_Optional_<inner-name>` typedef.
    (and (vector? tk) (= :optional (first tk)))
    (optional-type-name (type-kw->cxc-name-str (second tk)))
    (and (map? tk) (:record tk)) (->c-safe (:record tk))
    (and (map? tk) (:atom   tk)) (str (->c-safe (:atom tk)) " *")
    (and (map? tk) (:enum   tk)) (->c-safe (:enum tk))
    ;; F15 L2.c.iii.c.γ.β (2026-08-24) — `:named-tuple` type-kw
    ;; renders as the bare mangled struct name, matching L2.c.ii-b's
    ;; field-side convention. Value type (no pointer suffix); the
    ;; typedef itself is emitted via `:named-tuple-typedefs` on the
    ;; program AST (L2.c.iii.b wire-in). Dead code today since γ.α's
    ;; recognition branch isn't reached from any real lowering path
    ;; (upstream lowering doesn't produce lowered `:cxc-ty` starting
    ;; with `_Cxc_NT` in any test program).
    (and (map? tk) (:named-tuple tk)) (:named-tuple tk)
    :else (fail-nyi! (str "unrepresentable observable type " (pr-str tk))
                     node)))

(defn map-key-val-of
  "If ty-node is `Map of (K, V)`, return {:map-key K-name :map-val
   V-name}; else return {}. Used to decorate fields/ctor-params so
   downstream map-container instantiation collection can recover K/V
   from the mangled type without re-parsing the name."
  [ty-node]
  (if (and (= :type-of (:node ty-node))
           (= "Map" (:outer ty-node))
           (= :type-tuple (get-in ty-node [:inner :node])))
    (let [[k v] (get-in ty-node [:inner :types])]
      {:map-key (base-type-name k)
       :map-val (base-type-name v)})
    {}))

(defn optional-tk?
  "True when a type-kw is [:optional inner] shape."
  [tk]
  (and (vector? tk) (= :optional (first tk))))

(defn unwrap-tk
  "Return the inner type-kw if `tk` is [:optional inner]; else `tk` unchanged."
  [tk]
  (if (optional-tk? tk) (second tk) tk))

(defn type-kw->cxc-name-str
  "F67 L4b — reverse mapping from the internal type-kw vocabulary
   (populated by `cxc-type->type-kw` + `infer-type`) back to the
   user-facing cxc type name used by `signature-mismatch-detail`
   for string-comparison against protocol signature return types.
   Symmetric with the primitives table in `cxc-type->type-kw`. Sized
   numeric variants read the width directly from the type-kw vector
   and map back to the user name (Int8/UInt32/Float etc.). FFI alias
   kws (`[:cstring]`) and compiler-synthesized `{:named-tuple N}` map
   back to their user-facing names so protocol-signature comparison
   does not confuse a known type for an absent one."
  [tk]
  (cond
    (nil? tk)      nil
    (keyword? tk)
    (case tk
      :int    "Int"
      :float  "Double"
      :string "String"
      :bool   "Bool"
      :unit   "Unit"
      :never  "Never"
      :any    "Any"
      :bytes  "Bytes"
      :block  "Block"
      nil)
    (and (vector? tk) (= :int (first tk)))     (str "Int"   (second tk))
    (and (vector? tk) (= :uint (first tk)))    (str "UInt"  (second tk))
    (and (vector? tk) (= :float (first tk)))   (if (= 32 (second tk)) "Float" "Double")
    (and (vector? tk) (= :cstring (first tk))) "CString"
    (and (map? tk) (:record tk))      (:record tk)
    (and (map? tk) (:atom   tk))      (:atom   tk)
    (and (map? tk) (:enum   tk))      (:enum   tk)
    (and (map? tk) (:named-tuple tk)) (:named-tuple tk)
    :else                             nil))

(defn optional-type-name
  "Mangle a value-type name into its Optional-boxed C typedef name.
   One function owns Optional naming across every site that mints
   `_Cxc_Optional_<T>`: typedef declaration, field storage, inferred
   type rendering, container-synth return types. Previously two
   functions existed (`optional-type-name` + `mangled-optional-type-
   name`) and cross-module user types disagreed between them —
   `_Cxc_Optional_Preset` from field storage versus
   `_Cxc_Optional_simcore_Preset` from container synth, with the
   typedef flipping sides across cycles 250/257. Unified here
   2026-11-13.

   `Int` → `_Cxc_Optional_Int64` (Int aliases Int64 per §3.1). Other
   primitives pass through unchanged (`Int32` → `_Cxc_Optional_Int32`).
   User records / enums run through `mangle/->c-safe` so a type
   declared in module `simcore` mangles consistently
   (`Preset` → `simcore_Preset` → `_Cxc_Optional_simcore_Preset`).

   For parametric types (`List of T`) L5b-ii-a stays scalar-only —
   containers are reference-shaped and already nil-carrying; they
   never Optional-box. This helper only runs on names that reached
   the value-type branch of `cxc-type->c`."
  [cxc-ty-name]
  (let [canonical (if (= "Int" cxc-ty-name) "Int64" cxc-ty-name)]
    (str "_Cxc_Optional_" (->c-safe canonical))))

(def ^{:doc "Legacy alias retained during the unification landing.
   Every call site now funnels through `optional-type-name`; this
   alias stays so the container synthesizer sites that already read
   the mangled form keep working without a wider rename. Prefer
   `optional-type-name` at new call sites."}
  mangled-optional-type-name
  optional-type-name)
