;; Query a Clojure vector of maps with SQL, through a SQLite virtual table.

(ns sqlite-vtab)

(require '[babashka.ffi :as ffi :refer [defcfn]])

(ffi/load-library {:mac "libsqlite3.dylib" :linux "libsqlite3.so.0"})

(defcfn sqlite3-open "sqlite3_open" [:string :pointer] :int)
(defcfn sqlite3-close "sqlite3_close" [:pointer] :int)
(defcfn sqlite3-errmsg "sqlite3_errmsg" [:pointer] :string)
(defcfn sqlite3-exec "sqlite3_exec" [:pointer :string :pointer :pointer :pointer] :int)
(defcfn sqlite3-create-module "sqlite3_create_module" [:pointer :string :pointer :pointer] :int)
(defcfn sqlite3-declare-vtab "sqlite3_declare_vtab" [:pointer :string] :int)
(defcfn sqlite3-result-int64 "sqlite3_result_int64" [:pointer :int64] :void)
(defcfn sqlite3-result-text "sqlite3_result_text" [:pointer :string :int :pointer] :void)

(def SQLITE-OK 0)
(def SQLITE-TRANSIENT (ffi/segment -1))

(def langs
  [{:name "clojure" :kind "jvm" :born 2007}
   {:name "babashka" :kind "native" :born 2019}
   {:name "squint" :kind "js" :born 2022}])
(def columns [:name :kind :born])

(def sqlite3-module
  [:struct (into [[:version :int]]
                 (map (fn [k] [k :pointer]))
                 [:create :connect :best-index :disconnect :destroy :open :close
                  :filter :next :eof :column :rowid :update :begin :sync :commit
                  :rollback :find-function :rename :savepoint :release
                  :rollback-to :shadow-name :integrity])])
(def vtab [:struct [[:module :pointer] [:n-ref :int] [:err-msg :pointer]]])
;; SQLite uses :vtab. The rest of the cursor belongs to the module.
(def cursor [:struct [[:vtab :pointer] [:row :int]]])
(def row (ffi/place cursor :row))

(def arena (ffi/shared-arena))

(def cursor-size (ffi/sizeof cursor))
(def pointer-size (ffi/sizeof :pointer))
(def int64-size (ffi/sizeof :int64))

(defn cursor-row [p]
  (ffi/read (ffi/reinterpret p cursor-size) row))
(defn set-cursor-row! [p n]
  (ffi/write (ffi/reinterpret p cursor-size) row n)
  SQLITE-OK)

(defn connect [db _aux _argc _argv pp-vtab _err]
  (ffi/write (ffi/reinterpret pp-vtab pointer-size) :pointer (ffi/alloc arena vtab))
  (sqlite3-declare-vtab db "create table langs (name text, kind text, born int)"))

(defn open [_vtab pp-cursor]
  (ffi/write (ffi/reinterpret pp-cursor pointer-size) :pointer (ffi/alloc arena cursor))
  SQLITE-OK)

(defn column [cur ctx i]
  (let [v (get-in langs [(cursor-row cur) (columns i)])]
    (if (string? v)
      (sqlite3-result-text ctx v -1 SQLITE-TRANSIENT)
      (sqlite3-result-int64 ctx v))
    SQLITE-OK))

(defn callback [f argtypes] (ffi/callback arena f argtypes :int))

;; An omitted method is NULL. A NULL :create makes the table available under the
;; module name, and a NULL :update makes it read-only.
(def module
  (ffi/alloc-from
   arena sqlite3-module
   {:connect (callback connect [:pointer :pointer :int :pointer :pointer :pointer])
    :best-index (callback (fn [_ _] SQLITE-OK) [:pointer :pointer])
    :disconnect (callback (fn [_] SQLITE-OK) [:pointer])
    :open (callback open [:pointer :pointer])
    :close (callback (fn [_] SQLITE-OK) [:pointer])
    :filter (callback (fn [cur _ _ _ _] (set-cursor-row! cur 0))
                      [:pointer :int :pointer :int :pointer])
    :next (callback (fn [cur] (set-cursor-row! cur (inc (cursor-row cur)))) [:pointer])
    :eof (callback (fn [cur] (if (< (cursor-row cur) (count langs)) 0 1)) [:pointer])
    :column (callback column [:pointer :pointer :int])
    :rowid (callback (fn [cur p]
                       (ffi/write (ffi/reinterpret p int64-size) :int64 (cursor-row cur))
                       SQLITE-OK)
                     [:pointer :pointer])}))

(def db
  (let [pp (ffi/alloc arena :pointer)]
    (assert (zero? (sqlite3-open ":memory:" pp)))
    (ffi/read pp :pointer)))

(def rows (atom []))
(def collect-row
  (ffi/callback arena
                (fn [_ n values _]
                  (let [values (ffi/reinterpret values (* n pointer-size))]
                    (swap! rows conj (ffi/read values [:array :string n])))
                  0)
                [:pointer :int :pointer :pointer] :int))

(defn query [sql]
  (reset! rows [])
  (when-not (zero? (sqlite3-exec db sql collect-row ffi/null ffi/null))
    (throw (ex-info (sqlite3-errmsg db) {:sql sql})))
  @rows)

(assert (zero? (sqlite3-create-module db "langs" module ffi/null)))

(def result (query "select name, born from langs where born > 2010 order by name desc"))
(println "langs born after 2010:" result)
(println (if (= [["squint" "2022"] ["babashka" "2019"]] result) "VTAB OK" "VTAB FAIL"))

(sqlite3-close db)
(.close arena)
