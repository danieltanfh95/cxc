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

(defn- forward-class-decls
  "`@class A; @class B;` lines for every atom class in the program,
   skipping `cls` itself.  Needed when the method body sends messages
   to other atom types."
  [prog cls]
  (let [self-name (str (:name cls))
        names     (->> (:classes prog)
                       (map (comp str :name))
                       (remove #(= self-name %))
                       distinct)]
    (str/join "\n" (map #(str "@class " % ";") names))))

(def ^:private trace-macro-shim
  "CXC_TRACE / CXC_TRACE_EX no-op defines.  Host's `.m` guards these
   under `#ifdef CXC_TRACE_ENABLED` with the real event emitter in the
   positive branch and a void-cast in the negative; the delta always
   takes the no-op path so method bodies compile without pulling in
   the host's trace runtime symbols."
  (str "#define CXC_TRACE(kind, sender, target, msg) "
       "((void)(sender), (void)(target), (void)(msg))\n"
       "#define CXC_TRACE_EX(kind, sender, target, msg, extra) "
       "((void)(sender), (void)(target), (void)(msg), (void)(extra))\n"))

(defn delta-module
  "Assemble a delta `.m` string from a lowered program + target class.
   Emits a free function with the host's method body inlined, plus
   extern decls for phase constants and forward declarations for
   peer atom classes.

   S2a-v3 gap (2026-11-30).  Clang compiles the host's `OBJC_IVAR_$_
   <Cls>._<field>` symbols with hidden visibility, which no linker
   flag reliably promotes to the dynamic symbol table.  A delta that
   references ivars via `self->_n` emits an undefined
   `OBJC_IVAR_$_Counter._n` at link time; dlopen fails flat-namespace
   lookup because the host does not export that symbol.  Bodies that
   touch ivars still need `--body-file` with a hand-written KVC or
   objc-runtime-API variant; a proper fix (S2a-v4) is either a
   source-level rewrite that converts `_n` → `object_getIvar` calls
   or a build-side change that puts every ivar symbol into the host's
   export table.  The current `delta-module` ships the un-transformed
   body behind a stub header that will fail-loud on bodies that
   touch ivars, pointing callers to the --body-file escape hatch.

   `prog` is the lowered program (from `cxc.build/lower-source`).
   `cls-name` is the user-source class name.
   `sel-name` is the C-level selector (e.g. `\"bump\"`)."
  [prog cls-name sel-name]
  (let [cls      (first (filter #(= cls-name (str (:name %))) (:classes prog)))
        _        (when-not cls
                   (throw (ex-info (str "no such class: " cls-name)
                                   {:available (mapv (comp str :name)
                                                     (:classes prog))})))
        method   (find-method cls sel-name)
        _        (when-not method
                   (throw (ex-info "no such method on class"
                                   {:class cls-name :selector sel-name})))
        sym      (hotreload-symbol cls-name sel-name)
        externs  (or (emit/emit-phase-constants-extern cls) "")
        forwards (forward-class-decls prog cls)
        body     (emit/emit-method-body method)]
    (str "// hot-reload delta — target -[" cls-name " " sel-name "]\n"
         "// Entry point: " sym "\n"
         "// S2a-v3 slice: zero-ivar bodies compile; ivar access blocked\n"
         "// on hidden-visibility `OBJC_IVAR_$_<Cls>._<field>` symbols\n"
         "// — see `--body-file` for the hand-written escape hatch.\n"
         header
         trace-macro-shim "\n"
         (when (seq externs) (str externs "\n\n"))
         forwards "\n\n"
         "@class " cls-name ";\n\n"
         "void " sym "(id self, SEL _cmd) {\n"
         body
         "\n}\n")))
