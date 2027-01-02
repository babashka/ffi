(ns babashka.ffi-test
  "The Node.js host of babashka.ffi, run with nbb on Node.js 26.1 or newer:
  `bb test:node`. The cases follow test/babashka/ffi_test.clj, without the
  struct-by-value, variadic and function-pointer cases that node:ffi does
  not support."
  (:require [babashka.ffi :as ffi]
            [cljs.test :as t :refer [deftest is testing]]))

(ffi/defcfn strlen "strlen" [:string] :long)

(def windows? (= "win32" js/process.platform))

;; squint compiles a keyword to a string and a symbol with it, so a symbol
;; carries no metadata there and defcfn-form cannot name a var.
(def squint? (string? :probe))

(def point [:struct [[:x :int] [:y :int]]])

(deftest call-test
  (testing "a C call through the default lookup"
    (is (= 5 (strlen "hello")))
    (is (= :node (:babashka.ffi/backend (meta strlen)))))
  (testing "integer arguments coerce negative zero and fractions"
    (let [abs (ffi/cfn "abs" [:int] :int)]
      (is (= [0 5 2] [(abs (- 0)) (abs -5) (abs -2.7)]))))
  (testing "a 64-bit value is a number when it is a safe integer, else a bigint"
    (let [llabs (ffi/cfn "llabs" [:int64] :int64)]
      (is (= 5 (llabs -5)))
      (is (= 5 (llabs (js/BigInt -5))))
      (is (= (js/BigInt "9007199254740993") (llabs (js/BigInt "-9007199254740993"))))))
  (testing "a :bool return is the low byte, the rest of the register is not part of a C bool"
    (is (= [false false true true]
           (mapv (ffi/cfn "toupper" [:int] :bool) [0 1024 1025 1]))))
  (testing "a predicate that returns an int is declared :int"
    (is (= [true false]
           (mapv (comp not zero? (ffi/cfn "isalpha" [:int] :int)) [97 49]))))
  (testing ":double, :float and :string returns"
    (is (= 3 ((ffi/cfn "sqrt" [:double] :double) 9)))
    (is (= 3 ((ffi/cfn "sqrtf" [:float] :float) 9)))
    (is (string? ((ffi/cfn "getenv" [:string] :string) "PATH")))
    (is (nil? ((ffi/cfn "getenv" [:string] :string) "BABASHKA_FFI_NOT_SET"))))
  (testing "the arity is checked, and the message names the symbol"
    #_{:clj-kondo/ignore [:invalid-arity]}
    (is (thrown-with-msg? js/Error #"strlen expects 1 args, got more than 1" (strlen "a" "b")))
    #_{:clj-kondo/ignore [:invalid-arity]}
    (is (thrown-with-msg? js/Error #"strlen expects 1 args, got 0" (strlen)))
    (let [memcmp (ffi/cfn "memcmp" [:pointer :pointer :size_t :int :int] :int)]
      (is (thrown-with-msg? js/Error #"memcmp expects 5 args, got 2" (memcmp nil nil)))))
  (testing "an unknown symbol is an error on the first call"
    (let [f (ffi/cfn "babashka_ffi_no_such_symbol" [] :int)]
      (is (thrown-with-msg? js/Error #"symbol not found" (f)))))
  (testing "find-symbol"
    (is (ffi/pointer? (ffi/find-symbol "strlen")))
    (is (nil? (ffi/find-symbol "babashka_ffi_no_such_symbol")))))

(deftest unsupported-test
  (testing "unsupported signatures throw when the binding is created"
    (is (thrown-with-msg? js/Error #"does not pass a struct by value"
                          (ffi/cfn "div" [:int :int] [:struct [[:quot :int] [:rem :int]]])))
    (is (thrown-with-msg? js/Error #"does not pass a struct by value"
                          (ffi/callback (ffi/global-arena) identity [[:struct [[:x :int]]]] :void)))
    (is (thrown-with-msg? js/Error #"does not make variadic calls"
                          (ffi/cfn "printf" [:string :&] :int)))
    (is (thrown-with-msg? js/Error #"cannot call a function pointer"
                          (ffi/cfn (ffi/find-symbol "strlen") [:string] :long)))))

(deftest memory-test
  (testing "an arena allocation roundtrip"
    (ffi/with-open [arena (ffi/confined-arena)]
      (let [p (ffi/alloc arena :int64)]
        (ffi/write p :int64 42)
        (is (= 42 (ffi/read p :int64))))))
  (testing "the byte offset is the last argument"
    (ffi/with-open [arena (ffi/confined-arena)]
      (let [p (ffi/alloc arena 16)]
        (ffi/write p :int 7 4)
        (is (= 0 (ffi/read p :int)))
        (is (= 7 (ffi/read p :int 4))))))
  (testing "every scalar type round trips, with C's wrapping"
    (ffi/with-open [arena (ffi/confined-arena)]
      (let [p (ffi/alloc arena 8)
            rt (fn [t v] (ffi/write p t v) (ffi/read p t))]
        (is (= [-1 0xFFFFFFFF] [(rt :int 0xFFFFFFFF) (rt :uint -1)]))
        (is (= [-1 0xFFFF] [(rt :int16 0xFFFF) (rt :uint16 -1)]))
        (is (= [-1 0xFF 44] [(rt :int8 0xFF) (rt :uint8 -1) (rt :char 300)]))
        (is (= [true false] [(rt :bool 1) (rt :bool nil)]))
        (is (= [1.5 1.5] [(rt :double 1.5) (rt :float 1.5)]))
        (is (= -1 (rt :long -1)))
        (is (= (js/BigInt "18446744073709551615") (rt :ulong -1)))
        (is (= (ffi/address p) (ffi/address (rt :pointer p))))
        (is (ffi/null? (rt :pointer nil))))))
  (testing "an access is checked against the size"
    (ffi/with-open [arena (ffi/confined-arena)]
      (let [p (ffi/alloc arena 4)]
        (is (thrown-with-msg? js/Error #"out of bounds" (ffi/read p :int 1)))
        (is (thrown-with-msg? js/Error #"out of bounds" (ffi/write p :long 1)))
        (is (thrown-with-msg? js/Error #"reinterpret" (ffi/read (ffi/segment (ffi/address p)) :int))))))
  (testing "a closed arena invalidates its pointers"
    (let [arena (ffi/confined-arena)
          p (ffi/alloc arena :int)]
      (.close arena)
      (is (not (ffi/pointer? p)))
      (is (thrown-with-msg? js/Error #"closed arena" (ffi/read p :int)))
      (is (thrown-with-msg? js/Error #"arena is closed" (ffi/alloc arena :int)))
      (is (thrown-with-msg? js/Error #"already closed" (.close arena)))))
  (testing "the automatic and global arenas do not close"
    (is (thrown-with-msg? js/Error #"cannot close" (.close (ffi/auto-arena))))
    (is (thrown-with-msg? js/Error #"cannot close" (.close (ffi/global-arena)))))
  (testing "an alignment is honored"
    (ffi/with-open [arena (ffi/confined-arena)]
      (is (every? (fn [_] (zero? (mod (ffi/address (ffi/alloc arena 3 64)) 64))) (range 8)))))
  (testing "reinterpret with an arena calls the cleanup at close"
    (let [arena (ffi/confined-arena)
          freed (atom nil)]
      (ffi/with-open [owner (ffi/confined-arena)]
        (let [view (ffi/reinterpret (ffi/alloc owner 8) 4 arena #(reset! freed (ffi/size %)))]
          (is (= 4 (ffi/size view)))
          (.close arena)
          (is (= 4 @freed))
          (is (thrown-with-msg? js/Error #"closed arena" (ffi/read view :int)))))))
  (testing "the arena is required"
    (is (thrown-with-msg? js/Error #"takes an arena first" (ffi/alloc 8 8)))))

(deftest layout-test
  (testing "sizeof and alignof resolve a layout"
    (is (= 8 (ffi/sizeof point)))
    (is (= 4 (ffi/alignof point)))
    (is (= 16 (ffi/sizeof [:struct [[:c :char] [:d :double]]]))))
  (testing "alloc and slice take a layout where they take a size"
    (ffi/with-open [arena (ffi/confined-arena)]
      (let [arr (ffi/alloc arena [:struct [[:lo point] [:hi point]]])]
        (is (= 16 (ffi/size arr)))
        (is (= 8 (ffi/size (ffi/slice arr 8 point))))
        (is (= 12 (ffi/size (ffi/slice arr 4))))
        (is (thrown-with-msg? js/Error #"out of bounds" (ffi/slice arr 12 point))))))
  (testing "a string allocated in an arena reads back"
    (ffi/with-open [arena (ffi/confined-arena)]
      (is (= "hello" (ffi/ptr->string (ffi/string->ptr arena "hello"))))
      (let [s (str "h" (js/String.fromCharCode 0xe9) "llo " (js/String.fromCharCode 0x2713))]
        (is (= s (ffi/ptr->string (ffi/string->ptr arena s))))))))

(deftest write-string-test
  (ffi/with-open [arena (ffi/confined-arena)]
    (testing "write-string writes the bytes and a NUL byte"
      (let [p (ffi/alloc arena 16)]
        (ffi/write p :char 120 6)
        (ffi/write-string p "hello")
        (is (= "hello" (ffi/ptr->string p)))
        (is (zero? (ffi/read p :char 5)))))
    (testing "write-string writes at a byte offset"
      (let [p (ffi/alloc arena 16)]
        (ffi/write-string p "abc" 8)
        (is (= "abc" (ffi/ptr->string (ffi/slice p 8))))))
    (testing "write-string encodes UTF-8"
      (let [s (str "h" (js/String.fromCharCode 0xe9) "llo " (js/String.fromCharCode 0x2713))
            n (js/Buffer.byteLength s "utf8")
            p (ffi/alloc arena (inc n))]
        (ffi/write-string p s)
        (is (= s (ffi/ptr->string p)))))
    (testing "write-string rejects a write past the pointer size"
      (let [p (ffi/alloc arena 5)]
        (is (thrown-with-msg? js/Error #"out of bounds" (ffi/write-string p "hello")))
        (testing "and leaves the memory unchanged"
          (is (zero? (ffi/read p :char 0))))))
    (testing "write-string rejects a zero-size pointer"
      (is (thrown-with-msg? js/Error #"size 0"
                            (ffi/write-string (ffi/segment (ffi/address (ffi/alloc arena 8))) "x"))))))

(deftest struct-access-test
  (let [rect [:struct [[:lo point] [:hi point]]]]
    (testing "a struct reads back as a map and writes from one"
      (ffi/with-open [arena (ffi/confined-arena)]
        (let [p (ffi/alloc arena point)]
          (ffi/write p point {:x 3 :y 4})
          (is (= {:x 3 :y 4} (ffi/read p point))))))
    (testing "nested layouts round trip"
      (ffi/with-open [arena (ffi/confined-arena)]
        (let [r (ffi/alloc arena rect)
              v {:lo {:x 1 :y 2} :hi {:x 3 :y 4}}]
          (ffi/write r rect v)
          (is (= v (ffi/read r rect))))))
    (testing "an offset addresses one element of an array of structs"
      (ffi/with-open [arena (ffi/confined-arena)]
        (let [arr (ffi/alloc arena 24)]
          (dotimes [i 3]
            (ffi/write arr point {:x i :y (* 2 i)} (* i 8)))
          (is (= [{:x 0 :y 0} {:x 1 :y 2} {:x 2 :y 4}]
                 (mapv #(ffi/read arr point (* % 8)) (range 3)))))))
    (testing "a :string field takes a pointer the caller owns"
      (ffi/with-open [arena (ffi/confined-arena)]
        (let [named [:struct [[:id :int] [:name :string]]]
              p (ffi/alloc arena named)]
          (ffi/write p named {:id 7 :name (ffi/string->ptr arena "seven")})
          (is (= {:id 7 :name "seven"} (ffi/read p named))))))
    (testing "a string field rejects a string value and suggests string->ptr"
      (ffi/with-open [arena (ffi/confined-arena)]
        (is (thrown-with-msg?
             js/Error #"string->ptr arena"
             (ffi/write (ffi/alloc arena 16) [:struct [[:s :string]]] {:s "x"})))))
    (testing "an invalid struct value reports the field"
      (ffi/with-open [arena (ffi/confined-arena)]
        (is (thrown-with-msg?
             js/Error #"misses field [:\"]?y\"?"
             (ffi/write (ffi/alloc arena point) point {:x 1})))))
    (testing "C fills a struct through a pointer, and the layout reads it"
      (if windows?
        (println "gettimeofday skipped: not in the Windows C runtime")
        (ffi/with-open [arena (ffi/confined-arena)]
          (let [tv [:struct [[:sec :long] [:usec :long]]]
                p (ffi/alloc arena tv)]
            (is (zero? ((ffi/cfn "gettimeofday" [:pointer :pointer] :int) p nil)))
            (is (< 1700000000 (:sec (ffi/read p tv))))))))))

(deftest alloc-from-test
  (let [opts [:struct [[:id :int]
                       [:size point]
                       [:pad :float]
                       [:v [:array :int 4]]
                       [:u [:union [[:i :int] [:d :double]]]]
                       [:name :string]]]
        zero {:id 0 :size {:x 0 :y 0} :pad 0 :v [0 0 0 0] :name nil}
        read-opts #(dissoc (ffi/read % opts) :u)]
    (ffi/with-open [arena (ffi/confined-arena)]
      (testing "an init map writes its fields and leaves the others zero"
        (is (= (assoc zero :pad 32) (read-opts (ffi/alloc-from arena opts {:pad 32.0})))))
      (testing "a nested init map leaves its missing fields zero"
        (is (= (assoc zero :size {:x 0 :y 5})
               (read-opts (ffi/alloc-from arena opts {:size {:y 5}})))))
      (testing "a short init vector leaves the trailing elements zero"
        (is (= [1 2 0 0] (ffi/read (ffi/alloc-from arena [:array :int 4] [1 2]) [:array :int 4]))))
      (testing "a one-element init vector is written once"
        (is (= [1 0 0 0] (ffi/read (ffi/alloc-from arena [:array :int 4] [1]) [:array :int 4]))))
      (testing "an init map in an array of structs leaves its missing fields zero"
        (is (= [{:x 0 :y 1} {:x 0 :y 0}]
               (ffi/read (ffi/alloc-from arena [:array point 2] [{:y 1}]) [:array point 2]))))
      (testing "an init map for an array is rejected"
        (is (thrown-with-msg? js/Error #"array value needs at most 4 elements"
                              (ffi/alloc-from arena [:array :int 4] {2 1}))))
      (testing "an array layout without a count has the length of the init value"
        (doseq [init [[1 2 3] (list 1 2 3) #js [1 2 3] (js/Int32Array. #js [1 2 3])]]
          (let [p (ffi/alloc-from arena [:array :int] init)]
            (is (= 12 (ffi/size p)))
            (is (= [1 2 3] (ffi/read p [:array :int 3]))))))
      (testing "an empty init value for an array layout without a count returns a pointer of size 0"
        (doseq [init [[] (js/Int32Array. 0)]]
          (let [p (ffi/alloc-from arena [:array :int] init)]
            (is (zero? (ffi/size p)))
            (is (not (ffi/null? p))))))
      (testing "an array layout without a count rejects nil, a number and a map"
        (doseq [init [nil 3 {0 1}]]
          (is (thrown-with-msg? js/Error #"needs a sequential value or an array"
                                (ffi/alloc-from arena [:array :int] init)))))
      (testing "an array layout with count 0 is rejected"
        (is (thrown-with-msg? js/Error #"needs a positive element count"
                              (ffi/alloc-from arena [:array :int 0] []))))
      (testing "a struct field, an array element, alloc and write reject an array layout without a count"
        (doseq [f [#(ffi/alloc-from arena [:struct [[:v [:array :int]]]] {:v [1]})
                   #(ffi/alloc-from arena [:array [:array :int]] [[1]])
                   #(ffi/alloc arena [:array :int])
                   #(ffi/write (ffi/alloc arena 16) [:array :int] [1])]]
          (is (thrown-with-msg? js/Error #"an array layout is \[:array elem n\]" (f)))))
      (testing "a typed array of the element type is copied"
        (is (= [1 -2 3 0] (ffi/read (ffi/alloc-from arena [:array :int 4] (js/Int32Array. #js [1 -2 3])) [:array :int 4])))
        (is (= [1.5 0] (ffi/read (ffi/alloc-from arena [:array :double 2] (js/Float64Array. #js [1.5])) [:array :double 2])))
        (is (= [7 0] (ffi/read (ffi/alloc-from arena [:array :long 2] (js/BigInt64Array. #js [(js/BigInt 7)])) [:array :long 2]))))
      (testing "an Int32Array for :uint writes the same bytes as a vector"
        (is (= [4294967295 1]
               (ffi/read (ffi/alloc-from arena [:array :uint 2] (js/Int32Array. #js [-1 1])) [:array :uint 2])
               (ffi/read (ffi/alloc-from arena [:array :uint 2] [-1 1]) [:array :uint 2]))))
      (testing "an Int32Array in a struct field is written at the offset of the field"
        (is (= (assoc zero :v [1 2 3 0])
               (read-opts (ffi/alloc-from arena opts {:v (js/Int32Array. #js [1 2 3])})))))
      (testing "a typed array longer than the layout is rejected"
        (is (thrown-with-msg? js/Error #"array value needs at most 2 elements, got 3"
                              (ffi/alloc-from arena [:array :int 2] (js/Int32Array. 3)))))
      (testing "an init vector longer than the array is rejected"
        (is (thrown-with-msg? js/Error #"array value needs at most 4 elements, got 5"
                              (ffi/alloc-from arena [:array :int 4] [1 2 3 4 5]))))
      (testing "an init map with an unknown field is rejected, and squint prints the keyword :nope as a string"
        (is (thrown-with-msg? js/Error #"unknown field (:nope|\"nope\")"
                              (ffi/alloc-from arena opts {:nope 1}))))
      (testing "a union init pair writes the named member"
        (is (= 2.5 (ffi/read (ffi/alloc-from arena opts {:u [:d 2.5]}) (ffi/place opts [:u :d])))))
      (testing "a string for a :string field is copied into the arena"
        (is (= "box" (:name (read-opts (ffi/alloc-from arena opts {:name "box"}))))))
      (testing "a type keyword :int takes a scalar init value"
        (is (= 42 (ffi/read (ffi/alloc-from arena :int 42) :int))))
      (testing "a type keyword :pointer takes a pointer"
        (let [p (ffi/alloc arena :int)]
          (is (= (ffi/address p)
                 (ffi/address (ffi/read (ffi/alloc-from arena :pointer p) :pointer))))))
      (testing "a type keyword :string copies the string into the arena"
        (is (= "hi" (ffi/ptr->string (ffi/read (ffi/alloc-from arena :string "hi") :pointer)))))
      (testing "an integer byte count is rejected"
        (is (thrown-with-msg? js/Error #"alloc-from takes a type keyword or a layout, got 16"
                              (ffi/alloc-from arena 16 1))))
      (testing "alloc rejects an init map in place of the alignment"
        (is (thrown-with-msg? js/Error #"alloc takes a power of two as alignment, got"
                              #_{:clj-kondo/ignore [:type-mismatch]} (ffi/alloc arena opts {:pad 32.0}))))
      (testing "alloc takes an integer alignment for an array layout"
        (is (zero? (mod (ffi/address (ffi/alloc arena [:array :int 4] 8)) 8)))))))

(defn- sizeless [arena s]
  (ffi/segment (ffi/address (ffi/string->ptr arena s))))

(deftest ptr->string-test
  (ffi/with-open [arena (ffi/confined-arena)]
    (testing "a pointer with no size reads to the NUL"
      (let [p (sizeless arena "hello")]
        (is (zero? (ffi/size p)))
        (is (= "hello" (ffi/ptr->string p)))))
    (testing "a limit stops the read"
      (let [p (sizeless arena "hello")]
        (is (= "hello" (ffi/ptr->string p 64)))
        (is (= "hello" (ffi/ptr->string p 6)))))
    (testing "a string without NUL within the limit throws"
      (is (thrown-with-msg? js/Error #"no NUL byte in the first 3 bytes"
                            (ffi/ptr->string (sizeless arena "hello") 3))))
    (testing "a limit narrows but never widens an existing bound"
      (let [p (ffi/alloc arena 8)]
        (dotimes [i 8] (ffi/write p :int8 65 i))
        (is (thrown-with-msg? js/Error #"no NUL byte in the first 8 bytes"
                              (ffi/ptr->string p 64)))
        (is (thrown-with-msg? js/Error #"no NUL byte in the first 8 bytes"
                              (ffi/ptr->string p)))))
    (testing "NULL is nil, with and without a limit"
      (is (nil? (ffi/ptr->string ffi/null)))
      (is (nil? (ffi/ptr->string ffi/null 8))))))

(defn- sort-ints [make-callback xs]
  (let [qsort (ffi/cfn "qsort" [:pointer :size_t :size_t :pointer] :void)
        n (count xs)]
    (ffi/with-open [arena (ffi/confined-arena)]
      (let [p (ffi/alloc arena (* 4 n))]
        (dotimes [i n] (ffi/write p :int (nth xs i) (* 4 i)))
        (qsort p n 4 (make-callback))
        (mapv #(ffi/read p :int (* 4 %)) (range n))))))

(defn- compare-ints [a b]
  (- (ffi/read (ffi/reinterpret a 4) :int)
     (ffi/read (ffi/reinterpret b 4) :int)))

(deftest callback-test
  (let [xs [5 3 9 1 7 2]
        sorted [1 2 3 5 7 9]]
    (testing "every arena kind owns a callback"
      (ffi/with-open [a (ffi/confined-arena)]
        (is (= sorted (sort-ints #(ffi/callback a compare-ints [:pointer :pointer] :int) xs))))
      (ffi/with-open [a (ffi/shared-arena)]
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
        (is (thrown? js/Error (sort-ints (constantly cb) xs)))))
    (testing "a callback receives the declared types and returns through the coercion"
      (ffi/with-open [a (ffi/confined-arena)]
        (let [seen (atom nil)
              cb (ffi/callback a (fn [k e] (reset! seen [(ffi/pointer? k) (ffi/size e)]) 0.4)
                               [:pointer :pointer] :int)
              bsearch (ffi/cfn "bsearch" [:pointer :pointer :size_t :size_t :pointer] :pointer)
              arr (ffi/alloc a 8)
              hit (bsearch arr arr 2 4 cb)]
          (is (= [true 0] @seen))
          (is (ffi/pointer? hit))
          (is (not (ffi/null? hit))))))
    (testing ":string is not a callback type"
      (is (thrown-with-msg? js/Error #"not [:\"]?string\"?"
                            (ffi/callback (ffi/global-arena) identity [:string] :void))))))

(def p2 [:struct [[:x :int] [:y :int]]])
(def bone [:struct [[:name [:array :char 32]] [:parent :int]]])
(def spine
  (vec (concat (map #(.charCodeAt % 0) "spine") (repeat 27 0))))

(deftest array-layout-element-error-test
  (testing "an element error names the index of the element"
    (ffi/with-open [arena (ffi/confined-arena)]
      (let [p (ffi/alloc arena 16)]
        (is (thrown-with-msg? js/Error #"at \[1\], a [:\"]?int\"? field cannot take \"two\""
                              (ffi/write p [:array :int 2] [1 "two"])))
        (is (thrown-with-msg? js/Error #"at \[1 [:\"]?x\"?\], a [:\"]?int\"? field cannot take \"two\""
                              (ffi/write p [:array p2 2] [{:x 1 :y 2} {:x "two" :y 4}])))
        (is (thrown-with-msg? js/Error #"at \[1 0\], a [:\"]?int\"? field cannot take \"two\""
                              (ffi/write p [:array [:array :int 2] 2] [[1 2] ["two" 4]])))))))

(deftest array-layout-elements-test
  (testing "an array of 300 structs holds each element"
    (ffi/with-open [arena (ffi/confined-arena)]
      (let [t [:array p2 300]
            pts (mapv (fn [i] {:x i :y (- i)}) (range 300))
            rev (vec (reverse pts))
            p (ffi/alloc-from arena [:array p2] pts)]
        (is (= pts (ffi/read p t)))
        (ffi/write p t rev)
        (is (= rev (ffi/read p t))))))
  (testing "an array of arrays holds each row"
    (ffi/with-open [arena (ffi/confined-arena)]
      (let [t [:array [:array :int 4] 3]
            rows [[1 2 3 4] [5 6 7 8] [9 10 11 12]]
            p (ffi/alloc-from arena t [[1 2] [5]])]
        (is (= 48 (ffi/sizeof t)))
        (is (= 4 (ffi/alignof t)))
        (is (= [[1 2 0 0] [5 0 0 0] [0 0 0 0]] (ffi/read p t)))
        (ffi/write p t rows)
        (is (= rows (ffi/read p t)))
        (is (= [9 10 11 12] (ffi/read p [:array :int 4] 32))))))
  (testing "nil and a pointer are valid :long elements"
    (ffi/with-open [arena (ffi/confined-arena)]
      (let [p (ffi/alloc-from arena [:array :long] [7 7])]
        (ffi/write p [:array :long 2] [nil p])
        (is (= 0 (js/Number (first (ffi/read p [:array :long 2])))))
        (is (= (ffi/address p) (second (ffi/read p [:array :long 2]))))))))

(deftest array-layout-test
  (testing "an array is its elements back to back"
    (is (= 16 (ffi/sizeof [:array :int 4])))
    (is (= 4 (ffi/alignof [:array :int 4])))
    (is (= 36 (ffi/sizeof bone)))
    (is (= 32 (ffi/sizeof [:array [:array :double 2] 2])))
    (is (= 16 (ffi/sizeof [:array p2 2]))))
  (testing "an array reads as a vector and writes from any sequence"
    (ffi/with-open [arena (ffi/confined-arena)]
      (let [p (ffi/alloc arena [:array :int 4])]
        (ffi/write p [:array :int 4] [1 2 3 4])
        (is (= [1 2 3 4] (ffi/read p [:array :int 4])))
        (is (= 3 (ffi/read p :int 8)))
        (ffi/write p [:array :int 4] (js/Int32Array. #js [5 6 7 8]))
        (is (= [5 6 7 8] (ffi/read p [:array :int 4])))
        (is (thrown-with-msg? js/Error #"array value needs 4 elements, got 3"
                              (ffi/write p [:array :int 4] (js/Int32Array. 3))))
        (ffi/write p [:array :uint 2] (js/Int32Array. #js [-1 1]))
        (is (= [4294967295 1] (ffi/read p [:array :uint 2])))
        (ffi/write p [:array :double 2] (js/Float64Array. #js [1.5 2.5]))
        (is (= [1.5 2.5] (ffi/read p [:array :double 2])))
        (ffi/write p [:array :int 4] (list 9 9 9 9))
        (is (= [9 9 9 9] (ffi/read p [:array :int 4]))))))
  (testing "a char array in a struct, and the fixed-width string in it"
    (ffi/with-open [arena (ffi/confined-arena)]
      (let [p (ffi/alloc arena bone)]
        (ffi/write p bone {:name spine :parent 7})
        (is (= {:name spine :parent 7} (ffi/read p bone)))
        (is (= "spine" (ffi/ptr->string (ffi/slice p 0 32) 32))))))
  (testing "arrays nest, and hold structs and pointers"
    (ffi/with-open [arena (ffi/confined-arena)]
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
    (ffi/with-open [arena (ffi/confined-arena)]
      (let [p (ffi/alloc arena [:array :int 4])]
        (is (thrown-with-msg? js/Error #"needs 4 elements, got 3"
                              (ffi/write p [:array :int 4] [1 2 3])))
        (is (thrown-with-msg? js/Error #"needs 4 elements, got 5"
                              (ffi/write p [:array :int 4] [1 2 3 4 5])))
        (is (thrown-with-msg? js/Error #"needs 4 elements, got 42"
                              (ffi/write p [:array :int 4] 42))))))
  (testing "a malformed array layout is an error at resolve time"
    (is (thrown-with-msg? js/Error #"positive element count" (ffi/sizeof [:array :int 0])))
    (is (thrown-with-msg? js/Error #"is \[[:\"]?array\"? elem n\]" (ffi/sizeof [:array :int])))
    (is (thrown-with-msg? js/Error #"[:\"]?void\"? is not an element" (ffi/sizeof [:array :void 2])))
    (ffi/with-open [arena (ffi/confined-arena)]
      (let [p (ffi/alloc arena 16)]
        (doseq [[re t] [[#"is \[[:\"]?array\"? elem n\]" [:array]]
                        [#"positive element count" [:array :int 0]]
                        [#"[:\"]?void\"? is not an element" [:array :void 2]]]]
          (is (thrown-with-msg? js/Error re (ffi/read p t)))
          (is (thrown-with-msg? js/Error re (ffi/write p t [1 2])))
          (is (thrown-with-msg? js/Error re (ffi/alignof t)))))))
  (testing "C passes an array as a pointer, so a bare array is not a signature type"
    (is (thrown-with-msg? js/Error #"C passes an array as a pointer"
                          (ffi/cfn "abs" [[:array :int 4]] :int)))
    (is (thrown-with-msg? js/Error #"C passes an array as a pointer"
                          (ffi/cfn "abs" [:int] [:array :int 4])))))

(deftest bulk-array-test
  (ffi/with-open [arena (ffi/confined-arena)]
    (let [p (ffi/alloc arena 64)]
      (testing "a copy in and out of a typed array, at an offset"
        (ffi/write-array p :int (js/Int32Array. #js [1 2 3 4]))
        (is (= [1 2 3 4] (vec (ffi/read-array p :int 4))))
        (is (instance? js/Int32Array (ffi/read-array p :int 4)))
        (is (= [3 4] (vec (ffi/read-array p :int 2 8))))
        (ffi/write-array p :double (js/Float64Array. #js [1.5 2.5]) 16)
        (is (= [1.5 2.5] (vec (ffi/read-array p :double 2 16)))))
      (testing "the copy agrees with the layout read"
        (is (= (ffi/read p [:array :int 4]) (vec (ffi/read-array p :int 4)))))
      (testing "a copy is a memcpy: the type gives the width, not the sign"
        (ffi/write p :uint 0xFFFFFFFF)
        (is (= -1 (first (ffi/read-array p :uint 1))))
        (is (= 0xFFFFFFFF (ffi/read p :uint))))
      (testing ":pointer copies addresses"
        (let [s (ffi/string->ptr arena "x")]
          (ffi/write p [:array :pointer 1] [s])
          (is (= [(js/BigInt (ffi/address s))] (vec (ffi/read-array p :pointer 1))))))
      (testing "unsupported array types report alternatives"
        (is (thrown-with-msg? js/Error #"use read and write with \[[:\"]?array\"?"
                              (ffi/read-array p [:struct [[:x :int]]] 2)))
        (is (thrown-with-msg? js/Error #"pointers to bytes elsewhere"
                              (ffi/read-array p :string 2)))
        (is (thrown-with-msg? js/Error #"[:\"]?int\"? needs Int32Array, got BigInt64Array"
                              (ffi/write-array p :int (js/BigInt64Array. 2)))))
      (testing "a copy past the end throws instead of reading on"
        (is (thrown? js/Error (ffi/read-array p :int 17)))
        (is (thrown? js/Error (ffi/write-array p :long (js/BigInt64Array. 9)))))
      (testing "byte-buffer shares the bytes"
        (let [b (ffi/byte-buffer p 4)]
          (ffi/write p :int 1)
          (is (= 1 (.readInt32LE b 0)))
          (.writeInt32LE b 9 0)
          (is (= 9 (ffi/read p :int))))))))

(deftest read-into-test
  (ffi/with-open [arena (ffi/confined-arena)]
    (let [p (ffi/alloc arena 32)]
      (ffi/write-array p :int (js/Int32Array. #js [1 2 3 4 5 6 7 8]))
      (testing "read-into! fills the array and returns it"
        (let [arr (js/Int32Array. #js [0 0 0])]
          (is (identical? arr (ffi/read-into! p :int arr)))
          (is (= [1 2 3] (vec arr)))))
      (testing "read-into! reads from a byte offset"
        (is (= [3 4] (vec (ffi/read-into! p :int (js/Int32Array. #js [0 0]) 8)))))
      (testing "read-into! with index 1 and n 2 leaves the other elements"
        (is (= [9 3 4 9] (vec (ffi/read-into! p :int (js/Int32Array. #js [9 9 9 9]) 8 1 2)))))
      (testing "read-into! reads :double from an unaligned address"
        (ffi/write p :double 1.5 4)
        (is (= [0.0 1.5] (vec (ffi/read-into! p :double (js/Float64Array. #js [0 0]) 4 1 1)))))
      (testing "read-into! accepts a zero-size pointer for 0 elements"
        (let [end (ffi/slice p 32)]
          (is (= [] (vec (ffi/read-into! end :byte (js/Int8Array. 0)))))
          (is (= [0] (vec (ffi/read-into! end :byte (js/Int8Array. 1) 0 1 0))))))
      (testing "read-into! rejects a layout"
        (is (thrown-with-msg? js/Error #"read-into! .* use read and write with"
                              (ffi/read-into! p [:struct [[:x :int]]] (js/Int32Array. 2)))))
      (testing "read-into! rejects an array of another type and nil"
        (is (thrown-with-msg? js/Error #"int\"? needs" (ffi/read-into! p :int (js/BigInt64Array. 2))))
        (is (thrown-with-msg? js/Error #"got nil" (ffi/read-into! p :int nil))))
      (testing "read-into! rejects a range outside the memory or the array"
        (let [arr (js/Int32Array. #js [9 9 9 9])]
          (doseq [[offset index n] [[20 0 4] [-4 0 1] [0 1 4] [0 -1 2] [0 5 0] [0 0 -1]]]
            (is (thrown? js/Error (ffi/read-into! p :int arr offset index n))
                (str [offset index n])))
          (is (= [9 9 9 9] (vec arr))))))))

(deftest write-array-range-test
  (ffi/with-open [arena (ffi/confined-arena)]
    (let [p (ffi/alloc arena 16)
          arr (js/Int32Array. #js [1 2 3 4])]
      (testing "write-array with index 1 and n 2 writes those elements at the byte offset"
        (is (nil? (ffi/write-array p :int arr 4 1 2)))
        (is (= [0 2 3 0] (vec (ffi/read-array p :int 4)))))
      (testing "write-array accepts n 0 at the end of the array"
        (is (nil? (ffi/write-array p :int arr 0 4 0))))
      (testing "write-array rejects an array of another type"
        (is (thrown-with-msg? js/Error #"int\"? needs" (ffi/write-array p :int (js/BigInt64Array. 2) 0 0 1)))
        (is (thrown-with-msg? js/Error #"int\"? needs"
                              (ffi/write-array (ffi/segment (ffi/address p)) :int (js/BigInt64Array. 2) 0 0 1))))
      (testing "write-array rejects a range outside the memory or the array"
        (doseq [[offset index n] [[8 0 3] [-4 0 1] [0 1 4] [0 -1 2] [0 5 0] [0 0 -1]]]
          (is (thrown? js/Error (ffi/write-array p :int arr offset index n))
              (str [offset index n])))
        (is (= [0 2 3 0] (vec (ffi/read-array p :int 4))))))))

(deftest segment-copy-test
  (ffi/with-open [arena (ffi/confined-arena)]
    (let [src (ffi/alloc arena 16)
          dst (ffi/alloc arena 32)]
      (ffi/write-array src :int (js/Int32Array. #js [1 2 3 4]))
      (testing "a copy of the whole source, and of n bytes into a slice"
        (ffi/copy src dst)
        (is (= [1 2 3 4] (vec (ffi/read-array dst :int 4))))
        (ffi/copy src (ffi/slice dst 16) 8)
        (is (= [1 2 3 4 1 2 0 0] (vec (ffi/read-array dst :int 8)))))
      (testing "clone allocates a copy of the same size in the arena"
        (let [c (ffi/clone arena src)]
          (is (= 16 (ffi/size c)))
          (is (= [1 2 3 4] (vec (ffi/read-array c :int 4))))
          (is (not= (ffi/address c) (ffi/address src)))))
      (testing "a copy that does not fit throws instead of writing past the end"
        (is (thrown? js/Error (ffi/copy dst src)))
        (is (thrown? js/Error (ffi/copy src dst 17))))
      (testing "a pointer without a size says to reinterpret it"
        (is (thrown-with-msg? js/Error #"reinterpret"
                              (ffi/copy (ffi/segment (ffi/address src)) dst))))
      (testing "overlapping regions copy as memmove"
        (ffi/write-array dst :int (js/Int32Array. #js [1 2 3 4 5 6 7 8]))
        (ffi/copy dst (ffi/slice dst 4) 16)
        (is (= [1 1 2 3 4 6 7 8] (vec (ffi/read-array dst :int 8))))))))

(deftest zero-length-access-test
  (ffi/with-open [arena (ffi/confined-arena)]
    (let [p (ffi/alloc arena 4)
          sizeless (ffi/segment (ffi/address p))
          end (ffi/slice p 4)]
      (testing "read-array, write-array and copy accept a zero-size pointer for 0 elements"
        (is (= [] (vec (ffi/read-array end :byte 0))))
        (is (= [] (vec (ffi/read-array sizeless :int 0))))
        (is (nil? (ffi/write-array end :byte (js/Int8Array. 0))))
        (is (nil? (ffi/copy sizeless end 0))))
      (testing "read-array, write-array and copy reject a zero-size pointer for 1 element"
        (is (thrown-with-msg? js/Error #"reinterpret" (ffi/read-array end :byte 1)))
        (is (thrown-with-msg? js/Error #"reinterpret" (ffi/write-array end :byte (js/Int8Array. 1))))
        (is (thrown-with-msg? js/Error #"reinterpret" (ffi/copy sizeless end 1)))))))

(deftest union-layout-test
  (let [data [:union [[:whatever :pointer] [:result :int]]]
        curl-msg [:struct [[:msg :int] [:easy :pointer] [:data data]]]]
    (testing "a union is as large as its largest member, at its strictest alignment"
      (is (= 24 (ffi/sizeof curl-msg)))
      (is (= [8 8] [(ffi/sizeof [:union [[:c :char] [:d :double]]])
                    (ffi/alignof [:union [[:c :char] [:d :double]]])]))
      (is (= [4 2] [(ffi/sizeof [:union [[:a [:array :char 3]] [:b :int16]]])
                    (ffi/alignof [:union [[:a [:array :char 3]] [:b :int16]]])])))
    (testing "read returns union bytes as a pointer"
      (ffi/with-open [arena (ffi/confined-arena)]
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
      (ffi/with-open [arena (ffi/confined-arena)]
        (let [p (ffi/alloc arena data)]
          (ffi/write p data [:result 9])
          (is (= 9 (ffi/read p :int)))
          (is (thrown-with-msg? js/Error #"is a pair \[member value\]" (ffi/write p data {:result 1})))
          (is (thrown-with-msg? js/Error #"unknown member [:\"]?nope\"?" (ffi/write p data [:nope 1])))
          (is (thrown-with-msg? js/Error #"is a pair" (ffi/write p data 5))))))
    (testing "a malformed union layout is an error at resolve time"
      (is (thrown-with-msg? js/Error #"is \[[:\"]?union\"? members\]" (ffi/sizeof [:union [[:a :int]] :x])))
      (is (thrown-with-msg? js/Error #"names a member twice" (ffi/sizeof [:union [[:a :int] [:a :int]]]))))))

(deftest nested-value-error-path-test
  (let [data [:union [[:whatever :pointer] [:result :int]]]
        curl-msg [:struct [[:msg :int] [:easy :pointer] [:data data]]]
        outer [:struct [[:id :int] [:msgs [:array curl-msg 2]]]]
        ok {:msg 1 :easy nil :data [:result 0]}]
    (ffi/with-open [arena (ffi/confined-arena)]
      (let [p (ffi/alloc arena outer)]
        (is (thrown-with-msg? js/Error #"at \[[:\"]?msgs\"? 0 [:\"]?data\"?\], union value is a pair"
                              (ffi/write p outer {:id 1 :msgs [(assoc ok :data [:foo 1 :baz 2]) ok]})))
        (is (thrown-with-msg? js/Error #"at \[[:\"]?msgs\"? 1 [:\"]?data\"?\], union value names unknown member [:\"]?foo\"?"
                              (ffi/write p outer {:id 1 :msgs [ok (assoc ok :data [:foo 1])]})))
        (is (thrown-with-msg? js/Error #"at \[[:\"]?msgs\"? 1\], struct value misses field [:\"]?easy\"?"
                              (ffi/write p outer {:id 1 :msgs [ok (dissoc ok :easy)]})))
        (is (thrown-with-msg? js/Error #"at \[[:\"]?msgs\"?\], array value needs 2 elements"
                              (ffi/write p outer {:id 1 :msgs [ok]})))
        (let [item [:struct [[:id :int] [:name :string] [:q :pointer]]]
              bag [:struct [[:items [:array item 2]]]]
              fine {:id 1 :name (ffi/string->ptr arena "x") :q nil}
              b (ffi/alloc arena bag)]
          (is (thrown-with-msg? js/Error #"at \[[:\"]?items\"? 0 [:\"]?name\"?\], a [:\"]?string\"? field holds a pointer"
                                (ffi/write b bag {:items [(assoc fine :name "bare") fine]})))
          (is (thrown-with-msg? js/Error #"at \[[:\"]?items\"? 1 [:\"]?id\"?\], a [:\"]?int\"? field cannot take \"two\""
                                (ffi/write b bag {:items [fine (assoc fine :id "two")]})))
          (is (thrown-with-msg? js/Error #"at \[[:\"]?items\"? 1 [:\"]?q\"?\], a [:\"]?pointer\"? field cannot take 42"
                                (ffi/write b bag {:items [fine (assoc fine :q 42)]}))))
        (is (thrown-with-msg? js/Error #"^babashka.ffi: union value"
                              (ffi/write p data [:foo 1])))))))

(deftest place-test
  (let [data [:union [[:whatever :pointer] [:result :int]]]
        curl-msg [:struct [[:msg :int] [:easy :pointer] [:data data]]]
        outer [:struct [[:id :int] [:msgs [:array curl-msg 2]]]]]
    (ffi/with-open [arena (ffi/confined-arena)]
      (let [p (ffi/alloc arena bone)
            q (ffi/alloc arena outer)
            pts (ffi/alloc arena 32)
            parent (ffi/place bone :parent)]
        (ffi/write p bone {:name spine :parent 7})
        (testing "read and write take a place where they take a type"
          (is (= 7 (ffi/read p parent)))
          (is (= (ffi/read p :int 32) (ffi/read p parent)))
          (ffi/write p parent 3)
          (is (= 3 (ffi/read p :int 32)))
          (is (= spine (ffi/read p (ffi/place bone :name)))))
        (testing "without a path the place is the whole layout"
          (is (= {:name spine :parent 3} (ffi/read p (ffi/place bone))))
          (ffi/write p (ffi/place bone) {:name spine :parent 11})
          (is (= 11 (ffi/read p parent))))
        (testing "a path through an array, a struct and a union"
          (let [result (ffi/place outer [:msgs 1 :data :result])]
            (ffi/write q outer {:id 1 :msgs [{:msg 1 :easy nil :data [:result 5]}
                                             {:msg 2 :easy nil :data [:result 6]}]})
            (is (= 6 (ffi/read q result)))
            (ffi/write q result 9)
            (is (= 9 (ffi/read q result))))
          (is (= 8 (ffi/size (ffi/read q (ffi/place outer [:msgs 0 :data])))))
          (ffi/write q (ffi/place outer [:msgs 0]) {:msg 7 :easy nil :data [:result 1]})
          (is (= 7 (ffi/read q (ffi/place outer [:msgs 0 :msg]))))
          (ffi/write p (ffi/place bone [:name 0]) 65)
          (is (= 65 (ffi/read p (ffi/place bone [:name 0])))))
        (testing "the byte offset still composes: striding an array of structs"
          (dotimes [i 4] (ffi/write pts point {:x i :y (* 10 i)} (* i 8)))
          (is (= [0 10 20 30] (mapv #(ffi/read pts (ffi/place point :y) (* % 8)) (range 4)))))
        (testing "a place is checked against the size of the pointer"
          (is (thrown-with-msg? js/Error #"out of bounds"
                                (ffi/read (ffi/slice p 0 32) parent))))
        (testing "an invalid path throws when the place is created"
          (is (thrown-with-msg? js/Error #"no member [:\"]?z\"?; the members are \[[:\"]?name\"? [:\"]?parent\"?\]"
                                (ffi/place bone :z)))
          (is (thrown-with-msg? js/Error #"no member [:\"]?z\"? at \[[:\"]?msgs\"? 1\]"
                                (ffi/place outer [:msgs 1 :z])))
          (is (thrown-with-msg? js/Error #"2 is not an index into 2 elements at \[[:\"]?msgs\"?\]"
                                (ffi/place outer [:msgs 2 :msg])))
          (is (thrown-with-msg? js/Error #"continues past [:\"]?int\"? at \[[:\"]?id\"?\]"
                                (ffi/place outer [:id :x]))))
        (testing "an invalid value reports the place path"
          (is (thrown-with-msg? js/Error #"at \[[:\"]?msgs\"? 1 [:\"]?data\"?\], union value is a pair"
                                (ffi/write q (ffi/place outer [:msgs 1 :data]) {:result 1})))
          (is (thrown-with-msg? js/Error #"at \[[:\"]?msgs\"? 1 [:\"]?msg\"?\], a [:\"]?int\"? field cannot take"
                                (ffi/write q (ffi/place outer [:msgs 1 :msg]) "x"))))))))

(ffi/defcfn c-abs "The absolute value." "abs" [:int] :int)
(ffi/defcfn twice-abs "abs" [:int] :int
  raw [x] (* 2 (raw x)))

(deftest macro-form-test
  (if squint?
    (println "macro form skipped: squint has no metadata on a symbol")
    (do
  (testing "defcfn-form is a function, so a compiled build can make the macro from it"
    (let [form (ffi/defcfn-form 'c-abs '("The absolute value." "abs" [:int] :int))]
      (is (= 'def (first form)))
      (is (= 'c-abs (second form)))
      (is (= "The absolute value." (:doc (meta (second form)))))
      (is (= '(babashka.ffi/cfn nil "abs" [:int] :int) (nth form 2)))))
  (testing "the wrapper form binds the raw name around a fn"
    (let [form (ffi/defcfn-form 'twice '("abs" [:int] :int raw [x] (* 2 (raw x))))
          [_let [raw binding] [_fn fname & tail]] (nth form 2)]
      (is (= 'raw raw))
      (is (= '(babashka.ffi/cfn nil "abs" [:int] :int) binding))
      (is (= 'twice fname))
      (is (= '([x] (* 2 (raw x))) tail))))
  (testing "it validates as the macro does"
    (is (thrown-with-msg? js/Error #"needs a C symbol, argtypes and a return type"
                          (ffi/defcfn-form 'f '("abs" [:int]))))
    (is (thrown-with-msg? js/Error #"raw binding name must differ"
                          (ffi/defcfn-form 'f '("abs" [:int] :int f [x] x)))))
  (testing "with-open-form closes in reverse order through the macro of the same name"
    (is (= '(do 1 2) (ffi/with-open-form [] '(1 2))))
    (let [[_let bindings [_try inner [_finally close]]] (ffi/with-open-form '[a (mk) b (mk2)] '(body))]
      (is (= '[a (mk)] bindings))
      (is (= '(babashka.ffi/with-open [b (mk2)] body) inner))
      (is (= '(.close a) close)))))))

(deftest defcfn-test
  (testing "a docstring and the wrapper form"
    (is (= 5 (c-abs -5)))
    (is (= 10 (twice-abs -5))))
  (testing ":library limits the search to one library"
    (if windows?
      (println "zlib skipped: Windows does not ship it")
      (let [lib (ffi/load-system-library "z")]
        (is (string? (:path lib)))
        (is (string? ((ffi/cfn lib "zlibVersion" [] :string))))
        (is (string? ((ffi/cfn (delay lib) "zlibVersion" [] :string))))
        (is (thrown-with-msg? js/Error #"[:\"]?library\"? must be"
                              ((ffi/cfn :nope "zlibVersion" [] :string))))))))

(def version-libs
  "The library maps of version_lib.c with VERSION 1 and 2, or a string with
  the cause of a skip."
  (delay
    (let [^js node-fs (js/process.getBuiltinModule "node:fs")
          ^js child-process (js/process.getBuiltinModule "node:child_process")
          ^js node-path (js/process.getBuiltinModule "node:path")
          src "test-resources/version_lib.c"
          ext (cond windows? ".dll" (= "darwin" js/process.platform) ".dylib" :else ".so")]
      (try
        (.mkdirSync node-fs "target" #js {:recursive true})
        (mapv (fn [version]
                (let [out (str "target/libversion-node-" version ext)]
                  (.rmSync node-fs out #js {:force true})
                  (if windows?
                    (.execFileSync child-process "cl"
                                   #js ["/nologo" "/LD" (str "/DVERSION=" version) src
                                        (str "/Fe:" out) (str "/Fo:" out ".obj")])
                    (.execFileSync child-process "cc"
                                   #js ["-shared" "-fPIC" (str "-DVERSION=" version) "-o" out src]))
                  (ffi/load-library (.resolve node-path out))))
              [1 2])
        (catch :default e (str "the fixture did not compile: " (.-message e)))))))

(def ^:dynamic *library* nil)

(defn- error-message [f]
  (try (f) nil (catch :default e (.-message e))))

(deftest library-reference-test
  (if (string? @version-libs)
    (println "library reference skipped:" @version-libs)
    (let [[lib1 lib2] @version-libs
          lib (atom lib1)
          version (ffi/cfn lib "lib_version" [] :int)
          length (ffi/cfn lib "lib_strlen" [:string] :int)]
      (testing "a binding calls the library in the atom"
        (is (= [1 103] [(version) (length "abc")]))
        (reset! lib lib2)
        (is (= [2 203] [(version) (length "abc")]))
        (reset! lib lib1)
        (is (= [1 103] [(version) (length "abc")])))
      (testing "an unchanged atom keeps the resolved function"
        (let [calls (ffi/cfn lib "lib_calls" [] :int)
              n (calls)]
          (is (= [(+ n 1) (+ n 2)] [(calls) (calls)]))))
      ;; squint has no vars
      (when-not squint?
        (testing "a var as :library follows its value"
          (let [f (ffi/cfn (var *library*) "lib_version" [] :int)]
            (is (= [1 2 1] [(binding [*library* lib1] (f))
                            (binding [*library* lib2] (f))
                            (binding [*library* lib1] (f))]))
            (is (ffi/pointer? (binding [*library* lib1] (ffi/find-symbol (var *library*) "lib_version")))))))
      (testing "a map, delay or function keeps the first library"
        (reset! lib lib1)
        (let [fs (mapv (fn [l] (ffi/cfn l "lib_version" [] :int)) [@lib (delay @lib) (fn [] @lib)])]
          (is (= [1 1 1] (mapv (fn [f] (f)) fs)))
          (reset! lib lib2)
          (is (= [1 1 1] (mapv (fn [f] (f)) fs)))))
      ;; a squint volatile does not satisfy IDeref
      (when-not squint?
        (testing "a volatile keeps the first library"
          (let [current (volatile! lib1)
                f (ffi/cfn current "lib_version" [] :int)]
            (is (= 1 (f)))
            (vreset! current lib2)
            (is (= 1 (f))))))
      (testing "a custom IDeref is read once and keeps the first library"
        (let [reads (atom 0)
              current (atom lib1)
              custom (reify IDeref
                       (-deref [_] (swap! reads inc) (into {} @current)))
              f (ffi/cfn custom "lib_version" [] :int)]
          (is (= 1 (f)))
          (reset! current lib2)
          (is (= [1 1 1] [(f) (f) @reads]))))
      (testing "an atom without a library throws, and the next library works"
        (let [empty-lib (atom nil)
              f (ffi/cfn empty-lib "lib_version" [] :int)]
          (is (re-find #"library must be" (str (error-message f))))
          (reset! empty-lib lib1)
          (is (= 1 (f)))
          (reset! empty-lib nil)
          (is (re-find #"library must be" (str (error-message f))))
          (reset! empty-lib lib2)
          (is (= 2 (f)))))
      (testing "metadata and arity errors match a binding with a library map"
        (let [g (ffi/cfn lib1 "lib_strlen" [:string] :int)]
          (is (= (meta g) (meta length)))
          (is (string? (error-message length)))
          (is (= [(error-message g) (error-message (fn [] (g "a" "b")))]
                 [(error-message length) (error-message (fn [] (length "a" "b")))])))))))

(defmethod t/report [:cljs.test/default :end-run-tests] [m]
  (when-not (t/successful? m)
    (set! (.-exitCode js/process) 1)))

(defn -main [& _]
  (t/run-tests 'babashka.ffi-test))
