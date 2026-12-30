(ns babashka.ffi
  "Call functions in native shared libraries.

  Load a library, bind C functions with explicit argument and return types,
  and manage native memory:

      (require '[babashka.ffi :as ffi])
      (ffi/load-system-library \"sqlite3\")
      (def sqlite3-open (ffi/cfn \"sqlite3_open\" [:string :pointer] :int))
      (with-open [arena (ffi/confined-arena)]
        (let [pp (ffi/alloc arena :pointer)]
          (sqlite3-open \"x.db\" pp)
          (ffi/read pp :pointer)))

  Every allocation belongs to an arena. The arena controls the lifetime of
  the memory.

  Use these type keywords:

      :void
      :int :uint :long :ulong :int8 :uint8 :int16 :uint16 :int32
      :uint32 :int64 :uint64 :size_t :ssize_t :char :byte
      :bool :pointer :string :double :float

  A pointer is a native java.lang.foreign.MemorySegment with a size. read and
  write check each access against this size. Pointers from C have size zero.
  Use reinterpret to specify their size before access.

  :bool represents a one-byte C boolean and returns true or false.
  For predicates declared to return C int, use :int and test with zero?.

  A layout describes memory: [:struct [[name type] ...]] for a struct and
  [:array type n] for a fixed array. read returns a struct as a map and an
  array as a vector. write accepts a map for a struct and a sequence for an
  array. A field of a struct can be either, so `char name[32]` is
  [:name [:array :char 32]].

  [:union [[name type] ...]] describes a C union. read returns a union as a
  pointer to its bytes. Read the active member from that pointer using its
  type. write takes a [member value] pair. Unions cannot be passed by value.

  Use place to select a layout member by name or by a path of names and array
  indices. Pass the result to read or write instead of a type. A place stores
  the member's offset and type.

  read-array and write-array copy elements of one scalar type between
  native memory and a Java array of that width, as a memcpy.

  Use a layout in a function signature to pass or return a struct by value.
  Represent struct values as maps:

      (ffi/defcfn c-div \"div\" [:int :int] [:struct [[:quot :int] [:rem :int]]])
      (c-div 7 2)   ;=> {:quot 3 :rem 1}

  On the JVM, struct calls use the FFM linker and need only the JDK. Native
  images use libffi for struct calls. See doc/guide.md.

  Native images compile a fixed set of fast call shapes: up to six
  arguments, at most three mixed floating-point arguments or four of the
  same floating-point type, up to 10 integer or pointer arguments, and a
  :float return with up to four arguments. A fixed signature outside this
  set requires libffi. Binding fails if libffi is unavailable.

  Native images use libffi for every variadic call. Without libffi, a
  variadic call throws. In a native image, callbacks support up to four
  arguments with at most two :double arguments, or up to six
  integer and pointer arguments. Callbacks do not support :float. The
  callback return type must be :void, an integer type, :pointer, or :double.
  Argument order does not affect these limits. See doc/guide.md for details
  and workarounds.

  Add :& to argtypes to declare a variadic C function. The types before :& are
  the fixed parameters. Types after :& declare the tail once. With no types
  after :&, each call infers the tail types from its values.
  Integers and pointers use 64-bit integers. C promotion converts floats to
  doubles. Strings use C strings:

      (ffi/defcfn c-open \"open\" [:string :int :&] :int)
      (c-open path O_RDONLY)         ; empty tail
      (c-open path flags 0644)       ; one-int tail, same binding"
  (:refer-clojure :exclude [read with-open])
  (:require [clojure.string :as str])
  (:import [java.lang.foreign Arena FunctionDescriptor Linker
            MemoryLayout MemorySegment SegmentAllocator SymbolLookup ValueLayout]
           [java.lang.invoke MethodHandle MethodHandles MethodType]))

(set! *warn-on-reflection* true)

;; Everything that touches Linker/handles is lazy: creating downcall handles or
;; upcall stubs during build-time class initialization is forbidden in a native
;; image (addresses would be baked into the image heap).
(def ^:private linker* (delay (Linker/nativeLinker)))

;; A binding carries metadata, :babashka.ffi/backend. with-meta on a fn
;; returns a wrapper that routes every call through applyTo with a fresh
;; argument seq, so a binding is this type instead: the calls delegate
;; directly. A call with the wrong number of arguments names the symbol,
;; and the binding prints as its signature.
(defn- arity-ex [sym expects got]
  (ex-info (str "babashka.ffi: " sym " expects " expects " args, got " got)
           {:symbol sym}))

(defn- binding-string [sym argtypes rettype]
  (str sym " " (pr-str argtypes) " -> " rettype))

(defn- follows?
  "Returns true if a binding follows the value of lib, as with an atom or a var."
  [lib]
  (instance? clojure.lang.IRef lib))

(deftype Resolved [lib f])

(defn- current-binding
  "Returns the binding for the current value of ref."
  ^clojure.lang.IFn [^clojure.lang.IDeref ref make ^clojure.lang.Volatile current]
  (let [lib (.deref ref)
        ^Resolved r (.deref current)]
    (if (and r (identical? lib (.-lib r)))
      (.-f r)
      (let [f (make (fn [] lib))]
        (.reset current (Resolved. lib f))
        f))))

;; With a ref, a call goes to the binding for the current value of ref instead of
;; f. Threads that see a new value at the same time can each make a binding, and
;; the last one is kept.
(deftype Binding [^clojure.lang.IFn f m sym argtypes rettype ^long arity ref make current]
  clojure.lang.Fn
  clojure.lang.IFn
  (invoke [_]
    (if (or (== arity -1) (== arity 0)) (.invoke (if ref (current-binding ref make current) f)) (throw (arity-ex sym arity 0))))
  (invoke [_ a0]
    (if (or (== arity -1) (== arity 1)) (.invoke (if ref (current-binding ref make current) f) a0) (throw (arity-ex sym arity 1))))
  (invoke [_ a0 a1]
    (if (or (== arity -1) (== arity 2)) (.invoke (if ref (current-binding ref make current) f) a0 a1) (throw (arity-ex sym arity 2))))
  (invoke [_ a0 a1 a2]
    (if (or (== arity -1) (== arity 3)) (.invoke (if ref (current-binding ref make current) f) a0 a1 a2) (throw (arity-ex sym arity 3))))
  (invoke [_ a0 a1 a2 a3]
    (if (or (== arity -1) (== arity 4)) (.invoke (if ref (current-binding ref make current) f) a0 a1 a2 a3) (throw (arity-ex sym arity 4))))
  (invoke [_ a0 a1 a2 a3 a4]
    (if (or (== arity -1) (== arity 5)) (.invoke (if ref (current-binding ref make current) f) a0 a1 a2 a3 a4) (throw (arity-ex sym arity 5))))
  (invoke [_ a0 a1 a2 a3 a4 a5]
    (if (or (== arity -1) (== arity 6)) (.invoke (if ref (current-binding ref make current) f) a0 a1 a2 a3 a4 a5) (throw (arity-ex sym arity 6))))
  (invoke [_ a0 a1 a2 a3 a4 a5 a6]
    (if (or (== arity -1) (== arity 7)) (.invoke (if ref (current-binding ref make current) f) a0 a1 a2 a3 a4 a5 a6) (throw (arity-ex sym arity 7))))
  (invoke [_ a0 a1 a2 a3 a4 a5 a6 a7]
    (if (or (== arity -1) (== arity 8)) (.invoke (if ref (current-binding ref make current) f) a0 a1 a2 a3 a4 a5 a6 a7) (throw (arity-ex sym arity 8))))
  (invoke [_ a0 a1 a2 a3 a4 a5 a6 a7 a8]
    (if (or (== arity -1) (== arity 9)) (.invoke (if ref (current-binding ref make current) f) a0 a1 a2 a3 a4 a5 a6 a7 a8) (throw (arity-ex sym arity 9))))
  (invoke [_ a0 a1 a2 a3 a4 a5 a6 a7 a8 a9]
    (if (or (== arity -1) (== arity 10)) (.invoke (if ref (current-binding ref make current) f) a0 a1 a2 a3 a4 a5 a6 a7 a8 a9) (throw (arity-ex sym arity 10))))
  (invoke [_ a0 a1 a2 a3 a4 a5 a6 a7 a8 a9 a10]
    (if (or (== arity -1) (== arity 11)) (.invoke (if ref (current-binding ref make current) f) a0 a1 a2 a3 a4 a5 a6 a7 a8 a9 a10) (throw (arity-ex sym arity 11))))
  (invoke [_ a0 a1 a2 a3 a4 a5 a6 a7 a8 a9 a10 a11]
    (if (or (== arity -1) (== arity 12)) (.invoke (if ref (current-binding ref make current) f) a0 a1 a2 a3 a4 a5 a6 a7 a8 a9 a10 a11) (throw (arity-ex sym arity 12))))
  (invoke [_ a0 a1 a2 a3 a4 a5 a6 a7 a8 a9 a10 a11 a12]
    (if (or (== arity -1) (== arity 13)) (.invoke (if ref (current-binding ref make current) f) a0 a1 a2 a3 a4 a5 a6 a7 a8 a9 a10 a11 a12) (throw (arity-ex sym arity 13))))
  (invoke [_ a0 a1 a2 a3 a4 a5 a6 a7 a8 a9 a10 a11 a12 a13]
    (if (or (== arity -1) (== arity 14)) (.invoke (if ref (current-binding ref make current) f) a0 a1 a2 a3 a4 a5 a6 a7 a8 a9 a10 a11 a12 a13) (throw (arity-ex sym arity 14))))
  (invoke [_ a0 a1 a2 a3 a4 a5 a6 a7 a8 a9 a10 a11 a12 a13 a14]
    (if (or (== arity -1) (== arity 15)) (.invoke (if ref (current-binding ref make current) f) a0 a1 a2 a3 a4 a5 a6 a7 a8 a9 a10 a11 a12 a13 a14) (throw (arity-ex sym arity 15))))
  (invoke [_ a0 a1 a2 a3 a4 a5 a6 a7 a8 a9 a10 a11 a12 a13 a14 a15]
    (if (or (== arity -1) (== arity 16)) (.invoke (if ref (current-binding ref make current) f) a0 a1 a2 a3 a4 a5 a6 a7 a8 a9 a10 a11 a12 a13 a14 a15) (throw (arity-ex sym arity 16))))
  (invoke [_ a0 a1 a2 a3 a4 a5 a6 a7 a8 a9 a10 a11 a12 a13 a14 a15 a16]
    (if (or (== arity -1) (== arity 17)) (.invoke (if ref (current-binding ref make current) f) a0 a1 a2 a3 a4 a5 a6 a7 a8 a9 a10 a11 a12 a13 a14 a15 a16) (throw (arity-ex sym arity 17))))
  (invoke [_ a0 a1 a2 a3 a4 a5 a6 a7 a8 a9 a10 a11 a12 a13 a14 a15 a16 a17]
    (if (or (== arity -1) (== arity 18)) (.invoke (if ref (current-binding ref make current) f) a0 a1 a2 a3 a4 a5 a6 a7 a8 a9 a10 a11 a12 a13 a14 a15 a16 a17) (throw (arity-ex sym arity 18))))
  (invoke [_ a0 a1 a2 a3 a4 a5 a6 a7 a8 a9 a10 a11 a12 a13 a14 a15 a16 a17 a18]
    (if (or (== arity -1) (== arity 19)) (.invoke (if ref (current-binding ref make current) f) a0 a1 a2 a3 a4 a5 a6 a7 a8 a9 a10 a11 a12 a13 a14 a15 a16 a17 a18) (throw (arity-ex sym arity 19))))
  (invoke [_ a0 a1 a2 a3 a4 a5 a6 a7 a8 a9 a10 a11 a12 a13 a14 a15 a16 a17 a18 a19]
    (if (or (== arity -1) (== arity 20)) (.invoke (if ref (current-binding ref make current) f) a0 a1 a2 a3 a4 a5 a6 a7 a8 a9 a10 a11 a12 a13 a14 a15 a16 a17 a18 a19) (throw (arity-ex sym arity 20))))
  (invoke [_ a0 a1 a2 a3 a4 a5 a6 a7 a8 a9 a10 a11 a12 a13 a14 a15 a16 a17 a18 a19 ^objects more]
    (if (== arity -1)
      (.applyTo (if ref (current-binding ref make current) f) (concat [a0 a1 a2 a3 a4 a5 a6 a7 a8 a9 a10 a11 a12 a13 a14 a15 a16 a17 a18 a19] (seq more)))
      (throw (arity-ex sym arity (+ 20 (alength more))))))
  (applyTo [_ args]
    (if (or (== arity -1) (== arity (count args)))
      (.applyTo (if ref (current-binding ref make current) f) args)
      (throw (arity-ex sym arity (count args)))))
  (call [_] (if (or (== arity -1) (== arity 0)) (.invoke (if ref (current-binding ref make current) f)) (throw (arity-ex sym arity 0))))
  (run [_] (if (or (== arity -1) (== arity 0)) (.invoke (if ref (current-binding ref make current) f)) (throw (arity-ex sym arity 0))))
  clojure.lang.IObj
  (meta [_] m)
  (withMeta [_ m2] (Binding. f m2 sym argtypes rettype arity ref make current))
  Object
  (toString [_] (binding-string sym argtypes rettype)))

(alter-meta! #'->Resolved assoc :private true)
(alter-meta! #'->Binding assoc :private true)

(defn- binding-with-meta
  "Wraps binding f in a Binding: meta m, the symbol and signature for
  errors and printing. A variadic signature leaves the arity check to f.
  With a ref, calls the binding that make returns for the value of ref instead
  of f."
  ([f m sym argtypes rettype] (binding-with-meta f m sym argtypes rettype nil nil))
  ([f m sym argtypes rettype ref make]
   (->Binding f m sym argtypes rettype
              (if (some #(= :& %) argtypes) -1 (count argtypes))
              ref make (when ref (volatile! nil)))))

(def ^:private long-carrier?
  #{:int :uint :long :ulong :int8 :uint8 :int16 :uint16 :int32 :uint32
    :int64 :uint64 :size_t :ssize_t :char :byte :pointer :string :bool})

(defn- carrier [t]
  (cond (long-carrier? t) :long
        (= :double t) :double
        (= :float t) :float
        (= :void t) :void
        :else (throw (ex-info (str "babashka.ffi: unknown type " t) {:type t}))))

(defn- carrier-class ^Class [t]
  (case (carrier t)
    :long Long/TYPE :double Double/TYPE :float Float/TYPE :void Void/TYPE))

(declare ^:private signature-layout)

(defn- carrier-handle
  "Adapts downcall handle h so that its parameters and result are the
  carriers. The descriptor names each type at the width C gives it, and the
  generic invoker takes the boxed value of a carrier, so the two are cast
  into line here."
  ^MethodHandle [^MethodHandle h argtypes rettype]
  (MethodHandles/explicitCastArguments
   h (MethodType/methodType ^Class (carrier-class rettype)
                            ^"[Ljava.lang.Class;" (into-array Class (map carrier-class argtypes)))))

(def ^:private signature-layout
  "The FFM layout of each type in a signature, at the width C gives it.

  An argument that stays in a register is read from its low bits, so a
  narrow integer described as a long arrives intact. One that runs out of
  registers does not: macOS on AArch64 packs a stack slot to the width of
  the argument, so a long in place of an int moves every argument after it
  and the callee reads the wrong bytes.

  A pointer keeps the long carrier. It is eight bytes either way, and an
  ADDRESS would make the handle take a MemorySegment where every call path
  here passes a long."
  {:int ValueLayout/JAVA_INT :uint ValueLayout/JAVA_INT
   :int32 ValueLayout/JAVA_INT :uint32 ValueLayout/JAVA_INT
   :int16 ValueLayout/JAVA_SHORT :uint16 ValueLayout/JAVA_SHORT
   :int8 ValueLayout/JAVA_BYTE :uint8 ValueLayout/JAVA_BYTE
   :byte ValueLayout/JAVA_BYTE :char ValueLayout/JAVA_BYTE
   :bool ValueLayout/JAVA_BYTE
   :long ValueLayout/JAVA_LONG :ulong ValueLayout/JAVA_LONG
   :int64 ValueLayout/JAVA_LONG :uint64 ValueLayout/JAVA_LONG
   :size_t ValueLayout/JAVA_LONG :ssize_t ValueLayout/JAVA_LONG
   :pointer ValueLayout/JAVA_LONG :string ValueLayout/JAVA_LONG
   :float ValueLayout/JAVA_FLOAT :double ValueLayout/JAVA_DOUBLE})

(def ^:private variadic-tail-types
  "The types a declared variadic tail may name. C promotes every variadic
  argument: a float becomes a double and an integer narrower than int
  becomes an int, so those widths cannot be passed and are refused with the
  promoted type to use. A struct layout is also a tail type."
  #{:int :uint :int32 :uint32 :long :ulong :int64 :uint64 :size_t :ssize_t
    :pointer :string :double})

(defn- check-variadic-marker
  "Validates use of the :& variadic marker. Returns nil for a plain
  signature. For a variadic one returns [fixed tail]: the types before :&,
  and the types after it. An empty tail means the tail is inferred from
  the values on each call; a non-empty one declares the shape once."
  [argtypes]
  (let [i (.indexOf ^java.util.List argtypes :&)]
    (when-not (neg? i)
      (let [fixed (subvec argtypes 0 i)
            tail (subvec argtypes (inc i))]
        (when (some #(= :& %) tail)
          (throw (ex-info "babashka.ffi: :& appears twice" {:argtypes argtypes})))
        (when (zero? (count fixed))
          (throw (ex-info "babashka.ffi: a variadic signature needs at least one fixed argtype before :&"
                          {:argtypes argtypes})))
        (doseq [t tail]
          ;; check-by-value! has already refused an array or a union layout
          (when-not (or (vector? t) (contains? variadic-tail-types t))
            (throw (ex-info (str "babashka.ffi: " (pr-str t) " cannot be a variadic tail type: C promotes it"
                                 (case t
                                   :float " to :double"
                                   (:int8 :uint8 :int16 :uint16 :byte :char :bool) " to :int"
                                   "")
                                 "; declare " (pr-str (case t :float :double
                                                            (:int8 :uint8 :int16 :uint16 :byte :char :bool) :int
                                                            t)))
                            {:argtypes argtypes :type t}))))
        [fixed tail]))))

(defn- tail-type
  "The inferred type of one variadic tail value. Sound because C promotes
  variadic floats to double and small ints to int, and every integer width
  and pointer shares the 64-bit carrier."
  [v]
  (cond
    (or (integer? v) (nil? v) (instance? MemorySegment v)) :long
    (float? v) :double
    (ratio? v) :double
    (string? v) :string
    :else (throw (ex-info (str "babashka.ffi: cannot infer variadic tail type of " (type v))
                          {:value v}))))

(defn- descriptor ^FunctionDescriptor [argtypes rettype]
  (let [args (into-array MemoryLayout (map signature-layout argtypes))]
    (if (= :void rettype)
      (FunctionDescriptor/ofVoid args)
      (FunctionDescriptor/of (signature-layout rettype) args))))

(def ^:private carrier-value-layout
  {:long ValueLayout/JAVA_LONG :double ValueLayout/JAVA_DOUBLE
   :float ValueLayout/JAVA_FLOAT})

(def ^:private narrow-int?
  "The integer types C gives fewer than eight bytes."
  #{:int :uint :int32 :uint32 :int16 :uint16 :int8 :uint8 :byte :char})

(defn- carrier-descriptor
  "The FunctionDescriptor of a signature in carriers, every integer widened
  to a long.

  A native image registers the upcall shapes it can make when it is built.
  One shape per width per position is not a set anything can register, so a
  callback there keeps the carrier shape and narrows each value on arrival
  instead, through narrow-int? in callback. A C caller writes the low half
  of the register and leaves the upper half zero, so a narrow integer read
  at its carrier width arrives without its sign."
  ^FunctionDescriptor [argtypes rettype]
  (let [lay #(carrier-value-layout (carrier %))
        args (into-array MemoryLayout (map lay argtypes))]
    (if (= :void rettype)
      (FunctionDescriptor/ofVoid args)
      (FunctionDescriptor/of (lay rettype) args))))

;; On the SysV x86-64 and AArch64 ABIs, integer and floating-point arguments
;; are assigned registers from two independent sequences (GP and FP), so
;; argument order BETWEEN those classes does not affect the calling
;; convention as long as nothing spills to the stack (<= 6 integer and <= 8
;; floating args). WITHIN the FP class, float and double share ONE register
;; sequence, so their relative order must be preserved: the sort moves
;; integer carriers first and keeps the floating args in declared order
;; (:double and :float have equal rank; the sort is stable). Not valid on
;; Windows x64 (positional registers) or for variadic calls
;; (stack-positional).
(def ^:private carrier-rank {:long 0 :double 1 :float 1})

(def ^:private windows?
  (.startsWith ^String (System/getProperty "os.name" "") "Windows"))

(defn- sort-permutation
  "Indices that stably sort types by carrier class, or nil when already
  sorted. Always nil on Windows, whose ABI assigns registers by position:
  there the descriptor must preserve the declared order, and the registered
  family holds ordered shapes (see script/gen_ffi_metadata.clj)."
  [types]
  (when-not windows?
    (let [perm (vec (sort-by (fn [i] [(carrier-rank (carrier (nth types i))) i])
                             (range (count types))))]
      (when-not (= perm (vec (range (count types))))
        perm))))

(defn- inverse-permutation [perm]
  (reduce (fn [inv p] (assoc inv (nth perm p) p))
          (vec (repeat (count perm) nil))
          (range (count perm))))

;; -- memory -------------------------------------------------------------------

(defn- pointer-ex [p]
  (ex-info (cond
             ;; A heap segment does not contain a C address.
             (and (instance? MemorySegment p) (not (.isNative ^MemorySegment p)))
             "babashka.ffi: expected a pointer to native memory, got a heap MemorySegment"
             ;; C can access released memory through a closed segment.
             (and (instance? MemorySegment p)
                  (not (.isAlive (.scope ^MemorySegment p))))
             (str "babashka.ffi: the pointer at address " (.address ^MemorySegment p)
                  " belongs to a closed arena")
             ;; a confined arena is for one thread; another thread must not
             ;; hand its memory to C
             (instance? MemorySegment p)
             (str "babashka.ffi: the pointer at address " (.address ^MemorySegment p)
                  " belongs to an arena confined to another thread")
             :else
             (str "babashka.ffi: expected a pointer (a MemorySegment), got "
                  (pr-str p)
                  ". Wrap a raw address with (ffi/segment addr)"))
           {:value p}))

(defn- native-segment?
  "Returns true when p is a native MemorySegment with a live scope that this
  thread may access."
  [p]
  (and (instance? MemorySegment p)
       (.isNative ^MemorySegment p)
       (.isAlive (.scope ^MemorySegment p))
       (.isAccessibleBy ^MemorySegment p (Thread/currentThread))))

(defn- as-pointer
  "Returns p as a native MemorySegment.
  Rejects raw addresses, heap segments, and all other values."
  ^MemorySegment [p]
  (if (native-segment? p) p (throw (pointer-ex p))))

(defn- pointer-address
  "Returns the native address of p. Treats nil as the NULL pointer."
  [p]
  (cond (nil? p) 0
        (native-segment? p) (.address ^MemorySegment p)
        :else (throw (pointer-ex p))))

(defn- not-accessible-ex
  "Returns the error for a value that accessible rejects.
  This separate function permits JIT inlining of accessible."
  [p]
  (if (instance? MemorySegment p)
    (ex-info (str "babashka.ffi: the pointer at address " (.address ^MemorySegment p)
                  " has size 0; give it a size with reinterpret")
             {:pointer p})
    (pointer-ex p)))

(defn- accessible
  "Returns p as a nonzero MemorySegment. The JDK checks access against its size.
  Accepts heap segments because these operations do not pass an address to C."
  ^MemorySegment [p]
  (if (and (instance? MemorySegment p) (pos? (.byteSize ^MemorySegment p)))
    p
    (throw (not-accessible-ex p))))

(defn- accessible-n
  "Returns p as a MemorySegment for an access of length n.
  Accepts a zero-size pointer if n is zero."
  ^MemorySegment [p ^long n]
  (if (and (zero? n) (instance? MemorySegment p))
    p
    (accessible p)))

(defn segment
  "Returns a pointer to addr. The default size is zero.
  A specified nonzero size enables bounds checks.

  CAUTION: Keep addr before size. A transposed call can stop the process at
  the first read."
  (^MemorySegment [addr] (MemorySegment/ofAddress (long addr)))
  (^MemorySegment [addr size]
   (.reinterpret (MemorySegment/ofAddress (long addr)) (long size))))

(defn reinterpret
  "Returns a view of segment seg with byte size size.

  Without an arena, the view retains seg's lifetime.

  With an arena, the view is valid only while that arena is open. A read after
  the arena closes throws. The arena calls the optional cleanup function with
  the view when it closes. Use this function for a C library deallocator.

  CAUTION: Give the actual size. The runtime cannot know if this size is
  correct. A larger size permits out-of-bounds reads.

  CAUTION: If the arena is closed, do not pass the view to C. C can access the
  released memory."
  (^MemorySegment [seg size] (.reinterpret (as-pointer seg) (long size)))
  (^MemorySegment [seg size arena]
   (.reinterpret (as-pointer seg) (long size) ^Arena arena nil))
  (^MemorySegment [seg size arena cleanup]
   (.reinterpret (as-pointer seg) (long size) ^Arena arena
                 (reify java.util.function.Consumer
                   (accept [_ s] (cleanup s))))))

(declare sizeof)

(defn slice
  "Returns a slice of seg at byte offset. By default, the slice ends with seg.
  len is an integer byte count, a type keyword, or a layout. To select one
  struct from an array:

      (slice arr (* i (sizeof point)) point)

  CAUTION: Keep offset before len. A transposed call throws only if the result
  does not fit in seg."
  (^MemorySegment [seg offset] (.asSlice (as-pointer seg) (long offset)))
  (^MemorySegment [seg offset len]
   (.asSlice (as-pointer seg) (long offset)
             (long (if (integer? len) len (sizeof len))))))

(defn address
  "Returns the native address of pointer p as a Clojure long."
  [p]
  (.address (as-pointer p)))

(defn size
  "Returns the size of pointer p in bytes. A pointer that C returned has
  size 0."
  [p]
  (.byteSize (as-pointer p)))

(defn pointer?
  "Returns true when x is a pointer: a MemorySegment of native memory."
  [x]
  (native-segment? x))

(defn- string-at
  "Returns the NUL-terminated UTF-8 string at addr. Returns nil for address zero.

  This is what ptr->string does for a pointer with no size, and routing it
  through that function was measured: the shared branch on the size then sees
  both sized and sizeless pointers, and the cost lands on every caller. The
  direct read went from 25 to 30 nanoseconds, a slot read from 26 to 28. Four
  lines of duplication buy that back."
  [^long addr]
  (when-not (zero? addr)
    (.getString (.reinterpret (MemorySegment/ofAddress addr) Long/MAX_VALUE) 0)))

(defn ptr->string
  "Returns the NUL-terminated UTF-8 string at p. Returns nil for a NULL
  pointer.

  A pointer returned by C has no size, so the read runs to the first NUL
  byte. This is what a :string return type does.

  limit is a maximum byte count. If p has a nonzero size, the read is also
  bounded by that size. Throws if no NUL byte occurs within these bounds.

  CAUTION: Without a limit, ptr->string can read past a buffer that has no
  NUL byte. This can stop the process."
  ([p]
   (let [seg (as-pointer p)]
     (when-not (zero? (.address seg))
       (.getString (if (zero? (.byteSize seg))
                     ;; the size C did not give us: read to the NUL, exactly
                     ;; as the :string return type does
                     (.reinterpret seg Long/MAX_VALUE)
                     (accessible seg))
                   0))))
  ([p limit]
   (let [seg (as-pointer p)
         size (.byteSize seg)
         ;; a limit narrows, it never widens: a pointer that already knows its
         ;; size keeps it, so the scan cannot leave the allocation
         limit (if (zero? size) (long limit) (min (long limit) size))]
     (when-not (zero? (.address seg))
       (let [bounded (.reinterpret seg limit)
             n (loop [i 0]
                 (cond (= i limit) nil
                       (zero? (.get bounded ValueLayout/JAVA_BYTE i)) i
                       :else (recur (inc i))))]
         (when-not n
           (throw (ex-info (str "babashka.ffi: no NUL byte in the first " limit
                                " bytes at address " (.address seg))
                           {:limit limit})))
         (.getString (.reinterpret seg (inc (long n))) 0))))))

(defn- with-string-args
  "Calls f with argtypes' :string args replaced by temp C-string pointers,
  freed after the call. Strings passed to C must not be retained by it."
  [argtypes args f]
  (if (some #(= :string %) argtypes)
    (clojure.core/with-open [arena (Arena/ofConfined)]
      (f (mapv (fn [t a]
                 (if (and (= :string t) (string? a))
                   (.address (.allocateFrom ^Arena arena ^String a))
                   a))
               argtypes args)))
    (f args)))

;; One coercion function per type, looked up when a binding is created, so
;; nothing dispatches on the type during a call.
(def ^:private arg-coercer
  (let [;; the common case first: a boxed long, then a pointer
        as-long (fn ^long [a] (cond (instance? Long a) (.longValue ^Long a)
                                    (nil? a) 0
                                    (native-segment? a) (.address ^MemorySegment a)
                                    :else (long a)))
        as-addr (fn ^long [a] (cond (native-segment? a) (.address ^MemorySegment a)
                                    (nil? a) 0
                                    :else (throw (pointer-ex a))))
        as-bool (fn ^long [a] (if a 1 0))]
    (into {:double double :float float :bool as-bool :pointer as-addr}
          (map (fn [t] [t as-long]))
          (disj long-carrier? :bool :pointer))))

(defn- narrow-ret [t raw]
  (case t
    :void nil
    ;; a C bool is one byte, and the rest of the register is whatever the
    ;; callee left there
    :bool (not (zero? (bit-and (long raw) 0xFF)))
    (:int :int32) (long (unchecked-int (long raw)))
    (:uint :uint32) (bit-and (long raw) 0xFFFFFFFF)
    :int16 (long (unchecked-short (long raw)))
    :uint16 (bit-and (long raw) 0xFFFF)
    (:int8 :byte :char) (long (unchecked-byte (long raw)))
    :uint8 (bit-and (long raw) 0xFF)
    :string (string-at (long raw))
    ;; the descriptor carries a pointer as a 64-bit integer, so the segment is
    ;; built here: zero-length, as the JDK hands one out
    :pointer (MemorySegment/ofAddress (long raw))
    raw))

;; -- libraries ----------------------------------------------------------------

(def ^:private libraries (atom []))

(defn- os-key []
  (let [os (System/getProperty "os.name")]
    (cond (.startsWith ^String os "Mac") :mac
          (.startsWith ^String os "Windows") :windows
          :else :linux)))

(defn- search-dirs
  "Directories probed for bare library names after the system's own dlopen
  search fails. On Linux LD_LIBRARY_PATH comes first: dlopen honors it by
  itself, but the versioned-soname glob cannot."
  []
  (case (os-key)
    :mac ["/opt/homebrew/lib" "/usr/local/lib" "/opt/local/lib" "/usr/lib"]
    :windows []
    (concat
     (when-let [p (System/getenv "LD_LIBRARY_PATH")]
       (remove str/blank? (str/split p #":")))
     (let [multiarch (if (= "aarch64" (System/getProperty "os.arch"))
                      "aarch64-linux-gnu"
                      "x86_64-linux-gnu")]
      ["/usr/local/lib"
       ;; RHEL family and the FreeBSD linux compat layer keep libraries here
       "/usr/lib64"
       "/usr/lib"
       (str "/usr/lib/" multiarch)
       ;; unmerged-/usr RHEL family and the FreeBSD linux compat layer
       "/lib64"
       "/lib"
       ;; unmerged-/usr systems keep runtime libraries here
       (str "/lib/" multiarch)]))))

(def ^:private last-lookup-error (volatile! nil))

(declare ^:private native-image?)

(defn- static-elf?
  "Returns true if path is a 64-bit little-endian ELF file without a
  PT_INTERP program header."
  [^String path]
  (try
    (clojure.core/with-open [f (java.io.RandomAccessFile. path "r")]
      (let [hdr (byte-array 64)
            _ (.readFully f hdr)
            buf (.order (java.nio.ByteBuffer/wrap hdr) java.nio.ByteOrder/LITTLE_ENDIAN)]
        (and (= 0x464c457f (.getInt buf 0))
             (= 2 (aget hdr 4))
             (= 1 (aget hdr 5))
             (let [phoff (.getLong buf 0x20)
                   phentsize (long (.getShort buf 0x36))
                   phnum (long (.getShort buf 0x38))]
               (not-any? (fn [^long i]
                           (.seek f (+ phoff (* i phentsize)))
                           (= 3 (Integer/reverseBytes (.readInt f))))
                         (range phnum))))))
    (catch Exception _ false)))

(def ^:private static-executable?
  (delay (and native-image?
              (= :linux (os-key))
              (static-elf? "/proc/self/exe"))))

(defn- static-executable-ex [data cause]
  (ex-info "babashka.ffi: a statically linked executable cannot load shared libraries, use a dynamically linked build"
           data cause))

(defn- try-lookup ^SymbolLookup [^String path]
  (try (SymbolLookup/libraryLookup path (Arena/global))
       (catch java.lang.IllegalCallerException e
         ;; native access denied: no candidate can ever load, so fail loud
         ;; instead of reporting a misleading not-found
         (throw (ex-info (str "babashka.ffi: native access is not enabled on this JVM: "
                              (ex-message e)
                              " (run with --enable-native-access=ALL-UNNAMED)")
                         {:path path} e)))
       (catch Throwable e
         (vreset! last-lookup-error e)
         nil)))

(defn- lookup-one
  "One path through the full search: as given, then, for a bare name, the
  common install directories. A {:path :lookup} map, nil when not found."
  [^String path]
  (or (when-let [lk (try-lookup path)]
        {:path path :lookup lk})
      (when-not (.contains path "/")
        (some (fn [dir]
                (let [p (str dir "/" path)]
                  (when-let [lk (try-lookup p)]
                    {:path p :lookup lk})))
              (search-dirs)))))

(defn load-library
  "Loads a shared library and adds it to the symbol search.

  Use load-system-library for file names that follow platform conventions.

  lib can be a path, a vector of candidates, or a map of operating systems to
  candidates. The function tries vector entries in order. An operating-system
  map uses the keys :mac, :linux, and :windows:

      (ffi/load-library
        {:mac [\"/opt/homebrew/opt/openssl@3/lib/libcrypto.3.dylib\"
               \"/usr/local/opt/openssl@3/lib/libcrypto.3.dylib\"]
         :linux \"libcrypto.so.3\"})

  :darwin is an alias for :mac. For a bare name, the function also searches
  common installation directories. Returns a library map whose :path value
  identifies the loaded candidate. The map can be the first argument to cfn.
  In that form, cfn searches this library and its dependencies."
  [lib]
  (let [paths (cond
                (map? lib)
                (let [v (or (get lib (os-key))
                            (when (= :mac (os-key)) (get lib :darwin))
                            (throw (ex-info (str "babashka.ffi: no library for OS " (os-key))
                                            {:libs lib})))]
                  (mapv str (if (vector? v) v [v])))
                (vector? lib) (mapv str lib)
                :else [(str lib)])
        m (or (some lookup-one paths)
              (when @static-executable?
                (throw (static-executable-ex {:library lib} @last-lookup-error)))
              (throw (ex-info (str "babashka.ffi: cannot load library: "
                                   (str/join ", " paths)
                                   " (bare names also searched in "
                                   (pr-str (vec (search-dirs))) ")")
                              {:library lib}
                              @last-lookup-error)))]
    (swap! libraries conj (:lookup m))
    m))

(defn load-system-library
  "Loads a shared library by its short name. For example, \"z\" selects
  libz.dylib, libz.so, or z.dll. On Linux, the search also includes versioned
  names such as libz.so.1. Returns the same library map as load-library."
  [name]
  (case (os-key)
    :mac (load-library (str "lib" name ".dylib"))
    :windows (load-library (str name ".dll"))
    (let [base (str "lib" name ".so")]
      (or (try (load-library base) (catch Exception _ nil))
          ;; glob lib<name>.so.* in the search dirs
          (when-let [m (some (fn [dir]
                               (let [d (java.io.File. ^String dir)
                                     ;; newest soname first, numerically:
                                     ;; libz.so.10 beats libz.so.9
                                     vkey (fn [^String f]
                                            (mapv #(or (parse-long %) -1)
                                                  (rest (str/split (subs f (count base)) #"\."))))
                                     newest-first (fn [x y]
                                                    (let [a (vkey x) b (vkey y)
                                                          n (max (count a) (count b))
                                                          pad #(into % (repeat (- n (count %)) -1))]
                                                      (compare (pad b) (pad a))))
                                     cands (when (.isDirectory d)
                                             (->> (.list d)
                                                  (filter #(.startsWith ^String % (str base ".")))
                                                  (sort newest-first)))]
                                 (some (fn [c]
                                         (let [p (str dir "/" c)]
                                           (when-let [lk (try-lookup p)]
                                             {:path p :lookup lk})))
                                       cands)))
                             (search-dirs))]
            (swap! libraries conj (:lookup m))
            m)
          (when @static-executable?
            (throw (static-executable-ex {:library name} @last-lookup-error)))
          (throw (ex-info (str "babashka.ffi: cannot find library " name
                               " (tried " base " and " base ".* in "
                               (pr-str (vec (search-dirs))) ")")
                          {:library name}
                          @last-lookup-error))))))

(defn- resolve-library
  "Returns the SymbolLookup for a :library value. The value can be a library
  map or a function that returns one. It can also be an IDeref object that
  holds a library map."
  ^SymbolLookup [lib]
  (let [;; fn? and not ifn?: a keyword, a vector or a set is an IFn too, and
        ;; calling one with no arguments gives an arity error instead of the
        ;; message below
        lib (cond (map? lib) lib
                  (instance? clojure.lang.IDeref lib) @lib
                  (fn? lib) (lib)
                  :else lib)
        lookup (if (map? lib) (:lookup lib) lib)]
    (if (instance? SymbolLookup lookup)
      lookup
      (throw (ex-info (str "babashka.ffi: :library must be a library map, a function that returns one, or a delay, atom or var that holds one, got "
                           (pr-str lib))
                      {:library lib})))))

(defn- find-in ^MemorySegment [^SymbolLookup l ^String sym]
  (.orElse (.find l sym) nil))

(defn- find-default ^MemorySegment [^String sym]
  (try (find-in (.defaultLookup ^Linker @linker*) sym)
       (catch Throwable e
         (if @static-executable?
           (throw (static-executable-ex {:symbol sym} e))
           (throw e)))))

(defn- lookup-symbol ^MemorySegment [lib ^String sym]
  ;; nil? and not truthiness: false is not "no library", it is a wrong one
  (if (nil? lib)
    (or (some #(find-in % sym) @libraries)
        (find-default sym))
    (find-in (resolve-library lib) sym)))

(defn- require-symbol ^MemorySegment [lib sym]
  (if (instance? MemorySegment sym)
    ;; The caller already resolved this function pointer.
    (as-pointer sym)
    (or (lookup-symbol lib ^String sym)
        (throw (ex-info (str "babashka.ffi: symbol not found: " sym) {:symbol sym})))))

(defn- symbol-address
  "Returns an IDeref of the native address of sym.
  Each deref of a function pointer throws if its arena is closed."
  [lib sym]
  (if (instance? MemorySegment sym)
    (reify clojure.lang.IDeref
      (deref [_] (.address (as-pointer sym))))
    (delay (.address (require-symbol lib sym)))))

(defn find-symbol
  "Finds sym and returns a pointer to it. Returns nil for an unknown symbol.

  A library value limits the search to one library and its dependencies.
  Without a library value, find-symbol searches all loaded libraries. Then it
  searches the default system lookup."
  ([sym] (find-symbol nil sym))
  ([lib sym]
   (lookup-symbol lib (str sym))))

;; -- foreign functions --------------------------------------------------------

(def ^:private native-image?
  (boolean (System/getProperty "org.graalvm.nativeimage.imagecode")))

;; In a native image, FFM downcall handles are interpreted (~3.4us/call);
;; the generated trampolines (babashka.ffi.impl.FfiTrampoline) call through raw
;; function pointers as compiled direct calls (~2ns). One per canonical
;; shape; loaded only in the image, never on the JVM, where the FFM handle
;; path is JIT-compiled and fast.
;; The trampolines are generated into this repository by
;; script/gen_ffi_metadata.clj and committed, so an image builds them from
;; here rather than carrying a copy of its own. There are two sets, and the
;; image loads the one for the platform it is built on: Windows assigns
;; argument registers by position, so it has a trampoline per argument
;; order, where every other platform sorts the arguments onto one.
(def ^:private trampoline-ns
  (if windows?
    "babashka.ffi.impl.ffi-trampolines-ordered"
    "babashka.ffi.impl.ffi-trampolines"))

(def ^:private trampoline-ids
  (when native-image?
    @(requiring-resolve (symbol trampoline-ns "ids"))))

(def ^:private trampoline-invoker
  (when native-image?
    (requiring-resolve (symbol trampoline-ns "invoker"))))

;; A trampoline takes every argument as a long, which is the width C gives a
;; pointer and a 64-bit integer and not the one it gives a narrower type. An
;; argument in a register is read from its low bits, so the difference does
;; not show. One on the stack does show it where the ABI packs a stack slot
;; to the width of the argument, which macOS on AArch64 does and the others
;; here do not. AArch64 passes eight integers in registers, so a shape with a
;; narrow type after the eighth argument is left to libffi there. The check
;; reads os.arch when the image is built, so it holds for a build on the
;; machine it targets and not for a cross build.
(def ^:private apple-aarch64?
  (and (= "aarch64" (System/getProperty "os.arch"))
       (= :mac (os-key))))

(declare ^:private shape-key)

(defn- narrow-on-stack?
  "True when one of types, past the eight that AArch64 passes in registers,
  is narrower than the long a trampoline passes it as."
  [types]
  (boolean (some #(< (.byteSize ^ValueLayout (signature-layout %)) 8)
                 (drop 8 types))))

(defn- trampoline-id
  "The trampoline for this shape, or nil when it has none or cannot use the
  one it has."
  [types* rettype]
  (when-not (and apple-aarch64? (narrow-on-stack? types*))
    (get trampoline-ids (shape-key types* rettype))))

(defn- shape-key [types* rettype]
  (let [c {:long "J" :double "D" :float "F"}]
    (str (if (= :void rettype) "V" (c (carrier rettype)))
         "_"
         (apply str (map #(c (carrier %)) types*)))))

(defn- unsupported-ex [sym argtypes rettype why]
  (ex-info (str "babashka.ffi: unsupported signature: " sym " "
                (pr-str argtypes) " -> " rettype ". " why ". "
                "Workaround: call through libffi (examples/libffi.clj shows how). "
                "Please report this signature in a babashka issue; it can likely be supported.")
           {:symbol sym :argtypes argtypes :rettype rettype}))

(def ^:private layout-kinds
  ;; Keep in sync with .clj-kondo/hooks/babashka/ffi.clj.
  #{:struct :array :union})

(defn- layout-vector? [t]
  (and (vector? t) (contains? layout-kinds (nth t 0 nil))))

(defn- struct-layout? [t]
  (and (vector? t) (= :struct (first t))))

(defn- array-layout? [t]
  (and (vector? t) (identical? :array (nth t 0 nil))))

(defn- union-layout? [t]
  (and (vector? t) (= :union (first t))))

(declare ^:private layout-of)

(defn- holds-union?
  "True when a resolved layout is a union or contains one at any depth."
  [lay]
  (case (:type lay)
    :union true
    :struct (boolean (some holds-union? (:fields lay)))
    :array (holds-union? (:elem lay))
    false))

(declare ^:private fixed-cfn ^:private fixed-ffm-cfn ^:private variadic-ffm-cfn
         ^:private libffi-cfn ^:private libffi-available? ^:private struct-ffm-cfn
         ^:private jvm-cfn)

(declare ^:private libffi)

(def ^:private capture-size
  (.byteSize (java.lang.foreign.Linker$Option/captureStateLayout)))

(defn- capture-name
  "Returns the FFM name of the error code that code selects on this OS."
  [code]
  (if (and (= :last-error code) (= :windows (os-key))) "GetLastError" "errno"))

(defn- capture-offset [code]
  (.byteOffset (java.lang.foreign.Linker$Option/captureStateLayout)
               ^"[Ljava.lang.foreign.MemoryLayout$PathElement;"
               (into-array java.lang.foreign.MemoryLayout$PathElement
                           [(java.lang.foreign.MemoryLayout$PathElement/groupElement
                             ^String (capture-name code))])))

(defn- with-code
  "Returns [result code] if state is a segment, or result if state is nil."
  [^MemorySegment state offset result]
  (if state
    [result (long (.get state ValueLayout/JAVA_INT (long offset)))]
    result))

(defn- check-error-code!
  "Throws if this host cannot return the error code of the signature."
  [sym argtypes rettype code]
  (when-not (contains? #{:errno :last-error} code)
    (throw (ex-info (str "babashka.ffi: unknown :error-code " (pr-str code)
                         ", expected :errno or :last-error")
                    {:error-code code})))
  (when (vector? rettype)
    (throw (ex-info "babashka.ffi: :error-code does not support a struct return type"
                    {:symbol sym :rettype rettype})))
  (when native-image?
    (when-not (libffi-available?)
      (throw (unsupported-ex sym argtypes rettype
                             ":error-code in a native image goes through libffi, and this build has none")))
    (when-not ((:capture-available? @libffi))
      (throw (unsupported-ex sym argtypes rettype
                             ":error-code needs an image that exports ffi_call")))))

(defn- variadic-libffi-cfn
  "A variadic binding through libffi: one cif per distinct tail shape,
  cached. libffi applies the platform's variadic convention from
  ffi_prep_cif_var, so the limits of the registered FFM descriptors do not
  apply. The cache starts over past 64 shapes, so a binding that sees ever
  new tails does not hold native memory without bound; the garbage
  collector releases a dropped shape's cif."
  [lib sym fixed rettype code]
  (let [nf (count fixed)
        cache (atom {})
        address (symbol-address lib sym)]
    (binding-with-meta
      (fn [& args]
        (when (< (count args) nf)
          (throw (ex-info (str "babashka.ffi: " sym " expects at least " nf
                               " args, got " (count args))
                          {:symbol sym})))
        (let [args (vec args)
              tail-types (mapv tail-type (subvec args nf))
              ;; a hit reads the atom; only a miss swaps, and a delay per
              ;; shape means two threads that miss at once build one cif
              f @(or (get @cache tail-types)
                     (get (swap! cache
                                 (fn [m]
                                   (cond (get m tail-types) m
                                         ;; past 64 shapes the cache starts
                                         ;; over; the GC frees dropped cifs
                                         :else (assoc (if (> (count m) 64) {} m)
                                                      tail-types
                                                      (delay (libffi-cfn lib sym (into fixed tail-types)
                                                                         rettype nf address code))))))
                          tail-types))]
          (apply f args)))
      {:babashka.ffi/backend :libffi} sym (conj fixed :&) rettype)))

;; JVM only. A native image initializes this namespace when it is built and
;; skips the form, so the image does not carry code it never calls.
(when-not native-image?
  (defn- variadic-handle-cfn
    "Creates a variadic JVM binding for more than 20 arguments.
    address is a delay containing the resolved symbol."
    [address sym all-types rettype nf]
    (let [n (count all-types)
          handle (delay (carrier-handle
                         (.downcallHandle
                          ^Linker @linker*
                          ^MemorySegment @address
                          (descriptor all-types rettype)
                          (into-array java.lang.foreign.Linker$Option
                                      [(java.lang.foreign.Linker$Option/firstVariadicArg nf)]))
                         all-types rettype))
          coercers ^objects (object-array (map arg-coercer all-types))]
      (fn [& args]
        (when-not (= n (count args))
          (throw (arity-ex sym n (count args))))
        (with-string-args all-types (vec args)
          (fn [args]
            (let [^objects arr (object-array args)]
              (dotimes [i n] (aset arr i ((aget coercers i) (aget arr i))))
              (narrow-ret rettype (.invokeWithArguments ^MethodHandle @handle arr)))))))))

;; AFn supports invoke methods with up to 20 arguments.
(def ^:private max-class-arity 20)

(defn- declared-variadic-cfn
  "A variadic binding whose tail shape is declared in the signature, so it
  is resolved once here and the call infers nothing. In a native image the
  call goes through libffi with the variadic convention; on the JVM one FFM
  handle with firstVariadicArg. The arity is exact: fixed plus tail."
  [lib sym fixed tail rettype structs? code]
  (doseq [t (conj fixed rettype)] (when-not (vector? t) (carrier t)))
  (let [nf (count fixed)
        all-types (into fixed tail)
        n (count all-types)
        arity-error (fn [got]
                      (throw (ex-info (str "babashka.ffi: " sym " expects " n " args, got " got)
                                      {:symbol sym})))]
    (when (and native-image? (not (libffi-available?)))
      (throw (unsupported-ex sym all-types rettype
                             "a variadic call in a native image goes through libffi, and this build has none")))
    (if native-image?
      (let [call (libffi-cfn lib sym all-types rettype nf nil code)]
        (binding-with-meta (fn [& args]
                     (when-not (= n (count args)) (arity-error (count args)))
                     (apply call args))
          {:babashka.ffi/backend :libffi} sym (into (conj fixed :&) tail) rettype))
      (let [shown (into (conj fixed :&) tail)]
        (cond
          (or structs? code)
          (struct-ffm-cfn lib sym all-types rettype
                          {:first-variadic nf :argtypes shown :error-code code})
          (<= n max-class-arity)
          (jvm-cfn lib sym all-types rettype {:first-variadic nf :argtypes shown})
          :else
          (binding-with-meta
            (variadic-handle-cfn (delay (require-symbol lib sym)) sym all-types rettype nf)
            {:babashka.ffi/backend :ffm} sym shown rettype))))))

(defn- variadic-cfn
  "A variadic binding: fixed types declared, tail inferred per call. In a
  native image the call goes through libffi (an FFM handle is interpreted
  there, which costs microseconds); on the JVM one FFM handle per distinct
  tail shape, cached."
  [lib sym fixed argtypes rettype structs? code]
  (doseq [t (conj fixed rettype)] (when-not (vector? t) (carrier t)))
  (cond
    (not native-image?) (variadic-ffm-cfn lib sym fixed rettype structs? code)
    (libffi-available?) (variadic-libffi-cfn lib sym fixed rettype code)
    :else (throw (unsupported-ex sym argtypes rettype
                                 "a variadic call in a native image goes through libffi, and this build has none"))))

;; JVM only. A native image initializes this namespace when it is built and
;; skips the form, so the image does not carry code it never calls.
(when-not native-image?
  (defn- tail-shape-key
    "Returns the variadic tail shape as a long, or nil for more than 30 values."
    [tail]
    (loop [s (seq tail) k 1 n 0]
      (cond (nil? s) k
            (== n 30) nil
            :else (let [v (first s)
                        code (cond (instance? Long v) 1
                                   (instance? Double v) 2
                                   (string? v) 3
                                   :else (case (tail-type v) :long 1 :double 2 :string 3))]
                    (recur (next s) (+ (* 4 k) (long code)) (inc n))))))

  (defn- variadic-ffm-cfn
    "Creates a variadic JVM binding that infers tail types per call."
    [lib sym fixed rettype structs? code]
    (let [nf (count fixed)
          cache (atom {})
          last-hit (volatile! nil)
          shown (conj fixed :&)
          ;; Resolve the symbol once for all tail shapes.
          address (delay (require-symbol lib sym))
          binding-for
          (fn [k tail]
            (or (get @cache k)
                (let [all-types (into fixed (map tail-type) tail)
                      f (cond
                          (or structs? code)
                          (struct-ffm-cfn nil sym all-types rettype
                                          {:first-variadic nf :address address :argtypes shown
                                           :error-code code})
                          (<= (count all-types) max-class-arity)
                          (jvm-cfn nil @address all-types rettype
                                   {:first-variadic nf :sym sym :argtypes shown})
                          :else
                          (variadic-handle-cfn address sym all-types rettype nf))]
                  (swap! cache (fn [m] (assoc (if (>= (count m) 64) {} m) k f)))
                  f)))]
      (binding-with-meta
        (fn [& args]
          (let [n (count args)]
            (when (< n nf)
              (throw (ex-info (str "babashka.ffi: " sym " expects at least " nf
                                   " args, got " n)
                              {:symbol sym})))
            (let [tail (nthnext args nf)
                  k (or (tail-shape-key tail) (mapv tail-type tail))
                  hit @last-hit
                  f (if (and hit (= k (aget ^objects hit 0)))
                      (aget ^objects hit 1)
                      (let [f (binding-for k tail)]
                        (vreset! last-hit (object-array [k f]))
                        f))]
              (case n
                1 (f (first args))
                2 (f (first args) (second args))
                3 (f (first args) (second args) (nth args 2))
                4 (f (first args) (second args) (nth args 2) (nth args 3))
                (apply f args)))))
        {:babashka.ffi/backend :ffm} sym shown rettype))))

(defn- check-by-value!
  "Throws if a type in argtypes or rettype is an array or holds a union."
  [argtypes rettype]
  ;; C never passes an array by value: a parameter declared as one is a
  ;; pointer to its first element, and a function cannot return one
  (doseq [t (cons rettype argtypes)]
    (when (array-layout? t)
      (throw (ex-info (str "babashka.ffi: an array is not a C argument or return type: " (pr-str t)
                           ". C passes an array as a pointer, so declare :pointer."
                           " A struct that holds an array is passed by value as usual.")
                      {:argtypes argtypes :rettype rettype})))
    ;; libffi has no union type, and a largest-member stand-in gets the
    ;; register class wrong when the members differ in class, so a union
    ;; is not passed by value on either host. See ADR 0005.
    (when (and (vector? t) (holds-union? (layout-of t)))
      (throw (ex-info (str "babashka.ffi: a union is not passed by value: " (pr-str t)
                           ". Declare :pointer and read the union from memory."
                           " A struct that holds a union is not passed by value either.")
                      {:argtypes argtypes :rettype rettype})))))

(defn- bind-cfn
  "Returns the binding of a valid signature. The mechanism depends on the
  signature and the host. code is the :error-code option or nil."
  [lib sym argtypes rettype code]
  (let [[fixed tail :as variadic] (check-variadic-marker argtypes)
        ;; any vector on a type position is a layout; layout-of says which
        ;; kinds exist
        structs? (or (vector? rettype) (boolean (some vector? argtypes)))]
    (cond
      ;; a declared tail shape is resolved once, here, like a fixed
      ;; signature; only the calling convention is variadic. See ADR 0007.
      (and variadic (seq tail))
      (declared-variadic-cfn lib sym fixed tail rettype structs? code)
      variadic (variadic-cfn lib sym fixed argtypes rettype structs? code)
      code (if native-image?
             (libffi-cfn lib sym argtypes rettype nil nil code)
             (struct-ffm-cfn lib sym argtypes rettype {:error-code code}))
      ;; the FFM linker builds a struct handle at run time, so the JVM needs
      ;; no libffi for this. An image cannot, and calls libffi instead.
      structs? (if native-image?
                 (libffi-cfn lib sym argtypes rettype)
                 (struct-ffm-cfn lib sym argtypes rettype))
      :else (fixed-cfn lib sym argtypes rettype))))

(defn cfn
  "Creates a Clojure function that calls the C function sym. sym is a C symbol
  name or a function pointer. argtypes is a vector of argument types. rettype
  is the return type. Use type keywords for scalars and layouts for structs
  passed by value. Struct values are maps of their fields. Struct calls
  require libffi in a native image and only the JDK on the JVM.

  Use a function pointer for a function that has no exported name. The pointer
  can come from a loader, C function, struct field, find-symbol, or callback.

  A library value limits the search to one library and its dependencies.
  Without a library value, cfn searches all loaded libraries. Then it searches
  the default system lookup. The first call resolves the symbol. You can
  create the binding before you load its library.

  With a library map, function or delay, a binding keeps the library of its
  first call.
  With an atom or var, a call after the value changes uses the new library.

  A :& in argtypes declares a variadic C function. The types before :& are
  the fixed parameters. Types after :& declare the variadic argument types.
  With no types after :&, each call infers them from its values."
  ([sym argtypes rettype] (cfn nil sym argtypes rettype nil))
  ([lib sym argtypes rettype]
   (if (map? rettype)
     (cfn nil lib sym argtypes rettype)
     (cfn lib sym argtypes rettype nil)))
  ([lib sym argtypes rettype {code :error-code}]
   (when-not (or (string? sym) (native-segment? sym))
     (throw (if (instance? MemorySegment sym)
              (pointer-ex sym)
              (ex-info (str "babashka.ffi: C symbol must be a string or a pointer: "
                            (pr-str sym))
                       {:sym sym}))))
   ;; A null function pointer stops the process on the first call. A loader
   ;; returns this value when it does not have the requested function.
   (when (and (instance? MemorySegment sym) (zero? (.address ^MemorySegment sym)))
     (throw (ex-info "babashka.ffi: cannot bind the null address" {:sym sym})))
   (doseq [t argtypes]
     (when (= :void t)
       (throw (ex-info (str "babashka.ffi: :void is not an argument type: " (pr-str argtypes))
                       {:argtypes argtypes})))
     ;; A layout kind here usually means that argtypes and rettype are transposed.
     (when (contains? layout-kinds t)
       (throw (ex-info (str "babashka.ffi: " t " is a layout kind, not an argument type. "
                            "A layout goes in one type position as " (pr-str [t '...])
                            ". Make sure that argtypes and the return type are in the correct order: "
                            (pr-str argtypes))
                       {:argtypes argtypes :rettype rettype}))))
   (check-by-value! argtypes rettype)
   (when code (check-error-code! sym argtypes rettype code))
   (if (and (string? sym)
            (follows? lib))
     (let [make (fn [lib] (bind-cfn lib sym argtypes rettype code))]
       ;; making a binding checks the signature
       (binding-with-meta nil (meta (make lib)) sym argtypes rettype lib make))
     (bind-cfn lib sym argtypes rettype code))))

(defn- fixed-cfn
  [lib sym argtypes rettype]
  (if (and native-image?
           (not (trampoline-id (let [p (sort-permutation argtypes)]
                                 (if p (mapv argtypes p) argtypes))
                               rettype))
           (libffi-available?))
    ;; no trampoline for this shape: libffi makes the call (~1us)
    (libffi-cfn lib sym argtypes rettype)
    (fixed-ffm-cfn lib sym argtypes rettype)))

;; On the JVM a binding is a generated class that holds its downcall handle
;; as a constant, see babashka.ffi.impl.binding. Resolved here, at load
;; time, and never in a native image: a run-time require would make the
;; Clojure compiler reachable and grow the image.
(def ^:private jvm-cfn
  (when-not native-image?
    (let [f (requiring-resolve 'babashka.ffi.impl.binding/jvm-cfn)
          helpers {:carrier carrier
                   :arg-coercer arg-coercer
                   :narrow-ret narrow-ret
                   :with-string-args with-string-args
                   :descriptor descriptor
                   :require-symbol require-symbol
                   :linker (fn [] @linker*)
                   :arity-ex arity-ex
                   :binding-string binding-string
                   :binding-with-meta binding-with-meta}]
      (fn
        ([lib sym argtypes rettype] (f helpers lib sym argtypes rettype))
        ([lib sym argtypes rettype opts] (f helpers lib sym argtypes rettype opts))))))

;; The struct call on the JVM, through the same generated-class mechanism.
;; Resolved here, at load time, and never in a native image, where a struct
;; call goes through libffi.
(def ^:private jvm-struct-invoker
  (when-not native-image?
    (let [f (requiring-resolve 'babashka.ffi.impl.binding/struct-invoker)
          helpers {:carrier carrier :arg-coercer arg-coercer :narrow-ret narrow-ret}]
      (fn [raw slots types ret-kind rettype]
        (f helpers raw slots types ret-kind rettype)))))

(defn- fixed-ffm-cfn
  [lib sym argtypes rettype]
  (let [types argtypes
        perm (sort-permutation types)
        types* (if perm (mapv types perm) types)
        ;; raw invoker: a fn of the coerced argument array. In a native
        ;; image a generated trampoline (compiled direct call) when the
        ;; shape has one; otherwise an FFM downcall handle.
        tramp-id (trampoline-id types* rettype)
        ;; in a native image every trampoline shape is known ahead of time
        ;; (ordered shapes on Windows, canonical elsewhere). A signature
        ;; without one calls through libffi; a build without libffi gets
        ;; a useful message instead of GraalVM's rebuild-the-image error
        ;; at call time
        _ (when (and native-image? (not tramp-id) (not (libffi-available?)))
            (throw (unsupported-ex sym argtypes rettype
                                   "this build has no libffi; see the signature limits in doc/guide.md")))
        raw (if tramp-id
              (if (instance? MemorySegment sym)
                (let [invoke (trampoline-invoker tramp-id (.address (as-pointer sym)))]
                  (fn [arr]
                    ;; throws if the arena of sym is closed
                    (as-pointer sym)
                    (invoke arr)))
                (delay (trampoline-invoker tramp-id (.address (require-symbol lib sym)))))
              (delay
                (let [handle (carrier-handle
                              (.downcallHandle ^Linker @linker*
                                               (require-symbol lib sym)
                                               (descriptor types* rettype)
                                               (make-array java.lang.foreign.Linker$Option 0))
                              types* rettype)]
                  (fn [^objects arr] (.invokeWithArguments ^MethodHandle handle arr)))))
         n (count types)
         strings? (boolean (some #(= :string %) types*))
         coercers ^objects (object-array (map arg-coercer types*))
         call (fn [^objects arr]
                (narrow-ret rettype ((force raw) arr)))
         ;; `in` holds the arguments as written; the call needs them in
         ;; descriptor order, coerced. Without a permutation that is done in
         ;; place, with one it fills a second array through the permutation,
         ;; and either way nothing allocates a seq or a vector.
         perm-arr (when perm (int-array perm))
         fill (if perm-arr
                (fn ^objects [^objects in]
                  (let [out (object-array n)]
                    (dotimes [i n]
                      (aset out i ((aget coercers i) (aget in (aget ^ints perm-arr i)))))
                    out))
                (fn ^objects [^objects in]
                  (dotimes [i n]
                    (aset in i ((aget coercers i) (aget in i))))
                  in))
         coerce-all (fn ^objects [args] (fill (object-array args)))
         ;; strings need a temporary arena that has to outlive the call
         general (fn [args]
                   (let [args* (if perm (mapv (vec args) perm) (vec args))]
                     (with-string-args types* args*
                       (fn [args]
                         (let [arr (object-array args)]
                           (dotimes [i n]
                             (aset arr i ((aget coercers i) (aget arr i))))
                           (call arr))))))
         arity-error (fn [got]
                       (throw (ex-info (str "babashka.ffi: " sym " expects " n
                                            " args, got " got)
                                       {:symbol sym})))]
     (if (and (not native-image?) (<= n (long max-class-arity)))
       ;; the JVM: a generated class, its metadata and arity check included
       (jvm-cfn lib sym types rettype)
       (binding-with-meta
       (cond
         strings?
         (fn [& args]
           (if (= (count args) n) (general args) (arity-error (count args))))

         ;; fixed arities, no seq allocation, no intermediate vectors
         :else
         (case n
             0 (fn [] (call (object-array 0)))
             1 (fn [a] (call (fill (doto (object-array 1) (aset 0 a)))))
             2 (fn [a b] (call (fill (doto (object-array 2) (aset 0 a) (aset 1 b)))))
             3 (fn [a b d] (call (fill (doto (object-array 3)
                                        (aset 0 a) (aset 1 b) (aset 2 d)))))
             4 (fn [a b d e] (call (fill (doto (object-array 4)
                                           (aset 0 a) (aset 1 b)
                                           (aset 2 d) (aset 3 e)))))
             (fn [& args]
               (if (= (count args) n) (call (coerce-all args)) (arity-error (count args))))))
       ;; which call mechanism this binding uses, for tests and diagnostics:
       ;; :trampoline = compiled direct call, :ffm = downcall handle
       ;; (interpreted in a native image)
       {:babashka.ffi/backend (if tramp-id :trampoline :ffm)} sym argtypes rettype))))

(defmacro defcfn
  "Defines name as a C function binding created by cfn:

      (defcfn sqlite3-open \"sqlite3_open\" [:string :pointer] :int)

      (defcfn sqlite3-open
        \"Opens the database at path, storing the handle in out-param pp.\"
        \"sqlite3_open\" [:string :pointer] :int)

  An optional docstring and attribute map can precede the C symbol, argument
  types, and return type. Preserves metadata on name, including ^:private.

  The :library key in the attribute map selects a library for cfn:

      (def sqlite (delay (ffi/load-library (extract-bundled-library!))))
      (defcfn sqlite3-open {:library sqlite} \"sqlite3_open\"
        [:string :pointer] :int)

  The value can be a library map or a function that returns one. It can also
  be a delay, atom or var that holds a library map.
  With a library map, function or delay, a binding keeps the library of its
  first call.
  With an atom or var, a call after the value changes uses the new library.

  Without :library, a binding searches all loaded libraries. Then it searches
  the default system lookup. A system library with the same name can supply
  the symbol.

  The wrapper form binds the raw C function to a local name and defines name
  as the wrapper:

      (defcfn open-db
        \"sqlite3_open_v2\" [:string :pointer :int :string] :int
        open-native
        [filename flags]
        (with-open [arena (ffi/confined-arena)]
          (let [pdb (ffi/alloc arena :pointer)
                code (open-native filename pdb flags nil)]
            (if (zero? code)
              (ffi/read pdb :pointer)
              (throw (ex-info \"open failed\" {:code code}))))))

  The symbol after the return type names the raw binding. Only the wrapper
  body can use this name. The forms after the raw name are a normal fn tail.
  The wrapper can have multiple arities. Its argument lists can differ from
  the C function. The raw name does not enter the namespace. The wrapper
  form needs a literal argtypes vector. Only the plain form accepts an
  argtypes expression."
  {:arglists '([name docstring? attr-map? sym argtypes rettype]
               [name docstring? attr-map? sym argtypes rettype native-fn & fn-tail])}
  [name & args]
  (when (< (count args) 3)
    (throw (ex-info "babashka.ffi: defcfn needs a C symbol, argtypes and a return type"
                    {:name name})))
  ;; The first non-struct vector identifies literal argtypes.
  ;; Plain forms with dynamic argtypes use the last three arguments.
  (let [anchor (first (keep-indexed (fn [i a]
                                      (when (and (vector? a)
                                                 (not (layout-vector? a)))
                                        i))
                                    args))
        [prefix sym argtypes rettype wrapper]
        (if (and anchor (pos? anchor))
          [(take (dec anchor) args)
           (nth args (dec anchor))
           (nth args anchor)
           (when (> (count args) (inc anchor)) (nth args (inc anchor)))
           (drop (+ anchor 2) args)]
          [(drop-last 3 args)
           (first (take-last 3 args))
           (second (take-last 3 args))
           (last args)
           nil])
        docstring (first (filter string? prefix))
        attr-map (first (filter map? prefix))]
    (when (nil? rettype)
      (throw (ex-info "babashka.ffi: defcfn needs a C symbol, argtypes and a return type"
                      {:name name})))
    (when-not (and (<= (count prefix) 2)
                   (<= (count (filter string? prefix)) 1)
                   (<= (count (filter map? prefix)) 1)
                   (every? #(or (string? %) (map? %)) prefix))
      (throw (ex-info "babashka.ffi: defcfn accepts at most one docstring and one attribute map before the C symbol. The wrapper form needs a literal argtypes vector"
                      {:name name})))
    (when (and (seq wrapper)
               (not (and (symbol? (first wrapper)) (next wrapper))))
      (throw (ex-info "babashka.ffi: defcfn needs a raw binding name and a fn tail after the return type"
                      {:name name})))
    (when (= (first wrapper) name)
      (throw (ex-info "babashka.ffi: the raw binding name must differ from the defcfn name"
                      {:name name})))
    (let [native-fn (first wrapper)
          fn-tail (next wrapper)
          arglists (when fn-tail
                     (if (vector? (first fn-tail))
                       (list (first fn-tail))
                       (map first fn-tail)))
          name (with-meta name (cond-> (meta name)
                                 ;; :library selects the library. It is not
                                 ;; var metadata.
                                 attr-map (merge (dissoc attr-map :library :error-code))
                                 docstring (assoc :doc docstring)
                                 (and arglists
                                      (not (:arglists (meta name)))
                                      (not (:arglists attr-map)))
                                 (assoc :arglists (list 'quote arglists))))
          binding-form (if-let [code (:error-code attr-map)]
                         `(cfn ~(:library attr-map) ~sym ~argtypes ~rettype {:error-code ~code})
                         `(cfn ~(:library attr-map) ~sym ~argtypes ~rettype))]
      (if native-fn
        `(def ~name
           (let [~native-fn ~binding-form]
             (fn ~name ~@fn-tail)))
        `(def ~name ~binding-form)))))

(def ^:private sizes
  {:int 4 :uint 4 :int32 4 :uint32 4 :float 4
   :long 8 :ulong 8 :int64 8 :uint64 8 :size_t 8 :ssize_t 8
   :pointer 8 :string 8 :double 8
   :int16 2 :uint16 2 :int8 1 :uint8 1 :byte 1 :char 1 :bool 1})

;; The struct codecs live with the libffi call path, below.
(declare ^:private decoder ^:private encoder ^:private read-elements
         ^:private write-array-layout)

(defn- element-count
  "Returns the element count of array layout t. Throws if t is invalid."
  ^long [t]
  (let [n (nth t 2 nil)]
    (if (and (= 3 (count t)) (integer? n) (pos? n)
             (or (vector? (nth t 1)) (contains? sizes (nth t 1))))
      (long n)
      ;; layout-of throws the error for an invalid layout
      (long (:count (layout-of t))))))

;; layout-of does not cache arrays, so compute their size from the element type
(defn- type-size ^long [t]
  (cond (keyword? t) (long (or (sizes t) (:size (layout-of t))))
        (array-layout? t) (* (element-count t) (type-size (nth t 1)))
        :else (long (:size (layout-of t)))))

(defn- type-align ^long [t]
  (if (array-layout? t)
    (do (element-count t) ;; throws if t is invalid
        (type-align (nth t 1)))
    (long (:align (layout-of t)))))

;; Building a codec walks the layout and allocates a tree of closures, which
;; costs several times the access it performs. Both are built at offset zero
;; and cached per layout; a nonzero offset reads through a slice, so striding
;; over an array of structs does not fill the cache with one entry per index.
(def ^:private codec-cache (atom {}))
(def ^:private cache-limit 256)

(defn- cache-assoc
  "Returns m with v at k. A full cache starts again with only this entry."
  [m k v]
  (if (and (<= cache-limit (count m)) (not (contains? m k)))
    {k v}
    (assoc m k v)))

(defn- cached-codec [kind t]
  (let [k [kind t]]
    (or (get @codec-cache k)
        (let [lay (layout-of t)
              v (case kind
                  :decode (decoder lay 0)
                  :encode (encoder lay 0)
                  :init (encoder lay 0 [] true))]
          (swap! codec-cache cache-assoc k v)
          v))))

(defn sizeof
  "Returns the size of a type keyword or struct layout, in bytes. The size
  of a struct includes padding."
  [t]
  (type-size t))

(defn alignof
  "Returns the alignment, in bytes, of type keyword t or of a struct layout."
  [t]
  (type-align t))

(defn confined-arena
  "Returns an arena for one thread.
  Create this arena in with-open to release its memory."
  ^Arena []
  (Arena/ofConfined))

(defn shared-arena
  "Returns an arena for multiple threads.
  Create this arena in with-open to release its memory."
  ^Arena []
  (Arena/ofShared))

(defn auto-arena
  "Returns an arena that the garbage collector manages.
  Keep the arena reachable while C uses its pointers. You cannot close it."
  ^Arena []
  (Arena/ofAuto))

(defn global-arena
  "Returns the global arena. Its memory exists until the process stops.
  You cannot close this arena."
  ^Arena []
  (Arena/global))

(defmacro with-open
  "Evaluates body with each name bound to its value. Calls .close on each
  value in reverse order when body returns or throws.

  CAUTION: On Node.js the arena closes when body returns. Do not return a
  promise that still uses it."
  [bindings & body]
  (cond
    ;; a ClojureScript compile expands this macro from the JVM
    (not (:ns &env)) `(clojure.core/with-open ~bindings ~@body)
    (zero? (count bindings)) `(do ~@body)
    :else `(let [~(nth bindings 0) ~(nth bindings 1)]
             (try
               (with-open ~(subvec bindings 2) ~@body)
               (finally (.close ~(nth bindings 0)))))))

(defn- size-and-alignment
  "Returns the requested size and alignment.
  A type or layout uses natural alignment. An integer byte count uses
  alignment 16."
  [n]
  (cond (integer? n) [(long n) 16]
        (keyword? n) (let [size (sizeof n)] [size (max 1 (min 8 size))])
        (layout-vector? n) (let [lay (layout-of n)] [(:size lay) (:align lay)])
        :else (throw (ex-info (str "babashka.ffi: alloc takes an integer byte count, a type keyword or a layout, got " (pr-str n))
                              {:n n}))))

(defn alloc
  "Allocates zeroed native memory in arena and returns its pointer.
  n is an integer byte count, a type keyword, or a struct layout.

  Use a confined arena for access from one thread or a shared arena for
  access from multiple threads. Closing the arena releases its memory.

  A type or layout uses natural alignment. An integer byte count uses
  alignment 16. Specify an alignment to override this value.

  For memory allocated by C, bind the allocator with cfn and release the
  result with the matching C deallocator.

  CAUTION: Do not close the arena while C uses its memory. This can stop the
  process."
  ([^Arena arena n]
   (let [[size align] (size-and-alignment n)]
     (alloc arena size align)))
  ([^Arena arena n alignment]
   (when-not (integer? alignment)
     (throw (ex-info (str "babashka.ffi: alloc takes an integer alignment, got " (pr-str alignment))
                     {:alignment alignment})))
   ;; Arena.allocate(byteSize) guarantees only alignment 1.
   (.allocate arena (long (first (size-and-alignment n))) (long alignment))))

;; -- scalar access sites ------------------------------------------------------
;;
;; Every .get and .set against a ValueLayout compiles to a few kilobytes in a
;; native image: the VarHandle path with its bounds, scope and exception
;; branches, inlined at the site. A build report put write at 86 KB and read
;; at 33 KB for that reason. So the namespace has one site per width, here,
;; and read, write and the codec slots call these. Direct linking makes each
;; call a static invocation.

(defn- get-i32 ^long [^MemorySegment seg ^long off]
  (long (.get seg ValueLayout/JAVA_INT_UNALIGNED off)))
(defn- get-i64 ^long [^MemorySegment seg ^long off]
  (.get seg ValueLayout/JAVA_LONG_UNALIGNED off))
(defn- get-i16 ^long [^MemorySegment seg ^long off]
  (long (.get seg ValueLayout/JAVA_SHORT_UNALIGNED off)))
(defn- get-i8 ^long [^MemorySegment seg ^long off]
  (long (.get seg ValueLayout/JAVA_BYTE off)))
(defn- get-f64 ^double [^MemorySegment seg ^long off]
  (.get seg ValueLayout/JAVA_DOUBLE_UNALIGNED off))
;; a float stays a boxed Float, as read always returned one
(defn- get-f32 [^MemorySegment seg ^long off]
  (.get seg ValueLayout/JAVA_FLOAT_UNALIGNED off))

(defn- set-i32 [^MemorySegment seg ^long off ^long v]
  (.set seg ValueLayout/JAVA_INT_UNALIGNED off (unchecked-int v)))
(defn- set-i64 [^MemorySegment seg ^long off ^long v]
  (.set seg ValueLayout/JAVA_LONG_UNALIGNED off v))
(defn- set-i16 [^MemorySegment seg ^long off ^long v]
  (.set seg ValueLayout/JAVA_SHORT_UNALIGNED off (unchecked-short v)))
(defn- set-i8 [^MemorySegment seg ^long off ^long v]
  (.set seg ValueLayout/JAVA_BYTE off (unchecked-byte v)))
(defn- set-f64 [^MemorySegment seg ^long off ^double v]
  (.set seg ValueLayout/JAVA_DOUBLE_UNALIGNED off v))
(defn- set-f32 [^MemorySegment seg ^long off v]
  (.set seg ValueLayout/JAVA_FLOAT_UNALIGNED off (float v)))

;; A place is a location in a layout, resolved once: the codecs for it,
;; built at its offset. read and write take one where they take a type.
;; See ADR 0006.
(deftype Place [layout path decode encode]
  Object
  (toString [_] (str "place " (pr-str path) " in " (pr-str layout))))

;; the generated constructor is not API: place is
(alter-meta! #'->Place assoc :private true)

(defn read
  "Reads a value of type t from p. The default byte offset is zero.

  t is a type keyword, a layout, or a place returned by place. A place
  specifies the layout member's type and offset.

  Checks the access against the size of p. Rejects a zero-size pointer.
  reinterpret specifies a valid size."
  ([p t] (read p t 0))
  ([p t offset]
   (let [off (long offset)
         ^MemorySegment seg (accessible p)]
     (case t
       (:int :int32) (get-i32 seg off)
       (:uint :uint32) (bit-and (get-i32 seg off) 0xFFFFFFFF)
       (:long :ulong :int64 :uint64 :size_t :ssize_t) (get-i64 seg off)
       ;; read as a long and wrap it: the address layout's getter costs twice
       ;; as much in a native image
       :pointer (MemorySegment/ofAddress (get-i64 seg off))
       :int16 (get-i16 seg off)
       :uint16 (bit-and (get-i16 seg off) 0xFFFF)
       :bool (not (zero? (get-i8 seg off)))
       (:int8 :byte :char) (get-i8 seg off)
       :uint8 (bit-and (get-i8 seg off) 0xFF)
       :double (get-f64 seg off)
       :float (get-f32 seg off)
       :string (string-at (get-i64 seg off))
       (cond
         (instance? Place t)
         ((.-decode ^Place t) (if (zero? off) seg (.asSlice seg off)))
         (layout-vector? t)
         (let [seg (if (zero? off) seg (.asSlice seg off))]
           (if (array-layout? t)
             (read-elements seg t)
             ((cached-codec :decode t) seg)))
         :else
         (throw (ex-info (str "babashka.ffi: cannot read type " t) {:type t})))))))

(defn write
  "Writes v as type t to p. The default byte offset is zero. Returns nil.

  t is a type keyword, a layout, or a place returned by place. When a place
  selects a union member, pass the member's value directly.

  Checks the access against the size of p. Rejects a zero-size pointer.
  reinterpret specifies a valid size."
  ([p t v] (write p t v 0))
  ([p t v offset]
   (let [off (long offset)
         ^MemorySegment seg (accessible p)]
     (case t
       (:int :uint :int32 :uint32) (set-i32 seg off (long v))
       (:long :ulong :int64 :uint64 :size_t :ssize_t) (set-i64 seg off (long v))
       :pointer (set-i64 seg off (long (pointer-address v)))
       (:int16 :uint16) (set-i16 seg off (long v))
       :bool (set-i8 seg off (if v 1 0))
       (:int8 :uint8 :byte :char) (set-i8 seg off (long v))
       :double (set-f64 seg off (double v))
       :float (set-f32 seg off v)
       (cond
         (instance? Place t)
         ((.-encode ^Place t) nil (if (zero? off) seg (.asSlice seg off)) v)
         (layout-vector? t)
         (let [seg (if (zero? off) seg (.asSlice seg off))]
           (if (array-layout? t)
             (write-array-layout seg t v)
             ((cached-codec :encode t) nil seg v)))
         :else
         (throw (ex-info (str "babashka.ffi: cannot write type " t) {:type t}))))
     nil)))

;; -- bulk access ---------------------------------------------------------------

(def ^:private array-carriers
  "For each bulk-capable type: the unaligned value layout that
  MemorySegment/copy uses, the constructor of the Java array it fills, and
  the class of that array. The width comes from the type and nothing else:
  a copy is a memcpy, so :uint lands in an int[] with its bits unchanged and
  :pointer in a long[] of addresses."
  (let [entry (fn [layout ctor cls] {:layout layout :ctor ctor :class cls})
        i8 (entry ValueLayout/JAVA_BYTE byte-array (Class/forName "[B"))
        i16 (entry ValueLayout/JAVA_SHORT_UNALIGNED short-array (Class/forName "[S"))
        i32 (entry ValueLayout/JAVA_INT_UNALIGNED int-array (Class/forName "[I"))
        i64 (entry ValueLayout/JAVA_LONG_UNALIGNED long-array (Class/forName "[J"))
        f32 (entry ValueLayout/JAVA_FLOAT_UNALIGNED float-array (Class/forName "[F"))
        f64 (entry ValueLayout/JAVA_DOUBLE_UNALIGNED double-array (Class/forName "[D"))]
    {:int8 i8 :uint8 i8 :byte i8 :char i8 :bool i8
     :int16 i16 :uint16 i16
     :int i32 :uint i32 :int32 i32 :uint32 i32
     :long i64 :ulong i64 :int64 i64 :uint64 i64 :size_t i64 :ssize_t i64 :pointer i64
     :float f32 :double f64}))

(defn- bulk-carrier
  "Returns the array carrier of t if a raw copy writes the same bytes as an
  element by element write, or nil if t is another type."
  [t]
  (when-not (or (= :bool t) (= :pointer t))
    (array-carriers t)))

(defn- array-carrier [t]
  (or (array-carriers t)
      (throw (ex-info (cond
                        (layout-vector? t)
                        (str "babashka.ffi: read-array and write-array copy scalars into a Java array;"
                             " for a layout use read and write with " (pr-str [:array t 'n]))
                        (= :string t)
                        "babashka.ffi: :string elements are pointers to bytes elsewhere, which a copy cannot follow; copy :pointer and read each"
                        :else
                        (str "babashka.ffi: cannot copy type " (pr-str t)))
                      {:type t}))))

(defn read-array
  "Copies n elements of type t from pointer p, at byte offset (default 0),
  into a new Java array. Returns the array.

  Copies raw bytes without converting elements. For example,
  :int, :uint and :int32 return an int[] with the same bits, so a
  :uint above Integer/MAX_VALUE reads as a negative int. :long and the other
  eight-byte types fill a long[], and :pointer fills a long[] of addresses.
  :byte, :char, :int8, :uint8 and :bool fill a byte[]. For pointers, use
  read with [:array :pointer n].

  For an array of structs, or for elements decoded the way read decodes
  them, use read with an [:array t n] layout."
  ([p t n] (read-array p t n 0))
  ([p t n offset]
   (let [{:keys [^ValueLayout layout ctor]} (array-carrier t)
         n (int n)
         arr (ctor n)
         ^MemorySegment seg (accessible-n p n)]
     (MemorySegment/copy seg layout (long offset) arr 0 n)
     arr)))

(defn- copy-array
  "Copies the first n elements of Java array arr into seg at byte offset."
  [arr ^MemorySegment seg ^ValueLayout layout offset n]
  (MemorySegment/copy arr 0 seg layout (long offset) (int n)))

(defn write-array
  "Copies Java array arr into memory at pointer p, at byte offset (default
  0), as elements of type t. Returns nil.

  Copies raw bytes without converting elements. arr must be a Java array
  of the matching type: an int[] for :int, a long[] for :long or :pointer, a
  byte[] for :char."
  ([p t arr] (write-array p t arr 0))
  ([p t arr offset]
   (let [{:keys [^ValueLayout layout ^Class class]} (array-carrier t)]
     (when-not (instance? class arr)
       (throw (ex-info (str "babashka.ffi: " t " needs " (.getSimpleName class)
                            ", got " (if (nil? arr) "nil" (.getSimpleName (.getClass ^Object arr))))
                       {:type t :array arr})))
     (let [n (java.lang.reflect.Array/getLength arr)]
       (copy-array arr (accessible-n p n) layout offset n))
     nil)))

(defn copy
  "Copies bytes from pointer src to pointer dst. Without n, copies the byte
  size of src. dst must be at least that large. With n, copies n bytes.
  Returns nil.

  Use reinterpret to specify a size for pointers from C. To copy into the
  middle of dst, slice it first:

      (ffi/copy src (ffi/slice dst 16) n)

  Supports overlapping regions, as with memmove."
  ([src dst]
   (let [^MemorySegment s (accessible src)]
     (copy s dst (.byteSize s))))
  ([src dst n]
   (let [n (long n)
         ^MemorySegment s (accessible-n src n)
         ^MemorySegment d (accessible-n dst n)]
     (MemorySegment/copy s 0 d 0 n)
     nil)))

(defn clone
  "Allocates a copy of pointer src in arena with the same size and returns
  the new pointer. Use reinterpret to specify a size for pointers from C."
  ^MemorySegment [arena src]
  (let [^MemorySegment s (accessible src)
        d (alloc arena (.byteSize s))]
    (copy s d)
    d))

;; -- one member of a layout ---------------------------------------------------
;;
;; A place in a layout is a member name or a path of names and array
;; indices. Resolving one walks the resolved layout to an offset and the
;; layout at the end; the codecs for that place are built once, at that
;; offset, and cached per [layout path]. place resolves when it is made,
;; so read and write through it do no lookup. See ADR 0006.

(defn- resolve-path
  "Walks resolved layout lay along path. Returns the offset of the place and
  the layout there. Throws for a path that names nothing."
  [lay path]
  ;; an empty path is the root: the whole layout at offset 0
  (loop [lay lay off 0 done [] todo (seq path)]
    (if-not todo
      [off lay]
      (let [step (first todo)
            here (fn [] (if (seq done) (str " at " (pr-str done)) ""))]
        (case (:type lay)
          (:struct :union)
          (let [f (some #(when (= step (:name %)) %) (:fields lay))]
            (when-not (keyword? step)
              (throw (ex-info (str "babashka.ffi: " (pr-str step) " is not a member name" (here)
                                   "; the members are " (pr-str (mapv :name (:fields lay))))
                              {:path path :step step})))
            (when-not f
              (throw (ex-info (str "babashka.ffi: no member " (pr-str step) (here)
                                   "; the members are " (pr-str (mapv :name (:fields lay))))
                              {:path path :step step})))
            (recur f (+ off (long (:offset f))) (conj done step) (next todo)))
          :array
          (let [n (long (:count lay))]
            (when-not (and (integer? step) (<= 0 step) (< step n))
              (throw (ex-info (str "babashka.ffi: " (pr-str step) " is not an index into " n " elements" (here))
                              {:path path :step step :count n})))
            (recur (:elem lay) (+ off (* (long step) (long (:size (:elem lay))))) (conj done step) (next todo)))
          (throw (ex-info (str "babashka.ffi: the path continues past " (pr-str (:type lay)) (here)
                               " with " (pr-str step) ", but a " (pr-str (:type lay)) " has no members")
                          {:path path :step step})))))))

(def ^:private field-cache (atom {}))

(defn- field-codecs
  "The decoder and encoder for the place path names in layout t, built at
  its offset. Cached per [layout path], bounded like the other caches."
  [t path]
  (let [path (if (vector? path) path [path])
        k [t path]]
    (or (get @field-cache k)
        (let [[off lay] (resolve-path (layout-of t) path)
              v {:decode (decoder lay off)
                 :encode (encoder lay off path)}]
          (swap! field-cache cache-assoc k v)
          v))))

(defn place
  "Returns a place for read and write in layout t. path is a member name
  or a vector of member names and array indices. Without a path, returns
  a place for the whole layout.

      (def parent (place bone :parent))
      (read p parent)                          ;=> 7
      (write p parent 3)
      (read p (place outer [:msgs 1 :data :result]))
      (read p (place point))

  Uses the member's type for reads and writes: a struct as a map, an array
  as a vector, a union as a pointer on read and a pair on write. A path to
  a union member accepts the member's value directly on write.

  Throws for an invalid path. Create a place once and reuse it."
  ([t] (place t []))
  ([t path]
   (let [path (if (vector? path) path [path])
         {:keys [decode encode]} (field-codecs t path)]
     (->Place t path decode encode))))

(defn byte-buffer
  "Returns a java.nio.ByteBuffer view of n bytes of native memory at pointer p.
  The buffer and native memory share the same bytes.

  CAUTION: Do not use the buffer after you release the native memory. An
  invalid memory access can stop the process.

  The byte order is big-endian, as it is for each new ByteBuffer. If you need a
  different byte order, set it with .order."
  ^java.nio.ByteBuffer [p n]
  (let [^MemorySegment seg (accessible p)]
    (.asByteBuffer (.asSlice seg 0 (long n)))))

(defn string->ptr
  "Copies s into arena as a NUL-terminated UTF-8 string and returns its
  pointer. The arena controls the lifetime of the string."
  ^MemorySegment [^Arena arena ^String s]
  (.allocateFrom arena s))

(defn write-string
  "Writes s to p as a NUL-terminated UTF-8 string at byte offset (default 0).
  Returns nil.

  The write takes the UTF-8 byte count of s plus one byte.
  (alength (.getBytes s \"UTF-8\")) is that byte count without the NUL.
  Checks the write against the size of p. Rejects a zero-size pointer.
  reinterpret specifies a valid size."
  ([p s] (write-string p s 0))
  ([p ^String s offset]
   (let [bs (.getBytes s java.nio.charset.StandardCharsets/UTF_8)
         n (alength bs)
         dst (.asSlice ^MemorySegment (accessible p) (long offset) (inc n))]
     (MemorySegment/copy bs 0 dst ValueLayout/JAVA_BYTE 0 n)
     (set-i8 dst n 0)
     nil)))

(def null
  "The NULL pointer."
  MemorySegment/NULL)

(defn null?
  "Returns true for a NULL pointer. Returns false for all other pointers."
  [p]
  (zero? (.address (as-pointer p))))

;; -- structs by value ---------------------------------------------------------

;; A trampoline carries one primitive per argument and cannot pass a struct
;; in registers. On AArch64, a struct larger than 16 bytes returns through x8.
;; This register is not an argument register. Libffi uses a call description
;; to put each value in the correct place. See doc/adr/ai/0003.

(defn- align-up ^long [^long n ^long a]
  (* a (quot (+ n (dec a)) a)))

;; Immutable layouts make resolved values safe to cache.
(def ^:private layout-cache (atom {}))

(declare ^:private layout-of*)

(defn- layout-of
  "Resolves a type keyword or layout. Returns a map with :type, :size,
  and :align. A struct or union also has :fields. Each field has a :name
  and :offset. Fields keep declaration order and use natural C alignment.

  A layout is a vector that starts with its kind, such as [:struct fields].
  A keyword is a primitive type."
  [t]
  (if (keyword? t)
    (layout-of* t)
    (or (get @layout-cache t)
        (let [v (layout-of* t)]
          ;; a key per array length would fill the cache
          (when-not (array-layout? t)
            (swap! layout-cache cache-assoc t v))
          v))))

(defn- layout-of*
  [t]
  (cond
    (struct-layout? t)
    (let [members (second t)]
      (when-not (= 2 (count t))
        (throw (ex-info (str "babashka.ffi: a struct layout is [:struct fields], got " (pr-str t))
                        {:layout t})))
      (when-not (and (vector? members)
                     (seq members)
                     (every? #(and (vector? %) (= 2 (count %)) (keyword? (first %)))
                             members))
        (throw (ex-info (str "babashka.ffi: :struct needs a non-empty vector of [name type] pairs, with keyword names: "
                             (pr-str t))
                        {:layout t})))
      (when-not (apply distinct? (map first members))
        (throw (ex-info (str "babashka.ffi: a struct layout names a field twice: " (pr-str t))
                        {:layout t})))
      (let [fields (mapv (fn [[nm ty]] (assoc (layout-of ty) :name nm)) members)
            align (long (reduce max 1 (map :align fields)))
            [fields end] (reduce (fn [[fs off] f]
                                   (let [off (align-up off (:align f))]
                                     [(conj fs (assoc f :offset off))
                                      (+ off (long (:size f)))]))
                                 [[] 0] fields)]
        {:type :struct :fields fields :align align :size (align-up end align)}))

    (union-layout? t)
    (let [members (second t)]
      (when-not (= 2 (count t))
        (throw (ex-info (str "babashka.ffi: a union layout is [:union members], got " (pr-str t))
                        {:layout t})))
      (when-not (and (vector? members)
                     (seq members)
                     (every? #(and (vector? %) (= 2 (count %)) (keyword? (first %)))
                             members))
        (throw (ex-info (str "babashka.ffi: :union needs a non-empty vector of [name type] pairs, with keyword names: "
                             (pr-str t))
                        {:layout t})))
      (when-not (apply distinct? (map first members))
        (throw (ex-info (str "babashka.ffi: a union layout names a member twice: " (pr-str t))
                        {:layout t})))
      ;; every member starts at offset 0; the union is as large as its
      ;; largest member, rounded up to its strictest alignment
      (let [fields (mapv (fn [[nm ty]] (assoc (layout-of ty) :name nm :offset 0)) members)
            align (long (reduce max 1 (map :align fields)))
            size (long (reduce max 0 (map :size fields)))]
        {:type :union :fields fields :align align :size (align-up size align)}))

    (array-layout? t)
    (let [[_ elem n] t]
      (when-not (= 3 (count t))
        (throw (ex-info (str "babashka.ffi: an array layout is [:array elem n], got " (pr-str t))
                        {:layout t})))
      (when-not (and (integer? n) (pos? n))
        (throw (ex-info (str "babashka.ffi: :array needs a positive element count, got " (pr-str t))
                        {:layout t})))
      (when (= :void elem)
        (throw (ex-info (str "babashka.ffi: :void is not an element type: " (pr-str t))
                        {:layout t})))
      ;; a C array is its elements back to back: the size is the count
      ;; times the element size, and the alignment is the element's
      (let [el (layout-of elem)]
        {:type :array :elem el :count (long n)
         :align (:align el) :size (* (long n) (long (:size el)))}))

    (keyword? t)
    (if-let [size (sizes t)]
      {:type t :size size :align size}
      (throw (ex-info (str "babashka.ffi: unknown type " t) {:type t})))

    (vector? t)
    (throw (ex-info (str "babashka.ffi: unknown layout kind " (pr-str (first t)) " in " (pr-str t))
                    {:layout t}))

    :else
    (throw (ex-info (str "babashka.ffi: not a type keyword or a layout: " (pr-str t))
                    {:layout t}))))

;; The encoder and decoder convert between Clojure values and bytes. They
;; resolve the layout when the binding is made. A call then uses the returned
;; functions without resolving the layout again.

;; A codec slot for a scalar resolves the type once. read and write dispatch
;; on the type and check the segment on every call; inside a codec the type
;; is fixed and the caller checked the segment, so a slot does neither.

(defn- scalar-reader
  "Returns a function of a segment that reads scalar type t at offset. The
  result matches read for the same type. One function per type, so a codec
  slot dispatches nothing per call; each body is a call to the shared access
  site for its width."
  [t ^long offset]
  (let [off offset]
    (case t
      (:int :int32) (fn [^MemorySegment seg] (get-i32 seg off))
      (:uint :uint32) (fn [^MemorySegment seg] (bit-and (get-i32 seg off) 0xFFFFFFFF))
      (:long :ulong :int64 :uint64 :size_t :ssize_t) (fn [^MemorySegment seg] (get-i64 seg off))
      :pointer (fn [^MemorySegment seg] (MemorySegment/ofAddress (get-i64 seg off)))
      :int16 (fn [^MemorySegment seg] (get-i16 seg off))
      :uint16 (fn [^MemorySegment seg] (bit-and (get-i16 seg off) 0xFFFF))
      :bool (fn [^MemorySegment seg] (not (zero? (get-i8 seg off))))
      (:int8 :byte :char) (fn [^MemorySegment seg] (get-i8 seg off))
      :uint8 (fn [^MemorySegment seg] (bit-and (get-i8 seg off) 0xFF))
      :double (fn [^MemorySegment seg] (get-f64 seg off))
      :float (fn [^MemorySegment seg] (get-f32 seg off))
      :string (fn [^MemorySegment seg] (string-at (get-i64 seg off)))
      (throw (ex-info (str "babashka.ffi: cannot read type " t) {:type t})))))

(defn- scalar-writer
  "Returns a function of a segment and a value that writes scalar type t at
  offset, with the coercion write applies to that type."
  [t ^long offset]
  (let [off offset]
    (case t
      (:int :uint :int32 :uint32) (fn [^MemorySegment seg v] (set-i32 seg off (long v)))
      (:long :ulong :int64 :uint64 :size_t :ssize_t) (fn [^MemorySegment seg v] (set-i64 seg off (long v)))
      :pointer (fn [^MemorySegment seg v] (set-i64 seg off (long (pointer-address v))))
      (:int16 :uint16) (fn [^MemorySegment seg v] (set-i16 seg off (long v)))
      :bool (fn [^MemorySegment seg v] (set-i8 seg off (if v 1 0)))
      (:int8 :uint8 :byte :char) (fn [^MemorySegment seg v] (set-i8 seg off (long v)))
      :double (fn [^MemorySegment seg v] (set-f64 seg off (double v)))
      :float (fn [^MemorySegment seg v] (set-f32 seg off v))
      (throw (ex-info (str "babashka.ffi: cannot write type " t) {:type t})))))

(defn- at-path
  "The place of a nested value in an error message: nothing at the top
  level, otherwise the path of field names and array indices to it."
  [path]
  (if (seq path) (str "at " (pr-str path) ", ") ""))

(defn- scalar-value-error
  "Returns a function that throws for a value scalar type t cannot take, at
  path, keeping the original exception as the cause."
  [t path]
  (fn [v ^Exception e]
    (throw (ex-info (str "babashka.ffi: " (at-path path) "a " t " field cannot take " (pr-str v)
                         (when-not (instance? clojure.lang.ExceptionInfo e)
                           (str " (" (.getSimpleName (class e)) ")")))
                    {:value v :type t :path path}
                    e))))

(defn- encoder
  "Returns a function that writes a value to a segment. The function writes
  the value at offset, with layout lay. A struct value must contain each
  field and no other field. The arena contains temporary :string fields.
  path names the value's place in an enclosing layout, for error messages.
  With init?, a struct value may omit fields and an array value may omit
  trailing elements. The encoder leaves their bytes as they are."
  ([lay offset] (encoder lay offset [] false))
  ([lay offset path] (encoder lay offset path false))
  ([lay ^long offset path init?]
  (let [t (:type lay)]
    (case t
      :struct
      (let [fields (:fields lay)
            c (count fields)
            names (mapv :name fields)
            ^objects encs (object-array
                           (map (fn [f] (encoder f (+ offset (long (:offset f))) (conj path (:name f)) init?))
                                fields))
            by-name (zipmap names encs)
            field-error
            (fn [v]
              (let [missing (when (and (map? v) (not init?)) (remove #(contains? v %) names))
                    unknown (when (map? v) (remove (set names) (keys v)))]
                (throw (ex-info (str "babashka.ffi: " (at-path path) "struct value "
                                     (cond (not (map? v)) (str "needs a map of " (pr-str names))
                                           (seq missing) (str "misses field " (pr-str (first missing)))
                                           (seq unknown) (str "has unknown field " (pr-str (first unknown)))
                                           :else (str "needs a map of " (pr-str names)))
                                     ", got " (pr-str v))
                                {:value v :fields names :path path}))))]
        (if init?
          (fn [arena seg v]
            (when-not (map? v)
              (field-error v))
            (reduce-kv (fn [_ k x]
                         (if-let [enc (get by-name k)]
                           (enc arena seg x)
                           (field-error v)))
                       nil v))
          (fn [arena seg v]
            (when-not (and (map? v) (= (count v) c))
              (field-error v))
            (dotimes [i c]
              (let [x (get v (nth names i) ::missing)]
                (when (identical? ::missing x)
                  (field-error v))
                ((aget encs i) arena seg x))))))
      :string (fn [arena seg v]
                (write seg :pointer
                       (if (string? v)
                         (do (when-not arena
                               ;; write takes no arena, so it cannot own the
                               ;; C string this would allocate
                               (throw (ex-info (str "babashka.ffi: " (at-path path) "a :string field holds a pointer to bytes"
                                                    " that outlive this write, so their lifetime is yours"
                                                    " to choose: (string->ptr arena " (pr-str v) ")")
                                               {:value v :path path})))
                             (.allocateFrom ^Arena arena ^String v))
                         v)
                       offset))
      :union
      ;; a union value is a tagged pair, [member value]: one member is the
      ;; shape, and it is the form spec's s/or conforms to. See ADR 0005.
      (let [fields (:fields lay)
            names (mapv :name fields)
            encs (into {} (map (fn [f] [(:name f) (encoder f offset (conj path (:name f)) init?)]) fields))
            member-error
            (fn [v]
              (throw (ex-info (str "babashka.ffi: " (at-path path) "union value "
                                   (cond (not (and (vector? v) (= 2 (count v))))
                                         (str "is a pair [member value], with member one of " (pr-str names))
                                         :else
                                         (str "names unknown member " (pr-str (nth v 0)) "; give one of " (pr-str names)))
                                   ", got " (pr-str v))
                              {:value v :members names :path path})))]
        (fn [arena seg v]
          (when-not (and (vector? v) (= 2 (count v)))
            (member-error v))
          (let [enc (get encs (nth v 0))]
            (when-not enc (member-error v))
            (enc arena seg (nth v 1)))))
      :array
      (let [el (:elem lay)
            n (long (:count lay))
            sz (long (:size el))
            encs (delay
                   (object-array
                    (map (fn [i] (encoder el (+ offset (* (long i) sz)) (conj path i) init?)) (range n))))
            {array-class :class array-layout :layout} (bulk-carrier (:type el))
            ;; the element count is part of the layout, so a value of another
            ;; length is an error, as a struct value with another field set is
            length-error
            (fn [v]
              (throw (ex-info (str "babashka.ffi: " (at-path path) "array value needs "
                                   (when init? "at most ") n " elements, got "
                                   (if (or (sequential? v) (some-> v class .isArray))
                                     (count v)
                                     (pr-str v)))
                              {:value v :count n :path path})))]
        (fn [arena seg v]
          (when-not (and (or (sequential? v) (some-> v class .isArray))
                         (if init? (<= (count v) n) (= n (count v))))
            (length-error v))
          (if (and array-class (instance? array-class v))
            (copy-array v seg array-layout offset (count v))
            (let [^objects encs @encs]
              (if (or (vector? v) (some-> v class .isArray))
                (dotimes [i (count v)] ((aget encs i) arena seg (nth v i)))
                (loop [i 0 s (seq v)]
                  (when s
                    ((aget encs i) arena seg (first s))
                    (recur (inc i) (next s)))))))))
      ;; write :pointer takes a segment or nil itself
      ;; a value the scalar cannot take surfaces as a ClassCastException from
      ;; the coercion, or as the pointer error; both get the place and the
      ;; type. The try costs nothing on the path that does not throw.
      (:pointer :bool) (let [w (scalar-writer t offset)
                             wrong (scalar-value-error t path)]
                         (fn [_ seg v]
                           (try (w seg v)
                                (catch Exception e (wrong v e)))))
      ;; the same coercion as the FFM path: nil and a pointer become a
      ;; long, so a variadic tail value encodes like it always did
      (let [coerce (arg-coercer t)
            w (scalar-writer t offset)
            wrong (scalar-value-error t path)]
        (fn [_ seg v]
          (try (w seg (coerce v))
               (catch Exception e (wrong v e)))))))))

(defn- decoder
  "Returns a function that reads a value from a segment. The function uses
  layout lay at offset. It returns a struct as a map and an array as a
  vector."
  [lay ^long offset]
  (case (:type lay)
    ;; a union has no tag of its own, so it decodes to its bytes and the
    ;; caller reads the member it knows applies; see ADR 0005
    :union
    (let [size (long (:size lay))]
      (fn [^MemorySegment seg] (.asSlice seg offset size)))

    :array
    (let [el (:elem lay)
          n (long (:count lay))
          sz (long (:size el))
          ^objects decs (object-array
                         (map (fn [i] (decoder el (+ offset (* (long i) sz)))) (range n)))]
      (fn [seg]
        (let [^objects out (object-array n)]
          (dotimes [i n]
            (aset out i ((aget decs i) seg)))
          ;; the vector takes the array as its own storage, no copy
          (clojure.lang.LazilyPersistentVector/createOwning out))))

    :struct
    (let [fields (:fields lay)
          c (count fields)
          ^objects names (object-array (map :name fields))
          ^objects decs (object-array
                         (map (fn [f] (decoder f (+ offset (long (:offset f)))))
                              fields))]
      (fn [seg]
        (let [^objects kvs (object-array (* 2 c))]
          (dotimes [i c]
            (aset kvs (* 2 i) (aget names i))
            (aset kvs (inc (* 2 i)) ((aget decs i) seg)))
          ;; The Clojure reader uses an array map for up to eight fields.
          (if (<= c 8)
            (clojure.lang.PersistentArrayMap. kvs)
            (clojure.lang.PersistentHashMap/create kvs)))))

    (scalar-reader (:type lay) offset)))

;; the IFn$OLO hint lets callers use invokePrim, which does not box the offset
(defn- element-reader
  "Returns a function of a segment and an offset that reads scalar type t."
  ^clojure.lang.IFn$OLO [t]
  (case t
    (:int :int32) (fn [^MemorySegment seg ^long off] (get-i32 seg off))
    (:uint :uint32) (fn [^MemorySegment seg ^long off] (bit-and (get-i32 seg off) 0xFFFFFFFF))
    (:long :ulong :int64 :uint64 :size_t :ssize_t) (fn [^MemorySegment seg ^long off] (get-i64 seg off))
    :pointer (fn [^MemorySegment seg ^long off] (MemorySegment/ofAddress (get-i64 seg off)))
    :int16 (fn [^MemorySegment seg ^long off] (get-i16 seg off))
    :uint16 (fn [^MemorySegment seg ^long off] (bit-and (get-i16 seg off) 0xFFFF))
    :bool (fn [^MemorySegment seg ^long off] (not (zero? (get-i8 seg off))))
    (:int8 :byte :char) (fn [^MemorySegment seg ^long off] (get-i8 seg off))
    :uint8 (fn [^MemorySegment seg ^long off] (bit-and (get-i8 seg off) 0xFF))
    :double (fn [^MemorySegment seg ^long off] (get-f64 seg off))
    :float (fn [^MemorySegment seg ^long off] (get-f32 seg off))
    :string (fn [^MemorySegment seg ^long off] (string-at (get-i64 seg off)))))

;; the IFn$OLOO hint lets callers use invokePrim, which does not box the offset
(defn- element-writer
  "Returns a function of a segment, an offset and a value that writes scalar
  type t, or nil if t is :string."
  ^clojure.lang.IFn$OLOO [t]
  (case t
    (:int :uint :int32 :uint32) (fn [^MemorySegment seg ^long off v] (set-i32 seg off (long v)))
    (:long :ulong :int64 :uint64 :size_t :ssize_t) (fn [^MemorySegment seg ^long off v] (set-i64 seg off (long v)))
    :pointer (fn [^MemorySegment seg ^long off v] (set-i64 seg off (long (pointer-address v))))
    (:int16 :uint16) (fn [^MemorySegment seg ^long off v] (set-i16 seg off (long v)))
    :bool (fn [^MemorySegment seg ^long off v] (set-i8 seg off (if v 1 0)))
    (:int8 :uint8 :byte :char) (fn [^MemorySegment seg ^long off v] (set-i8 seg off (long v)))
    :double (fn [^MemorySegment seg ^long off v] (set-f64 seg off (double v)))
    :float (fn [^MemorySegment seg ^long off v] (set-f32 seg off v))
    :string nil))

(defn- read-elements [^MemorySegment seg t]
  (let [n (element-count t)
        et (nth t 1)
        size (type-size et)
        ^objects out (object-array n)]
    (if (keyword? et)
      (let [r (element-reader et)]
        (dotimes [i n]
          (aset out i (.invokePrim r seg (* i size)))))
      (let [dec (cached-codec :decode et)]
        (dotimes [i n]
          (aset out i (dec (.asSlice seg (* i size)))))))
    (clojure.lang.LazilyPersistentVector/createOwning out)))

(defn- write-strings
  "Writes the first c elements of xs to seg as :string elements."
  [arena ^MemorySegment seg xs ^long c]
  (dotimes [i c]
    (let [x (nth xs i)]
      (set-i64 seg (* 8 i) (long (pointer-address (if (string? x) (string->ptr arena x) x)))))))

(defn- write-elements
  "Writes value v to seg as n elements of type et. size is the byte size of
  an element. See encoder for arena and init?."
  [arena ^MemorySegment seg et n size v init?]
  (let [n (long n)
        size (long size)
        array? (and (some? v) (.isArray (class v)))
        c (long (if (or array? (sequential? v)) (count v) -1))
        {array-class :class array-layout :layout} (when array? (bulk-carrier et))
        ;; the array encoder throws the error that names the element
        slow (fn [] ((encoder (layout-of [:array et n]) 0 [] init?) arena seg v))]
    (cond
      (not (if init? (<= 0 c n) (= n c)))
      (slow)

      (and array-class (instance? array-class v))
      (copy-array v seg array-layout 0 c)

      :else
      (let [xs (if (or array? (vector? v)) v (vec v))
            w (when (keyword? et) (element-writer et))]
        (try
          (cond
            (= :string et)
            (write-strings arena seg xs c)

            (nil? w)
            (let [enc (cached-codec (if init? :init :encode) et)]
              (dotimes [i c]
                (enc arena (.asSlice seg (* i size)) (nth xs i))))

            (or (= :pointer et) (= :bool et))
            (dotimes [i c]
              (.invokePrim w seg (* i size) (nth xs i)))

            :else
            (let [coerce (arg-coercer et)]
              (dotimes [i c]
                (.invokePrim w seg (* i size) (coerce (nth xs i))))))
          (catch Exception e
            (slow)
            (throw e)))))))

(defn- write-array-layout [seg t v]
  (let [n (element-count t)
        et (nth t 1)]
    (write-elements nil seg et n (type-size et) v false)))

(defn- init-count
  "Returns the element count of init, or nil if t is not an array layout without a count."
  [t init]
  (when (and (= :array (first t)) (= 2 (count t)))
    (when-not (or (sequential? init) (some-> init class .isArray))
      (throw (ex-info (str "babashka.ffi: " (pr-str t) " needs a sequential value or an array, got " (pr-str init))
                      {:type t :value init})))
    (count init)))

(defn alloc-from
  "Allocates native memory of type t in arena, initializes it with init and
  returns its pointer.
  t is a type keyword or a layout.

  Omitted struct fields and trailing array elements are zero.
  An array layout without a count, [:array elem], has the length of init.
  A string for type :string is copied into arena.

  CAUTION: Do not close the arena while C uses its memory. This can stop the
  process."
  [^Arena arena t init]
  (when-not (or (keyword? t) (layout-vector? t))
    (throw (ex-info (str "babashka.ffi: alloc-from takes a type keyword or a layout, got " (pr-str t))
                    {:type t})))
  (if (keyword? t)
    (let [p (alloc arena t)]
      (if (= :string t)
        (write p :pointer (if (string? init) (string->ptr arena init) init))
        (write p t init))
      p)
    (if (array-layout? t)
      (let [n (init-count t init)]
        (if (and n (zero? (long n)))
          (.allocate arena 0 (long (:align (layout-of (second t)))))
          (let [n (element-count (if n (conj t n) t))
                et (nth t 1)
                size (type-size et)
                align (if (keyword? et) size (type-align et))
                p (.allocate arena (* n size) align)]
            (write-elements arena p et n size init true)
            p)))
      (let [lay (layout-of t)
            p (.allocate arena (long (:size lay)) (long (:align lay)))]
        ((cached-codec :init t) arena p init)
        p))))

;; libffi's FFI_TYPE_* codes, from ffi.h
(def ^:private ffi-type-codes
  {:void 0 :float 2 :double 3
   :uint8 5 :bool 5
   :int8 6 :byte 6 :char 6
   :uint16 7 :int16 8
   :uint 9 :uint32 9
   :int 10 :int32 10
   :ulong 11 :uint64 11 :size_t 11
   :long 12 :int64 12 :ssize_t 12
   :struct 13
   :pointer 14 :string 14})

;; struct ffi_type { size_t size; unsigned short alignment;
;;                   unsigned short type; struct ffi_type **elements; }
(def ^:private ffi-type-bytes 24)

;; sizeof(ffi_cif), with room for the fields that some architectures add
(def ^:private cif-bytes 256)

(defn- ffi-type!
  "Builds the ffi_type tree of layout t in arena. Returns the ffi_type.

  libffi has no array kind. An array is described the way its manual says
  to: a struct whose elements are the element type, repeated. One ffi_type
  serves every slot, since the elements are pointers to a shared type."
  ^MemorySegment [^Arena arena t]
  (let [p (.allocate arena (long ffi-type-bytes) 8)]
    (when (union-layout? t)
      (throw (ex-info "babashka.ffi: a union is not passed by value" {:layout t})))
    (if (or (struct-layout? t) (array-layout? t))
      (let [elems (if (struct-layout? t)
                    (mapv (fn [[_ ty]] (ffi-type! arena ty)) (second t))
                    (let [[_ elem n] t
                          et (ffi-type! arena elem)]
                      (vec (repeat n et))))
            n (count elems)
            arr (.allocate arena (long (* 8 (inc n))) 8)]
        (dotimes [i n] (write arr :pointer (nth elems i) (* 8 i)))
        (write arr :pointer nil (* 8 n))
        ;; ffi_prep_cif fills in the size and the alignment
        (write p :size_t 0 0)
        (write p :uint16 0 8)
        (write p :uint16 (ffi-type-codes :struct) 10)
        (write p :pointer arr 16))
      (let [code (or (ffi-type-codes t)
                     (throw (ex-info (str "babashka.ffi: unknown type " t) {:type t})))
            size (if (= :void t) 1 (sizeof t))]
        (write p :size_t size 0)
        (write p :uint16 size 8)
        (write p :uint16 code 10)
        (write p :pointer nil 16)))
    p))

(defn- check-layout!
  "Compares each struct and array size and alignment with the ffi_prep_cif
  result. Throws an exception if they are different."
  [lay ^MemorySegment tp]
  (when (contains? #{:struct :array} (:type lay))
    (let [size (read tp :size_t 0)
          align (read tp :uint16 8)]
      (when-not (and (= size (:size lay)) (= align (:align lay)))
        (throw (ex-info (str "babashka.ffi: " (name (:type lay)) " layout disagrees with libffi")
                        {:babashka.ffi/layout (select-keys lay [:size :align])
                         :libffi {:size size :align align}}))))
    (let [members (if (= :struct (:type lay)) (:fields lay) [(:elem lay)])
          n (count members)
          elems (reinterpret (read tp :pointer 16) (* 8 n))]
      ;; every slot of an array points at one shared element type, so the
      ;; first slot checks them all
      (dotimes [i n]
        (check-layout! (nth members i)
                       (reinterpret (read elems :pointer (* 8 i)) ffi-type-bytes))))))

;; FFI_DEFAULT_ABI comes from ffitarget.h. Read it at run time to use the
;; architecture on which the binary runs. A wrong value can corrupt memory.
;; Keep the value nil if the constant for a platform is not known.
;;
;; The Windows value assumes an MSVC-built libffi, which is what
;; script/setup-libffi.bat installs through vcpkg: FFI_WIN64 is 1 and
;; FFI_GNUW64, the value a MinGW build defaults to, is 2. The two differ in
;; the width of long double, which babashka.ffi has no type for.
(def ^:private default-abi
  (delay
    (let [arch (System/getProperty "os.arch")
          amd64? (contains? #{"amd64" "x86_64"} arch)]
      (cond (= :windows (os-key)) (when amd64? 1)   ; FFI_WIN64
            (= "aarch64" arch) 1                    ; FFI_SYSV
            amd64? 2                                ; FFI_UNIX64
            :else nil))))

(def ^:private linked-libffi
  "The libffi that is linked into a native image. Calls use the @CFunction
  bindings in babashka.ffi.impl.libffi. The value is resolved only when the
  build links libffi and says so with BABASHKA_FEATURE_LIBFFI=true, which the
  builder has to see: pass -EBABASHKA_FEATURE_LIBFFI to native-image. An
  image that loads the bindings without linking libffi does not link.
  The value is nil on the JVM."
  (when (and native-image? (= "true" (System/getenv "BABASHKA_FEATURE_LIBFFI")))
    (try {:prep-cif @(requiring-resolve 'babashka.ffi.impl.libffi/prep-cif)
          :prep-cif-var @(requiring-resolve 'babashka.ffi.impl.libffi/prep-cif-var)
          :call @(requiring-resolve 'babashka.ffi.impl.libffi/call)
          :capture-available? @(requiring-resolve 'babashka.ffi.impl.libffi/capture-available?)
          :capture-call @(requiring-resolve 'babashka.ffi.impl.libffi/capture-call)
          :closure-alloc @(requiring-resolve 'babashka.ffi.impl.libffi/closure-alloc)
          :prep-closure-loc @(requiring-resolve 'babashka.ffi.impl.libffi/prep-closure-loc)
          :closure-free @(requiring-resolve 'babashka.ffi.impl.libffi/closure-free)
          :closure-register @(requiring-resolve 'babashka.ffi.impl.libffi/closure-register)
          :closure-unregister @(requiring-resolve 'babashka.ffi.impl.libffi/closure-unregister)
          :closure-handler @(requiring-resolve 'babashka.ffi.impl.libffi/closure-handler)}
         (catch Throwable _ nil))))

(def ^:private libffi
  "The ffi_prep_cif and ffi_call functions, which accept addresses. Only a
  native image reaches this: every caller asks native-image? first, because
  the FFM linker covers on the JVM what libffi covers in an image."
  (delay
    (when-not linked-libffi
      (throw (ex-info "babashka.ffi: this call needs libffi, and this babashka binary was built without it (see bb describe, :libffi/version)"
                      {})))
    (when-not @default-abi
      (throw (ex-info (str "babashka.ffi: libffi calls are not supported on "
                           (System/getProperty "os.name") " "
                           (System/getProperty "os.arch"))
                      {})))
    linked-libffi))

(defn- libffi-available?
  "True when this process can make libffi calls, which means the linked
  libffi of a native image."
  []
  (try @libffi true (catch Exception _ false)))

;; -- struct calls on the JVM --------------------------------------------------

;; The FFM linker builds a downcall handle for any signature at run time,
;; struct layouts included, so a struct call on the JVM needs no libffi at
;; all. A native image cannot do this: it can only call a signature that was
;; registered when the image was built, and a struct descriptor carries the
;; whole layout, which no finite set of registrations covers. There the call
;; goes through libffi.

;; JVM only. A native image initializes this namespace when it is built and
;; skips the form, so the image does not carry code it never calls.
(when-not native-image?
  (def ^:private exact-layout
    "The FFM layout of each primitive type, at the width C gives it. A scalar
    ARGUMENT still travels as its carrier, the same widening every other FFM
    call uses, but a struct member keeps its own width."
    {:int ValueLayout/JAVA_INT :uint ValueLayout/JAVA_INT
     :int32 ValueLayout/JAVA_INT :uint32 ValueLayout/JAVA_INT
     :long ValueLayout/JAVA_LONG :ulong ValueLayout/JAVA_LONG
     :int64 ValueLayout/JAVA_LONG :uint64 ValueLayout/JAVA_LONG
     :size_t ValueLayout/JAVA_LONG :ssize_t ValueLayout/JAVA_LONG
     :int16 ValueLayout/JAVA_SHORT :uint16 ValueLayout/JAVA_SHORT
     :int8 ValueLayout/JAVA_BYTE :uint8 ValueLayout/JAVA_BYTE
     :byte ValueLayout/JAVA_BYTE :char ValueLayout/JAVA_BYTE
     :bool ValueLayout/JAVA_BYTE
     :float ValueLayout/JAVA_FLOAT :double ValueLayout/JAVA_DOUBLE
     :pointer ValueLayout/ADDRESS :string ValueLayout/ADDRESS})

  (defn- ffm-layout
    "The FFM MemoryLayout of a resolved layout map. A struct becomes a
    structLayout whose padding puts every member on the offset that layout-of
    computed, so babashka.ffi and the linker describe the same struct."
    ^MemoryLayout [lay]
    (case (:type lay)
      :union (throw (ex-info "babashka.ffi: a union is not passed by value" {:layout lay}))
      ;; A nested array flattens to one sequence of the innermost element: the
      ;; bytes are the same, and the JDK misclassifies a nested sequence layout
      ;; on macOS AArch64, where struct{ seq(2, seq(2, double)) } arrives as
      ;; garbage while seq(4, double) arrives in the four FP registers.
      :array
      (loop [n (long (:count lay)) el (:elem lay)]
        (if (= :array (:type el))
          (recur (* n (long (:count el))) (:elem el))
          (MemoryLayout/sequenceLayout n (ffm-layout el))))

      :struct
      (let [members (loop [acc [] off 0 fs (seq (:fields lay))]
                      (if-let [f (first fs)]
                        (let [at (long (:offset f))
                              acc (cond-> acc
                                    (> at off) (conj (MemoryLayout/paddingLayout (- at off))))]
                          (recur (conj acc (ffm-layout f))
                                 (+ at (long (:size f)))
                                 (next fs)))
                        (let [size (long (:size lay))]
                          (cond-> acc
                            (> size off) (conj (MemoryLayout/paddingLayout (- size off)))))))]
        (MemoryLayout/structLayout (into-array MemoryLayout members)))

      (or (exact-layout (:type lay))
          (throw (ex-info (str "babashka.ffi: unknown type " (:type lay))
                          {:type (:type lay)})))))

  (defn- struct-descriptor
    "The FunctionDescriptor of a signature that passes a struct by value. A
    struct position gets its own layout, a scalar position the width C gives
    it. rlay is nil for a :void return."
    ^FunctionDescriptor [alays rlay]
    (let [lay-of (fn [lay]
                   (if (= :struct (:type lay))
                     (ffm-layout lay)
                     (signature-layout (:type lay))))
          args (into-array MemoryLayout (map lay-of alays))]
      (if rlay
        (FunctionDescriptor/of (lay-of rlay) args)
        (FunctionDescriptor/ofVoid args))))

  (defn- struct-return-slot
    "Returns a function that writes a struct value of layout t to a segment
    of this thread and returns the segment. The upcall stub copies the
    segment before the thread can call again."
    [t]
    (let [enc (cached-codec :encode t)
          lay (layout-of t)
          slot (ThreadLocal/withInitial
                (reify java.util.function.Supplier
                  (get [_] (.allocate (Arena/ofAuto) (long (:size lay)) (long (:align lay))))))]
      (fn [v]
        (let [seg (.get slot)]
          (enc nil seg v)
          seg))))

  (defn- struct-ffm-cfn
    "Returns an FFM binding for a signature that passes a struct by value. Each
    call takes a confined arena, which holds the struct arguments, the
    temporary C strings, and the returned struct. The return is decoded before
    the arena closes. opts is a map or nil.
    :first-variadic is the number of fixed arguments of a variadic call.
    :address is a delay of the resolved symbol.
    :argtypes is the signature to print."
    ([lib sym argtypes rettype] (struct-ffm-cfn lib sym argtypes rettype nil))
    ([lib sym argtypes rettype {:keys [first-variadic address error-code] :as opts}]
    (let [n (count argtypes)
          void? (= :void rettype)
          alays (mapv layout-of argtypes)
          rlay (when-not void? (layout-of rettype))
          struct-ret? (boolean (and rlay (= :struct (:type rlay))))
          struct-arg? (fn [lay] (= :struct (:type lay)))
          ^objects encs (object-array
                         (map (fn [t lay] (when (struct-arg? lay) (cached-codec :encode t)))
                              argtypes alays))
          ^objects coercers (object-array
                             (map (fn [t lay] (when-not (struct-arg? lay) (arg-coercer t)))
                                  argtypes alays))
          ^longs byte-sizes (long-array (map #(long (:size %)) alays))
          ^longs aligns (long-array (map #(long (:align %)) alays))
          ^booleans string-arg? (boolean-array (map #(= :string %) argtypes))
          decode (when struct-ret? (cached-codec :decode rettype))
          handle (delay (.downcallHandle ^Linker @linker*
                                         (if address @address (require-symbol lib sym))
                                         (struct-descriptor alays rlay)
                                         ^"[Ljava.lang.foreign.Linker$Option;"
                                         (into-array java.lang.foreign.Linker$Option
                                                     (cond-> []
                                                       first-variadic
                                                       (conj (java.lang.foreign.Linker$Option/firstVariadicArg
                                                              first-variadic))
                                                       error-code
                                                       (conj (java.lang.foreign.Linker$Option/captureCallState
                                                              ^"[Ljava.lang.String;"
                                                              (into-array String [(capture-name error-code)])))))))
          ;; a struct return needs somewhere to land, which the handle takes as
          ;; its first argument. With :error-code that is the segment for the code
          lead (cond struct-ret? [:allocator] error-code [:segment] :else [])
          base (count lead)
          code-offset (when error-code (capture-offset error-code))
          ;; one slot per handle parameter, so a generated class can call it
          ;; with invokeExact instead of the generic invokeWithArguments
          slots (into lead
                      (map #(if (struct-arg? %) :segment :long))
                      alays)
          slot-types (into (mapv (constantly nil) lead) argtypes)
          ret-kind (cond struct-ret? :segment void? :void :else :long)
          exact (when jvm-struct-invoker
                  (jvm-struct-invoker handle slots slot-types ret-kind rettype))
          ;; the generic invoker takes the boxed value of a carrier, and the
          ;; descriptor names a scalar at the width C gives it
          generic (delay (MethodHandles/explicitCastArguments
                          ^MethodHandle @handle
                          (MethodType/methodType
                           ^Class (cond struct-ret? MemorySegment
                                        void? Void/TYPE
                                        :else (carrier-class rettype))
                           ^"[Ljava.lang.Class;"
                           (into-array Class (map (fn [slot t]
                                                    (case slot
                                                      :allocator SegmentAllocator
                                                      :segment MemorySegment
                                                      :long (carrier-class t)))
                                                  slots slot-types)))))
          arity-error (fn [got]
                        (throw (ex-info (str "babashka.ffi: " sym " expects " n
                                             " args, got " got)
                                        {:symbol sym})))
          ;; the arguments as the handle takes them: a segment per struct, the
          ;; caller's value per scalar, and a temporary C string per :string
          prepare (fn [^Arena a ^objects arr args]
                    (dotimes [i n]
                      (let [v (nth args i)
                            enc (aget encs i)]
                        (aset arr (+ base i)
                              (cond
                                enc (let [seg (.allocate a (aget byte-sizes i) (aget aligns i))]
                                      (enc a seg v)
                                      seg)
                                (and (aget string-arg? i) (string? v))
                                (.address (.allocateFrom a ^String v))
                                :else v)))))
          ;; the call itself, from the array the prepare filled, at a fixed
          ;; arity so that nothing allocates an argument seq per call
          ^clojure.lang.IFn f exact
          call (when exact
                 (case (+ base n)
                   1 (fn [^objects a] (.invoke f (aget a 0)))
                   2 (fn [^objects a] (.invoke f (aget a 0) (aget a 1)))
                   3 (fn [^objects a] (.invoke f (aget a 0) (aget a 1) (aget a 2)))
                   4 (fn [^objects a] (.invoke f (aget a 0) (aget a 1) (aget a 2) (aget a 3)))
                   5 (fn [^objects a] (.invoke f (aget a 0) (aget a 1) (aget a 2) (aget a 3)
                                               (aget a 4)))
                   6 (fn [^objects a] (.invoke f (aget a 0) (aget a 1) (aget a 2) (aget a 3)
                                               (aget a 4) (aget a 5)))
                   (fn [^objects a] (.applyTo f (clojure.lang.ArraySeq/create a)))))]
      (binding-with-meta
        (fn [& args]
          (let [args (vec args)]
            (when-not (= n (count args)) (arity-error (count args)))
            (clojure.core/with-open [a (Arena/ofConfined)]
              (let [^objects arr (object-array (+ base n))
                    state (when error-code (.allocate a (long capture-size) 8))]
                (when struct-ret? (aset arr 0 a))
                (when state (aset arr 0 state))
                (prepare a arr args)
                (with-code state code-offset
                 (if call
                  (let [r (call arr)]
                    (if struct-ret? (decode r) r))
                  ;; more parameters than a generated class takes
                  (do (dotimes [i n]
                        (when-not (aget encs i)
                          (aset arr (+ base i) ((aget coercers i) (aget arr (+ base i))))))
                      (let [raw (.invokeWithArguments ^MethodHandle @generic arr)]
                        (cond struct-ret? (decode raw)
                              void? nil
                              :else (narrow-ret rettype raw))))))))))
        {:babashka.ffi/backend :ffm} sym (or (:argtypes opts) argtypes) rettype)))))

(defn- libffi-cif
  "Returns an ffi_cif for argtypes and rettype, allocated in arena together
  with its ffi_type trees. alays are the resolved argument layouts. nfixed is
  the number of declared parameters of a variadic call, or nil.
  Throws if libffi lays out a struct differently."
  ^MemorySegment [^Arena arena sym argtypes rettype alays nfixed]
  (let [{:keys [prep-cif prep-cif-var]} @libffi
        n (count argtypes)
        atypes (mapv #(ffi-type! arena %) argtypes)
        rtype (ffi-type! arena rettype)
        atypes-arr (.allocate arena (long (* 8 (max 1 n))) 8)
        cif (.allocate arena (long cif-bytes) 16)
        cif-addr (.address cif)]
    (dotimes [i n] (write atypes-arr :pointer (nth atypes i) (* 8 i)))
    (let [status (long (if nfixed
                         (prep-cif-var cif-addr @default-abi (long nfixed) n
                                       (.address rtype) (.address atypes-arr))
                         (prep-cif cif-addr @default-abi n (.address rtype) (.address atypes-arr))))]
      (when-not (zero? status)
        (throw (ex-info (str "babashka.ffi: ffi_prep_cif failed for " sym)
                        {:symbol sym :status status}))))
    (dotimes [i n] (check-layout! (nth alays i) (nth atypes i)))
    (when-not (= :void rettype) (check-layout! (layout-of rettype) rtype))
    cif))

(defn- libffi-cfn
  "Returns a libffi binding: a struct signature on any platform, and in a
  native image every fixed signature without a trampoline and every variadic
  call. Builds the cif and ffi_type trees once, in an arena that the
  garbage collector releases when the binding becomes unreachable. Each
  call uses one allocation for its temporary values. nfixed, for a variadic call,
  is the number of declared parameters."
  ([lib sym argtypes rettype] (libffi-cfn lib sym argtypes rettype nil nil))
  ([lib sym argtypes rettype nfixed] (libffi-cfn lib sym argtypes rettype nfixed nil))
  ([lib sym argtypes rettype nfixed fnp0] (libffi-cfn lib sym argtypes rettype nfixed fnp0 nil))
  ([lib sym argtypes rettype nfixed fnp0 code]
  (let [n (count argtypes)
        void? (= :void rettype)
        ;; the layouts resolve first, so that a bad one is an error even
        ;; where there is no libffi
        alays (mapv layout-of argtypes)
        rlay (if void? {:type :void :size 8 :align 8} (layout-of rettype))
        {:keys [call capture-call]} @libffi
        code-offset (when code (capture-offset code))
        ;; the garbage collector releases this arena when the binding
        ;; becomes unreachable: the call below holds the cif segment, and a
        ;; segment keeps its arena reachable
        cif (libffi-cif (Arena/ofAuto) sym argtypes rettype alays nfixed)
        slot-size (fn ^long [^long s] (align-up (max 8 s) 8))
        slot-sizes (mapv #(slot-size (long (:size %))) alays)
        rvalue-off (* 8 (max 1 n))
        ;; libffi widens an integer return to ffi_arg, so the return slot
        ;; is never smaller than a word
        base-off (+ rvalue-off (slot-size (long (:size rlay))))
        slot-offs (long-array (butlast (reductions + base-off slot-sizes)))
        state-off (long (reduce + base-off slot-sizes))
        total (if code (+ state-off (long capture-size)) state-off)
        ^objects encs (object-array (map-indexed (fn [i lay] (encoder lay (aget slot-offs i)))
                                                 alays))
        decode (when-not void? (decoder rlay rvalue-off))
        ;; a variadic binding shares one address delay over its tail
        ;; shapes, so a :library function is asked once per binding
        fnp (or fnp0 (symbol-address lib sym))
        arity-error (fn [got]
                      (throw (ex-info (str "babashka.ffi: " sym " expects " n
                                           " args, got " got)
                                      {:symbol sym})))]
    (binding-with-meta
      ;; Each call uses a confined arena for scratch memory. Thus, threads
      ;; can share a binding and a call can re-enter it.
      (fn [& args]
        (let [args (vec args)]
          (when-not (= n (count args)) (arity-error (count args)))
          (clojure.core/with-open [a (Arena/ofConfined)]
            (let [scratch (.allocate a total 16)
                  base (.address scratch)]
              (dotimes [i n]
                (write scratch :long (+ base (aget slot-offs i)) (* 8 i))
                ((aget encs i) a scratch (nth args i)))
              ;; the fence keeps the cif segment, and with it the arena,
              ;; reachable while libffi reads them: without it the VM may
              ;; collect the binding during its own call
              (let [state (when code (.asSlice scratch state-off (long capture-size)))]
                (try (if state
                       (capture-call state (.address cif) @fnp (+ base rvalue-off) base)
                       (call (.address cif) @fnp (+ base rvalue-off) base))
                     (finally (java.lang.ref.Reference/reachabilityFence cif)))
                (with-code state code-offset (when decode (decode scratch))))))))
      {:babashka.ffi/backend :libffi} sym argtypes rettype))))

;; -- callbacks ----------------------------------------------------------------

(defn- wrap-callback [f converters ret]
  (let [[a b c d e g] (mapv #(or % identity) converters)
        ret (or ret identity)]
    (case (count converters)
      0 (fn [] (ret (f)))
      1 (fn [x] (ret (f (a x))))
      2 (fn [x y] (ret (f (a x) (b y))))
      3 (fn [x y z] (ret (f (a x) (b y) (c z))))
      4 (fn [w x y z] (ret (f (a w) (b x) (c y) (d z))))
      5 (fn [v w x y z] (ret (f (a v) (b w) (c x) (d y) (e z))))
      6 (fn [u v w x y z] (ret (f (a u) (b v) (c w) (d x) (e y) (g z))))
      nil)))

(defn- registered-upcall?
  "Returns true if a native image registers the upcall shape of argtypes and
  rettype when it is built."
  [argtypes rettype]
  (let [n (count argtypes)
        doubles (count (filter #(= :double (carrier %)) argtypes))]
    (not (or (> n 6)
             (and (> n 4) (pos? doubles))
             (some #(= :float (carrier %)) argtypes)
             (> doubles 2)
             (= :float (carrier rettype))))))

(defn- ffm-callback
  "Returns an FFM upcall stub that calls f. A struct position is JVM only."
  [^Arena arena f argtypes rettype structs?]
  (let [;; f returns arbitrary Clojure values and receives raw carriers:
        ;; coerce the result to the declared return type (a Boolean or
        ;; Integer crossing the upcall boundary uncaught would kill the VM)
        ;; and hand f the declared types, not the carriers
        ret-c (cond (= :void rettype) nil
                    (vector? rettype) (struct-return-slot rettype)
                    :else (arg-coercer rettype))
        in-c (mapv (fn [t]
                     (cond
                       (vector? t) (cached-codec :decode t)
                       (= :bool t) (fn [a] (narrow-ret :bool a))
                       (= :pointer t) (fn [a] (MemorySegment/ofAddress (long a)))
                       ;; an unsigned narrow integer can arrive sign-extended
                       (contains? #{:uint :uint32 :uint16 :uint8} t) (fn [a] (narrow-ret t a))
                       ;; the stub of a native image takes the carrier, so
                       ;; the sign of a narrow integer is in the low half
                       ;; and the upper half is whatever C left there
                       (and native-image? (narrow-int? t)) (fn [a] (narrow-ret t a))
                       :else nil))
                   argtypes)
        f (if (or ret-c (some some? in-c))
            (or (wrap-callback f in-c ret-c)
              (let [g f]
                (fn [& args]
                  (let [r (apply g (map-indexed
                                    (fn [i a]
                                      (if-let [c (nth in-c i)] (c a) a))
                                    args))]
                    (if ret-c (ret-c r) r)))))
            f)
        n (count argtypes)
        ;; the FFM linker takes any order, only a pre-registered image shape
        ;; needs the canonical one
        perm (when native-image? (sort-permutation argtypes))
        inv (when perm (inverse-permutation perm))
        argtypes (if perm (mapv argtypes perm) argtypes)
        f (if perm
            (fn [& sorted]
              (let [sorted (vec sorted)]
                (apply f (map (fn [j] (nth sorted (nth inv j))) (range n)))))
            f)
        position-class (fn [t] (if (vector? t) MemorySegment (carrier-class t)))
        obj-type (MethodType/methodType Object ^"[Ljava.lang.Class;"
                                        (into-array Class (repeat n Object)))
        target-type (MethodType/methodType
                     ^Class (position-class rettype)
                     ^"[Ljava.lang.Class;"
                     (into-array Class (map position-class argtypes)))
        mh (-> (MethodHandles/publicLookup)
               (.findVirtual clojure.lang.IFn "invoke" obj-type)
               (.bindTo f)
               (.asType target-type))
        ;; the stub takes each type at the width C gives it, as the
        ;; descriptor says, while everything above works in carriers. A
        ;; native image keeps the carrier shape, which is what it registered.
        desc (cond native-image? (carrier-descriptor argtypes rettype)
                   structs? (struct-descriptor (mapv layout-of argtypes)
                                               (when-not (= :void rettype) (layout-of rettype)))
                   :else (descriptor argtypes rettype))
        mh (if native-image?
             mh
             (MethodHandles/explicitCastArguments mh (.toMethodType ^FunctionDescriptor desc)))]
    (.upcallStub ^Linker @linker* mh desc arena
                 (make-array java.lang.foreign.Linker$Option 0))))

;; sizeof(ffi_closure), with room for the trampolines of every architecture
(def ^:private closure-bytes 256)

(def ^:private closure-arg-codes
  ;; the argument codes of babashka.ffi.impl.LibffiClosure
  {:int 0 :int32 0
   :uint 1 :uint32 1
   :long 2 :ulong 2 :int64 2 :uint64 2 :size_t 2 :ssize_t 2
   :pointer 3
   :int16 4 :uint16 5 :bool 6
   :int8 7 :byte 7 :char 7 :uint8 8
   :double 9 :float 10
   ;; a :string argument reaches f as its address, as on the FFM path
   :string 11
   ;; a struct layout, decoded by its codec
   :struct 12})

(def ^:private closure-ret-codes
  ;; the return codes of babashka.ffi.impl.LibffiClosure
  {:void 0 :long 1 :double 2 :float 3 :struct 4})

(defn- libffi-callback
  "Returns a libffi closure that calls f. libffi calls one handler for every
  signature, a static method that every native image registers as a direct
  upcall, so the image compiles it. The closure's user data is the index of
  f in the handler's table, with a type code for each argument the handler
  reads. Closing arena frees the closure."
  [^Arena arena f argtypes rettype]
  (let [{:keys [closure-alloc prep-closure-loc closure-free
                closure-register closure-unregister closure-handler]} @libffi
        alays (mapv layout-of argtypes)
        cif (libffi-cif arena "callback" argtypes rettype alays nil)
        kinds (int-array (map #(closure-arg-codes (if (vector? %) :struct %)) argtypes))
        decs (object-array (map (fn [t] (when (vector? t) (cached-codec :decode t)))
                                argtypes))
        sizes (long-array (map #(long (:size %)) alays))
        ret-kind (closure-ret-codes (cond (= :void rettype) :void
                                          (vector? rettype) :struct
                                          :else (carrier rettype)))
        ret (cond (= :void rettype) nil
                  (vector? rettype) (let [enc (cached-codec :encode rettype)]
                                      (fn [seg v] (enc nil seg v)))
                  :else (arg-coercer rettype))
        ret-size (if (= :void rettype) 0 (sizeof rettype))
        id (long (closure-register f kinds decs sizes ret-kind ret ret-size))
        code-slot (.allocate arena 8 8)
        closure (long (closure-alloc closure-bytes (.address code-slot)))
        _ (when (zero? closure)
            (closure-unregister id)
            (throw (ex-info "babashka.ffi: ffi_closure_alloc failed" {:argtypes argtypes :rettype rettype})))
        code (get-i64 code-slot 0)
        status (long (prep-closure-loc closure (.address cif) (closure-handler) id code))]
    (when-not (zero? status)
      (closure-free closure)
      (closure-unregister id)
      (throw (ex-info "babashka.ffi: ffi_prep_closure_loc failed"
                      {:argtypes argtypes :rettype rettype :status status})))
    (.reinterpret (MemorySegment/ofAddress code) 0 arena
                  (reify java.util.function.Consumer
                    (accept [_ _]
                      (closure-free closure)
                      (closure-unregister id))))))

(defn callback
  "Creates a C function pointer that invokes f. arena owns the pointer, which
  is valid until the arena releases it.
  argtypes and rettype use the cfn type keywords and struct layouts. f
  receives :pointer arguments as zero-size pointers and :bool arguments as
  booleans. Numeric arguments are passed as numbers. A struct argument is
  passed as a map, and f returns a struct as a map. For a :pointer return, f
  must return a pointer or nil for NULL.

  Choose the arena for the thread that calls back:

      (ffi/callback (ffi/shared-arena) f [:pointer] :void)

  A shared arena allows C to invoke the callback from any thread, including a
  thread that your code did not create. Use it for asynchronous callbacks, such
  as event-loop notifications. A confined arena accepts a call from its own
  thread only. Use it for synchronous callbacks, such as a comparison
  function. A global arena never releases the pointer.

  An automatic arena releases the pointer once the pointer itself becomes
  unreachable. The garbage collector cannot see the copy that C holds. Use an
  automatic arena only when your reference outlives every call that C can make.

  Creating a callback is not free in terms of performance, it takes about 8 us
  on the JVM and 2 to 4 us in babashka. In performance sensitive code, when
  possible, re-use a callback rather than creating it for every invocation.

  CAUTION: Unregister the callback before its arena releases the pointer.
  Catch exceptions inside f. An uncaught exception can stop the process."
  [arena f argtypes rettype]
  (doseq [t (cons rettype argtypes)]
    (if (vector? t) (layout-of t) (carrier t)))
  (when (some #(= :void %) argtypes)
    (throw (ex-info (str "babashka.ffi: :void is not an argument type: " (pr-str argtypes))
                    {:argtypes argtypes})))
  (check-by-value! argtypes rettype)
  (let [structs? (or (vector? rettype) (boolean (some vector? argtypes)))]
    (cond
      (not native-image?) (ffm-callback arena f argtypes rettype structs?)
      ;; a closure reaches f through a compiled handler, where an FFM stub
      ;; for a registered shape runs its method handle interpreted
      (libffi-available?) (libffi-callback arena f argtypes rettype)
      (and (not structs?) (registered-upcall? argtypes rettype)) (ffm-callback arena f argtypes rettype false)
      structs? (throw (unsupported-ex "callback" argtypes rettype
                                      "a struct by value in a callback needs libffi, and this build has none"))
      :else (throw (unsupported-ex "callback" argtypes rettype
                                   "without libffi, callbacks support up to 4 args with at most 2 :double, or up to 6 integer and pointer args; no :float, and a :void, integer, :pointer or :double return")))))
