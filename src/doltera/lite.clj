(ns doltera.lite
  "Embedded DoltLite (https://github.com/dolthub/doltlite): a SQLite fork whose
  storage is a content-addressed prolly tree, so the database file carries Dolt
  version control — commits, branches, merges, history — with SQLite's SQL and
  no server.

  libdoltlite exports the stock sqlite3_* C API. That is what makes it easy to
  bind and also what makes it easy to bind WRONG: a process that also loads the
  system libsqlite3 (jolt-lang/db does) has two libraries answering to the same
  symbol names, and jolt resolves a plain defcfn by name across every declared
  library in load order. So nothing here binds by name. The library is opened
  with load-library, each function's address is looked up in THAT library's
  handle, and calls go through pointer-fn. libsqlite3 and libdoltlite then live
  side by side, each reached only by its own bindings.

  Where the library is: $DOLTLITE_LIB when set, otherwise the install script's
  ~/.local/lib or /usr/local/lib, Homebrew's lib, then the loader's own search.

  Queries are a string or a sqlvec ([sql & params], `?` placeholders). Rows are
  maps keyed by the column label as a lower-cased keyword, matching what
  jdbc.core answers over SQLite, so code written against one reads the other.
  Values: INTEGER -> long, REAL -> double, TEXT -> string, BLOB -> byte array,
  NULL -> nil.

  A connection is a map. Calls on one connection are serialized by its own lock,
  and the handle is opened FULLMUTEX, so sharing one across threads is safe if
  not concurrent. DoltLite allows one writer per file at a time; a second gets
  SQLITE_BUSY after the busy timeout."
  (:require [clojure.string :as str]
            [jolt.ffi :as ffi]))

;; --- the library -------------------------------------------------------------

(defn- candidates []
  (let [home (System/getProperty "user.home")
        env (System/getenv "DOLTLITE_LIB")
        os (str/lower-case (or (System/getProperty "os.name") ""))
        file (if (str/includes? os "mac") "libdoltlite.dylib" "libdoltlite.so")
        dirs [(str home "/.local/lib") "/usr/local/lib" "/opt/homebrew/lib" "/usr/lib"]]
    (vec (concat (when (seq env) [env])
                 (map #(str % "/" file) dirs)
                 [file]
                 (when-not (str/includes? os "mac") ["libdoltlite.so.0"])))))

(def ^:private library
  (delay
    (let [cs (candidates)]
      (try (ffi/load-library cs)
           (catch Throwable e
             (throw (ex-info (str "libdoltlite not found (tried " (str/join ", " cs)
                                  "). Install DoltLite or set DOLTLITE_LIB.")
                             {:candidates cs} e)))))))

(defn library-path
  "The libdoltlite file this process loaded, loading it if needed."
  []
  (:path @library))

(defn available?
  "Whether libdoltlite can be loaded here. Never throws."
  []
  (try (some? (library-path)) (catch Throwable _ false)))

(def ^:private symbol-names
  ["sqlite3_open_v2" "sqlite3_close_v2" "sqlite3_errmsg" "sqlite3_extended_errcode"
   "sqlite3_prepare_v2" "sqlite3_step" "sqlite3_finalize" "sqlite3_column_count"
   "sqlite3_column_name" "sqlite3_column_type" "sqlite3_column_text"
   "sqlite3_column_blob" "sqlite3_column_bytes" "sqlite3_column_int64"
   "sqlite3_column_double" "sqlite3_bind_text" "sqlite3_bind_blob"
   "sqlite3_bind_int64" "sqlite3_bind_double" "sqlite3_bind_null"
   "sqlite3_changes" "sqlite3_last_insert_rowid" "sqlite3_busy_timeout"
   "sqlite3_stmt_readonly"])

(def ^:private symbols
  (delay
    (let [lib @library]
      (into {}
            (for [s symbol-names]
              (let [addr (ffi/find-symbol lib s)]
                (when-not addr
                  (throw (ex-info (str (:path lib) " does not export " s) {:symbol s})))
                [s addr]))))))

(defn- sym [s] (get @symbols s))

;; One pointer-fn per signature; the function's address is the first argument.
;; open, close, prepare and step can wait (on the disk, on another writer under
;; busy_timeout), so they are :blocking and take their strings as pointers.
(def ^:private call-open      (ffi/pointer-fn [:pointer :pointer :int :pointer] :int :blocking))
(def ^:private call-close     (ffi/pointer-fn [:pointer] :int :blocking))
(def ^:private call-prepare   (ffi/pointer-fn [:pointer :pointer :int :pointer :pointer] :int :blocking))
(def ^:private call-step      (ffi/pointer-fn [:pointer] :int :blocking))
(def ^:private call-p->int    (ffi/pointer-fn [:pointer] :int))
(def ^:private call-p->int64  (ffi/pointer-fn [:pointer] :int64))
(def ^:private call-p->string (ffi/pointer-fn [:pointer] :string))
(def ^:private call-pi->int   (ffi/pointer-fn [:pointer :int] :int))
(def ^:private call-pi->int64 (ffi/pointer-fn [:pointer :int] :int64))
(def ^:private call-pi->dbl   (ffi/pointer-fn [:pointer :int] :double))
(def ^:private call-pi->str   (ffi/pointer-fn [:pointer :int] :string))
(def ^:private call-pi->ptr   (ffi/pointer-fn [:pointer :int] :pointer))
(def ^:private call-bind-text (ffi/pointer-fn [:pointer :int :string :int :iptr] :int))
(def ^:private call-bind-blob (ffi/pointer-fn [:pointer :int :pointer :int :iptr] :int))
(def ^:private call-bind-i64  (ffi/pointer-fn [:pointer :int :int64] :int))
(def ^:private call-bind-dbl  (ffi/pointer-fn [:pointer :int :double] :int))
(def ^:private call-pi->void  (ffi/pointer-fn [:pointer :int] :int))

(def ^:private SQLITE-OK 0)
(def ^:private SQLITE-ROW 100)
(def ^:private SQLITE-DONE 101)
(def ^:private SQLITE-TRANSIENT -1)
(def ^:private OPEN-FLAGS (bit-or 0x2 0x4 0x10000)) ; READWRITE | CREATE | FULLMUTEX
(def ^:private TY-INT 1) (def ^:private TY-FLOAT 2) (def ^:private TY-BLOB 4) (def ^:private TY-NULL 5)

(defn- with-c-string [s f]
  (let [p (ffi/string->ptr s)]
    (try (f p) (finally (ffi/free p)))))

;; --- connections -------------------------------------------------------------

(defn connection?
  "Whether x is a connection this namespace opened."
  [x]
  (and (map? x) (contains? x ::db)))

(defn- handle [conn]
  (or @(::db conn)
      (throw (ex-info "doltera.lite: connection is closed" {:path (:path conn)}))))

(defn- error [db what extra]
  (ex-info (str "doltlite " what ": " (call-p->string (sym "sqlite3_errmsg") db))
           (merge {:rc (call-p->int (sym "sqlite3_extended_errcode") db)
                   :doltera/sql-error true}
                  extra)))

(defn connect
  "Open the DoltLite database at `path` — a file, \":memory:\", or DoltLite's
  `file.db@branch` to open a branch. A map form takes :path and :busy-timeout-ms
  (default 5000). A file that does not exist is created in DoltLite format; a
  stock SQLite file opens on SQLite's B-tree engine, without version control."
  [path-or-opts]
  (let [{:keys [path busy-timeout-ms] :or {busy-timeout-ms 5000}}
        (if (map? path-or-opts) path-or-opts {:path path-or-opts})
        path (str path)
        pp (ffi/alloc (ffi/sizeof :pointer))]
    (try
      (let [rc (with-c-string path #(call-open (sym "sqlite3_open_v2") % pp OPEN-FLAGS ffi/null))
            db (ffi/read pp :pointer)]
        (when-not (= rc SQLITE-OK)
          (let [e (if (ffi/null? db)
                    (ex-info (str "doltlite open failed: " path) {:rc rc :path path})
                    (error db (str "open failed: " path) {:path path}))]
            (when-not (ffi/null? db) (call-close (sym "sqlite3_close_v2") db))
            (throw e)))
        (call-pi->int (sym "sqlite3_busy_timeout") db (int busy-timeout-ms))
        {::db (atom db) ::lock (Object.) :path path})
      (finally (ffi/free pp)))))

(defn close
  "Close the connection. Closing twice is a no-op."
  [conn]
  (locking (::lock conn)
    (when-let [db @(::db conn)]
      (reset! (::db conn) nil)
      (call-close (sym "sqlite3_close_v2") db)))
  nil)

;; --- statements --------------------------------------------------------------

(defn- bind! [db stmt params]
  (loop [i 1 ps (seq params)]
    (when ps
      (let [v (first ps)
            rc (cond
                 (nil? v)     (call-pi->void (sym "sqlite3_bind_null") stmt i)
                 (bytes? v)   (let [n (alength ^bytes v)
                                    p (ffi/alloc (max 1 n))]
                                (try
                                  (ffi/write-array p v)
                                  (call-bind-blob (sym "sqlite3_bind_blob") stmt i p n SQLITE-TRANSIENT)
                                  (finally (ffi/free p))))
                 (boolean? v) (call-bind-i64 (sym "sqlite3_bind_int64") stmt i (if v 1 0))
                 (int? v)     (call-bind-i64 (sym "sqlite3_bind_int64") stmt i v)
                 (number? v)  (call-bind-dbl (sym "sqlite3_bind_double") stmt i (double v))
                 (string? v)  (call-bind-text (sym "sqlite3_bind_text") stmt i v -1 SQLITE-TRANSIENT)
                 (keyword? v) (call-bind-text (sym "sqlite3_bind_text") stmt i (name v) -1 SQLITE-TRANSIENT)
                 :else        (call-bind-text (sym "sqlite3_bind_text") stmt i (str v) -1 SQLITE-TRANSIENT))]
        (when-not (= rc SQLITE-OK)
          (throw (error db (str "bind failed for parameter " i) {})))
        (recur (inc i) (next ps))))))

(defn- read-value [stmt i]
  (let [ty (call-pi->int (sym "sqlite3_column_type") stmt i)]
    (cond
      (= ty TY-INT)   (call-pi->int64 (sym "sqlite3_column_int64") stmt i)
      (= ty TY-FLOAT) (call-pi->dbl (sym "sqlite3_column_double") stmt i)
      (= ty TY-NULL)  nil
      (= ty TY-BLOB)  (let [p (call-pi->ptr (sym "sqlite3_column_blob") stmt i)
                            n (call-pi->int (sym "sqlite3_column_bytes") stmt i)]
                        (if (or (zero? n) (ffi/null? p)) (byte-array 0) (ffi/read-array p n)))
      :else           (call-pi->str (sym "sqlite3_column_text") stmt i))))

(defn- prepare [db sql]
  (let [pp (ffi/alloc (ffi/sizeof :pointer))]
    (try
      (let [rc (with-c-string sql #(call-prepare (sym "sqlite3_prepare_v2") db % -1 pp ffi/null))]
        (when-not (= rc SQLITE-OK)
          (throw (error db "prepare failed" {:sql sql})))
        (ffi/read pp :pointer))
      (finally (ffi/free pp)))))

(defn- run
  "Prepare, bind and step `q` to completion. Answers {:rows [...] :count n}
  where :count is the rows the statement changed."
  [conn q]
  (let [[sql & params] (if (vector? q) q [q])]
    (locking (::lock conn)
      (let [db (handle conn)
            stmt (prepare db sql)]
        (try
          (if (ffi/null? stmt)          ; empty or comment-only SQL
            {:rows [] :count 0}
            (do
              (bind! db stmt params)
              (let [ncol (call-p->int (sym "sqlite3_column_count") stmt)
                    ks (mapv #(keyword (str/lower-case
                                        (or (call-pi->str (sym "sqlite3_column_name") stmt %) "")))
                             (range ncol))
                    rows (loop [acc (transient [])]
                           (let [r (call-step (sym "sqlite3_step") stmt)]
                             (cond
                               (= r SQLITE-ROW)
                               (recur (conj! acc (loop [i 0 m (transient {})]
                                                   (if (= i ncol)
                                                     (persistent! m)
                                                     (recur (inc i) (assoc! m (nth ks i) (read-value stmt i)))))))
                               (= r SQLITE-DONE) (persistent! acc)
                               :else (throw (error db "step failed" {:sql sql})))))]
                {:rows rows
                 ;; sqlite3_changes keeps the LAST writing statement's
                 ;; count, so a read must not report it. A RETURNING insert
                 ;; has columns and is still a write.
                 :count (if (zero? (call-p->int (sym "sqlite3_stmt_readonly") stmt))
                          (call-p->int (sym "sqlite3_changes") db)
                          0)})))
          (finally
            (when-not (ffi/null? stmt) (call-p->int (sym "sqlite3_finalize") stmt))))))))

(defn query
  "Run a query; a vector of row maps (empty for a statement with no rows)."
  [conn q]
  (:rows (run conn q)))

(defn fetch
  "Alias for query, the jdbc.core spelling."
  [conn q]
  (query conn q))

(defn fetch-one
  "The first row of a query, or nil."
  [conn q]
  (first (query conn q)))

(defn execute!
  "Run a statement; the number of rows it changed."
  [conn q]
  (:count (run conn q)))

(defn changes
  "Rows changed by the last statement on this connection."
  [conn]
  (locking (::lock conn) (call-p->int (sym "sqlite3_changes") (handle conn))))

(defn last-insert-rowid [conn]
  (locking (::lock conn) (call-p->int64 (sym "sqlite3_last_insert_rowid") (handle conn))))

(defn transaction
  "Run f inside BEGIN ... COMMIT, rolling back on any throw. `mode` is
  \"IMMEDIATE\", \"EXCLUSIVE\" or nil for a deferred transaction."
  ([conn f] (transaction conn nil f))
  ([conn mode f]
   (locking (::lock conn)
     (execute! conn (if mode (str "BEGIN " mode) "BEGIN"))
     (try
       (let [v (f)]
         (execute! conn "COMMIT")
         v)
       (catch Throwable t
         (try (execute! conn "ROLLBACK") (catch Throwable _ nil))
         (throw t))))))

;; --- version control ---------------------------------------------------------
;;
;; DoltLite exposes Dolt's procedures as SQL functions (SELECT dolt_commit(...))
;; and its system tables as tables or table functions. A few common ones are
;; wrapped; the rest are a query away.

(defn- dolt-call [conn f args]
  (let [marks (str/join ", " (repeat (count args) "?"))]
    (-> (fetch-one conn (into [(str "SELECT " f "(" marks ") AS r")] args)) :r)))

(defn dolt-add
  "Stage tables: the names given, or everything with no names."
  [conn & tables]
  (dolt-call conn "dolt_add" (if (seq tables) (vec tables) ["-A"])))

(defn dolt-commit
  "Stage everything and commit it with `msg`. Answers the commit hash. More
  flags go after the message, as dolt_commit takes them (\"--allow-empty\")."
  [conn msg & flags]
  (dolt-call conn "dolt_commit" (into ["-A" "-m" msg] flags)))

(defn dolt-branch [conn name] (dolt-call conn "dolt_branch" [name]))
(defn dolt-checkout [conn name] (dolt-call conn "dolt_checkout" [name]))
(defn dolt-merge [conn name] (dolt-call conn "dolt_merge" [name]))
(defn dolt-tag [conn name] (dolt-call conn "dolt_tag" [name]))
(defn dolt-reset-hard
  ([conn] (dolt-call conn "dolt_reset" ["--hard"]))
  ([conn ref] (dolt-call conn "dolt_reset" ["--hard" ref])))

(defn active-branch [conn] (:b (fetch-one conn "SELECT active_branch() AS b")))
(defn dolt-status [conn] (query conn "SELECT * FROM dolt_status"))
(defn dolt-log [conn] (query conn "SELECT * FROM dolt_log"))
