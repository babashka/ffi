(ns babashka.ffi.native-test
  "The checks a native image is the only place to make: the trampolines, the
  upcall shapes it registered, and the errors it gives for what it cannot
  call. Built and run by script/native_test.clj.

  Plain assertions and no test framework, so the image carries this
  namespace, babashka.ffi and nothing else. The suite in test/ covers what
  both hosts share; this covers what only an image decides."
  (:require [babashka.ffi :as ffi])
  (:gen-class))

(def ^:private failures (atom 0))

(def ^:private apple-aarch64?
  (and (= "aarch64" (System/getProperty "os.arch"))
       (.startsWith (System/getProperty "os.name") "Mac")))

(def ^:private libffi?
  "Whether the image links libffi. babashka.ffi reads the same variable, and
  both read it when the image is built."
  (= "true" (System/getenv "BABASHKA_FEATURE_LIBFFI")))

(defn- check [what expected actual]
  (if (= expected actual)
    (println "  ok  " what)
    (do (swap! failures inc)
        (println "  FAIL" what)
        (println "        expected:" (pr-str expected))
        (println "        actual:  " (pr-str actual)))))

(defn- check-throws [what re f]
  (let [msg (try (f) nil (catch Throwable e (ex-message e)))]
    (if (and msg (re-find re msg))
      (println "  ok  " what)
      (do (swap! failures inc)
          (println "  FAIL" what)
          (println "        expected a message matching" (pr-str (str re)))
          (println "        actual:  " (pr-str msg))))))

(defn- report []
  (println)
  (if (zero? @failures)
    (println "native image: all checks passed")
    (do (println "native image:" @failures "failed") (System/exit 1))))

(defn- static-checks []
  (println "a fully static image")
  (check "static-executable? is true" true (boolean @@#'ffi/static-executable?))
  (check-throws "load-library names static linking" #"statically linked"
                #(ffi/load-library "libz.so.1"))
  (check-throws "load-system-library names static linking" #"statically linked"
                #(ffi/load-system-library "z"))
  (check-throws "a call through the default lookup names static linking" #"statically linked"
                #((ffi/cfn "abs" [:int] :int) -5))
  (report))

(def ^:private windows?
  (.startsWith (System/getProperty "os.name") "Windows"))

(defn- ns-per-call [n f]
  (dotimes [_ n] (f))
  (let [t (System/nanoTime)]
    (dotimes [_ n] (f))
    (quot (- (System/nanoTime) t) n)))

(defn- error-code-checks []
  (println "error codes")
  (when windows?
    (run! ffi/load-library ["ucrtbase.dll" "kernel32.dll" "ws2_32.dll"]))
  (let [fopen (ffi/cfn "fopen" [:string :string] :pointer {:error-code :errno})
        failed-open #(fopen "/no/such/file" "r")]
    (check "fopen with string arguments" [true 2]
           (update (failed-open) 0 ffi/null?))
    (check "wrong codes in 100000 calls while another thread allocates" 0
           (let [stop (atom false)
                 garbage (future (while (not @stop) (vec (range 1000))))
                 bad (reduce (fn [bad _] (if (= 2 (second (failed-open))) bad (inc bad)))
                             0 (range 100000))]
             (reset! stop true)
             @garbage
             bad))
    (check "a successful call after a failed one returns the code 0" [5 0]
           (do (failed-open)
               ((ffi/cfn "abs" [:int] :int {:error-code :errno}) -5)))
    (check "strtol reports a value out of range through errno only, ERANGE" [34 0]
           (let [strtol (ffi/cfn "strtoll" [:string :pointer :int] :int64 {:error-code :errno})]
             [(second (strtol "99999999999999999999" nil 10)) (second (strtol "42" nil 10))]))
    (check "a :void result is nil" nil
           (first ((ffi/cfn "free" [:pointer] :void {:error-code :errno}) nil)))
    (check "a struct argument" 3
           (first ((ffi/cfn "p2_sum" [[:struct [[:x :int] [:y :int]]]] :int {:error-code :errno})
                   {:x 1 :y 2})))
    (check "a variadic tail inferred and declared" [6 6]
           [(first ((ffi/cfn "var_int_sum" [:int :&] :long {:error-code :errno}) 3 1 2 3))
            (first ((ffi/cfn "var_int_sum" [:int :& :int :int :int] :long {:error-code :errno})
                    3 1 2 3))])
    (let [seen (atom nil)
          cmp (ffi/callback (ffi/global-arena)
                            (fn [_ _] (reset! seen (second (failed-open))) 0)
                            [:pointer :pointer] :int)
          qsort (ffi/cfn "qsort" [:pointer :size_t :size_t :pointer] :void {:error-code :errno})]
      (ffi/with-open [a (ffi/confined-arena)]
        (check "a captured call inside a callback of a captured call" [nil 2]
               [(first (qsort (ffi/alloc a 8) 2 4 cmp)) @seen]))))
  (if windows?
    (do
      (check ":last-error of a Win32 function" [0 2]
             ((ffi/cfn "DeleteFileA" [:string] :int {:error-code :last-error}) "no-such-file"))
      (check ":last-error of a Winsock function, WSAENOTSOCK" [-1 10038]
             ((ffi/cfn "closesocket" [:size_t] :int {:error-code :last-error}) 1)))
    (let [close (ffi/cfn "close" [:int] :int {:error-code :last-error})
          plain (ffi/cfn "close" [:int] :int)
          open (ffi/cfn "open" [:string :int :&] :int {:error-code :errno})]
      (check ":last-error is errno" [-1 9] (close -1))
      (check "the variadic open" [-1 2] (open "/no/such/file" 0))
      (println "  close(-1), trampoline:" (ns-per-call 200000 #(plain -1)) "ns")
      (println "  close(-1), :error-code:" (ns-per-call 200000 #(close -1)) "ns")))
  (let [labs (ffi/cfn "abs" [:int] :int)
        labs-code (ffi/cfn "abs" [:int] :int {:error-code :errno})
        libffi-only (ffi/cfn "var_int_sum" [:int :& :int] :long)]
    (println "  abs, trampoline:" (ns-per-call 200000 #(labs -5)) "ns")
    (println "  abs, :error-code:" (ns-per-call 200000 #(labs-code -5)) "ns")
    (println "  a two argument libffi call without the option:"
             (ns-per-call 200000 #(libffi-only 1 5)) "ns")))

(defn -main [& args]
  (when (= "--static" (first args))
    (static-checks)
    (System/exit 0))
  (let [lib (or (first args) "target/libffistructs.dylib")]
    (ffi/load-library lib)

    (println "the image runs on the trampolines")
    (let [abs (ffi/cfn "abs" [:int] :int)
          strlen (ffi/cfn "strlen" [:string] :size_t)]
      (check "a scalar call goes through a trampoline"
             :trampoline (:babashka.ffi/backend (meta abs)))
      (check "abs" 5 (abs -5))
      (check "a :bool return is the low byte of what the trampoline returns"
             [false false true true]
             (mapv (ffi/cfn "abs" [:int] :bool) [0 1024 1025 1]))
      (check "strlen" 5 (strlen "hello")))

    (println "arguments up to and past the argument registers")
    (let [eight (ffi/cfn "eight_int_sum" (vec (repeat 8 :int)) :int)]
      (check "eight int arguments take a trampoline"
             :trampoline (:babashka.ffi/backend (meta eight)))
      (check "and all of them arrive" 36 (apply eight (range 1 9))))
    (let [ten (ffi/cfn "ten_long_sum" (vec (repeat 10 :long)) :long)]
      (check "ten long arguments take a trampoline on every ABI"
             :trampoline (:babashka.ffi/backend (meta ten)))
      (check "and all of them arrive" 55 (apply ten (range 1 11))))
    ;; macOS on AArch64 packs a stack slot to the argument, so narrow
    ;; arguments past the registers go to libffi
    (if (and apple-aarch64? (not libffi?))
      (check-throws "ten int arguments are declined here, and say so"
                    #"libffi" #(ffi/cfn "ten_int_sum" (vec (repeat 10 :int)) :int))
      (let [ten (ffi/cfn "ten_int_sum" (vec (repeat 10 :int)) :int)]
        (check (if apple-aarch64?
                 "ten int arguments go to libffi here"
                 "ten int arguments take a trampoline here")
               (if apple-aarch64? :libffi :trampoline)
               (:babashka.ffi/backend (meta ten)))
        (check "and all of them arrive" 55 (apply ten (range 1 11)))))

    (println "a double before an integer, which is a shape of its own on Windows")
    (let [f (ffi/cfn "double_then_long" [:double :long] :double)]
      (check "takes a trampoline" :trampoline (:babashka.ffi/backend (meta f)))
      (check "and both arguments arrive" 3.5 (f 1.5 2)))
    (let [cb (ffi/callback (ffi/global-arena) (fn [d l] (+ d l)) [:double :long] :double)]
      (check "and a callback of that shape receives both"
             3.5 ((ffi/cfn "call_double_then_long" [:pointer] :double) cb)))

    (println (if libffi?
               "a callback, which a libffi closure serves"
               "a callback, which an image serves from the shapes it registered"))
    (let [arena (ffi/global-arena)]
      (let [cb (ffi/callback arena (fn [a b] (+ a b)) [:int :int] :long)]
        (check "a negative narrow integer keeps its sign"
               -3 ((ffi/cfn "call_with_negatives" [:pointer] :long) cb)))
      (let [seen (atom nil)
            cb (ffi/callback arena (fn [a b c] (reset! seen [a b c]) (+ a b c))
                             [:int8 :int16 :int] :long)]
        (check "so do the narrower ones"
               -12 ((ffi/cfn "call_with_narrow" [:pointer] :long) cb))
        (check "and the callback saw them signed" [-3 -4 -5] @seen))
      (let [xs [5 3 9 1 7 2]
            cmp (ffi/callback arena
                              (fn [a b] (- (ffi/read (ffi/reinterpret a 4) :int)
                                           (ffi/read (ffi/reinterpret b 4) :int)))
                              [:pointer :pointer] :int)
            qsort (ffi/cfn "qsort" [:pointer :size_t :size_t :pointer] :void)]
        (ffi/with-open [a (ffi/confined-arena)]
          (let [p (ffi/alloc a (* 4 (count xs)))]
            (dotimes [i (count xs)] (ffi/write p :int (nth xs i) (* 4 i)))
            (qsort p (count xs) 4 cmp)
            (check "qsort calls back into the image"
                   [1 2 3 5 7 9] (mapv #(ffi/read p :int (* 4 %)) (range (count xs)))))))
      (let [seen (atom nil)
            sig [:uint :uint16 :uint8]
            cb (ffi/callback arena (fn [a b c] (reset! seen [a b c]) 0) sig :int)]
        ((ffi/cfn cb sig :int) 0xFFFFFFFF 0xFFFF 0xFF)
        (check "unsigned arguments with the high bit set arrive unsigned"
               [0xFFFFFFFF 0xFFFF 0xFF] @seen))
      (let [seen (atom [])
            cb (ffi/callback arena (fn [b] (swap! seen conj b) 0) [:bool] :int)
            f (ffi/cfn cb [:bool] :int)]
        (f true)
        (f false)
        (check "a :bool argument arrives as true and false" [true false] @seen))
      (let [cb (ffi/callback arena
                             (fn [a] (count (ffi/ptr->string (java.lang.foreign.MemorySegment/ofAddress a))))
                             [:string] :long)]
        (check "a :string argument arrives as its address"
               5 ((ffi/cfn cb [:string] :long) "hello")))
      (let [cb (ffi/callback arena identity [:pointer] :pointer)
            f (ffi/cfn cb [:pointer] :pointer)
            p (ffi/alloc arena 8)]
        (check "a :pointer return keeps its address" (ffi/address p) (ffi/address (f p)))
        (check "a nil :pointer return is NULL"
               true (ffi/null? ((ffi/cfn (ffi/callback arena (fn [_] nil) [:pointer] :pointer)
                                         [:pointer] :pointer)
                                p)))))
    (ffi/with-open [a (ffi/confined-arena)]
      (let [cb (ffi/callback a inc [:int] :int)]
        (check "a callback in a confined arena returns its result" 2 ((ffi/cfn cb [:int] :int) 1))))
    (let [cb (ffi/callback (ffi/global-arena) * [:double :double] :double)]
      (check "a new callback after a confined arena closes returns its product"
             6.0 ((ffi/cfn cb [:double :double] :double) 2.0 3.0)))

    (println "the image leaves out what only the JVM calls")
    (check "the FFM struct and variadic paths are not defined"
           [false false false false]
           (mapv #(bound? (find-var %))
                 '[babashka.ffi/struct-ffm-cfn babashka.ffi/struct-return-slot babashka.ffi/variadic-ffm-cfn
                   babashka.ffi/variadic-handle-cfn]))

    (println "memory, which needs no linker at all")
    (ffi/with-open [arena (ffi/confined-arena)]
      (let [point [:struct [[:x :int] [:y :int]]]
            p (ffi/alloc arena point)]
        (ffi/write p point {:x 3 :y 4})
        (check "a struct reads back through memory" {:x 3 :y 4} (ffi/read p point))
        (check "a string round trips"
               "hello" (ffi/ptr->string (ffi/string->ptr arena "hello")))
        (let [named [:struct [[:id :int] [:name :string]]]]
          (check "an init value fills the named fields and leaves the rest zero"
                 {:id 0 :name "seven"} (ffi/read (ffi/alloc-from arena named {:name "seven"}) named))
          (check "an array layout without a count has the length of a vector and of a long[]"
                 [[1 2 3] [1 2 3]]
                 (mapv #(ffi/read (ffi/alloc-from arena [:array :long] %) [:array :long 3])
                       [[1 2 3] (long-array [1 2 3])])))))

    (if libffi?
      (let [p2 [:struct [[:x :int] [:y :int]]]
            v3 [:struct [[:x :double] [:y :double] [:z :double]]]]
        (println "what libffi calls: structs by value and variadic signatures")
        (let [f (ffi/cfn "p2_sum" [p2] :int)]
          (check "a struct by value goes to libffi" :libffi (:babashka.ffi/backend (meta f)))
          (check "and its fields arrive" 3 (f {:x 1 :y 2})))
        (check "a struct between scalars"
               22.5 ((ffi/cfn "mixed_sum" [:int p2 :double v3] :double)
                     1 {:x 2 :y 3} 4.5 {:x 3.0 :y 4.0 :z 5.0}))
        (check "a :bool return next to a struct argument is the low byte"
               [true false]
               (mapv (ffi/cfn "p2_same" [p2] :bool) [{:x 3 :y 3} {:x 3 :y 4}]))
        (let [rect [:struct [[:lo p2] [:hi p2]]]]
          (check "a struct argument and a struct return"
                 {:lo {:x 3 :y 4} :hi {:x 1 :y 2}}
                 ((ffi/cfn "rect_swap" [rect] rect) {:lo {:x 1 :y 2} :hi {:x 3 :y 4}})))
        (let [inferred (ffi/cfn "var_int_sum" [:int :&] :long)
              declared (ffi/cfn "var_double_sum" [:int :& :double :double] :double)]
          (check "a variadic signature goes to libffi"
                 :libffi (:babashka.ffi/backend (meta inferred)))
          (check "a tail inferred per call" [6 -1] [(inferred 3 1 2 3) (inferred 2 -3 2)])
          (check "a declared tail of doubles" 4.0 (declared 2 1.5 2.5)))
        (let [js-value [:struct [[:u :int64] [:tag :int64]]]]
          (check "a variadic struct return with a tail inferred per call"
                 {:u 6 :tag 3} ((ffi/cfn "var_val" [:long :int :&] js-value) 3 3 1 2 3))
          (check "a variadic struct return with a declared tail"
                 {:u 30 :tag 5} ((ffi/cfn "var_val" [:long :int :& :long :long] js-value) 5 2 10 20))
          (check "a struct argument before :&"
                 10 ((ffi/cfn "var_p2_sum" [p2 :int :&] :long) {:x 1 :y 2} 2 3 4))
          (check "struct arguments after :&"
                 46 ((ffi/cfn "var_p2_tail" [:int :& p2 p2] :long) 2 {:x 1 :y 2} {:x 3 :y 4}))
          (check "16-byte struct arguments after :& and a struct return"
                 {:u 4 :tag 6}
                 ((ffi/cfn "var_val_tail" [:int :& js-value js-value] js-value)
                  2 {:u 1 :tag 2} {:u 3 :tag 4}))
          (let [f2 [:struct [[:a :float] [:b :float]]]]
            (check "float HFA arguments after :&"
                   46.0 ((ffi/cfn "var_f2_tail" [:int :& f2 f2] :double) 2 {:a 1.0 :b 2.0} {:a 3.0 :b 4.0}))))
        (println "what libffi calls back beyond the registered shapes: structs by value, more arguments and :float")
        (let [js-value [:struct [[:u :int64] [:tag :int64]]]
              sig [:pointer js-value :int :pointer]
              cb (ffi/callback (ffi/global-arena)
                               (fn [_ this argc _] {:u (+ (:u this) argc) :tag (:tag this)})
                               sig js-value)]
          (check "a struct argument and a struct return"
                 {:u 42 :tag 7} ((ffi/cfn cb sig js-value) nil {:u 40 :tag 7} 2 nil)))
        (let [big [:struct [[:a :long] [:b :long] [:c :long] [:d :long]]]
              cb (ffi/callback (ffi/global-arena)
                               (fn [a v b] {:a (:a b) :b (long (:z v)) :c a :d (:d b)})
                               [:int8 v3 big] big)]
          (check "a struct in memory, an HFA and a narrow integer"
                 {:a 1 :b 5 :c -3 :d 4}
                 ((ffi/cfn cb [:int8 v3 big] big) -3 {:x 3.0 :y 4.0 :z 5.0} {:a 1 :b 2 :c 3 :d 4})))
        (let [cb (ffi/callback (ffi/global-arena) (fn [p] (- (:x p) (:y p))) [p2] :int)]
          (check "a narrow integer return keeps its sign"
                 -7 ((ffi/cfn cb [p2] :int) {:x -5 :y 2})))
        (let [sig (vec (repeat 8 :int))
              cb (ffi/callback (ffi/global-arena) (fn [& xs] (apply + xs)) sig :int)]
          (check "eight int arguments"
                 -36 (apply (ffi/cfn cb sig :int) (map - (range 1 9)))))
        (let [seen (atom nil)
              sig (into (vec (repeat 8 :long)) [:int8 :int16])
              cb (ffi/callback (ffi/global-arena)
                               (fn [& xs] (reset! seen (vec (drop 8 xs))) (apply + xs)) sig :long)]
          (check "narrow arguments past the registers"
                 29 (apply (ffi/cfn cb sig :long) (concat (range 1 9) [-3 -4])))
          (check "and the callback saw them signed" [-3 -4] @seen))
        (doseq [[what lay v w] [["a 1-byte struct" [:struct [[:x :int8]]] {:x -2} {:x -1}]
                                ["a 12-byte struct" [:struct [[:a :int] [:b :int] [:c :int]]]
                                 {:a 1 :b 2 :c 3} {:a 2 :b 3 :c 4}]
                                ["a float HFA" [:struct [[:x :float] [:y :float]]]
                                 {:x 1.5 :y 2.5} {:x 2.5 :y 3.5}]]]
          (let [cb (ffi/callback (ffi/global-arena) (fn [s] (update-vals s inc)) [lay] lay)]
            (check (str what " as argument and return") w ((ffi/cfn cb [lay] lay) v))))
        (let [cb (ffi/callback (ffi/global-arena) (fn [a b] (* a b)) [:float :double] :float)]
          (check "a :float argument and a :float return"
                 3.0 (double ((ffi/cfn cb [:float :double] :float) 1.5 2.0))))
        (let [seen (atom nil)]
          (ffi/with-open [arena (ffi/confined-arena)]
            (let [cb (ffi/callback arena (fn [p] (reset! seen p)) [p2] :void)]
              ((ffi/cfn cb [p2] :void) {:x 1 :y 2})))
          (check "a callback in a confined arena receives its struct" {:x 1 :y 2} @seen)))
      (do
        (println "what a build without libffi refuses, rather than calling wrongly")
        (check-throws "a struct by value" #"libffi"
                      #(let [f (ffi/cfn "p2_sum" [[:struct [[:x :int] [:y :int]]]] :int)]
                         (f {:x 1 :y 2})))
        (check-throws "a variadic signature" #"libffi"
                      #(ffi/cfn "var_int_sum" [:int :&] :long))
        (check-throws "a callback with a struct by value" #"libffi"
                      #(ffi/callback (ffi/global-arena) identity [[:struct [[:x :int] [:y :int]]]] :int))
        (check-throws "a callback with eight arguments" #"libffi"
                      #(ffi/callback (ffi/global-arena) + (vec (repeat 8 :int)) :int))))

    (if libffi?
      (error-code-checks)
      (check-throws ":error-code without libffi" #"libffi"
                    #(ffi/cfn "abs" [:int] :int {:error-code :errno})))

    (println "a library in an atom")
    (let [[lib1 lib2] (map ffi/load-library (rest args))
          lib (atom lib1)
          version (ffi/cfn lib "lib_version" [] :int)
          length (ffi/cfn lib "lib_strlen" [:string] :int)
          pinned (ffi/cfn @lib "lib_version" [] :int)
          p2 [:struct [[:x :int] [:y :int]]]
          swap (when libffi? (ffi/cfn lib "lib_swap" [p2] p2))
          sum (when libffi? (ffi/cfn lib "lib_sum" [:int :&] :int))
          sum-2 (when libffi? (ffi/cfn lib "lib_sum" [:int :& :int :int] :int))
          struct-and-variadic #(when libffi? [(swap {:x 1 :y 5}) (sum 2 3 4) (sum-2 2 3 4)])]
      (check "the binding goes through a trampoline"
             :trampoline (:babashka.ffi/backend (meta version)))
      (check "the first library" [1 103 1] [(version) (length "abc") (pinned)])
      (check "a struct and a variadic call in the first library"
             (when libffi? [{:x 5 :y 1} 107 107]) (struct-and-variadic))
      (reset! lib lib2)
      (check "the second library, and a library map keeps the first"
             [2 203 1] [(version) (length "abc") (pinned)])
      (check "a struct and a variadic call in the second library"
             (when libffi? [{:x 5 :y 2} 207 207]) (struct-and-variadic))
      (reset! lib nil)
      (check-throws "an empty atom throws" #":library must be" version))

    (println "a function pointer in a confined arena")
    (let [p2 [:struct [[:x :int] [:y :int]]]
          calls (cond-> [["a scalar call" "abs" [:int] :int [-3] 3]]
                  libffi? (conj ["a struct call" "p2_sum" [p2] :int [{:x 1 :y 2}] 3]
                                ["a variadic call" "var_int_sum" [:int :&] :long [2 3 4] 7]
                                ["a declared variadic call" "var_int_sum" [:int :& :int :int] :long [2 3 4] 7]))]
      (doseq [[what sym argtypes rettype args expected] calls]
        (let [f (ffi/with-open [arena (ffi/confined-arena)]
                  (let [f (ffi/cfn (ffi/reinterpret (ffi/find-symbol sym) 0 arena) argtypes rettype)]
                    (check (str what " in an open arena") expected (apply f args))
                    (check-throws (str what " from another thread throws") #"confined to another thread"
                                  #(deref (future (apply f args))))
                    f))]
          (check-throws (str what " in a closed arena throws") #"closed arena"
                        #(apply f args)))))

    (println "static linking")
    (check "a dynamically linked image is not static" false
           (boolean @@#'ffi/static-executable?))

    (shutdown-agents)
    (report)))
