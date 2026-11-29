(ns cxc.delta-emit
  "S2a 2026-11-29 — emit a one-method delta `.m` for hot reload.
   Exports `cxc_hotreload_<Cls>_<sel>` as a free function with the
   method's body inlined.  `clang -dynamiclib` compiles it to a
   loadable dylib; the running binary's REPL `swap` op resolves the
   symbol and calls `method_setImplementation`.

   Current slice (Phase 1): the caller supplies the method body as
   a raw C string.  A follow-on landing lifts the body out of the
   lowered IR so `(delta-module prog cls sel)` is self-sufficient.
   This phase is still useful by itself — it is the piece every
   downstream slice composes with, and it lets the pipeline (file
   watcher → clang → dlopen → method_setImplementation) be smoke-
   tested against a known body before body-extraction complexity
   is introduced.

   Hot-reload IMP calling convention mirrors ObjC's `objc_msgSend`:
     void IMP(id self, SEL _cmd, ...args...)

   For now only zero-arg selectors are supported; typed-arg deltas
   wait on S3 selector-type-signature reflection.

   Symbol name scheme matches `docs/design/hot-reload.md`:
     cxc_hotreload_<Cls>_<sel-with-underscores>

   ObjC selector colons (`foo:bar:`) are not valid C identifier
   characters; `sanitize-sel` maps them to underscores."
  (:require [clojure.string :as str]))

(defn sanitize-sel
  "Map an ObjC selector to a C-identifier-safe symbol suffix.
   `foo:bar:` → `foo_bar_`.  Preserves everything that is already
   `[A-Za-z0-9_]`."
  [^String sel-name]
  (-> sel-name
      (str/replace #"[^A-Za-z0-9_]" "_")))

(defn hotreload-symbol
  "`cxc_hotreload_<Cls>_<sanitized-sel>`.  Matches the lookup done
   by `cxc_hot_reload_swap` on the running-binary side."
  [cls-name sel-name]
  (str "cxc_hotreload_" cls-name "_" (sanitize-sel sel-name)))

(defn delta-module
  "Assemble a delta `.m` string exporting one hot-reload symbol.

   `cls-name` and `sel-name` identify the method being replaced.
   `c-body` is the raw C statements for the new method body; it
   runs with `self` (id) and `_cmd` (SEL) in scope.  Follow-on
   landings will derive `c-body` from a lowered method node.

   The emitted TU is minimal by design: Foundation + objc/runtime
   headers, the class forward-declared via `@class` so `self` has
   a bearing type the compiler accepts, and the free function.
   `clang -dynamiclib -undefined dynamic_lookup` fills in any
   ivar / helper symbol the body references against the host
   binary at dlopen time.

   The forward-declared class gives us enough for selector dispatch
   via `objc_msgSend`-style casts.  Direct ivar access (`_phase`,
   `_n`, …) is NOT supported in this slice — the body must go
   through `valueForKey:`/`setValue:forKey:` or objc_msgSend if it
   needs to read/write ivars.  Lifting ivar access into the delta
   is a follow-on (the host binary's class `@interface` would need
   to be visible, or the delta would duplicate it)."
  [cls-name sel-name c-body]
  (let [sym (hotreload-symbol cls-name sel-name)]
    (str "// S2a 2026-11-29 — hot-reload delta module.\n"
         "// Target: -[" cls-name " " sel-name "]\n"
         "// Entry point: " sym "\n"
         "#import <Foundation/Foundation.h>\n"
         "#include <objc/runtime.h>\n"
         "#include <objc/message.h>\n"
         "@class " cls-name ";\n"
         "void " sym "(id self, SEL _cmd) {\n"
         c-body
         "\n}\n")))
