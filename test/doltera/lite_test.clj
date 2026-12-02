(ns doltera.lite-test
  "Checks for doltera.lite, the embedded DoltLite driver. Needs libdoltlite
  (DOLTLITE_LIB names it explicitly) and nothing else: no server, no network.
  Every check runs in a fresh temp directory or in :memory:."
  (:require [clojure.string :as str]
            [doltera.lite :as lite]))

(def failures (atom 0))

(defn check [label expected actual]
  (if (= expected actual)
    (println "  ok  " label)
    (do (swap! failures inc)
        (println "  FAIL" label "— expected" (pr-str expected) "got" (pr-str actual)))))

(defn thrown-message [f]
  (try (f) nil (catch Throwable e (ex-message e))))

(defn temp-path [name]
  (let [dir (str (System/getProperty "java.io.tmpdir") "/doltera-lite-" (System/nanoTime))]
    (.mkdirs (java.io.File. dir))
    (str dir "/" name)))

(defn run-basic-checks []
  (println "  --- sql over :memory:")
  (let [c (lite/connect ":memory:")]
    (try
      (check "connection is recognised" true (lite/connection? c))
      (check "a plain map is not a connection" false (lite/connection? {:close (fn [])}))
      (check "select literal" [{:x 1}] (lite/query c "select 1 as x"))
      (check "keys are lower-cased keywords" [{:v "a"}] (lite/query c "select 'a' as V"))
      (check "ddl affects nothing" 0
             (lite/execute! c "create table t (id integer primary key autoincrement, v text, f real, b blob)"))
      (check "multi-row insert counts rows" 2
             (lite/execute! c ["insert into t (v, f) values (?, ?), (?, ?)" "a" 1.5 "b" nil]))
      (check "rows typed" [{:id 1 :v "a" :f 1.5 :b nil} {:id 2 :v "b" :f nil :b nil}]
             (lite/query c "select * from t order by id"))
      (check "fetch is query" (lite/query c "select id from t") (lite/fetch c "select id from t"))
      (check "fetch-one first row" {:n 2} (lite/fetch-one c "select count(*) as n from t"))
      (check "fetch-one of nothing" nil (lite/fetch-one c "select 1 where 0"))
      (check "aggregate label kept" [{(keyword "count(*)") 2}] (lite/query c "select count(*) from t"))
      (check "update counts rows" 2 (lite/execute! c "update t set v = 'z'"))
      (check "changes after update" 2 (lite/changes c))
      (check "a read after a write changes nothing" 0 (lite/execute! c "select * from t"))
      (lite/execute! c "create table src (n integer)")
      (lite/execute! c "create table audit (n integer)")
      (lite/execute! c "create trigger src_ai after insert on src begin insert into audit values (new.n); end")
      (check "trigger rows are not counted" 1 (lite/execute! c ["insert into src values (?)" 1]))
      (lite/execute! c ["insert into t (v) values (?)" "c"])
      (check "last-insert-rowid" 3 (lite/last-insert-rowid c))
      (check "insert returning via query" [{:id 4}]
             (lite/query c ["insert into t (v) values (?) returning id" "d"]))
      (check "execute! of a returning insert counts it" 1
             (lite/execute! c ["insert into t (v) values (?) returning id" "e"]))
      (check "blob round-trip" [1 2 3]
             (do (lite/execute! c ["insert into t (id, b) values (99, ?)" (byte-array [1 2 3])])
                 (vec (:b (lite/fetch-one c "select b from t where id = 99")))))
      (check "empty blob is an empty array" 0
             (alength ^bytes (:b (lite/fetch-one c "select x'' as b"))))
      (check "big integer" [{:x 9007199254740993}] (lite/query c "select 9007199254740993 as x"))
      (check "boolean param binds as 0/1" [{:x 1}] (lite/query c ["select ? as x" true]))
      (check "keyword param binds as its name" [{:x "k"}] (lite/query c ["select ? as x" :k]))
      (check "unicode text" [{:x "héllo ✓"}] (lite/query c ["select ? as x" "héllo ✓"]))
      (check "prepare error names the sql" true
             (boolean (some-> (thrown-message #(lite/query c "select * from nope"))
                              (str/includes? "no such table"))))
      (check "constraint error says UNIQUE" true
             (boolean (some-> (thrown-message #(lite/execute! c "insert into t (id) values (1)"))
                              (str/includes? "UNIQUE"))))
      (check "pragma user_version round-trip" 7
             (do (lite/execute! c "PRAGMA user_version = 7")
                 (-> (lite/fetch-one c "PRAGMA user_version") vals first)))

      (println "  --- transactions")
      (lite/transaction c (fn [] (lite/execute! c "insert into t (id, v) values (200, 'tx')")))
      (check "transaction commits" 1 (count (lite/query c "select * from t where id = 200")))
      (check "transaction rethrows" :threw
             (try (lite/transaction c (fn []
                                        (lite/execute! c "insert into t (id, v) values (201, 'boom')")
                                        (throw (ex-info "no" {}))))
                  (catch Throwable _ :threw)))
      (check "rollback discarded the insert" 0 (count (lite/query c "select * from t where id = 201")))

      (println "  --- fts5")
      (lite/execute! c "create virtual table d using fts5(body)")
      (lite/execute! c ["insert into d (body) values (?), (?)" "sidon proof" "tyre"])
      (check "fts5 match" [{:body "sidon proof"}]
             (lite/query c ["select body from d where d match ? order by bm25(d)" "sidon"]))
      (finally (lite/close c))))
  (check "close is idempotent" nil (let [c (lite/connect ":memory:")] (lite/close c) (lite/close c))))


(defn run-file-checks []
  (println "  --- a file database and its history")
  (let [path (temp-path "repo.db")
        c (lite/connect path)]
    (try
      (lite/execute! c "create table person (id integer primary key, name text)")
      (lite/execute! c ["insert into person values (?, ?)" 1 "ada"])
      (check "dolt-status sees the new table" true
             (boolean (some #(= "person" (:table_name %)) (lite/dolt-status c))))
      (let [hash (lite/dolt-commit c "add person")]
        (check "dolt-commit answers a commit hash" true
               (boolean (and (string? hash) (re-matches #"[0-9a-v]{32,40}" hash)))))
      (check "dolt-status is clean after commit" [] (lite/dolt-status c))
      (check "dolt-log has the commit first" "add person" (:message (first (lite/dolt-log c))))
      (check "active-branch" "main" (lite/active-branch c))
      (lite/dolt-branch c "feat")
      (lite/dolt-checkout c "feat")
      (check "checkout moved the branch" "feat" (lite/active-branch c))
      (lite/execute! c ["insert into person values (?, ?)" 2 "grace"])
      (lite/dolt-commit c "add grace")
      (lite/dolt-checkout c "main")
      (check "main does not see feat's row" 1 (count (lite/query c "select * from person")))
      (lite/dolt-merge c "feat")
      (check "merge brings it in" 2 (count (lite/query c "select * from person")))
      (finally (lite/close c))))
  (let [path (temp-path "reopen.db")]
    (let [c (lite/connect path)]
      (lite/execute! c "create table k (v text)")
      (lite/execute! c ["insert into k values (?)" "kept"])
      (lite/execute! c "PRAGMA user_version = 3")
      (lite/close c))
    (let [c (lite/connect path)]
      (try
        (check "rows persist across a reopen" [{:v "kept"}] (lite/query c "select v from k"))
        (check "user_version persists" 3 (-> (lite/fetch-one c "PRAGMA user_version") vals first))
        (finally (lite/close c))))))

(defn run-isolation-checks []
  (println "  --- symbol isolation from the system sqlite")
  (check "binds doltlite, not whatever sqlite3 the process has"
         true
         (str/includes? (:x (let [c (lite/connect ":memory:")]
                              (try (lite/fetch-one c "select dolt_version() as x")
                                   (finally (lite/close c)))))
                        "."))
  (check "library path is reported" true (string? (lite/library-path))))

(defn -main [& _]
  (run-basic-checks)
  (run-file-checks)
  (run-isolation-checks)
  (if (pos? @failures)
    (throw (ex-info "test failures" {:n @failures}))
    (println "all lite checks passed")))
