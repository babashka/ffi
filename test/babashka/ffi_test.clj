(ns babashka.ffi-test
  "The home for API tests: anything that must hold on both hosts belongs
  here, written as plain clojure.test with no harness, so one file covers
  both. `bb test:bb` runs it through babashka's built-in babashka.ffi, and
  `bb test:jvm` runs it on the JVM. Babashka keeps its own suite for what
  only babashka can observe, such as the libffi backend selection, the
  trampoline set, and builds without libffi."
  (:require [babashka.ffi :as ffi :refer [defcfn]]
            [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

;; strlen lives in the C runtime, which the default lookup finds on every OS
;; that has one. Binding is lazy, so this is safe even where it does not.
(defcfn strlen "strlen" [:string] :long)


(def default-lookup?
  "A statically linked musl binary has no dlopen and no FFM default lookup,
  so it cannot reach the C runtime by name. Memory still works there, so only
  the tests that call a C function ask this."
  (delay (try (strlen "probe") true (catch Throwable _ false))))

(def point [:struct [[:x :int] [:y :int]]])

(deftest call-test
  (if-not @default-lookup?
    (println "C call skipped: this build has no default lookup")
    (testing "a C call through the default lookup"
      (is (= 5 (strlen "hello"))))))

(deftest bool-return-test
  (cond
    (not @default-lookup?)
    (println "bool return skipped: this build has no default lookup")
    :else
    (do
      (testing "a :bool return is the low byte, the rest of the register is not part of a C bool"
        (is (= [false false true true]
               (mapv (ffi/cfn "abs" [:int] :bool) [0 1024 1025 1]))))
      (if (str/starts-with? (System/getProperty "os.name") "Windows")
        (println "isalpha skipped: it is not in the Windows default lookup")
        (testing "a predicate that returns an int is declared :int, glibc answers 1024 for a letter"
          (is (= [true false]
                 (mapv (comp not zero? (ffi/cfn "isalpha" [:int] :int)) [97 49]))))))))

(def native-image?
  (boolean (System/getProperty "org.graalvm.nativeimage.imagecode")))

(deftest struct-call-test
  (if-not @default-lookup?
    (println "struct call skipped: this build has no default lookup")
    (let [div-t [:struct [[:quot :int] [:rem :int]]]
          c-div (ffi/cfn "div" [:int :int] div-t)]
      (testing "libc div returns a struct by value, as a map"
        (is (= [{:quot 3 :rem 1} {:quot -3 :rem -1}]
               [(c-div 7 2) (c-div -7 2)])))
      (testing "the JVM links a struct call itself, an image asks libffi"
        (is (= (if native-image? :libffi :ffm)
               (:babashka.ffi/backend (meta c-div)))))
      (testing "a struct value must name every field and no other"
        (let [f (ffi/cfn "div" [div-t] :void)]
          (is (thrown-with-msg? Exception #"misses field :rem" (f {:quot 1})))
          (is (thrown-with-msg? Exception #"has unknown field :x" (f {:quot 1 :rem 2 :x 3})))
          (is (thrown-with-msg? Exception #"needs a map of" (f [1 2]))))))))

(deftest memory-test
  (testing "an arena allocation roundtrip"
    (with-open [arena (ffi/confined-arena)]
      (let [p (ffi/alloc arena :int64)]
        (ffi/write p :int64 42)
        (is (= 42 (ffi/read p :int64))))))
  (testing "the byte offset is the last argument"
    (with-open [arena (ffi/confined-arena)]
      (let [p (ffi/alloc arena 16)]
        (ffi/write p :int 7 4)
        (is (= 0 (ffi/read p :int)))
        (is (= 7 (ffi/read p :int 4))))))
  (testing "the arena is required"
    #_{:clj-kondo/ignore [:invalid-arity]}
    (is (thrown? clojure.lang.ArityException (ffi/alloc 8)))))

(deftest layout-test
  (testing "sizeof and alignof resolve a layout"
    (is (= 8 (ffi/sizeof point)))
    (is (= 4 (ffi/alignof point))))
  (testing "alloc and slice take a layout where they take a size"
    (with-open [arena (ffi/confined-arena)]
      (let [arr (ffi/alloc arena [:struct [[:lo point] [:hi point]]])]
        (is (= 16 (ffi/size arr)))
        (is (= 8 (ffi/size (ffi/slice arr 8 point)))))))
  (testing "a string allocated in an arena reads back"
    (with-open [arena (ffi/confined-arena)]
      (is (= "hello" (ffi/ptr->string (ffi/string->ptr arena "hello")))))))

(def write-string?
  (delay (boolean (resolve 'babashka.ffi/write-string))))

(deftest write-string-test
  (if-not @write-string?
    (println "write-string skipped: this babashka predates write-string")
    (let [write-string (resolve 'babashka.ffi/write-string)]
      (with-open [arena (ffi/confined-arena)]
        (testing "write-string writes the bytes and a NUL byte"
          (let [p (ffi/alloc arena 16)]
            (ffi/write p :char 120 6)
            (write-string p "hello")
            (is (= "hello" (ffi/ptr->string p)))
            (is (zero? (ffi/read p :char 5)))))
        (testing "write-string writes at a byte offset"
          (let [p (ffi/alloc arena 16)]
            (write-string p "abc" 8)
            (is (= "abc" (ffi/ptr->string (ffi/slice p 8))))))
        (testing "write-string encodes UTF-8"
          (let [s "h\u00e9llo \u2713"
                n (alength (.getBytes s "UTF-8"))
                p (ffi/alloc arena (inc n))]
            (write-string p s)
            (is (= s (ffi/ptr->string p)))))
        (testing "write-string rejects a write past the pointer size"
          (let [p (ffi/alloc arena 5)]
            (is (thrown? Exception (write-string p "hello")))
            (testing "and leaves the memory unchanged"
              (is (zero? (ffi/read p :char 0))))))
        (testing "write-string rejects a zero-size pointer"
          (is (thrown-with-msg? Exception #"size 0"
                                (write-string (ffi/segment (ffi/address (ffi/alloc arena 8))) "x"))))))))

(def struct-access?
  "Reading a struct through a layout arrived after the first release, so the
  built-in namespace of an older babashka does not have it. The suite runs on
  whatever babashka is installed, so it asks rather than assumes."
  (delay (with-open [arena (ffi/confined-arena)]
           (try (ffi/read (ffi/alloc arena point) point) true
                (catch Exception _ false)))))

(deftest struct-access-test
  (if-not @struct-access?
    (println "struct read and write skipped: this babashka predates them")
    (let [rect [:struct [[:lo point] [:hi point]]]]
      (testing "a struct reads back as a map and writes from one"
        (with-open [arena (ffi/confined-arena)]
          (let [p (ffi/alloc arena point)]
            (ffi/write p point {:x 3 :y 4})
            (is (= {:x 3 :y 4} (ffi/read p point))))))
      (testing "nested layouts round trip"
        (with-open [arena (ffi/confined-arena)]
          (let [r (ffi/alloc arena rect)
                v {:lo {:x 1 :y 2} :hi {:x 3 :y 4}}]
            (ffi/write r rect v)
            (is (= v (ffi/read r rect))))))
      (testing "an offset addresses one element of an array of structs"
        (with-open [arena (ffi/confined-arena)]
          (let [arr (ffi/alloc arena 24)]
            (dotimes [i 3]
              (ffi/write arr point {:x i :y (* 2 i)} (* i 8)))
            (is (= [{:x 0 :y 0} {:x 1 :y 2} {:x 2 :y 4}]
                   (mapv #(ffi/read arr point (* % 8)) (range 3)))))))
      (testing "a :string field takes a pointer the caller owns"
        (with-open [arena (ffi/confined-arena)]
          (let [named [:struct [[:id :int] [:name :string]]]
                p (ffi/alloc arena named)]
            (ffi/write p named {:id 7 :name (ffi/string->ptr arena "seven")})
            (is (= {:id 7 :name "seven"} (ffi/read p named))))))
      (testing "a bare string has no owner, so it is refused with the remedy"
        (with-open [arena (ffi/confined-arena)]
          (is (thrown-with-msg?
               Exception #"string->ptr arena"
               (ffi/write (ffi/alloc arena 16) [:struct [[:s :string]]] {:s "x"})))))
      (testing "an invalid struct value reports the field"
        (with-open [arena (ffi/confined-arena)]
          (is (thrown-with-msg?
               Exception #"misses field :y"
               (ffi/write (ffi/alloc arena point) point {:x 1}))))))))

(def alloc-from?
  (delay (boolean (resolve 'babashka.ffi/alloc-from))))

(deftest alloc-from-test
  (if-not @alloc-from?
    (println "alloc-from skipped: this babashka predates alloc-from")
    (let [alloc-from (resolve 'babashka.ffi/alloc-from)
          opts [:struct [[:id :int]
                         [:size point]
                         [:pad :float]
                         [:v [:array :int 4]]
                         [:u [:union [[:i :int] [:d :double]]]]
                         [:name :string]]]
          zero {:id 0 :size {:x 0 :y 0} :pad 0.0 :v [0 0 0 0] :name nil}
          read-opts #(dissoc (ffi/read % opts) :u)]
      (with-open [arena (ffi/confined-arena)]
        (testing "an init map writes its fields and leaves the others zero"
          (is (= (assoc zero :pad 32.0) (read-opts (alloc-from arena opts {:pad 32.0})))))
        (testing "a nested init map leaves its missing fields zero"
          (is (= (assoc zero :size {:x 0 :y 5})
                 (read-opts (alloc-from arena opts {:size {:y 5}})))))
        (testing "a short init vector leaves the trailing elements zero"
          (is (= [1 2 0 0] (ffi/read (alloc-from arena [:array :int 4] [1 2]) [:array :int 4]))))
        (testing "a one-element init vector is written once"
          (is (= [1 0 0 0] (ffi/read (alloc-from arena [:array :int 4] [1]) [:array :int 4]))))
        (testing "an init map in an array of structs leaves its missing fields zero"
          (is (= [{:x 0 :y 1} {:x 0 :y 0}]
                 (ffi/read (alloc-from arena [:array point 2] [{:y 1}]) [:array point 2]))))
        (testing "an init map for an array is rejected"
          (is (thrown-with-msg? Exception #"array value needs at most 4 elements"
                                (alloc-from arena [:array :int 4] {2 1}))))
        (testing "an array layout without a count has the length of the init value"
          (doseq [init [[1 2 3] (list 1 2 3) (int-array [1 2 3]) (long-array [1 2 3])]
                  :let [p (alloc-from arena [:array :int] init)]]
            (is (= 12 (ffi/size p)))
            (is (= [1 2 3] (ffi/read p [:array :int 3])))))
        (testing "an array layout without a count takes incomplete structs"
          (is (= [{:x 0 :y 1} {:x 2 :y 0}]
                 (ffi/read (alloc-from arena [:array point] [{:y 1} {:x 2}]) [:array point 2]))))
        (testing "an empty init value for an array layout without a count returns a pointer of size 0"
          (doseq [init [[] (long-array 0)]
                  :let [p (alloc-from arena [:array :long] init)]]
            (is (zero? (ffi/size p)))
            (is (not (ffi/null? p)))))
        (testing "an array layout without a count rejects nil, a number and a map"
          (doseq [init [nil 3 {0 1}]]
            (is (thrown-with-msg? Exception #"needs a sequential value or an array"
                                  (alloc-from arena [:array :int] init)))))
        (testing "an array layout with count 0 is rejected"
          (is (thrown-with-msg? Exception #"needs a positive element count"
                                (alloc-from arena [:array :int 0] []))))
        (testing "a struct field, an array element, alloc and write reject an array layout without a count"
          (doseq [f [#(alloc-from arena [:struct [[:v [:array :int]]]] {:v [1]})
                     #(alloc-from arena [:array [:array :int]] [[1]])
                     #(ffi/alloc arena [:array :int])
                     #(ffi/write (ffi/alloc arena 16) [:array :int] [1])]]
            (is (thrown-with-msg? Exception #"an array layout is \[:array elem n\]" (f)))))
        (testing "a Java array of the element type is copied"
          (doseq [[t arr] [[:long (long-array [1 -2 3])] [:int (int-array [1 -2 3])]
                           [:int16 (short-array [1 -2 3])] [:byte (byte-array [1 -2 3])]
                           [:double (double-array [1 -2 3])] [:float (float-array [1 -2 3])]]]
            (is (= [1.0 -2.0 3.0 0.0]
                   (mapv double (ffi/read (alloc-from arena [:array t 4] arr) [:array t 4])))
                (str t))))
        (testing "an int[] and a vector write the same bytes for :uint"
          (is (= [4294967295 1]
                 (ffi/read (alloc-from arena [:array :uint 2] (int-array [-1 1])) [:array :uint 2])
                 (ffi/read (alloc-from arena [:array :uint 2] [-1 1]) [:array :uint 2]))))
        (testing "a long[] for :int is converted per element"
          (is (= [1 2] (ffi/read (alloc-from arena [:array :int 2] (long-array [1 2])) [:array :int 2]))))
        (testing "a byte[] for :bool is written as booleans"
          (is (= [true true] (ffi/read (alloc-from arena [:array :bool 2] (byte-array [2 3])) [:array :bool 2]))))
        (testing "an int[] in a struct field is written at the offset of the field"
          (is (= (assoc zero :v [1 2 3 0])
                 (read-opts (alloc-from arena opts {:v (int-array [1 2 3])})))))
        (testing "a Java array longer than the layout is rejected"
          (is (thrown-with-msg? Exception #"array value needs at most 2 elements, got 3"
                                (alloc-from arena [:array :long 2] (long-array 3)))))
        (testing "write rejects a Java array shorter than the layout"
          (is (thrown-with-msg? Exception #"array value needs 2 elements, got 1"
                                (ffi/write (ffi/alloc arena [:array :long 2]) [:array :long 2] (long-array 1)))))
        (testing "an init vector longer than the array is rejected"
          (is (thrown-with-msg? Exception #"array value needs at most 4 elements, got 5"
                                (alloc-from arena [:array :int 4] [1 2 3 4 5]))))
        (testing "an init map with an unknown field is rejected"
          (is (thrown-with-msg? Exception #"unknown field :nope"
                                (alloc-from arena opts {:nope 1}))))
        (testing "a union init pair writes the named member"
          (is (= 2.5 (ffi/read (alloc-from arena opts {:u [:d 2.5]}) (ffi/place opts [:u :d])))))
        (testing "a string for a :string field is copied into the arena"
          (is (= "box" (:name (read-opts (alloc-from arena opts {:name "box"}))))))
        (testing "a type keyword :int takes a scalar init value"
          (is (= 42 (ffi/read (alloc-from arena :int 42) :int))))
        (testing "a type keyword :pointer takes a pointer"
          (let [p (ffi/alloc arena :int)]
            (is (= (ffi/address p)
                   (ffi/address (ffi/read (alloc-from arena :pointer p) :pointer))))))
        (testing "a type keyword :string copies the string into the arena"
          (is (= "hi" (ffi/ptr->string (ffi/read (alloc-from arena :string "hi") :pointer)))))
        (testing "an integer byte count is rejected"
          (is (thrown-with-msg? Exception #"alloc-from takes a type keyword or a layout, got 16"
                                (alloc-from arena 16 1))))
        (testing "alloc rejects an init map in place of the alignment"
          (is (thrown-with-msg? Exception #"alloc takes an integer alignment, got"
                                #_{:clj-kondo/ignore [:type-mismatch]} (ffi/alloc arena opts {:pad 32.0}))))
        (testing "alloc takes an integer alignment for an array layout"
          (is (zero? (mod (ffi/address (ffi/alloc arena [:array :int 4] 8)) 8))))))))

(defn- sizeless
  "A pointer with no size, the way a C function returns one. Built from an
  arena string rather than a C call: reaching the C runtime by name is not
  portable, and on Windows it resolves to something that is not the function
  it names, which crashed the process here."
  [arena s]
  (ffi/segment (ffi/address (ffi/string->ptr arena s))))

(def unsized-string?
  "Reading a string from a pointer with no size arrived after the first
  release; an older built-in namespace refuses one."
  (delay (with-open [arena (ffi/confined-arena)]
           (try (= "probe" (ffi/ptr->string (sizeless arena "probe")))
                (catch Exception _ false)))))

(deftest ptr->string-test
  (if-not @unsized-string?
    (println "ptr->string skipped: this babashka predates reading a sizeless pointer")
    (with-open [arena (ffi/confined-arena)]
      (testing "a pointer with no size reads to the NUL"
        (let [p (sizeless arena "hello")]
          (is (zero? (ffi/size p)))
          (is (= "hello" (ffi/ptr->string p)))))
      (testing "a limit stops the read"
        (let [p (sizeless arena "hello")]
          (is (= "hello" (ffi/ptr->string p 64)))
          (is (= "hello" (ffi/ptr->string p 6)))))
      (testing "a limit with no NUL inside it is an error, not a walk"
        (is (thrown-with-msg? Exception #"no NUL byte in the first 3 bytes"
                              (ffi/ptr->string (sizeless arena "hello") 3))))
      (testing "a limit narrows but never widens an existing bound"
        (let [p (ffi/alloc arena 8)]
          ;; every byte non-NUL: a scan that respects the size must throw,
          ;; and must report the size rather than the larger limit
          (dotimes [i 8] (ffi/write p :int8 65 i))
          (is (thrown-with-msg? Exception #"no NUL byte in the first 8 bytes"
                                (ffi/ptr->string p 64)))))
      (testing "NULL is nil, with and without a limit"
        (is (nil? (ffi/ptr->string ffi/null)))
        (is (nil? (ffi/ptr->string ffi/null 8)))))))

(def callback-arena?
  "An arena owns a callback pointer since the first release; an older
  built-in namespace takes the function first and frees by pointer."
  (delay (try (ffi/callback (ffi/global-arena) (fn [] 0) [] :int) true
              (catch Throwable _ false))))

(defn- sort-ints
  "Sorts xs through libc qsort with cmp as the comparison callback. qsort
  calls back on this thread, during the call, which is what a confined arena
  allows."
  [make-callback xs]
  (let [qsort (ffi/cfn "qsort" [:pointer :size_t :size_t :pointer] :void)
        n (count xs)]
    (with-open [arena (ffi/confined-arena)]
      (let [p (ffi/alloc arena (* 4 n))]
        (dotimes [i n] (ffi/write p :int (nth xs i) (* 4 i)))
        (qsort p n 4 (make-callback))
        (mapv #(ffi/read p :int (* 4 %)) (range n))))))

(defn- compare-ints [a b]
  (- (ffi/read (ffi/reinterpret a 4) :int)
     (ffi/read (ffi/reinterpret b 4) :int)))

(deftest callback-test
  (cond
    (not @default-lookup?)
    (println "callback skipped: this build has no default lookup")
    (not @callback-arena?)
    (println "callback skipped: this babashka predates the arena argument")
    :else
    (let [xs [5 3 9 1 7 2]
          sorted [1 2 3 5 7 9]]
      (testing "every arena kind owns a callback"
        (with-open [a (ffi/confined-arena)]
          (is (= sorted (sort-ints #(ffi/callback a compare-ints [:pointer :pointer] :int) xs))))
        (with-open [a (ffi/shared-arena)]
          (is (= sorted (sort-ints #(ffi/callback a compare-ints [:pointer :pointer] :int) xs))))
        (is (= sorted (sort-ints #(ffi/callback (ffi/global-arena) compare-ints
                                                [:pointer :pointer] :int)
                                 xs)))
        (is (= sorted (sort-ints #(ffi/callback (ffi/auto-arena) compare-ints
                                                [:pointer :pointer] :int)
                                 xs))))
      (testing "a closed arena releases the pointer"
        (let [a (ffi/confined-arena)
              cb (ffi/callback a compare-ints [:pointer :pointer] :int)]
          (.close a)
          (is (thrown? Exception (sort-ints (constantly cb) xs)))))
      (testing "a shared arena accepts a call from another thread"
        (with-open [a (ffi/shared-arena)]
          (let [cb (ffi/callback a compare-ints [:pointer :pointer] :int)]
            (is (= sorted @(future (sort-ints (constantly cb) xs))))))))))

;; native_test.clj tests this in a native image
(when-not (System/getProperty "babashka.version")
  (deftest closed-function-pointer-test
    (testing "a function pointer throws after its arena closes"
      (let [f (with-open [arena (ffi/confined-arena)]
                (let [f (ffi/cfn (ffi/reinterpret (ffi/find-symbol "abs") 0 arena) [:int] :int)]
                  (is (= 3 (f -3)))
                  f))]
        (is (thrown? Exception (f -3)))))))

;; -- struct arguments ---------------------------------------------------------
;; Nothing portable in libc takes a struct by value, so this half of the ABI
;; needs a fixture. test-resources/struct_lib.c is compiled here when a C
;; compiler is on PATH, and the tests skip when it is not.

(def struct-lib
  "Compiles and loads the struct fixture. The value is true when the library
  is loaded, and a string saying why when it is not, so a skip names its own
  cause instead of guessing one."
  (delay
    (let [ext (cond (str/starts-with? (System/getProperty "os.name") "Windows") ".dll"
                    (str/starts-with? (System/getProperty "os.name") "Mac") ".dylib"
                    :else ".so")
          out (fs/path "target" (str "libffistructs" ext))
          src (fs/path "test-resources" "struct_lib.c")]
      (cond
        ;; the suite also runs from babashka's root, where this repo's
        ;; test-resources is not the working directory
        (not (fs/exists? src))
        (str "the fixture source is not under " (fs/absolutize src))

        (and (fs/exists? out)
             (not (neg? (compare (fs/last-modified-time out)
                                 (fs/last-modified-time src)))))
        (do (ffi/load-library (str (fs/absolutize out))) true)

        :else
        (do (fs/create-dirs (fs/parent out))
            (let [{:keys [exit err]}
                  (try (if (= ".dll" ext)
                         (p/sh "cl" "/nologo" "/LD" (str src)
                               (str "/Fe:" out) (str "/Fo:" out ".obj"))
                         (p/sh "cc" "-shared" "-fPIC" "-o" (str out) (str src)))
                       (catch Exception e {:exit -1 :err (ex-message e)}))]
              (if (zero? exit)
                (do (ffi/load-library (str (fs/absolutize out))) true)
                (str "the fixture did not compile: " (str/trim (str err))))))))))

(def p2 [:struct [[:x :int] [:y :int]]])
(def v3 [:struct [[:x :double] [:y :double] [:z :double]]])
(def big [:struct [[:a :long] [:b :long] [:c :long] [:d :long]]])
(def pad [:struct [[:c :char] [:d :double]]])
(def rect [:struct [[:lo p2] [:hi p2]]])
(def named [:struct [[:id :int] [:name :string]]])

(deftest struct-argument-test
  (if-not (and @struct-access? (true? @struct-lib))
    (println "struct arguments skipped:"
             (cond (not @struct-access?) "this babashka predates struct access"
                   (string? @struct-lib) @struct-lib
                   :else "unknown reason"))
    (do
      (testing "each ABI class of struct argument"
        (is (= 7 ((ffi/cfn "p2_sum" [p2] :int) {:x 3 :y 4})))
        (testing "a :bool return next to a struct argument is the low byte"
          (is (= [true false]
                 (mapv (ffi/cfn "p2_same" [p2] :bool) [{:x 3 :y 3} {:x 3 :y 4}]))))
        (is (= 6.0 ((ffi/cfn "v3_sum" [v3] :double) {:x 1.0 :y 2.0 :z 3.0})))
        (is (= 10 ((ffi/cfn "big_sum" [big] :long) {:a 1 :b 2 :c 3 :d 4})))
        (is (= 9.5 ((ffi/cfn "pad_sum" [pad] :double) {:c 7 :d 2.5})))
        (is (= 10 ((ffi/cfn "rect_sum" [rect] :int) {:lo {:x 1 :y 2} :hi {:x 3 :y 4}}))))
      (testing "structs mixed with scalar arguments"
        (is (= 26.0 ((ffi/cfn "mixed_sum" [:int p2 :double v3] :double)
                     1 {:x 3 :y 4} 5.0 {:x 6.0 :y 7.0 :z 0.0}))))
      (testing "a :string field is a pointer the caller owns"
        (with-open [arena (ffi/confined-arena)]
          (is (= 10 ((ffi/cfn "named_len" [named] :int)
                     {:id 5 :name (ffi/string->ptr arena "hello")})))))
      (testing "a struct goes in and another comes back"
        (is (= {:lo {:x 3 :y 4} :hi {:x 1 :y 2}}
               ((ffi/cfn "rect_swap" [rect] rect) {:lo {:x 1 :y 2} :hi {:x 3 :y 4}}))))
      (testing "a struct argument with a :void return"
        (with-open [arena (ffi/confined-arena)]
          (let [out (ffi/alloc arena :int)]
            ((ffi/cfn "p2_store" [p2 :pointer] :void) {:x 3 :y 4} out)
            (is (= 304 (ffi/read out :int)))))))))

;; -- fixed arrays -------------------------------------------------------------

(deftest struct-call-slot-shapes-test
  (if-not (true? @struct-lib)
    (println "struct slot shapes skipped:"
             (if (string? @struct-lib) @struct-lib "unknown reason"))
    (do
      (testing "a struct argument with a :void return"
        (with-open [arena (ffi/confined-arena)]
          (let [out (ffi/alloc arena :int)]
            ((ffi/cfn "p2_store" [p2 :pointer] :void) {:x 3 :y 4} out)
            (is (= 304 (ffi/read out :int))))))
      (testing "more parameters than a generated class takes"
        (let [wide (ffi/cfn "wide_struct_sum" (into [p2] (repeat 20 :int)) :int)]
          (is (= 213 (apply wide {:x 1 :y 2} (range 1 21))))
          (is (thrown-with-msg? Exception #"expects 21 args, got 20"
                                (apply wide {:x 1 :y 2} (range 1 20)))))))))

(def ^:private generated-files
  ["resources/META-INF/native-image/babashka/ffi/reachability-metadata.json"
   "resources/babashka/ffi/native-image-windows/reachability-metadata.json"
   "src-java/babashka/ffi/impl/FfiTrampoline.java"
   "src-java/babashka/ffi/impl/FfiTrampolineOrdered.java"
   "src/babashka/ffi/impl/ffi_trampolines.clj"
   "src/babashka/ffi/impl/ffi_trampolines_ordered.clj"])

(deftest metadata-generated-test
  ;; babashka only: the generator is a babashka script and reads JSON with
  ;; cheshire, which is built in there
  (when (and (System/getProperty "babashka.version") (fs/exists? "script/gen_ffi_metadata.clj"))
    ;; a CRLF checkout would fail the byte comparison
    (when-not (str/starts-with? (System/getProperty "os.name") "Windows")
      (testing "the committed generated sources match the generator"
        (let [before (mapv slurp generated-files)]
          (try
            (load-file "script/gen_ffi_metadata.clj")
            (doseq [[f b] (map vector generated-files before)]
              (is (= b (slurp f))
                  (str f ": run bb script/gen_ffi_metadata.clj and commit the result")))
            (finally
              (doseq [[f b] (map vector generated-files before)]
                (spit f b))))))
      (testing "the ordered set, which a Windows image loads"
        (let [parse (resolve 'cheshire.core/parse-string)
              base (parse (slurp (nth generated-files 0)))
              windows (parse (slurp (nth generated-files 1)))
              java-src (slurp (nth generated-files 3))
              upcalls (concat (get-in base ["foreign" "upcalls"])
                              (get-in windows ["foreign" "upcalls"]))]
          (testing "no FFM downcall descriptors: a trampoline or libffi makes every call"
            (is (empty? (get-in base ["foreign" "downcalls"]))))
          (testing "upcalls respect the 2-double family limit"
            (is (every? #(<= (count (filter #{"jdouble"} (get % "parameterTypes"))) 2)
                        upcalls)))
          (testing "the Windows file holds only what the base file lacks"
            (is (= 81 (count upcalls) (count (distinct upcalls)))))
          (testing "ordered shapes get trampolines, out-of-family ones do not"
            (is (str/includes? java-src "interface F_D_DJ "))
            (is (str/includes? java-src "interface F_J_JJJJJJJJJJ "))
            (is (str/includes? java-src "interface F_V_JJDDDD "))
            (is (not (str/includes? java-src "interface F_V_DDDFJ ")))))))))

(deftest stack-arguments-test
  ;; An argument that runs out of registers travels on the stack, and macOS
  ;; on AArch64 packs a stack slot to the width of the argument. A signature
  ;; that names a narrow integer as a 64-bit carrier moves every argument
  ;; after the first spilled one, and the callee reads the wrong bytes.
  (if-not (true? @struct-lib)
    (println "stack arguments skipped:"
             (if (string? @struct-lib) @struct-lib "unknown reason"))
    (do
      (testing "twelve int arguments all arrive"
        (let [f (ffi/cfn "wide_int_sum" (vec (repeat 12 :int)) :int)]
          (is (= 78 (apply f (range 1 13))))
          (is (= 12 (apply f (repeat 12 1))))))
      (testing "ten int arguments all arrive"
        (let [f (ffi/cfn "ten_int_sum" (vec (repeat 10 :int)) :int)]
          (is (= 55 (apply f (range 1 11))))))
      (testing "a callback receives a negative narrow integer with its sign"
        ;; C writes the low half of the register and leaves the upper half
        ;; zero, so a callback that reads the value at a wider type reads it
        ;; unsigned. babashka keeps the carrier shape its image registered
        ;; and narrows on arrival.
        (with-open [arena (ffi/confined-arena)]
          (let [seen (atom nil)
                cb (ffi/callback arena (fn [a b] (reset! seen [a b]) (+ a b))
                                 [:int :int] :long)]
            (is (= -3 ((ffi/cfn "call_with_negatives" [:pointer] :long) cb)))
            (is (= [-1 -2] @seen)))
          (let [seen (atom nil)
                cb (ffi/callback arena (fn [a b c] (reset! seen [a b c]) (+ a b c))
                                 [:int8 :int16 :int] :long)]
            (is (= -12 ((ffi/cfn "call_with_narrow" [:pointer] :long) cb)))
            (is (= [-3 -4 -5] @seen)))))
      (testing "a callback receives every argument C sends it"
        ;; a callback of this width is outside the native image limits
        (when-not (System/getProperty "babashka.version")
          (with-open [arena (ffi/confined-arena)]
            (let [seen (atom nil)
                  cb (ffi/callback arena
                                   (fn [& xs] (reset! seen (vec xs)) (apply + xs))
                                   (vec (repeat 10 :int)) :int)]
              (is (= 55 ((ffi/cfn "call_with_ten" [:pointer] :int) cb)))
              (is (= [1 2 3 4 5 6 7 8 9 10] @seen)))))))))

(def array-layout?
  "[:array elem n] arrived after the first release; an older built-in
  namespace does not know the kind."
  (delay (try (= 16 (ffi/sizeof [:array :int 4])) (catch Exception _ false))))

(def bone [:struct [[:name [:array :char 32]] [:parent :int]]])
(def spine
  "The bytes of \"spine\" in a char[32], as C stores a fixed-width string."
  (vec (concat (map long (.getBytes "spine")) (repeat 27 0))))

(deftest array-layout-test
  (if-not @array-layout?
    (println "array layouts skipped: this babashka predates them")
    (do
      (testing "an array is its elements back to back"
        (is (= 16 (ffi/sizeof [:array :int 4])))
        (is (= 4 (ffi/alignof [:array :int 4])))
        (is (= 36 (ffi/sizeof bone)))
        (is (= 32 (ffi/sizeof [:array [:array :double 2] 2])))
        (is (= 16 (ffi/sizeof [:array p2 2]))))
      (testing "an array reads as a vector and writes from any sequence"
        (with-open [arena (ffi/confined-arena)]
          (let [p (ffi/alloc arena [:array :int 4])]
            (ffi/write p [:array :int 4] [1 2 3 4])
            (is (= [1 2 3 4] (ffi/read p [:array :int 4])))
            (is (= 3 (ffi/read p :int 8)))
            (ffi/write p [:array :int 4] (int-array [5 6 7 8]))
            (is (= [5 6 7 8] (ffi/read p [:array :int 4])))
            (ffi/write p [:array :int 4] (list 9 9 9 9))
            (is (= [9 9 9 9] (ffi/read p [:array :int 4]))))))
      (testing "write copies a Java array of the element type"
        (with-open [arena (ffi/confined-arena)]
          (doseq [[t arr] [[:long (long-array [1 -2 3])] [:int (int-array [1 -2 3])]
                           [:int16 (short-array [1 -2 3])] [:byte (byte-array [1 -2 3])]
                           [:double (double-array [1 -2 3])] [:float (float-array [1 -2 3])]]
                  :let [p (ffi/alloc arena [:array t 3])]]
            (ffi/write p [:array t 3] arr)
            (is (= [1.0 -2.0 3.0] (mapv double (ffi/read p [:array t 3]))) (str t)))))
      (testing "an int[] and a vector write the same bytes for :uint"
        (with-open [arena (ffi/confined-arena)]
          (doseq [v [(int-array [-1 1]) [-1 1]]
                  :let [p (ffi/alloc arena [:array :uint 2])]]
            (ffi/write p [:array :uint 2] v)
            (is (= [4294967295 1] (ffi/read p [:array :uint 2]))))))
      (testing "write converts a long[] for :int and a byte[] for :bool"
        (with-open [arena (ffi/confined-arena)]
          (let [p (ffi/alloc arena 16)]
            (ffi/write p [:array :int 2] (long-array [1 -2]))
            (is (= [1 -2] (ffi/read p [:array :int 2])))
            (ffi/write p [:array :bool 2] (byte-array [2 3]))
            (is (= [1 1] (ffi/read p [:array :byte 2]))))))
      (testing "write puts an int[] in a struct field at the offset of the field"
        (with-open [arena (ffi/confined-arena)]
          (let [t [:struct [[:id :int] [:v [:array :int 2]] [:end :int]]]
                p (ffi/alloc arena t)]
            (ffi/write p t {:id 7 :v (int-array [1 2]) :end 9})
            (is (= {:id 7 :v [1 2] :end 9} (ffi/read p t))))))
      (testing "write rejects a long[] with another length than the layout"
        (with-open [arena (ffi/confined-arena)]
          (let [p (ffi/alloc arena [:array :long 2])]
            (doseq [n [1 3]]
              (is (thrown-with-msg? Exception (re-pattern (str "array value needs 2 elements, got " n))
                                    (ffi/write p [:array :long 2] (long-array n))))))))
      (when-not (System/getProperty "babashka.version")
        (testing "write of an int[] into too small memory throws and leaves the memory unchanged"
          (with-open [arena (ffi/confined-arena)]
            (let [p (ffi/alloc arena [:array :int 3])]
              (is (thrown? IndexOutOfBoundsException
                           (ffi/write p [:array :int 4] (int-array [1 2 3 4]))))
              (is (= [0 0 0] (ffi/read p [:array :int 3])))))))
      (testing "a char array in a struct, and the fixed-width string in it"
        (with-open [arena (ffi/confined-arena)]
          (let [p (ffi/alloc arena bone)]
            (ffi/write p bone {:name spine :parent 7})
            (is (= {:name spine :parent 7} (ffi/read p bone)))
            ;; the string read is a bounded ptr->string over the field
            (is (= "spine" (ffi/ptr->string (ffi/slice p 0 32) 32))))))
      (testing "arrays nest, and hold structs and pointers"
        (with-open [arena (ffi/confined-arena)]
          (let [m [:array [:array :double 2] 2]
                q (ffi/alloc arena m)]
            (ffi/write q m [[1.0 2.0] [3.0 4.0]])
            (is (= [[1.0 2.0] [3.0 4.0]] (ffi/read q m))))
          (let [pair [:array p2 2]
                q (ffi/alloc arena pair)]
            (ffi/write q pair [{:x 1 :y 2} {:x 3 :y 4}])
            (is (= [{:x 1 :y 2} {:x 3 :y 4}] (ffi/read q pair))))
          (let [ptrs [:array :pointer 2]
                q (ffi/alloc arena ptrs)]
            (ffi/write q ptrs [(ffi/string->ptr arena "one") (ffi/string->ptr arena "two")])
            (is (= ["one" "two"] (mapv ffi/ptr->string (ffi/read q ptrs)))))))
      (testing "the element count is part of the layout"
        (with-open [arena (ffi/confined-arena)]
          (let [p (ffi/alloc arena [:array :int 4])]
            (is (thrown-with-msg? Exception #"needs 4 elements, got 3"
                                  (ffi/write p [:array :int 4] [1 2 3])))
            (is (thrown-with-msg? Exception #"needs 4 elements, got 5"
                                  (ffi/write p [:array :int 4] [1 2 3 4 5])))
            (is (thrown-with-msg? Exception #"needs 4 elements, got 42"
                                  (ffi/write p [:array :int 4] 42))))))
      (testing "an element error names the index of the element"
        (with-open [arena (ffi/confined-arena)]
          (let [p (ffi/alloc arena 16)]
            (is (thrown-with-msg? Exception #"at \[1\], a :int field cannot take \"two\""
                                  (ffi/write p [:array :int 2] [1 "two"])))
            (is (thrown-with-msg? Exception #"at \[1 :x\], a :int field cannot take \"two\""
                                  (ffi/write p [:array p2 2] [{:x 1 :y 2} {:x "two" :y 4}])))
            (is (thrown-with-msg? Exception #"at \[1 0\], a :int field cannot take \"two\""
                                  (ffi/write p [:array [:array :int 2] 2] [[1 2] ["two" 4]]))))))
      (testing "an array of 300 structs holds each element"
        (with-open [arena (ffi/confined-arena)]
          (let [t [:array p2 300]
                pts (mapv (fn [i] {:x i :y (- i)}) (range 300))
                rev (vec (rseq pts))
                p (ffi/alloc arena t)]
            (ffi/write p t pts)
            (is (= pts (ffi/read p t)))
            (ffi/write p t rev)
            (is (= rev (ffi/read p t))))))
      (testing "an array of arrays holds each row"
        (with-open [arena (ffi/confined-arena)]
          (let [t [:array [:array :int 4] 3]
                rows [[1 2 3 4] [5 6 7 8] [9 10 11 12]]
                p (ffi/alloc arena t)]
            (is (= 48 (ffi/sizeof t)))
            (is (= 4 (ffi/alignof t)))
            (ffi/write p t rows)
            (is (= rows (ffi/read p t)))
            (is (= [9 10 11 12] (ffi/read p [:array :int 4] 32))))))
      (testing "a malformed array layout is an error at resolve time"
        (is (thrown-with-msg? Exception #"positive element count" (ffi/sizeof [:array :int 0])))
        (is (thrown-with-msg? Exception #"is \[:array elem n\]" (ffi/sizeof [:array :int])))
        (is (thrown-with-msg? Exception #":void is not an element" (ffi/sizeof [:array :void 2])))
        (with-open [arena (ffi/confined-arena)]
          (let [p (ffi/alloc arena 16)]
            (doseq [[re t] [[#"is \[:array elem n\]" [:array]]
                            [#"positive element count" [:array :int 0]]
                            [#":void is not an element" [:array :void 2]]]]
              (is (thrown-with-msg? Exception re (ffi/read p t)))
              (is (thrown-with-msg? Exception re (ffi/write p t [1 2])))
              (is (thrown-with-msg? Exception re (ffi/alignof t)))))))
      (testing "C passes an array as a pointer, so a bare array is not a signature type"
        (is (thrown-with-msg? Exception #"C passes an array as a pointer"
                              (ffi/cfn "abs" [[:array :int 4]] :int)))
        (is (thrown-with-msg? Exception #"C passes an array as a pointer"
                              (ffi/cfn "abs" [:int] [:array :int 4])))))))

(deftest array-in-struct-call-test
  (if-not (and @array-layout? (true? @struct-lib))
    (println "array struct calls skipped:"
             (cond (not @array-layout?) "this babashka predates array layouts"
                   (string? @struct-lib) @struct-lib
                   :else "unknown reason"))
    (let [quad [:struct [[:v [:array :int 4]]]]
          mat2 [:struct [[:m [:array [:array :double 2] 2]]]]
          pair [:struct [[:pts [:array p2 2]]]]]
      (testing "an array of ints in two integer registers"
        (is (= 10 ((ffi/cfn "quad_sum" [quad] :int) {:v [1 2 3 4]})))
        (is (= {:v [5 6 7 8]} ((ffi/cfn "quad_make" [:int] quad) 5))))
      (testing "a char array in a struct passed in memory, both directions"
        (is (= 12 ((ffi/cfn "bone_len" [bone] :int) {:name spine :parent 7})))
        (is (= {:name spine :parent 3} ((ffi/cfn "bone_make" [:int] bone) 3))))
      (testing "a two-dimensional array of doubles, which is an HFA"
        (is (= 5.0 ((ffi/cfn "mat2_trace" [mat2] :double) {:m [[1.0 2.0] [3.0 4.0]]}))))
      (testing "an array of structs"
        (is (= 10 ((ffi/cfn "pair_sum" [pair] :int) {:pts [{:x 1 :y 2} {:x 3 :y 4}]})))))))

;; -- bulk copy ----------------------------------------------------------------
;; read-array arrived after the first release. A test that names the var
;; does not load on an older built-in namespace, because the symbol resolves
;; at analysis time, so the two vars are looked up at run time instead.

(def bulk-array?
  (delay (boolean (resolve 'babashka.ffi/read-array))))

(deftest bulk-array-test
  (if-not @bulk-array?
    (println "bulk copy skipped: this babashka predates read-array")
    (let [read-array (resolve 'babashka.ffi/read-array)
          write-array (resolve 'babashka.ffi/write-array)]
      (with-open [arena (ffi/confined-arena)]
        (let [p (ffi/alloc arena 64)]
          (testing "a copy in and out of a Java array, at an offset"
            (write-array p :int (int-array [1 2 3 4]))
            (is (= [1 2 3 4] (vec (read-array p :int 4))))
            (is (instance? (Class/forName "[I") (read-array p :int 4)))
            (is (= [3 4] (vec (read-array p :int 2 8))))
            (write-array p :double (double-array [1.5 2.5]) 16)
            (is (= [1.5 2.5] (vec (read-array p :double 2 16)))))
          (testing "the copy agrees with the layout read"
            (is (= (ffi/read p [:array :int 4]) (vec (read-array p :int 4)))))
          (testing "a copy is a memcpy: the type gives the width, not the sign"
            (ffi/write p :uint 0xFFFFFFFF)
            (is (= -1 (first (read-array p :uint 1))))
            (is (= 0xFFFFFFFF (ffi/read p :uint))))
          (testing ":pointer copies addresses"
            (let [s (ffi/string->ptr arena "x")]
              (ffi/write p [:array :pointer 1] [s])
              (is (= [(ffi/address s)] (vec (read-array p :pointer 1))))))
          (testing "what a copy cannot do says where to go instead"
            (is (thrown-with-msg? Exception #"use read and write with \[:array"
                                  (read-array p [:struct [[:x :int]]] 2)))
            (is (thrown-with-msg? Exception #"pointers to bytes elsewhere"
                                  (read-array p :string 2)))
            (is (thrown-with-msg? Exception #":int needs int\[\], got long\[\]"
                                  (write-array p :int (long-array 2)))))
          (testing "a copy past the end throws instead of reading on"
            (is (thrown? Exception (read-array p :int 17)))
            (is (thrown? Exception (write-array p :long (long-array 9))))))))))

;; read-into! and the index and count of write-array arrived together.

(def read-into?
  (delay (boolean (resolve 'babashka.ffi/read-into!))))

(deftest read-into-test
  (if-not @read-into?
    (println "read-into! skipped: this babashka predates read-into!")
    (let [read-into! (resolve 'babashka.ffi/read-into!)]
      (with-open [arena (ffi/confined-arena)]
        (let [p (ffi/alloc arena 32)]
          (ffi/write-array p :int (int-array [1 2 3 4 5 6 7 8]))
          (testing "read-into! fills the array and returns it"
            (let [arr (int-array [0 0 0])]
              (is (identical? arr (read-into! p :int arr)))
              (is (= [1 2 3] (vec arr)))))
          (testing "read-into! reads from a byte offset"
            (is (= [3 4] (vec (read-into! p :int (int-array [0 0]) 8)))))
          (testing "read-into! with index 1 and n 2 leaves the other elements"
            (is (= [9 3 4 9] (vec (read-into! p :int (int-array [9 9 9 9]) 8 1 2)))))
          (testing "read-into! reads :double from an unaligned address"
            (ffi/write p :double 1.5 4)
            (is (= [0.0 1.5] (vec (read-into! p :double (double-array [0 0]) 4 1 1)))))
          (testing "read-into! accepts a zero-size pointer for 0 elements"
            (let [end (ffi/slice p 32)]
              (is (= [] (vec (read-into! end :byte (byte-array 0)))))
              (is (= [0] (vec (read-into! end :byte (byte-array 1) 0 1 0))))))
          (testing "read-into! rejects a layout"
            (is (thrown-with-msg? Exception #"read-into! .* use read and write with"
                                  (read-into! p [:struct [[:x :int]]] (int-array 2)))))
          (testing "read-into! rejects an array of another type and nil"
            (is (thrown-with-msg? Exception #"int\"? needs" (read-into! p :int (long-array 2))))
            (is (thrown-with-msg? Exception #"got nil" (read-into! p :int nil))))
          (testing "read-into! rejects a range outside the memory or the array"
            (let [arr (int-array [9 9 9 9])]
              (doseq [[offset index n] [[20 0 4] [-4 0 1] [0 1 4] [0 -1 2] [0 5 0] [0 0 -1]]]
                (is (thrown? Exception (read-into! p :int arr offset index n))
                    (str [offset index n])))
              (is (= [9 9 9 9] (vec arr))))))))))

(deftest write-array-range-test
  (if-not @read-into?
    (println "write-array range skipped: this babashka predates it")
    (with-open [arena (ffi/confined-arena)]
      (let [p (ffi/alloc arena 16)
            arr (int-array [1 2 3 4])]
        (testing "write-array with index 1 and n 2 writes those elements at the byte offset"
          (is (nil? (ffi/write-array p :int arr 4 1 2)))
          (is (= [0 2 3 0] (vec (ffi/read-array p :int 4)))))
        (testing "write-array accepts n 0 at the end of the array"
          (is (nil? (ffi/write-array p :int arr 0 4 0))))
        (testing "write-array rejects an array of another type"
          (is (thrown-with-msg? Exception #"int\"? needs" (ffi/write-array p :int (long-array 2) 0 0 1)))
          (is (thrown-with-msg? Exception #"int\"? needs"
                                (ffi/write-array (ffi/segment (ffi/address p)) :int (long-array 2) 0 0 1))))
        (testing "write-array rejects a range outside the memory or the array"
          (doseq [[offset index n] [[8 0 3] [-4 0 1] [0 1 4] [0 -1 2] [0 5 0] [0 0 -1]]]
            (is (thrown? Exception (ffi/write-array p :int arr offset index n))
                (str [offset index n])))
          (is (= [0 2 3 0] (vec (ffi/read-array p :int 4)))))))))

;; -- segment copy -------------------------------------------------------------
;; copy and clone arrived after the first release; the vars are looked up at
;; run time so the namespace loads on an older babashka and skips.

(def segment-copy?
  (delay (boolean (resolve 'babashka.ffi/copy))))

(deftest segment-copy-test
  (if-not @segment-copy?
    (println "segment copy skipped: this babashka predates copy")
    (let [copy (resolve 'babashka.ffi/copy)
          clone (resolve 'babashka.ffi/clone)
          read-array (resolve 'babashka.ffi/read-array)
          write-array (resolve 'babashka.ffi/write-array)]
      (with-open [arena (ffi/confined-arena)]
        (let [src (ffi/alloc arena 16)
              dst (ffi/alloc arena 32)]
          (write-array src :int (int-array [1 2 3 4]))
          (testing "a copy of the whole source, and of n bytes into a slice"
            (copy src dst)
            (is (= [1 2 3 4] (vec (read-array dst :int 4))))
            (copy src (ffi/slice dst 16) 8)
            (is (= [1 2 3 4 1 2 0 0] (vec (read-array dst :int 8)))))
          (testing "clone allocates a copy of the same size in the arena"
            (let [c (clone arena src)]
              (is (= 16 (ffi/size c)))
              (is (= [1 2 3 4] (vec (read-array c :int 4))))
              (is (not= (ffi/address c) (ffi/address src)))))
          (testing "a copy that does not fit throws instead of writing past the end"
            (is (thrown? Exception (copy dst src)))
            (is (thrown? Exception (copy src dst 17))))
          (testing "a pointer without a size says to reinterpret it"
            (is (thrown-with-msg? Exception #"reinterpret"
                                  (copy (ffi/segment (ffi/address src)) dst))))
          (testing "overlapping regions copy as memmove"
            (write-array dst :int (int-array [1 2 3 4 5 6 7 8]))
            (copy dst (ffi/slice dst 4) 16)
            (is (= [1 1 2 3 4 6 7 8] (vec (read-array dst :int 8))))))))))

(deftest zero-length-access-test
  (when-not (System/getProperty "babashka.version")
    (with-open [arena (ffi/confined-arena)]
      (let [p (ffi/alloc arena 4)
            sizeless (ffi/segment (ffi/address p))
            end (ffi/slice p 4)]
        (testing "read-array, write-array and copy accept a zero-size pointer for 0 elements"
          (is (= [] (vec (ffi/read-array end :byte 0))))
          (is (= [] (vec (ffi/read-array sizeless :int 0))))
          (is (nil? (ffi/write-array end :byte (byte-array 0))))
          (is (nil? (ffi/copy sizeless end 0))))
        (testing "read-array, write-array and copy reject a zero-size pointer for 1 element"
          (is (thrown-with-msg? Exception #"reinterpret" (ffi/read-array end :byte 1)))
          (is (thrown-with-msg? Exception #"reinterpret" (ffi/write-array end :byte (byte-array 1))))
          (is (thrown-with-msg? Exception #"reinterpret" (ffi/copy sizeless end 1))))))))

;; -- unions -------------------------------------------------------------------

(def union-layout?
  "[:union members] arrived after the first release; an older built-in
  namespace does not know the kind."
  (delay (try (= 8 (ffi/sizeof [:union [[:a :int] [:b :double]]])) (catch Exception _ false))))

(def tagged [:struct [[:tag :int] [:u [:union [[:i :int] [:d :double] [:s :pointer]]]]]])

(deftest union-layout-test
  (if-not @union-layout?
    (println "union layouts skipped: this babashka predates them")
    (let [data [:union [[:whatever :pointer] [:result :int]]]
          curl-msg [:struct [[:msg :int] [:easy :pointer] [:data data]]]]
      (testing "a union is as large as its largest member, at its strictest alignment"
        (is (= 24 (ffi/sizeof curl-msg)))
        (is (= [8 8] [(ffi/sizeof [:union [[:c :char] [:d :double]]])
                      (ffi/alignof [:union [[:c :char] [:d :double]]])]))
        (is (= [4 2] [(ffi/sizeof [:union [[:a [:array :char 3]] [:b :int16]]])
                      (ffi/alignof [:union [[:a [:array :char 3]] [:b :int16]]])])))
      (testing "read gives the union's bytes as a pointer; the caller reads the member"
        (with-open [arena (ffi/confined-arena)]
          (let [p (ffi/alloc arena curl-msg)]
            (ffi/write p curl-msg {:msg 1 :easy nil :data [:result 7]})
            (let [{:keys [msg data]} (ffi/read p curl-msg)]
              (is (= 1 msg))
              (is (ffi/pointer? data))
              (is (= 8 (ffi/size data)))
              (is (= 7 (ffi/read data :int)))
              (is (= (+ (ffi/address p) 16) (ffi/address data))))
            (ffi/write p curl-msg {:msg 1 :easy nil :data [:whatever (ffi/string->ptr arena "x")]})
            (is (= "x" (ffi/ptr->string (ffi/read (:data (ffi/read p curl-msg)) :pointer)))))))
      (testing "write takes a pair, [member value]"
        (with-open [arena (ffi/confined-arena)]
          (let [p (ffi/alloc arena data)]
            (ffi/write p data [:result 9])
            (is (= 9 (ffi/read p :int)))
            (is (thrown-with-msg? Exception #"is a pair \[member value\]" (ffi/write p data {:result 1})))
            (is (thrown-with-msg? Exception #"is a pair \[member value\]" (ffi/write p data [:result 1 :whatever nil])))
            (is (thrown-with-msg? Exception #"unknown member :nope" (ffi/write p data [:nope 1])))
            (is (thrown-with-msg? Exception #"is a pair" (ffi/write p data 5))))))
      (testing "a union is not passed by value, bare or inside a struct"
        (is (thrown-with-msg? Exception #"not passed by value" (ffi/cfn "abs" [data] :int)))
        (is (thrown-with-msg? Exception #"not passed by value" (ffi/cfn "abs" [:int] data)))
        (is (thrown-with-msg? Exception #"not passed by value" (ffi/cfn "abs" [curl-msg] :int)))
        (is (fn? (ffi/cfn "abs" [:pointer] :int))))
      (testing "a malformed union layout is an error at resolve time"
        (is (thrown-with-msg? Exception #"is \[:union members\]" (ffi/sizeof [:union [[:a :int]] :x])))
        (is (thrown-with-msg? Exception #"names a member twice" (ffi/sizeof [:union [[:a :int] [:a :int]]])))))))

(deftest union-in-struct-c-test
  (if-not (and @union-layout? (true? @struct-lib))
    (println "union C test skipped:"
             (cond (not @union-layout?) "this babashka predates union layouts"
                   (string? @struct-lib) @struct-lib
                   :else "unknown reason"))
    (let [fill (ffi/cfn "tagged_fill" [:pointer :int] :void)
          value (ffi/cfn "tagged_value" [:pointer] :double)]
      (testing "the compiler and the layout agree on where the union sits"
        (with-open [arena (ffi/confined-arena)]
          (let [p (ffi/alloc arena tagged)]
            (is (= 16 (ffi/sizeof tagged)))
            (fill p 0)
            (is (= 42 (ffi/read (:u (ffi/read p tagged)) :int)))
            (fill p 1)
            (is (= 2.5 (ffi/read (:u (ffi/read p tagged)) :double)))
            (fill p 2)
            (is (= "union" (ffi/ptr->string (ffi/read (:u (ffi/read p tagged)) :pointer))))
            ;; and the other way: C reads what the layout wrote
            (ffi/write p tagged {:tag 1 :u [:d 6.5]})
            (is (= 6.5 (value p)))
            (ffi/write p tagged {:tag 0 :u [:i 9]})
            (is (= 9.0 (value p)))))))))

;; -- the public API is the documented one --------------------------------------

(deftest public-api-is-documented-test
  ;; babashka exposes every public var of this namespace, so a var that is
  ;; public by accident becomes API. API.md is generated from the public vars
  ;; and reviewed in every change, so it serves as the list of intent: a new
  ;; public var fails here until `bb quickdoc` is run on purpose. JVM only:
  ;; in babashka the built-in namespace can be older than this checkout.
  (when-not (System/getProperty "babashka.version")
  (let [doc (slurp "API.md")
        documented (set (map second (re-seq #"<a name=\"babashka.ffi/([^\"]+)\"" doc)))
        public (set (map name (keys (ns-publics 'babashka.ffi))))]
    (is (empty? (sort (remove documented public)))
        "public vars missing from API.md: run bb quickdoc, and check they are meant to be public")
    (is (empty? (sort (remove public documented)))
        "API.md documents vars that are no longer public: run bb quickdoc"))))

(deftest nested-value-error-path-test
  ;; a wrong value deep in a layout names its place, so the reader of the
  ;; message does not have to search the structure for it
  (if-not @union-layout?
    (println "nested error path skipped: this babashka predates union layouts")
    (let [data [:union [[:whatever :pointer] [:result :int]]]
          curl-msg [:struct [[:msg :int] [:easy :pointer] [:data data]]]
          outer [:struct [[:id :int] [:msgs [:array curl-msg 2]]]]
          ok {:msg 1 :easy nil :data [:result 0]}]
      (with-open [arena (ffi/confined-arena)]
        (let [p (ffi/alloc arena outer)]
          (is (thrown-with-msg? Exception #"at \[:msgs 0 :data\], union value is a pair"
                                (ffi/write p outer {:id 1 :msgs [(assoc ok :data [:foo 1 :baz 2]) ok]})))
          (is (thrown-with-msg? Exception #"at \[:msgs 1 :data\], union value names unknown member :foo"
                                (ffi/write p outer {:id 1 :msgs [ok (assoc ok :data [:foo 1])]})))
          (is (thrown-with-msg? Exception #"at \[:msgs 1\], struct value misses field :easy"
                                (ffi/write p outer {:id 1 :msgs [ok (dissoc ok :easy)]})))
          (is (thrown-with-msg? Exception #"at \[:msgs\], array value needs 2 elements"
                                (ffi/write p outer {:id 1 :msgs [ok]})))
          ;; a :string field with a bare string, and a scalar the type cannot take
          (let [item [:struct [[:id :int] [:name :string] [:q :pointer]]]
                bag [:struct [[:items [:array item 2]]]]
                fine {:id 1 :name (ffi/string->ptr arena "x") :q nil}
                b (ffi/alloc arena bag)]
            (is (thrown-with-msg? Exception #"at \[:items 0 :name\], a :string field holds a pointer"
                                  (ffi/write b bag {:items [(assoc fine :name "bare") fine]})))
            (is (thrown-with-msg? Exception #"at \[:items 1 :id\], a :int field cannot take \"two\""
                                  (ffi/write b bag {:items [fine (assoc fine :id "two")]})))
            (is (thrown-with-msg? Exception #"at \[:items 1 :q\], a :pointer field cannot take 42"
                                  (ffi/write b bag {:items [fine (assoc fine :q 42)]})))
            ;; the original exception stays as the cause
            (is (instance? ClassCastException
                           (ex-cause (try (ffi/write b bag {:items [fine (assoc fine :id "two")]})
                                          (catch Exception e e))))))
          ;; the top level has no place to name
          (is (thrown-with-msg? Exception #"^babashka.ffi: union value"
                                (ffi/write p data [:foo 1]))))))))

;; -- a place: one member by name or path ---------------------------------------
;; place arrived after the first release. The var is looked up at run time so
;; the namespace loads on an older babashka and skips.

(def place?
  (delay (boolean (resolve 'babashka.ffi/place))))

(deftest place-test
  (if-not @place?
    (println "place skipped: this babashka predates it")
    (let [place (resolve 'babashka.ffi/place)
          data [:union [[:whatever :pointer] [:result :int]]]
          curl-msg [:struct [[:msg :int] [:easy :pointer] [:data data]]]
          outer [:struct [[:id :int] [:msgs [:array curl-msg 2]]]]]
      (with-open [arena (ffi/confined-arena)]
        (let [p (ffi/alloc arena bone)
              q (ffi/alloc arena outer)
              pts (ffi/alloc arena 32)
              parent (place bone :parent)]
          (ffi/write p bone {:name spine :parent 7})
          (testing "read and write take a place where they take a type"
            (is (= 7 (ffi/read p parent)))
            (is (= (ffi/read p :int 32) (ffi/read p parent)))
            (ffi/write p parent 3)
            (is (= 3 (ffi/read p :int 32)))
            (is (= spine (ffi/read p (place bone :name)))))
          (testing "without a path the place is the whole layout"
            (is (= {:name spine :parent 3} (ffi/read p (place bone))))
            (is (= (ffi/read p bone) (ffi/read p (place bone))))
            (ffi/write p (place bone) {:name spine :parent 11})
            (is (= 11 (ffi/read p parent))))
          (testing "a path through an array, a struct and a union"
            (let [result (place outer [:msgs 1 :data :result])]
              (ffi/write q outer {:id 1 :msgs [{:msg 1 :easy nil :data [:result 5]}
                                               {:msg 2 :easy nil :data [:result 6]}]})
              (is (= 6 (ffi/read q result)))
              (ffi/write q result 9)
              (is (= 9 (ffi/read q result)))
              ;; the path names the union member, so it is the tag: same bytes as the pair route
              (ffi/write q outer {:id 1 :msgs [{:msg 1 :easy nil :data [:result 5]}
                                               {:msg 2 :easy nil :data [:result 9]}]})
              (is (= 9 (ffi/read q result))))
            (is (= 8 (ffi/size (ffi/read q (place outer [:msgs 0 :data])))))
            (ffi/write q (place outer [:msgs 0]) {:msg 7 :easy nil :data [:result 1]})
            (is (= 7 (ffi/read q (place outer [:msgs 0 :msg]))))
            (ffi/write p (place bone [:name 0]) 65)
            (is (= 65 (ffi/read p (place bone [:name 0])))))
          (testing "the byte offset still composes: striding an array of structs"
            (dotimes [i 4] (ffi/write pts point {:x i :y (* 10 i)} (* i 8)))
            (is (= [0 10 20 30] (mapv #(ffi/read pts (place point :y) (* % 8)) (range 4)))))
          (testing "a path that names nothing is an error when the place is made, not nil"
            (is (thrown-with-msg? Exception #"no member :z; the members are \[:name :parent\]"
                                  (place bone :z)))
            (is (thrown-with-msg? Exception #"no member :z at \[:msgs 1\]"
                                  (place outer [:msgs 1 :z])))
            (is (thrown-with-msg? Exception #"2 is not an index into 2 elements at \[:msgs\]"
                                  (place outer [:msgs 2 :msg])))
            (is (thrown-with-msg? Exception #"continues past :int at \[:id\]"
                                  (place outer [:id :x]))))
          (testing "a wrong value at the place says where"
            (is (thrown-with-msg? Exception #"at \[:msgs 1 :data\], union value is a pair"
                                  (ffi/write q (place outer [:msgs 1 :data]) {:result 1})))
            (is (thrown-with-msg? Exception #"at \[:msgs 1 :msg\], a :int field cannot take"
                                  (ffi/write q (place outer [:msgs 1 :msg]) "x")))))))))


;; -- a declared variadic tail ------------------------------------------------

(def declared-tail?
  "Types after :& arrived after the first release; an older built-in
  namespace refuses them. The probe also needs snprintf through the default
  lookup, which a musl build and Windows do not give."
  (delay (try (with-open [arena (ffi/confined-arena)]
                (let [f (ffi/cfn "snprintf" [:pointer :size_t :string :& :int] :int)
                      buf (ffi/alloc arena 16)]
                  (= 2 (f buf 16 "%d" 42))))
              (catch Throwable _ false))))

(when @declared-tail?
  (defcfn snprintf-int "snprintf" [:pointer :size_t :string :& :int] :int))

(deftest declared-variadic-tail-test
  (if-not @declared-tail?
    (println "declared variadic tail skipped: this babashka predates it, or snprintf is not reachable")
    (with-open [arena (ffi/confined-arena)]
      (let [buf (ffi/alloc arena 64)
            declared (ffi/cfn "snprintf" [:pointer :size_t :string :& :int :string] :int)
            inferred (ffi/cfn "snprintf" [:pointer :size_t :string :&] :int)]
        (testing "a declared tail calls with the variadic convention and an exact arity"
          (is (= 12 (declared buf 64 "%d and %s" 42 "hello")))
          (is (= "42 and hello" (ffi/ptr->string buf 64)))
          (is (= (inferred buf 64 "%d and %s" 42 "hello") (declared buf 64 "%d and %s" 42 "hello")))
          (is (thrown-with-msg? Exception #"expects 5 args, got 4" (declared buf 64 "%d" 42))))
        (testing "defcfn binds a declared tail with an exact arity"
          (is (= 2 (snprintf-int buf 64 "%d" 42)))
          (is (= "42" (ffi/ptr->string buf 64))))
        (testing "an inferred binding accepts different tail shapes"
          (let [out (fn [& args] (apply inferred buf 64 args) (ffi/ptr->string buf 64))]
            (is (= ["7" "x" "7 x" "plain" "8"]
                   [(out "%d" 7) (out "%s" "x") (out "%d %s" 7 "x") (out "plain") (out "%d" 8)]))
            (is (re-matches #"1[.,]50 9" (out "%.2f %d" 1.5 9)))
            (is (thrown-with-msg? Exception #"expects at least 3 args, got 2" (inferred buf 64)))))
        (testing "a double in the tail"
          ((ffi/cfn "snprintf" [:pointer :size_t :string :& :double] :int) buf 64 "%.2f" 2.5)
          ;; the decimal separator follows the process locale
          (is (re-matches #"2[.,]50" (ffi/ptr->string buf 64))))
        (testing "a type C would promote is refused with the type to declare"
          (is (thrown-with-msg? Exception #"promotes it to :double; declare :double"
                                (ffi/cfn "snprintf" [:pointer :size_t :string :& :float] :int)))
          (is (thrown-with-msg? Exception #"promotes it to :int; declare :int"
                                (ffi/cfn "snprintf" [:pointer :size_t :string :& :int8] :int))))
        (testing "the marker rules"
          (is (thrown-with-msg? Exception #"appears twice" (ffi/cfn "snprintf" [:string :& :int :&] :int)))
          (is (thrown-with-msg? Exception #"at least one fixed" (ffi/cfn "snprintf" [:& :int] :int))))))))

(def val-layout [:struct [[:u :int64] [:tag :int64]]])

(deftest variadic-struct-test
  (cond
    (System/getProperty "babashka.version")
    (println "variadic structs skipped: babashka carries an older babashka.ffi")
    (not (true? @struct-lib))
    (println "variadic structs skipped:" (if (string? @struct-lib) @struct-lib "unknown reason"))
    :else
    (do
      (testing "a variadic function returns a struct with an inferred tail"
        (let [f (ffi/cfn "var_val" [:long :int :&] val-layout)]
          (is (= {:u 6 :tag 3} (f 3 3 1 2 3)))
          (is (= {:u 0 :tag 4} (f 4 0)))
          (is (= {:u 5 :tag 1} (f 1 2 nil 5)))
          (is (= {:u 190 :tag 9} (apply f 9 20 (range 20))))
          (is (str/includes? (pr-str f) "var_val [:long :int :&]"))))
      (testing "a variadic function returns a struct with a declared tail"
        (is (= {:u 30 :tag 5} ((ffi/cfn "var_val" [:long :int :& :long :long] val-layout) 5 2 10 20))))
      (testing "a :string tail reaches a variadic function with a struct return"
        (with-open [arena (ffi/confined-arena)]
          (let [buf (ffi/alloc arena 64)]
            (is (= {:u 6 :tag 7}
                   ((ffi/cfn "var_format" [:pointer :string :&] val-layout) buf "%s-%d" "abc" 42)))
            (is (= "abc-42" (ffi/ptr->string buf 64)))
            (is (= {:u 2 :tag 7}
                   ((ffi/cfn "var_format" [:pointer :string :& :string] val-layout) buf "%s" "hi"))))))
      (testing "a struct argument before :& reaches a variadic function"
        (is (= 10 ((ffi/cfn "var_p2_sum" [p2 :int :&] :long) {:x 1 :y 2} 2 3 4)))
        (is (= 10 ((ffi/cfn "var_p2_sum" [p2 :int :& :long] :long) {:x 1 :y 2} 1 7))))
      (testing "a declared tail passes structs after :&"
        (is (= 46 ((ffi/cfn "var_p2_tail" [:int :& p2 p2] :long) 2 {:x 1 :y 2} {:x 3 :y 4})))
        (is (= {:u 4 :tag 6}
               ((ffi/cfn "var_val_tail" [:int :& val-layout val-layout] val-layout)
                2 {:u 1 :tag 2} {:u 3 :tag 4})))
        (let [f2 [:struct [[:a :float] [:b :float]]]]
          (is (= 46.0 ((ffi/cfn "var_f2_tail" [:int :& f2 f2] :double) 2 {:a 1.0 :b 2.0} {:a 3.0 :b 4.0}))))
        (is (thrown-with-msg? Exception #"cannot infer variadic tail type"
                              ((ffi/cfn "var_p2_tail" [:int :&] :long) 1 {:x 1 :y 2})))))))


;; -- callbacks with five and six integer arguments ----------------------------

(def wide-callback?
  "A native image registers pure-integer upcalls up to six arguments since
  the FSEvents work; an older image stops at four."
  (delay (try (ffi/callback (ffi/global-arena) (fn [_ _ _ _ _ _] 0)
                            [:long :long :long :long :long :long] :long)
              true
              (catch Throwable _ false))))

(deftest wide-callback-test
  (if-not @wide-callback?
    (println "wide callback skipped: this babashka stops at four callback arguments")
    (with-open [arena (ffi/confined-arena)]
      (testing "six longs in, one out, called back through its own pointer"
        (let [cb (ffi/callback arena (fn [a b c d e f] (+ a (* 10 b) (* 100 c) (* 1000 d) (* 10000 e) (* 100000 f)))
                               [:long :long :long :long :long :long] :long)
              call (ffi/cfn cb [:long :long :long :long :long :long] :long)]
          (is (= 654321 (call 1 2 3 4 5 6)))))
      (testing "five pointers, the shape of a GLFW or FSEvents callback"
        (let [seen (atom nil)
              cb (ffi/callback arena (fn [a b c d e] (reset! seen (mapv ffi/address [a b c d e])))
                               [:pointer :pointer :pointer :pointer :pointer] :void)
              call (ffi/cfn cb [:pointer :pointer :pointer :pointer :pointer] :void)
              p (ffi/alloc arena 8)]
          (call p p ffi/null p ffi/null)
          (is (= [(ffi/address p) (ffi/address p) 0 (ffi/address p) 0] @seen))))
      (testing "a :pointer return comes back as a pointer, nil as null"
        (let [p (ffi/alloc arena 8)
              cb (ffi/callback arena identity [:pointer] :pointer)
              call (ffi/cfn cb [:pointer] :pointer)
              null-cb (ffi/callback arena (fn [_] nil) [:pointer] :pointer)
              null-call (ffi/cfn null-cb [:pointer] :pointer)]
          (is (= (ffi/address p) (ffi/address (call p))))
          (is (ffi/null? (null-call p))))))))

(deftest callback-argument-order-test
  (with-open [arena (ffi/confined-arena)]
    (testing "doubles before longs arrive in declared order"
      (let [cb (ffi/callback arena (fn [a b c d] (+ (* 1000 a) (* 100 b) (* 10 c) d))
                             [:double :long :double :long] :double)
            call (ffi/cfn cb [:double :long :double :long] :double)]
        (is (= 1234.0 (call 1.0 2 3.0 4)))))))

(deftest callback-argument-conversion-test
  (when-not (System/getProperty "babashka.version")
    (with-open [arena (ffi/confined-arena)]
      (testing "arities 0 to 6 and the rest-args fallback at 7, a distinct value per position"
        (doseq [n (range 8)]
          (let [types (vec (take n (cycle [:pointer :bool :long])))
                args (mapv (fn [i t] (case t
                                       :pointer (ffi/alloc arena 8)
                                       :bool (odd? i)
                                       :long (* 10 i)))
                           (range n) types)
                as-value (fn [t v] (if (= :pointer t) (ffi/address v) v))
                seen (atom nil)
                cb (ffi/callback arena
                     (fn [& values]
                       (reset! seen (mapv as-value types values))
                       (int n))
                     types :long)
                call (ffi/cfn cb types :long)]
            (is (= n (apply call args)) (str "arity " n))
            (is (= (mapv as-value types args) @seen)
                (str "converted arguments at arity " n))))))))
(deftest struct-callback-test
  (when-not (System/getProperty "babashka.version")
    (with-open [arena (ffi/confined-arena)]
      (testing "a struct argument and a struct return in the shape of a QuickJS JSCFunction"
        (let [js-value [:struct [[:u :int64] [:tag :int64]]]
              sig [:pointer js-value :int :pointer]
              cb (ffi/callback arena (fn [_ this argc _] {:u (+ (:u this) argc) :tag (:tag this)})
                               sig js-value)]
          (is (= {:u 42 :tag 7} ((ffi/cfn cb sig js-value) nil {:u 40 :tag 7} 2 nil)))))
      (testing "a struct in memory, an HFA and a narrow integer"
        (let [v3 [:struct [[:x :double] [:y :double] [:z :double]]]
              big [:struct [[:a :long] [:b :long] [:c :long] [:d :long]]]
              cb (ffi/callback arena (fn [a v b] {:a (:a b) :b (long (:z v)) :c a :d (:d b)})
                               [:int8 v3 big] big)]
          (is (= {:a 1 :b 5 :c -3 :d 4}
                 ((ffi/cfn cb [:int8 v3 big] big) -3 {:x 3.0 :y 4.0 :z 5.0} {:a 1 :b 2 :c 3 :d 4})))))
      (testing "a nested struct with an array field"
        (let [quad [:struct [[:v [:array :int 4]]]]
              pair [:struct [[:lo quad] [:hi quad]]]
              cb (ffi/callback arena (fn [p] {:lo (:hi p) :hi (:lo p)}) [pair] pair)]
          (is (= {:lo {:v [5 6 7 8]} :hi {:v [1 2 3 4]}}
                 ((ffi/cfn cb [pair] pair) {:lo {:v [1 2 3 4]} :hi {:v [5 6 7 8]}})))))
      (testing "a 1-byte struct, a 12-byte struct and a float HFA"
        (doseq [[lay v w] [[[:struct [[:x :int8]]] {:x -2} {:x -1}]
                           [[:struct [[:a :int] [:b :int] [:c :int]]] {:a 1 :b 2 :c 3} {:a 2 :b 3 :c 4}]
                           [[:struct [[:x :float] [:y :float]]] {:x 1.5 :y 2.5} {:x 2.5 :y 3.5}]]]
          (let [cb (ffi/callback arena (fn [s] (update-vals s inc)) [lay] lay)]
            (is (= w ((ffi/cfn cb [lay] lay) v)) (pr-str lay)))))
      (testing "a union and an array are refused"
        (is (thrown-with-msg? Exception #"a union is not passed by value"
                              (ffi/callback arena identity [[:union [[:a :int] [:b :double]]]] :void)))
        (is (thrown-with-msg? Exception #"an array is not a C argument"
                              (ffi/callback arena identity [[:array :int 2]] :void)))))))

(deftest unsigned-callback-argument-test
  (with-open [arena (ffi/confined-arena)]
    (let [seen (atom nil)
          sig [:uint :uint16 :uint8]
          cb (ffi/callback arena (fn [a b c] (reset! seen [a b c]) 0) sig :long)]
      ((ffi/cfn cb sig :long) 4294967295 65535 255)
      (is (= [4294967295 65535 255] @seen)))))

(deftest narrow-callback-arguments-on-the-stack-test
  (when-not (System/getProperty "babashka.version")
    (with-open [arena (ffi/confined-arena)]
      (let [seen (atom nil)
            sig (into (vec (repeat 8 :long)) [:int8 :int16])
            cb (ffi/callback arena (fn [& xs] (reset! seen (vec (drop 8 xs))) (apply + xs)) sig :long)]
        (is (= 29 (apply (ffi/cfn cb sig :long) (concat (range 1 9) [-3 -4]))))
        (is (= [-3 -4] @seen))))))

(deftest jvm-return-conversion-test
  (when-not (System/getProperty "babashka.version")
    (with-open [arena (ffi/confined-arena)]
      (doseq [[t cases]
              [[:int [[0 0] [2147483647 2147483647] [2147483648 -2147483648] [4294967295 -1]]]
               [:int32 [[4294967295 -1]]]
               [:uint [[-1 4294967295] [4294967296 0]]]
               [:uint32 [[-1 4294967295]]]
               [:int16 [[32768 -32768] [65535 -1]]]
               [:uint16 [[-1 65535] [65536 0]]]
               [:int8 [[128 -128] [255 -1]]]
               [:byte [[255 -1]]]
               [:char [[255 -1]]]
               [:uint8 [[-1 255] [256 0]]]
               [:long [[Long/MIN_VALUE Long/MIN_VALUE] [Long/MAX_VALUE Long/MAX_VALUE]]]
               [:ulong [[-1 -1]]]
               [:int64 [[Long/MIN_VALUE Long/MIN_VALUE]]]
               [:uint64 [[-1 -1]]]
               [:size_t [[4294967296 4294967296]]]
               [:ssize_t [[-1 -1]]]]]
        (let [cb (ffi/callback arena identity [:long] t)
              call (ffi/cfn cb [:long] t)]
          (doseq [[input expected] cases]
            (is (= expected (call input)) (str t " " input)))))
      (doseq [t [:double :float]]
        (let [cb (ffi/callback arena identity [t] t)
              call (ffi/cfn cb [t] t)]
          (doseq [value [0.0 -0.0 1.25 Double/POSITIVE_INFINITY Double/NEGATIVE_INFINITY]]
            (is (= (Double/doubleToRawLongBits value)
                   (Double/doubleToRawLongBits (double (call value)))) (str t " " value)))
          (is (Double/isNaN (double (call Double/NaN)))))))
    (with-open [arena (ffi/confined-arena)]
      (let [cb (ffi/callback arena identity [:bool] :bool)
            call (ffi/cfn cb [:bool] :bool)]
        (is (true? (call true)))
        (is (false? (call false)))))))

(deftest binding-diagnostics-test
  ;; JVM only: in babashka the built-in namespace can be older than this
  ;; checkout
  (when-not (System/getProperty "babashka.version")
  (let [c-abs (ffi/cfn "abs" [:int] :int)]
    (testing "a call with the wrong number of arguments names the symbol"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"babashka.ffi: abs expects 1 args, got 2"
                            (c-abs 1 2)))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"babashka.ffi: abs expects 1 args, got 0"
                            (c-abs)))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"expects 1 args, got 3"
                            (apply c-abs [1 2 3]))))
    (testing "a binding prints as its signature"
      (is (= "abs [:int] -> :int" (str c-abs))))
    (testing "a binding is a fn and keeps its meta through vary-meta"
      (is (fn? c-abs))
      (is (= 5 (c-abs -5)))
      (is (= (:babashka.ffi/backend (meta c-abs))
             (:babashka.ffi/backend (meta (vary-meta c-abs assoc :x 1)))))
      (is (= 5 ((vary-meta c-abs assoc :x 1) -5)))))))

(deftest c-locale-test
  (if-not @default-lookup?
    (println "C locale skipped: this build has no default lookup")
    (let [os (System/getProperty "os.name")
          windows? (str/starts-with? os "Windows")
          _ (when windows? (ffi/load-library "ucrtbase.dll"))
          lc-numeric (if (re-find #"(?i)linux" os) 1 4)
          query (ffi/cfn "setlocale" [:int :pointer] :pointer)
          setlocale (ffi/cfn "setlocale" [:int :string] :pointer)
          strtod (ffi/cfn "strtod" [:string :pointer] :double)
          current #(ffi/ptr->string (query lc-numeric ffi/null))]
      (if windows?
        (testing "LC_NUMERIC is \"C\" on Windows and strtod reads \"0.95\" as 0.95"
          (is (= "C" (current)))
          (is (= 0.95 (strtod "0.95" ffi/null))))
        (let [env (some #(not-empty (System/getenv %)) ["LC_ALL" "LC_NUMERIC" "LANG"])
              original (current)]
          (testing "LC_NUMERIC equals LC_ALL, LC_NUMERIC or LANG from the environment"
            (is (= (or env "C") original)))
          (if (ffi/null? (setlocale lc-numeric "de_DE.UTF-8"))
            (println "decimal comma skipped: de_DE.UTF-8 is not installed")
            (try
              (testing "strtod reads \"0.95\" as 0.0 in de_DE.UTF-8"
                (is (= 0.0 (strtod "0.95" ffi/null))))
              (testing "setlocale LC_NUMERIC \"C\" makes strtod read \"0.95\" as 0.95"
                (setlocale lc-numeric "C")
                (is (= 0.95 (strtod "0.95" ffi/null))))
              (finally
                (setlocale lc-numeric original)))))))))

(defn- elf-file [phdr-types]
  (let [phnum (count phdr-types)
        buf (doto (java.nio.ByteBuffer/allocate (+ 64 (* 56 phnum)))
              (.order java.nio.ByteOrder/LITTLE_ENDIAN)
              (.putInt 0 0x464c457f)
              (.put 4 (byte 2))
              (.put 5 (byte 1))
              (.putLong 0x20 64)
              (.putShort 0x36 (short 56))
              (.putShort 0x38 (short phnum)))
        f (fs/create-temp-file {:prefix "elf"})]
    (doseq [[i t] (map-indexed vector phdr-types)]
      (.putInt buf (int (+ 64 (* 56 i))) (int t)))
    (fs/write-bytes f (.array buf))
    (str f)))

(deftest static-elf-test
  (when-not (System/getProperty "babashka.version")
    (let [static-elf? @(resolve 'babashka.ffi/static-elf?)]
      (testing "an ELF file with PT_LOAD and no PT_INTERP is static"
        (is (true? (static-elf? (elf-file [1 1])))))
      (testing "an ELF file with PT_INTERP is not static"
        (is (false? (static-elf? (elf-file [6 3 1])))))
      (testing "a file that is not ELF is not static"
        (let [f (fs/create-temp-file)]
          (fs/write-bytes f (byte-array 100))
          (is (false? (static-elf? (str f))))))
      (testing "a missing file is not static"
        (is (false? (static-elf? "/nonexistent/exe"))))
      (when (fs/exists? "/proc/self/exe")
        (testing "the running JVM is not static"
          (is (false? (static-elf? "/proc/self/exe"))))))))

;; -- a library value that changes ---------------------------------------------

(def version-libs
  "The library maps of version_lib.c with VERSION 1 and 2, or a string with
  the cause of a skip."
  (delay
    (let [windows? (str/starts-with? (System/getProperty "os.name") "Windows")
          mac? (str/starts-with? (System/getProperty "os.name") "Mac")
          src (fs/path "test-resources" "version_lib.c")]
      (if-not (fs/exists? src)
        (str "the fixture source is not under " (fs/absolutize src))
        (try
          (fs/create-dirs "target")
          (mapv (fn [version]
                  (let [out (fs/path "target" (str "libversion-" version
                                                   (cond windows? ".dll" mac? ".dylib" :else ".so")))]
                    (fs/delete-if-exists out)
                    (if windows?
                      (p/check (p/sh "cl" "/nologo" "/LD" (str "/DVERSION=" version) (str src)
                                     (str "/Fe:" out) (str "/Fo:" out ".obj")))
                      (p/check (p/sh "cc" "-shared" "-fPIC" (str "-DVERSION=" version)
                                     "-o" (str out) (str src))))
                    (ffi/load-library (str (fs/absolutize out)))))
                [1 2])
          (catch Exception e (str "the fixture did not compile: " (ex-message e))))))))

(def library-var nil)

(defn- error-message [f]
  (try (f) nil (catch Exception e (ex-message e))))

(deftest library-reference-test
  (if (string? @version-libs)
    (println "library reference skipped:" @version-libs)
    (let [[lib1 lib2] @version-libs
          lib (atom lib1)
          version (ffi/cfn lib "lib_version" [] :int)
          swap (ffi/cfn lib "lib_swap" [p2] p2)]
      (testing "every kind of binding calls the library in the atom"
        (let [length (ffi/cfn lib "lib_strlen" [:string] :int)
              sum (ffi/cfn lib "lib_sum" [:int :&] :int)
              sum-2 (ffi/cfn lib "lib_sum" [:int :& :int :int] :int)
              call-all (fn [] [(version) (length "abc") (swap {:x 1 :y 5}) (sum 2 3 4) (sum-2 2 3 4)])]
          (reset! lib lib1)
          (is (= [1 103 {:x 5 :y 1} 107 107] (call-all)))
          (reset! lib lib2)
          (is (= [2 203 {:x 5 :y 2} 207 207] (call-all)))))
      (testing "a var as :library follows the root value"
        (alter-var-root #'library-var (constantly lib1))
        (let [f (ffi/cfn #'library-var "lib_version" [] :int)]
          (is (= 1 (f)))
          (alter-var-root #'library-var (constantly lib2))
          (is (= 2 (f)))))
      (testing "a map, delay, function or pointer keeps the first library"
        (reset! lib lib1)
        (let [fs (mapv #(ffi/cfn % "lib_version" [] :int) [@lib (delay @lib) (fn [] @lib)])
              fs (conj fs (ffi/cfn (ffi/find-symbol @lib "lib_version") [] :int))]
          (is (= [1 1 1 1] (mapv #(%) fs)))
          (reset! lib lib2)
          (is (= [1 1 1 1] (mapv #(%) fs)))))
      (testing "a volatile as :library keeps the first library"
        (let [current (volatile! lib1)
              f (ffi/cfn current "lib_version" [] :int)]
          (is (= 1 (f)))
          (vreset! current lib2)
          (is (= 1 (f)))))
      (when-not (System/getProperty "babashka.version")
        (testing "a custom IDeref as :library is read once and keeps the first library"
          (doseq [[sym argtypes rettype args expected] [["lib_version" [] :int [] 1]
                                                        ["lib_swap" [p2] p2 [{:x 1 :y 5}] {:x 5 :y 1}]]]
            (let [reads (atom 0)
                  current (atom lib1)
                  custom (reify clojure.lang.IDeref
                           (deref [_] (swap! reads inc) (into {} @current)))
                  f (ffi/cfn custom sym argtypes rettype)]
              (is (= expected (apply f args)))
              (reset! current lib2)
              (is (= expected (apply f args)))
              (is (= 1 @reads))))))
      (testing "a missing symbol or library throws, and the next library works"
        (reset! lib (dissoc lib1 :lookup))
        (is (re-find #":library must be" (error-message version)))
        (is (re-find #":library must be" (error-message #(swap {:x 1 :y 5}))))
        (reset! lib nil)
        (is (re-find #":library must be" (error-message version)))
        (reset! lib lib1)
        (is (= [1 {:x 5 :y 1}] [(version) (swap {:x 1 :y 5})])))
      (testing "metadata, printing and arity errors match a binding with a library map"
        (doseq [[f sym argtypes rettype] [[version "lib_version" [] :int] [swap "lib_swap" [p2] p2]]
                :let [g (ffi/cfn lib1 sym argtypes rettype)]]
          (is (= [(meta g) (str g) (error-message #(g 1 2))]
                 [(meta f) (str f) (error-message #(f 1 2))]))
          (is (= {:probe true} (meta (with-meta f {:probe true}))))))
      (testing "a call that is running finishes in the old library"
        (reset! lib lib1)
        (with-open [arena (ffi/confined-arena)]
          (let [apply-fn (ffi/cfn lib "lib_apply" [:pointer :int] :int)
                cb (ffi/callback arena (fn [x] (reset! lib lib2) (+ x (* 10 (version)))) [:int] :int)]
            (is (= [(+ 5 20 1) 2] [(apply-fn cb 5) (version)])))))
      (testing "a thread that sees a new library calls the new library"
        (reset! lib lib1)
        (let [generation (atom 0)
              stop (atom false)
              threads (mapv (fn [_]
                              (future
                                (loop [wrong 0]
                                  (if @stop
                                    wrong
                                    (let [before @generation
                                          v (version)
                                          y (:y (swap {:x 1 :y 5}))
                                          expected (inc (mod (quot before 2) 2))]
                                      (recur (if (and (even? before)
                                                      (= before @generation)
                                                      (not= [expected expected] [v y]))
                                               (inc wrong)
                                               wrong)))))))
                            (range 4))]
          (dotimes [i 300]
            (swap! generation inc)
            (reset! lib (if (even? i) lib2 lib1))
            (swap! generation inc)
            (Thread/sleep 0 200000))
          (reset! stop true)
          (is (= [0 0 0 0] (mapv deref threads))))))))
