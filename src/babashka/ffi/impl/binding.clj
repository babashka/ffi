(ns ^:no-doc babashka.ffi.impl.binding
  "JVM downcalls through a generated class that holds its handle as a
  constant.

  MethodHandle.invokeWithArguments is the generic path: it checks and boxes
  every argument on each call, about 40ns. Clojure cannot emit invokeExact,
  a generated class can. Each binding is one hidden class whose static
  final field holds the downcall handle. The JIT folds a static final and
  inlines the downcall stub, about 3ns. The bytes vary only by arity and by
  a void return, so one set per shape serves every binding. Doubles and
  floats travel as their raw long bits.

  The handle resolves on the first call: the static final holds the
  invoker of a MutableCallSite whose first target resolves the symbol,
  installs the downcall handle and calls it. The JIT treats the target as
  a constant and recompiles when it changes.

  The bytes come from the Class-File API, java.lang.classfile, final since
  JDK 24.

  babashka.ffi loads this namespace while it loads itself, on the JVM only,
  through requiring-resolve on a quoted symbol. A static require would make
  it reachable in a native image. Do not require this namespace directly."
  (:import [clojure.lang IDeref IFn IPersistentMap Util]
           [java.lang.classfile ClassBuilder ClassFile CodeBuilder]
           [java.lang.constant ClassDesc ConstantDescs MethodTypeDesc]
           [java.lang.foreign Linker MemorySegment SegmentAllocator]
           [java.lang.invoke MethodHandle MethodHandles MethodHandles$Lookup$ClassOption
            MethodType MutableCallSite]
           [java.lang.reflect Constructor]
           [java.util.function Consumer]))

(set! *warn-on-reflection* true)

;; babashka.ffi passes its helpers in, so this namespace depends on nothing
;; and loads in any order

;; -- the handle: every argument a long, the result a long or nothing --------

(def ^:private long-bits->double
  (delay (.findStatic (MethodHandles/lookup) Double "longBitsToDouble"
                      (MethodType/methodType Double/TYPE Long/TYPE))))

(def ^:private double->long-bits
  (delay (.findStatic (MethodHandles/lookup) Double "doubleToRawLongBits"
                      (MethodType/methodType Long/TYPE Double/TYPE))))

(defn- long-bits-handle
  "Adapts downcall handle h so that each argument is a long, doubles and
  floats as raw bits, and the result is a long or void."
  ^MethodHandle [carrier ^MethodHandle h argtypes rettype]
  (let [carriers (mapv carrier argtypes)
        ret ^Class (case (carrier rettype) :void Void/TYPE :long Long/TYPE Double/TYPE)
        params ^"[Ljava.lang.Class;" (into-array Class (map #(if (= :long %) Long/TYPE Double/TYPE)
                                                             carriers))
        h (MethodHandles/explicitCastArguments h (MethodType/methodType ret params))
        h (reduce (fn [^MethodHandle h i]
                    (if (= :long (carriers i))
                      h
                      (MethodHandles/filterArguments
                       h (int i) (into-array MethodHandle [@long-bits->double]))))
                  h
                  (range (count carriers)))]
    (if (identical? Double/TYPE ret)
      (MethodHandles/filterReturnValue h @double->long-bits)
      h)))

(defn- long-type ^MethodType [n void?]
  (MethodType/methodType ^Class (if void? Void/TYPE Long/TYPE)
                         ^"[Ljava.lang.Class;" (into-array Class (repeat n Long/TYPE))))

(defn- lazy-invoker
  "A handle of type t. Its first call runs resolve, installs the handle
  that returns and calls it. Later calls go to that handle."
  ^MethodHandle [^MethodType t resolve]
  (let [site (MutableCallSite. t)
        install (fn [] (let [^MethodHandle h (resolve)] (.setTarget site h) h))
        resolver (-> (.findVirtual (MethodHandles/lookup) IFn "invoke"
                                   (MethodType/methodType Object ^"[Ljava.lang.Class;" (make-array Class 0)))
                     (.bindTo install)
                     (.asType (MethodType/methodType MethodHandle ^"[Ljava.lang.Class;" (make-array Class 0))))]
    (.setTarget site (MethodHandles/foldArguments (MethodHandles/invoker t) resolver))
    (.dynamicInvoker site)))

(def ^:private ^"[Ljava.lang.Class;" no-classes (make-array Class 0))

(defn- following-invoker
  "Returns a handle of type t that calls the handle resolve returns for the
  value of ref. A call that finds another value resolves again."
  ^MethodHandle [^MethodType t ^IDeref ref resolve]
  (let [site (MutableCallSite. t)
        lookup (MethodHandles/lookup)
        ;; constants to the JIT, so the guard costs one read of ref
        value (.bindTo (.findVirtual lookup IDeref "deref" (MethodType/methodType Object no-classes)) ref)
        same (.findStatic lookup Util "identical"
                          (MethodType/methodType Boolean/TYPE ^"[Ljava.lang.Class;" (into-array Class [Object Object])))
        resolve-and-call (volatile! nil)
        install (fn []
                  (let [lib (.deref ref)
                        ^MethodHandle h (resolve lib)
                        same-lib (-> (MethodHandles/insertArguments same 1 (object-array [lib]))
                                     (MethodHandles/foldArguments value))]
                    (.setTarget site (MethodHandles/guardWithTest same-lib h @resolve-and-call))
                    h))
        resolver (-> (.findVirtual lookup IFn "invoke" (MethodType/methodType Object no-classes))
                     (.bindTo install)
                     (.asType (MethodType/methodType MethodHandle no-classes)))]
    (vreset! resolve-and-call (MethodHandles/foldArguments (MethodHandles/invoker t) resolver))
    (.setTarget site @resolve-and-call)
    (.dynamicInvoker site)))

;; Coercers return a primitive long and the return fn takes one, through
;; the IFn$OL and IFn$LO interfaces, so no argument or result is boxed
;; between the caller and the downcall.
(defn- bits-coercer [carrier arg-coercer t]
  (if (= :long (carrier t))
    (arg-coercer t)
    (fn ^long [a] (Double/doubleToRawLongBits (double a)))))

(defn- bits-ret-fn [narrow-ret rettype]
  ;; Resolve the type once, keeping the raw result primitive until conversion.
  (case rettype
    :void (fn [^long _] nil)
    :bool (fn [^long r] (not (zero? (bit-and r 0xFF))))
    (:int :int32) (fn [^long r] (long (unchecked-int r)))
    (:uint :uint32) (fn [^long r] (bit-and r 0xFFFFFFFF))
    :int16 (fn [^long r] (long (unchecked-short r)))
    :uint16 (fn [^long r] (bit-and r 0xFFFF))
    (:int8 :byte :char) (fn [^long r] (long (unchecked-byte r)))
    :uint8 (fn [^long r] (bit-and r 0xFF))
    (:double :float) (fn [^long r] (Double/longBitsToDouble r))
    :pointer (fn [^long r] (narrow-ret :pointer r))
    :string (fn [^long r] (narrow-ret :string r))
    (fn [^long r] r)))

;; -- the class ---------------------------------------------------------------

(defn- cd ^ClassDesc [internal-name] (ClassDesc/ofInternalName internal-name))

(defn- mt ^MethodTypeDesc [^ClassDesc ret & params]
  (MethodTypeDesc/of ret ^"[Ljava.lang.constant.ClassDesc;" (into-array ClassDesc params)))

(def ^:private ^ClassDesc cd-object ConstantDescs/CD_Object)
(def ^:private ^ClassDesc cd-objects (.arrayType ConstantDescs/CD_Object))
(def ^:private ^ClassDesc cd-string ConstantDescs/CD_String)
(def ^:private ^ClassDesc cd-class ConstantDescs/CD_Class)
(def ^:private ^ClassDesc cd-integer ConstantDescs/CD_Integer)
(def ^:private ^ClassDesc cd-mh ConstantDescs/CD_MethodHandle)
(def ^:private ^ClassDesc cd-mhs ConstantDescs/CD_MethodHandles)
(def ^:private ^ClassDesc cd-lookup ConstantDescs/CD_MethodHandles_Lookup)
(def ^:private ^ClassDesc cd-afn (cd "clojure/lang/AFn"))
(def ^:private ^ClassDesc cd-ifn (cd "clojure/lang/IFn"))
(def ^:private ^ClassDesc cd-coercer (cd "clojure/lang/IFn$OL"))
(def ^:private ^ClassDesc cd-ret-fn (cd "clojure/lang/IFn$LO"))
(def ^:private ^ClassDesc cd-imap (cd "clojure/lang/IPersistentMap"))
(def ^:private ^ClassDesc cd-iobj (cd "clojure/lang/IObj"))
(def ^:private ^ClassDesc cd-iseq (cd "clojure/lang/ISeq"))
(def ^:private ^ClassDesc cd-rt (cd "clojure/lang/RT"))

(def ^:private ^ClassDesc cd-long ConstantDescs/CD_long)
(def ^:private ^ClassDesc cd-int ConstantDescs/CD_int)
(def ^:private ^ClassDesc cd-void ConstantDescs/CD_void)
(def ^:private ^ClassDesc cd-segment (cd "java/lang/foreign/MemorySegment"))
(def ^:private ^ClassDesc cd-allocator (cd "java/lang/foreign/SegmentAllocator"))

(defn- consumer ^Consumer [f]
  (reify Consumer (accept [_ b] (f b))))

(defn- method [^ClassBuilder clb name ^MethodTypeDesc type flags f]
  (.withMethodBody clb ^String name type (int flags) (consumer f)))

(defn- class-bytes*
  "Bytes of the class for n arguments. Static finals TARGET, ARITY and STR
  come from the class data: the handle, the arity error fn and the print
  fn. Instance fields hold the coercers, the return fn, the signature for
  errors and printing, and the metadata."
  ^bytes [n void?]
  (let [;; a hidden class shares the package of the lookup that defines it
        this (cd (str "babashka/ffi/impl/Binding" n (if void? "V" "J")))
        static-final (bit-or ClassFile/ACC_PRIVATE ClassFile/ACC_STATIC ClassFile/ACC_FINAL)
        final ClassFile/ACC_FINAL
        ctor (mt cd-void cd-objects cd-object cd-object cd-imap)
        target (apply mt (if void? cd-void cd-long) (repeat n cd-long))
        invoke (apply mt cd-object (repeat n cd-object))
        throw-arity (mt cd-object cd-int)]
    (.build (ClassFile/of) this
            (consumer
             (fn [^ClassBuilder clb]
               (.withFlags clb (int (bit-or ClassFile/ACC_PUBLIC ClassFile/ACC_FINAL)))
               (.withSuperclass clb cd-afn)
               (.withInterfaceSymbols clb ^"[Ljava.lang.constant.ClassDesc;" (into-array ClassDesc [(cd "clojure/lang/Fn") cd-iobj]))
               (doseq [[flags field type] (concat [[static-final "TARGET" cd-mh]
                                                   [static-final "ARITY" cd-ifn]
                                                   [static-final "STR" cd-ifn]
                                                   [final "cs" cd-objects]
                                                   [final "ret" cd-ret-fn]
                                                   [final "info" cd-object]
                                                   [final "m" cd-imap]]
                                                  (map (fn [i] [final (str "c" i) cd-coercer]) (range n)))]
                 (.withField clb ^String field ^ClassDesc type (int flags)))
               (method clb "<clinit>" (mt cd-void) ClassFile/ACC_STATIC
                       (fn [^CodeBuilder cob]
                         (.invokestatic cob cd-mhs "lookup" (mt cd-lookup))
                         (.loadConstant cob "_")
                         (.loadConstant cob ^ClassDesc cd-objects)
                         (.invokestatic cob cd-mhs "classData" (mt cd-object cd-lookup cd-string cd-class))
                         (.checkcast cob cd-objects)
                         (doseq [[i field type] [[0 "TARGET" cd-mh] [1 "ARITY" cd-ifn] [2 "STR" cd-ifn]]]
                           (when (< i 2) (.dup cob))
                           (.loadConstant cob (int i))
                           (.aaload cob)
                           (.checkcast cob ^ClassDesc type)
                           (.putstatic cob this field type))
                         (.return_ cob)))
               (method clb "<init>" ctor ClassFile/ACC_PUBLIC
                       (fn [^CodeBuilder cob]
                         (.aload cob 0)
                         (.invokespecial cob cd-afn "<init>" (mt cd-void))
                         (doseq [[slot field type cast] [[1 "cs" cd-objects nil]
                                                         [2 "ret" cd-ret-fn cd-ret-fn]
                                                         [3 "info" cd-object nil]
                                                         [4 "m" cd-imap nil]]]
                           (.aload cob 0)
                           (.aload cob slot)
                           (when cast (.checkcast cob ^ClassDesc cast))
                           (.putfield cob this field type))
                         (dotimes [i n]
                           (.aload cob 0)
                           (.aload cob 1)
                           (.loadConstant cob (int i))
                           (.aaload cob)
                           (.checkcast cob cd-coercer)
                           (.putfield cob this (str "c" i) cd-coercer))
                         (.return_ cob)))
               (method clb "invoke" invoke ClassFile/ACC_PUBLIC
                       (fn [^CodeBuilder cob]
                         (when-not void?
                           (.aload cob 0)
                           (.getfield cob this "ret" cd-ret-fn))
                         (.getstatic cob this "TARGET" cd-mh)
                         (dotimes [i n]
                           (.aload cob 0)
                           (.getfield cob this (str "c" i) cd-coercer)
                           (.aload cob (inc i))
                           (.invokeinterface cob cd-coercer "invokePrim" (mt cd-long cd-object)))
                         (.invokevirtual cob cd-mh "invokeExact" target)
                         (if void?
                           (.aconst_null cob)
                           (.invokeinterface cob cd-ret-fn "invokePrim" (mt cd-object cd-long)))
                         (.areturn cob)))
               (method clb "throwArity" throw-arity ClassFile/ACC_PUBLIC
                       (fn [^CodeBuilder cob]
                         (.getstatic cob this "ARITY" cd-ifn)
                         (.aload cob 0)
                         (.getfield cob this "info" cd-object)
                         (.iload cob 1)
                         (.invokestatic cob cd-integer "valueOf" (mt cd-integer cd-int))
                         (.invokeinterface cob cd-ifn "invoke" (mt cd-object cd-object cd-object))
                         (.areturn cob)))
               ;; AFn reports 21 for any call beyond 20 arguments: count them here
               (method clb "invoke" (apply mt cd-object (concat (repeat 20 cd-object) [cd-objects])) ClassFile/ACC_PUBLIC
                       (fn [^CodeBuilder cob]
                         (.aload cob 0)
                         (.bipush cob 20)
                         (.aload cob 21)
                         (.arraylength cob)
                         (.iadd cob)
                         (.invokevirtual cob this "throwArity" throw-arity)
                         (.areturn cob)))
               (method clb "applyTo" (mt cd-object cd-iseq) ClassFile/ACC_PUBLIC
                       (fn [^CodeBuilder cob]
                         (let [matches (.newLabel cob)]
                           (.aload cob 1)
                           (.invokestatic cob cd-rt "count" (mt cd-int cd-object))
                           (.dup cob)
                           (.istore cob 2)
                           (.loadConstant cob (int n))
                           (.if_icmpeq cob matches)
                           (.aload cob 0)
                           (.iload cob 2)
                           (.invokevirtual cob this "throwArity" throw-arity)
                           (.areturn cob)
                           (.labelBinding cob matches)
                           (.aload cob 0)
                           (.aload cob 1)
                           (.invokestatic cob cd-afn "applyToHelper" (mt cd-object cd-ifn cd-iseq))
                           (.areturn cob))))
               (method clb "toString" (mt cd-string) ClassFile/ACC_PUBLIC
                       (fn [^CodeBuilder cob]
                         (.getstatic cob this "STR" cd-ifn)
                         (.aload cob 0)
                         (.getfield cob this "info" cd-object)
                         (.invokeinterface cob cd-ifn "invoke" (mt cd-object cd-object))
                         (.checkcast cob cd-string)
                         (.areturn cob)))
               (method clb "meta" (mt cd-imap) ClassFile/ACC_PUBLIC
                       (fn [^CodeBuilder cob]
                         (.aload cob 0)
                         (.getfield cob this "m" cd-imap)
                         (.areturn cob)))
               (method clb "withMeta" (mt cd-iobj cd-imap) ClassFile/ACC_PUBLIC
                       (fn [^CodeBuilder cob]
                         (.new_ cob this)
                         (.dup cob)
                         (doseq [[field type] [["cs" cd-objects] ["ret" cd-ret-fn] ["info" cd-object]]]
                           (.aload cob 0)
                           (.getfield cob this field type))
                         (.aload cob 1)
                         (.invokespecial cob this "<init>" ctor)
                         (.areturn cob))))))))

(def ^:private class-bytes (memoize class-bytes*))

(def ^:private no-options (make-array MethodHandles$Lookup$ClassOption 0))

(defn make-binding
  "The binding for pd, a delayed handle whose arguments are longs and whose
  result is a long or void: an instance of the class generated for that
  arity. cs holds one coercer per argument, ret converts the result, m is
  the metadata. sym, argtypes and rettype name the binding in errors and
  printing, through the :arity-ex and :binding-string fns in helpers. The
  handle resolves on the first call. An :invoker in helpers replaces pd."
  [pd ^objects cs ret m sym argtypes rettype {:keys [arity-ex binding-string invoker]}]
  (let [n (alength cs)
        void? (= :void rettype)
        ;; Displayed argtypes can include :&.
        info {:sym sym :argtypes argtypes :rettype rettype :arity n}
        data (object-array
              [(or invoker (lazy-invoker (long-type n void?) #(force pd)))
               (fn [info got] (throw (arity-ex (:sym info) (:arity info) got)))
               (fn [info] (binding-string (:sym info) (:argtypes info) (:rettype info)))])
        cls (.lookupClass (.defineHiddenClassWithClassData (MethodHandles/lookup)
                                                           ^bytes (class-bytes n void?)
                                                           data true no-options))
        ^Constructor ctor (.getConstructor ^Class cls
                                           (into-array Class [(class cs) Object Object IPersistentMap]))]
    (.newInstance ctor (object-array [cs ret info m]))))

;; -- structs by value ---------------------------------------------------------
;;
;; A struct argument travels as a MemorySegment, and a struct return takes a
;; SegmentAllocator in front of the arguments, so this class has one slot per
;; handle parameter: a long for a scalar, an object for a segment or an
;; allocator. babashka.ffi owns the arena, encodes each struct into a segment
;; and decodes the result; this class only makes the call.

(def ^:private slot-letter {:long "J" :segment "S" :allocator "A"})
(def ^:private slot-desc {:long cd-long :segment cd-segment :allocator cd-allocator})
(def ^:private ret-desc {:void cd-void :long cd-long :segment cd-segment})

(defn- struct-class-bytes*
  "Bytes of the class for these slots and return kind. The static final
  TARGET comes from the class data. An instance holds one coercer per :long
  slot, and the return fn for a :long return."
  ^bytes [slots ret-kind]
  (let [n (count slots)
        this (cd (str "babashka/ffi/impl/Struct"
                      (apply str (map slot-letter slots))
                      (ret-kind {:void "V" :long "J" :segment "S"})))
        static-final (bit-or ClassFile/ACC_PRIVATE ClassFile/ACC_STATIC ClassFile/ACC_FINAL)
        final ClassFile/ACC_FINAL
        ctor (mt cd-void cd-objects cd-object)
        target (apply mt (ret-desc ret-kind) (map slot-desc slots))
        invoke (apply mt cd-object (repeat n cd-object))
        long-slots (filterv #(= :long (nth slots %)) (range n))]
    (.build (ClassFile/of) this
            (consumer
             (fn [^ClassBuilder clb]
               (.withFlags clb (int (bit-or ClassFile/ACC_PUBLIC ClassFile/ACC_FINAL)))
               (.withSuperclass clb cd-afn)
               (.withInterfaceSymbols clb ^"[Ljava.lang.constant.ClassDesc;"
                                      (into-array ClassDesc [(cd "clojure/lang/Fn")]))
               (doseq [[flags field type] (concat [[static-final "TARGET" cd-mh]
                                                   [final "ret" cd-ret-fn]]
                                                  (map (fn [i] [final (str "c" i) cd-coercer])
                                                       long-slots))]
                 (.withField clb ^String field ^ClassDesc type (int flags)))
               (method clb "<clinit>" (mt cd-void) ClassFile/ACC_STATIC
                       (fn [^CodeBuilder cob]
                         (.invokestatic cob cd-mhs "lookup" (mt cd-lookup))
                         (.loadConstant cob "_")
                         (.loadConstant cob ^ClassDesc cd-mh)
                         (.invokestatic cob cd-mhs "classData" (mt cd-object cd-lookup cd-string cd-class))
                         (.checkcast cob cd-mh)
                         (.putstatic cob this "TARGET" cd-mh)
                         (.return_ cob)))
               (method clb "<init>" ctor ClassFile/ACC_PUBLIC
                       (fn [^CodeBuilder cob]
                         (.aload cob 0)
                         (.invokespecial cob cd-afn "<init>" (mt cd-void))
                         (.aload cob 0)
                         (.aload cob 2)
                         (.checkcast cob cd-ret-fn)
                         (.putfield cob this "ret" cd-ret-fn)
                         (doseq [i long-slots]
                           (.aload cob 0)
                           (.aload cob 1)
                           (.loadConstant cob (int i))
                           (.aaload cob)
                           (.checkcast cob cd-coercer)
                           (.putfield cob this (str "c" i) cd-coercer))
                         (.return_ cob)))
               (method clb "invoke" invoke ClassFile/ACC_PUBLIC
                       (fn [^CodeBuilder cob]
                         (when (= :long ret-kind)
                           (.aload cob 0)
                           (.getfield cob this "ret" cd-ret-fn))
                         (.getstatic cob this "TARGET" cd-mh)
                         (dotimes [i n]
                           (case (nth slots i)
                             :long (do (.aload cob 0)
                                       (.getfield cob this (str "c" i) cd-coercer)
                                       (.aload cob (inc i))
                                       (.invokeinterface cob cd-coercer "invokePrim" (mt cd-long cd-object)))
                             :segment (do (.aload cob (inc i)) (.checkcast cob cd-segment))
                             :allocator (do (.aload cob (inc i)) (.checkcast cob cd-allocator))))
                         (.invokevirtual cob cd-mh "invokeExact" target)
                         (case ret-kind
                           :void (.aconst_null cob)
                           :long (.invokeinterface cob cd-ret-fn "invokePrim" (mt cd-object cd-long))
                           ;; the segment is already an Object on the stack
                           :segment nil)
                         (.areturn cob))))))))

(def ^:private struct-class-bytes (memoize struct-class-bytes*))

(defn- struct-handle
  "Adapts downcall handle h to the slots: a scalar argument becomes a long,
  doubles and floats as raw bits, a struct argument stays a MemorySegment
  and an allocator a SegmentAllocator. The result becomes a long, a
  MemorySegment or nothing. types holds the argtype of each :long slot and
  nil elsewhere."
  ^MethodHandle [carrier ^MethodHandle h slots types ret-kind rettype]
  (let [double-ret? (and (= :long ret-kind) (not= :long (carrier rettype)))
        cast-params ^"[Ljava.lang.Class;"
        (into-array Class (map (fn [slot t]
                                 (case slot
                                   :allocator SegmentAllocator
                                   :segment MemorySegment
                                   :long (if (= :long (carrier t)) Long/TYPE Double/TYPE)))
                               slots types))
        cast-ret ^Class (case ret-kind
                          :void Void/TYPE
                          :segment MemorySegment
                          :long (if double-ret? Double/TYPE Long/TYPE))
        h (MethodHandles/explicitCastArguments h (MethodType/methodType cast-ret cast-params))
        h (reduce (fn [^MethodHandle h i]
                    (if (and (= :long (nth slots i))
                             (not= :long (carrier (nth types i))))
                      (MethodHandles/filterArguments
                       h (int i) (into-array MethodHandle [@long-bits->double]))
                      h))
                  h
                  (range (count slots)))]
    (if double-ret?
      (MethodHandles/filterReturnValue h @double->long-bits)
      h)))

(defn- slot-method-type
  "The type the generated class calls invokeExact with, which the adapted
  handle must have exactly."
  ^MethodType [slots ret-kind]
  (MethodType/methodType
   ^Class (case ret-kind :void Void/TYPE :segment MemorySegment :long Long/TYPE)
   ^"[Ljava.lang.Class;"
   (into-array Class (map {:long Long/TYPE :segment MemorySegment :allocator SegmentAllocator}
                          slots))))

(def ^:private max-struct-arity
  "AFn invokes with at most 20 arguments, and a struct return takes one of
  the slots for its allocator."
  20)

(defn struct-invoker
  "Returns a function of the handle's slots, or nil for a signature with
  more of them than a generated class takes. slots names each parameter,
  :allocator, :segment or :long, and types holds the argtype at each :long
  slot. ret-kind is :long, :segment or :void.

  The caller owns the arena: it passes it for an :allocator slot, a
  MemorySegment for a :segment slot and its own value for a :long slot, and
  decodes a returned MemorySegment itself. raw is a delay of the downcall
  handle. helpers holds the babashka.ffi fns :carrier, :arg-coercer and
  :narrow-ret."
  [{:keys [carrier arg-coercer narrow-ret]} raw slots types ret-kind rettype]
  (when (<= (count slots) max-struct-arity)
    (let [pd (delay (struct-handle carrier @raw slots types ret-kind rettype))
          cs (object-array (map (fn [slot t]
                                  (when (= :long slot) (bits-coercer carrier arg-coercer t)))
                                slots types))
          ret (when (= :long ret-kind) (bits-ret-fn narrow-ret rettype))
          cls (.lookupClass (.defineHiddenClassWithClassData
                             (MethodHandles/lookup)
                             ^bytes (struct-class-bytes slots ret-kind)
                             (lazy-invoker (slot-method-type slots ret-kind) #(force pd))
                             true no-options))
          ^Constructor ctor (.getConstructor ^Class cls (into-array Class [(class cs) Object]))]
      (.newInstance ctor (object-array [cs ret])))))

(defn jvm-cfn
  "Creates a JVM binding with declared types for up to 20 arguments.
  helpers holds the babashka.ffi fns :carrier,
  :arg-coercer, :narrow-ret, :with-string-args, :descriptor,
  :require-symbol, :linker, :arity-ex, :binding-string,
  :binding-with-meta and :follows?.

  opts accepts :first-variadic for the number of fixed parameters.
  :sym and :argtypes override the symbol and signature in errors and printing."
  ([helpers lib sym argtypes rettype] (jvm-cfn helpers lib sym argtypes rettype nil))
  ([{:keys [carrier arg-coercer narrow-ret with-string-args descriptor require-symbol linker
            binding-with-meta follows?]
     :as helpers}
    lib sym argtypes rettype {:keys [first-variadic] :as opts}]
   (let [m {:babashka.ffi/backend :ffm}
         shown-sym (:sym opts sym)
         shown-argtypes (:argtypes opts argtypes)
         options (if first-variadic
                   (into-array java.lang.foreign.Linker$Option
                               [(java.lang.foreign.Linker$Option/firstVariadicArg (int first-variadic))])
                   (make-array java.lang.foreign.Linker$Option 0))
         resolve (fn [lib]
                   (long-bits-handle carrier
                                     (.downcallHandle ^Linker (linker)
                                                      (require-symbol lib sym)
                                                      (descriptor argtypes rettype)
                                                      options)
                                     argtypes rettype))
         pd (delay (resolve lib))
         helpers (cond-> helpers
                   (and (string? sym) (follows? lib))
                   (assoc :invoker
                          (following-invoker (long-type (count argtypes) (= :void rettype)) lib
                                             (fn [value] (resolve (fn [] value))))))
         fixed (make-binding pd
                             (object-array (map #(bits-coercer carrier arg-coercer %) argtypes))
                             (bits-ret-fn narrow-ret rettype)
                             m shown-sym shown-argtypes rettype helpers)]
     (if (some #(= :string %) argtypes)
       ;; strings need a temporary arena that has to outlive the call
       (let [n (count argtypes)
             arity-ex (:arity-ex helpers)]
         (binding-with-meta (fn [& args]
                              ;; Check arity before with-string-args truncates surplus arguments.
                              (when-not (= n (count args))
                                (throw (arity-ex shown-sym n (count args))))
                              (with-string-args argtypes (vec args) #(apply fixed %)))
                            m shown-sym shown-argtypes rettype))
       fixed))))
