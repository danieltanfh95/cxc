(ns cxc.delta-emit
  "S2a 2026-11-29 — emit a one-method delta `.m` for hot reload.
   Exports `cxc_hotreload_<Cls>_<sel>` as a free function with the
   method's body inlined.  `clang -dynamiclib` compiles it to a
   loadable dylib; the running binary's REPL `swap` op resolves the
   symbol and calls `method_setImplementation`.

   Two entry points:
     - `delta-module-raw` — caller supplies the method body as a raw
       C string (useful for pipeline smoke tests with a known body)
     - `delta-module` — takes the lowered class + method AST and
       extracts the body using `emit/emit-method-body`; the delta is
       self-sufficient given the class AST

   Hot-reload IMP calling convention mirrors ObjC's `objc_msgSend`:
     void IMP(id self, SEL _cmd, ...args...)

   For now only zero-arg selectors are supported; typed-arg deltas
   wait on S3 selector-type-signature reflection.

   Symbol name scheme matches `docs/design/hot-reload.md`:
     cxc_hotreload_<Cls>_<sel-with-underscores>

   ObjC selector colons (`foo:bar:`) are not valid C identifier
   characters; `sanitize-sel` maps them to underscores."
  (:require [clojure.string :as str]
            [cxc.emit :as emit]))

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

(def ^:private header
  "Standard delta TU prelude: Foundation for @class / ARC, objc/runtime
   for class-dispatch casts, objc/message for objc_msgSend."
  (str "#import <Foundation/Foundation.h>\n"
       "#include <objc/runtime.h>\n"
       "#include <objc/message.h>\n"))

(defn delta-module-raw
  "Assemble a delta `.m` string from a raw method body.  Used when
   the caller already has a hand-crafted body (pipeline smoke tests,
   S2d harness); production hot-reload calls `delta-module` which
   lifts the body out of a lowered class AST."
  [cls-name sel-name c-body]
  (let [sym (hotreload-symbol cls-name sel-name)]
    (str "// hot-reload delta (raw body) — target -[" cls-name " " sel-name "]\n"
         "// Entry point: " sym "\n"
         header
         "@class " cls-name ";\n"
         "void " sym "(id self, SEL _cmd) {\n"
         c-body
         "\n}\n")))

(defn- find-method
  "Locate the method on a class by its C-level selector name.
   Returns the method node or nil."
  [cls sel-name]
  (first (filter #(= sel-name (str (:selector %))) (:methods cls))))

(defn delta-module
  "Assemble a delta `.m` string from a lowered class AST.  Emits
   the host's @interface (for ivar access + selector dispatch
   type-check), extern decls for every phase constant (dyld binds
   at dlopen so pointer-eq phase guards keep working), and the
   method body extracted via `emit/emit-method-body`.  The free
   function `cxc_hotreload_<Cls>_<sel>` is the IMP's entry point.

   `cls` is a lowered class node (what emit.clj consumes).
   `sel-name` is the C-level selector (e.g. `\"bump\"`).

   Returns the delta source as a string.  Throws when the class has
   no method matching `sel-name`.

   Non-goals this slice: multi-method deltas, cross-class references
   (callouts to other atom classes), typed arg selectors.  Each is a
   separate follow-on; the current emission runs any zero-arg
   selector whose body touches only its own atom's ivars + phase."
  [cls sel-name]
  (let [cls-name  (str (:name cls))
        method    (find-method cls sel-name)
        _         (when-not method
                    (throw (ex-info "no such method on class"
                                    {:class cls-name :selector sel-name})))
        sym       (hotreload-symbol cls-name sel-name)
        iface     (emit/emit-interface cls)
        externs   (or (emit/emit-phase-constants-extern cls) "")
        body      (emit/emit-method-body method)]
    (str "// hot-reload delta — target -[" cls-name " " sel-name "]\n"
         "// Entry point: " sym "\n"
         header
         (when (seq externs) (str externs "\n\n"))
         iface "\n\n"
         "void " sym "(id self, SEL _cmd) {\n"
         body
         "\n}\n")))
