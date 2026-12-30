(ns native-test
  "Builds a native image of babashka.ffi and runs test-native against it.

  The image is what decides the call path: the trampolines, the upcall
  shapes it registered and the errors for what it cannot call. None of that
  is observable from the JVM suite, and running the tests against a released
  babashka only reports the babashka.ffi that binary was built with.

  Needs GRAALVM_HOME and a C compiler, cc or on Windows cl.

  BABASHKA_LIBFFI decides whether the image links libffi. Unset or none, it
  does not, and a struct call and a variadic signature are expected to
  throw. Set to system, it links the libffi of the system with -lffi. Any
  other value is the path of a libffi archive or import library.

      bb test:native
      BABASHKA_LIBFFI=system bb test:native

  With --static, the image is fully static, linked with musl on Linux, and
  checks that babashka.ffi names static linking when it cannot load a
  library. Needs a GraalVM with musl support.

      bb test:native --static"
  (:require [babashka.deps :as deps]
            [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str]))

(def graalvm
  (or (System/getenv "GRAALVM_HOME")
      (do (binding [*out* *err*] (println "GRAALVM_HOME is not set"))
          (System/exit 1))))

(defn- graalvm-bin [program]
  (str (or (fs/which program {:paths [(str (fs/path graalvm "bin"))]})
           (throw (ex-info (str program " not found under " graalvm) {})))))

(def out (fs/path "target" "native"))
(def classes (fs/path out "classes"))
(def image (fs/path out (if (fs/windows?) "ffi-native-test.exe" "ffi-native-test")))

(def lib
  (str (fs/path "target"
                (cond (fs/windows?) "ffistructs.dll"
                      (str/starts-with? (System/getProperty "os.name") "Mac") "libffistructs.dylib"
                      :else "libffistructs.so"))))

(def version-libs
  (mapv #(str (fs/path "target" (str "version-" % (if (fs/windows?) ".dll" ".so")))) [1 2]))

(def version-fixture (str (fs/path "test-resources" "version_lib.c")))

(def fixture (str (fs/path "test-resources" "struct_lib.c")))

(def libffi
  (let [v (System/getenv "BABASHKA_LIBFFI")]
    (when-not (contains? #{nil "" "none"} v) v)))

(defn- step [title] (println "==" title))

(defn- classpath
  "The classpath of this project with alias, from the Clojure CLI that
  babashka carries. It prints the path itself and starts no process."
  [alias]
  (str/trim (with-out-str (deps/clojure ["-Spath" (str "-A" alias)]))))

(defn- clojure
  "Runs Clojure with args through the same CLI and waits for it."
  [& args]
  (-> (deps/clojure (vec args)) deref p/check))

(defn -main [& args]
  (let [static? (= "--static" (first args))
        libffi (when-not static? libffi)]
    (fs/delete-tree out)
    (fs/create-dirs classes)

    (when-not static?
      (step "the fixture")
      (if (fs/windows?)
        (p/shell "cl" "/nologo" "/LD" fixture (str "/Fe:" lib)
                 (str "/Fo:" (fs/path "target" "ffistructs.obj")))
        (p/shell "cc" "-shared" "-fPIC" "-o" lib fixture))
      (doseq [[version out] (map vector [1 2] version-libs)]
        (if (fs/windows?)
          (p/shell "cl" "/nologo" "/LD" (str "/DVERSION=" version) version-fixture
                   (str "/Fe:" out) (str "/Fo:" out ".obj"))
          (p/shell "cc" "-shared" "-fPIC" (str "-DVERSION=" version) "-o" out version-fixture))))

    (step "javac")
    (let [sdk (classpath :native)
          cp (str/join fs/path-separator [sdk "test-native" (str classes)])]
      (p/shell (graalvm-bin "javac") "--release" "25" "-cp" sdk "-d" (str classes)
               "src-java/babashka/ffi/impl/FfiTrampoline.java"
               "src-java/babashka/ffi/impl/FfiTrampolineOrdered.java"
               "src-java/babashka/ffi/impl/Libffi.java"
               "src-java/babashka/ffi/impl/LibffiCapture.java"
               "src-java/babashka/ffi/impl/LibffiClosure.java")

      (step "compiling the namespaces")
      (clojure "-Scp" cp "-J--enable-native-access=ALL-UNNAMED"
               "-e" (pr-str (list 'binding ['*compile-path* (str classes)]
                                  '(compile 'babashka.ffi.native-test))))

      (step (str "native-image, " (cond static? "fully static"
                                        libffi (str "with libffi: " libffi)
                                        :else "without libffi")))
      (apply p/shell {:extra-env {"BABASHKA_FEATURE_LIBFFI" (str (boolean libffi))}}
             (graalvm-bin "native-image")
             "-cp" cp
             "--features=clj_easy.graal_build_time.InitClojureClasses"
             "-H:+UnlockExperimentalVMOptions"
             "-H:+ForeignAPISupport"
             "--enable-native-access=ALL-UNNAMED"
             "--no-fallback"
             "-O1"
             (concat
              ;; Windows assigns argument registers by position, so its image
              ;; loads the ordered trampolines, and the upcall shapes only they
              ;; need are in a metadata file of their own
              (when (fs/windows?)
                ["-H:ConfigurationResourceRoots=babashka/ffi/native-image-windows"])
              ;; babashka.ffi reads the variable when the image is built, and
              ;; loads the libffi bindings only then
              ["-EBABASHKA_FEATURE_LIBFFI"]
              (when static?
                ["--static" "--libc=musl"])
              (when (= "true" (System/getenv "FFI_TEST_MOSTLY_STATIC"))
                ["-H:+StaticExecutableWithDynamicLibC"])
              (when libffi
                (map #(str "-H:NativeLinkerOption=" %)
                     (if (= "system" libffi)
                       ["-lffi"]
                       ;; a static libffi: :error-code looks up ffi_call by name
                       [(str (fs/absolutize libffi))
                        (cond (fs/windows?) "/EXPORT:ffi_call"
                              (str/starts-with? (System/getProperty "os.name") "Mac")
                              "-Wl,-exported_symbol,_ffi_call"
                              :else "-Wl,--export-dynamic-symbol=ffi_call")])))
              ["-o" (str (fs/path out "ffi-native-test"))
               "babashka.ffi.native_test"])))

    (println "image size:" (fs/size image))
    (step "running the image")
    (if static?
      (p/shell (str (fs/absolutize image)) "--static")
      (apply p/shell (str (fs/absolutize image)) lib version-libs))))

(when (= *file* (System/getProperty "babashka.file"))
  (apply -main *command-line-args*))
