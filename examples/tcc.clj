;; Compiles C functions in memory with TinyCC and calls them from Clojure.
;;
;;   bb examples/tcc.clj
;;   bb -m tcc
;;
;; On Linux it needs the C library development files, such as libc6-dev.

(ns tcc
  (:require
   [babashka.artifact :as artifact]
   [babashka.ffi :as ffi :refer [defcfn]]
   [babashka.fs :as fs]
   [clojure.string :as str]))

(def libtcc (artifact/file 'org.babashka/ffi-examples-tcc))
(def tcc-home (str (fs/path (fs/parent libtcc) "tcc")))

(ffi/load-library libtcc)

(defcfn tcc-new "tcc_new" [] :pointer)
(defcfn tcc-delete "tcc_delete" [:pointer] :void)
(defcfn tcc-set-lib-path "tcc_set_lib_path" [:pointer :string] :void)
(defcfn tcc-set-error-func "tcc_set_error_func" [:pointer :pointer :pointer] :void)
(defcfn tcc-set-output-type "tcc_set_output_type" [:pointer :int] :int)
(defcfn tcc-add-symbol "tcc_add_symbol" [:pointer :string :pointer] :int)
(defcfn tcc-compile-string "tcc_compile_string" [:pointer :string] :int)
(defcfn tcc-relocate "tcc_relocate" [:pointer] :int)
(defcfn tcc-get-symbol "tcc_get_symbol" [:pointer :string] :pointer)

(def TCC-OUTPUT-MEMORY 1)

(def errors (atom []))

(def on-error
  (ffi/callback (ffi/global-arena)
                (fn [_ message] (swap! errors conj (ffi/ptr->string message)) nil)
                [:pointer :pointer] :void))

(def types
  {"void" :void "int" :int "long long" :long "float" :float "double" :double})

(defn c-type [s]
  (let [s (str/replace (str/trim s) #"\s+" " ")]
    (cond
      (re-find #"^(const )?char ?\*" s) :string
      (str/includes? s "*") :pointer
      :else (or (types s)
                (throw (ex-info (str "Unsupported C type: " s) {:type s}))))))

(defn signature
  "Returns the name, prototype and ffi types of the last function in src."
  [src]
  (let [[_ ret name args] (last (re-seq #"(?m)^\s*(\w[\w ]*[ *]+)(?!if\b)(\w+)\(([^)]*)\)\s*\{" src))]
    (when-not name
      (throw (ex-info "No C function found" {:src src})))
    {:name name
     :prototype (str ret name "(" args ");")
     :rettype (c-type ret)
     :argtypes (if (contains? #{"" "void"} args)
                 []
                 (mapv #(c-type (str/replace % #"\w+\s*$" "")) (str/split args #",")))}))

;; C name -> {:name :prototype :pointer :f}
(defonce functions (atom {}))

(defn compile-c
  "Compiles src in memory, registers its last function and returns its name.
  The C code can call the functions registered before it.
  Throws if src does not compile."
  [src]
  (let [{:keys [name prototype argtypes rettype]} (signature src)
        others (vals (dissoc @functions name))
        state (tcc-new)
        check (fn [result]
                (when (neg? result)
                  (tcc-delete state)
                  (throw (ex-info (str/join "\n" @errors) {:src src}))))]
    (reset! errors [])
    (tcc-set-lib-path state tcc-home)
    (tcc-set-error-func state ffi/null on-error)
    (tcc-set-output-type state TCC-OUTPUT-MEMORY)
    (doseq [{:keys [name pointer]} others]
      (tcc-add-symbol state name pointer))
    (check (tcc-compile-string state (str (str/join "\n" (map :prototype others))
                                          "\n#line 1 \"" name "\"\n" src)))
    (check (tcc-relocate state))
    ;; state owns the code, so it is not deleted
    (let [pointer (tcc-get-symbol state name)]
      (swap! functions assoc name {:name name :prototype prototype :pointer pointer
                                   :f (ffi/cfn pointer argtypes rettype)})
      name)))

(defmacro defc
  "Compiles the C function in src and defines sym as a function that calls it.
  Evaluate it again to replace the C function."
  {:clj-kondo/lint-as 'clj-kondo.lint-as/def-catch-all}
  [sym src]
  `(let [name# (compile-c ~src)]
     (defn ~sym [& args#]
       (apply (:f (@functions name#)) args#))))

(defn register
  "Makes the Clojure function f callable from C."
  [f prototype argtypes rettype]
  (let [[_ name] (re-find #"(\w+)\(" prototype)]
    (swap! functions assoc name
           {:name name :prototype prototype :f f
            :pointer (ffi/callback (ffi/global-arena) f argtypes rettype)})))

(defn polynomial
  "Returns a C expression in x for the coefficients, highest power first."
  [coefficients]
  (reduce (fn [acc c] (str "(" acc ") * x + " c)) (map double coefficients)))

(defn sort-descending
  "Sorts ints with qsort and a Clojure comparator."
  [sort-ints ints]
  (with-open [arena (ffi/confined-arena)]
    (let [n (count ints)
          p (ffi/alloc arena (* n (ffi/sizeof :int)))
          read-int (fn [p] (ffi/read (ffi/reinterpret p (ffi/sizeof :int)) :int))
          comparator (ffi/callback arena
                                   (fn [a b] (compare (read-int b) (read-int a)))
                                   [:pointer :pointer] :int)]
      (ffi/write-array p :int (int-array ints))
      (sort-ints p n comparator)
      (vec (ffi/read-array p :int n)))))

(defn -main [& _args]
  (defc add "int add(int a, int b) { return a + b; }")
  (println "add:" (add 1 2))

  (defc add "int add(int a, int b) { return 100 * (a + b); }")
  (println "add, redefined:" (add 1 2))

  (try (defc add "int add(int a, int b) { return a + c; }")
       (catch Exception e (println "error:" (ex-message e))))

  (defc twice "int twice(int a) { return add(a, a); }")
  (println "C calls C:" (twice 5))

  (register (fn [x] (* x x)) "int square(int);" [:int] :int)
  (defc sum-squares "int sum_squares(int n) {
    int sum = 0;
    for (int i = 1; i <= n; i++) sum += square(i);
    return sum;
  }")
  (println "C calls Clojure:" (sum-squares 10))

  (defc sort-ints "#include <stdlib.h>
  void sort_ints(int *xs, int n, void *comparator) {
    qsort(xs, n, sizeof(int), comparator);
  }")
  (println "qsort with a Clojure comparator:" (sort-descending sort-ints [3 1 2 5 4]))

  (defc pick "static int increment(int x) { return x + 1; }
  static int twofold(int x) { return x * 2; }
  void *pick(int i) { return i ? twofold : increment; }")
  (println "C returns function pointers:"
           (mapv #((ffi/cfn (pick %) [:int] :int) 10) [0 1]))

  (defc p (str "double p(double x) { return " (polynomial [2 0 1 5]) "; }"))
  (println "C generated from [2 0 1 5]:" (p 3.0))

  (defc mandelbrot "int mandelbrot(double cr, double ci) {
    double x = 0, y = 0;
    int i = 0;
    while (i < 200 && x * x + y * y < 4) {
      double t = x * x - y * y + cr;
      y = 2 * x * y + ci;
      x = t;
      i++;
    }
    return i;
  }")
  (doseq [y (range -1.1 1.15 0.1)]
    (println (str/join (for [x (range -2.1 0.8 0.04)]
                         (nth " .:-=+*#%@" (min 9 (quot (mandelbrot x y) 5))))))))

(when (= *file* (System/getProperty "babashka.file"))
  (-main))
