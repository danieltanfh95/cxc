(ns cxc.lower.selectors
  "Selector / free-function name construction for the ObjC emit layer.

   Two groups of fns:

     - Naming: `c-method-name` (record method → free C fn name),
       `objc-method-selector` (bare-name → Cocoa selector with the
       `WithFirst:Second:...` initWith convention).

     - Stream plumbing (Layer 5b Step 6 / Layer 4b): source-side
       selector shapes (`cxc_emit_<name>[With...]`), subscriber-side
       selector shapes
       (`cxc_stream_<name>_from_<Source>Withsender:-k1>:...`),
       per-stream subscribers-hashtable ivar / property, and the
       full `stream-source-methods` factory that produces the emit +
       add/remove-subscriber method set for one atom's stream-order.

   No lowering-pass helpers touch this file — pure name builders +
   node factories."
  (:require [clojure.string :as str]
            [cxc.mangle :refer [->c-safe c-safe-id]]))

(set! *warn-on-reflection* true)

(defn c-method-name
  "Free-function name for a record's method: `<Record>_<method>`.
   F56 L2+L3: `<Record>` is passed through `->c-safe` so prelude
   records get `_Cxc_Duration_plus` rather than `Duration_plus`."
  [record-name method-name]
  (str (->c-safe record-name) "_" method-name))

(defn objc-method-selector
  "Build the ObjC selector for a method call. Zero-arg → bare name;
   with args → `<name>With<first>:-rest>:...` matching the initWith
   convention on ctors. Not to be confused with cxc's `.name` — cxc
   source uses dot syntax; only the emit layer sees selectors."
  [method-name arg-names]
  (if (empty? arg-names)
    method-name
    (str method-name "With" (first arg-names) ":"
         (str/join "" (map #(str % ":") (rest arg-names))))))

(defn stream-selector
  "Cocoa selector on the SUBSCRIBER side for a stream receive. Encoding:
   `cxc_stream_<streamname>_from_<SourceClass>Withsender:-k1>:-k2>:...`.
   The `_from_<Source>` suffix scopes the selector to the source class,
   so two receive-glyph transitions on the same subscriber pulling
   streams named identically from different sources compile to distinct
   selectors (Choice 1A, see design analysis).

   Layer 5b Step 6b: every subscriber-side selector carries a leading
   `sender:` argument (typed `id`) filled by the source's fanout with
   `self`. Container fan-in forwarding methods use it as the element
   pointer on re-emit (`e:`); ordinary main-side subscribers receive it
   but can ignore it. Source-side selectors (`cxc_emit_<name>[With...]`)
   are unchanged — sender is derived at fanout, not passed by the caller
   of `:> name`."
  [source-class stream-name payload-keys]
  (objc-method-selector (str "cxc_stream_" stream-name "_from_" (->c-safe source-class))
                        (into ["sender"] payload-keys)))

(defn stream-emit-selector
  "Cocoa selector on the SOURCE side for a stream emit method:
   `cxc_emit_<streamname>[With<k1>:-k2>:...]`. Called by `:>` emit-site
   lowering; body iterates the subscriber hashtable + cxc_send_async's
   each."
  [stream-name payload-keys]
  (objc-method-selector (str "cxc_emit_" stream-name) payload-keys))

(defn stream-subscribers-ivar-name
  [stream-name]
  (str "_stream_subscribers_" stream-name))

(defn stream-subscribers-prop
  "Per-stream `NSHashTable *_stream_subscribers_<name>` property.
   `strong` under ARC because the hashtable itself is owned by this
   atom; weak semantics are on the HASHTABLE's stored subscribers
   (configured via +weakObjectsHashTable), not on the container."
  [stream-name]
  {:name   (subs (stream-subscribers-ivar-name stream-name) 1)  ; drop leading _
   :c-type "NSHashTable *"
   :attrs  ["nonatomic" "strong"]})

(defn stream-transducers-ivar-name
  "hickey-cycle-315 — parallel per-stream `_stream_transducers_<name>`
   NSMapTable storing subscriber → _CxcXf (block). Weak keys so
   subscribers can dealloc without leaking, strong values so blocks
   outlive their creation scope."
  [stream-name]
  (str "_stream_transducers_" stream-name))

(defn stream-transducers-prop
  [stream-name]
  {:name   (subs (stream-transducers-ivar-name stream-name) 1)
   :c-type "NSMapTable *"
   :attrs  ["nonatomic" "strong"]})

(defn stream-source-methods
  "Synthesize the per-stream ivars, init statements, and methods for
   an atom that emits `streams`. `typed-payloads` maps stream-name →
   inferred payload [{:name :type-kw :c-type} ...] (from
   infer-stream-payload-types). Callers wire the returned pieces into
   the class's :properties, cxc_structuralSetup body, and :methods
   list."
  [source-class stream-order typed-payloads]
  (if (empty? stream-order)
    {:properties [] :init-stmts [] :methods []}
    (let [props     (into (mapv stream-subscribers-prop stream-order)
                          (mapv stream-transducers-prop stream-order))
          init-stmts (into
                      (mapv (fn [nm]
                              {:node :hashtable-init
                               :ivar (stream-subscribers-ivar-name nm)})
                            stream-order)
                      (mapv (fn [nm]
                              {:node :maptable-weak-strong-init
                               :ivar (stream-transducers-ivar-name nm)})
                            stream-order))
          emit-methods
          (mapv (fn [nm]
                  (let [payload (get typed-payloads nm [])
                        keys    (mapv :name payload)
                        c-types (mapv :c-type payload)
                        method-params (mapv (fn [p] {:name (c-safe-id (:name p))
                                                     :c-type (:c-type p)})
                                            payload)]
                    {:node        :objc-method
                     :selector    (stream-emit-selector nm keys)
                     :return-type "void"
                     :params      method-params
                     ;; hickey-cycle-315 — fanout now routes each event
                     ;; through the per-subscriber transducer (if any)
                     ;; stored in `_stream_transducers_<nm>`. Subscribers
                     ;; without a transducer dispatch directly as before.
                     ;; `:payload-c-types` carries the non-sender payload
                     ;; c-types so emit can build the typed xf signature
                     ;; (block storage is id-opaque; cast on read).
                     :body        [{:node             :stream-fanout
                                    :ivar             (stream-subscribers-ivar-name nm)
                                    :xf-ivar          (stream-transducers-ivar-name nm)
                                    :selector         (stream-selector source-class nm keys)
                                    :arg-names        (into ["sender"] (map c-safe-id keys))
                                    :arg-c-types      (into ["id"] c-types)
                                    :payload-c-types  c-types
                                    :payload-names    (mapv c-safe-id keys)
                                    :prepend-self?    true}]}))
                stream-order)
          ;; Layer 4b: nullable-slot dynamic subscription. When a slot
          ;; is reassigned, the setter unsubs from the old source. Sends
          ;; are nil-message-safe (Cocoa), so callers pass whatever's in
          ;; the slot without pre-checking.
          per-stream-selector (fn [verb nm] (str "cxc_" verb "SubscriberFor_" nm ":"))
          per-stream-with-xf-selector (fn [nm]
                                        (str "cxc_addSubscriberFor_" nm ":withXf:"))
          per-stream-method   (fn [verb body-node-kind]
                                (mapv (fn [nm]
                                        {:node        :objc-method
                                         :selector    (per-stream-selector verb nm)
                                         :return-type "void"
                                         :params      [{:name "sub" :c-type "id"}]
                                         :body        [{:node body-node-kind
                                                        :ivar (stream-subscribers-ivar-name nm)
                                                        :xf-ivar (when (= body-node-kind :stream-remove-sub)
                                                                   (stream-transducers-ivar-name nm))}]})
                                      stream-order))
          per-stream-add-with-xf
          (mapv (fn [nm]
                  {:node        :objc-method
                   :selector    (per-stream-with-xf-selector nm)
                   :return-type "void"
                   ;; xf param stays id-typed so the one subscribe
                   ;; method can accept any payload-shape transducer;
                   ;; the fanout casts on read.
                   :params      [{:name "sub" :c-type "id"}
                                 {:name "xf"  :c-type "id"}]
                   :body        [{:node   :stream-add-sub-with-xf
                                  :ivar   (stream-subscribers-ivar-name nm)
                                  :xf-ivar (stream-transducers-ivar-name nm)}]})
                stream-order)
          generic-method      (fn [verb generic-selector]
                                {:node        :objc-method
                                 :selector    generic-selector
                                 :return-type "void"
                                 :params      [{:name "streamName" :c-type "NSString *"}
                                               {:name "sub"        :c-type "id"}]
                                 :body        [{:node     :stream-add-sub-dispatch
                                                :branches (mapv (fn [nm]
                                                                  {:stream-name nm
                                                                   :selector    (per-stream-selector verb nm)})
                                                                stream-order)}]})
          per-stream-add    (per-stream-method "add"    :stream-add-sub)
          per-stream-remove (per-stream-method "remove" :stream-remove-sub)
          generic-add       (generic-method "add"    "cxc_addSubscriberToStream:sub:")
          generic-remove    (generic-method "remove" "cxc_removeSubscriberFromStream:sub:")]
      {:properties props
       :init-stmts init-stmts
       :methods    (-> emit-methods
                       (into per-stream-add)
                       (into per-stream-remove)
                       (into per-stream-add-with-xf)
                       (conj generic-add generic-remove))})))
