(ns babashka.sqlite-test
  (:require [babashka.ffi :as ffi]
            [babashka.sqlite :as sq]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(deftest version-test
  (is (re-find #"^3\." (sq/version))))

(deftest query-test
  (sq/with-conn [db nil]
    (testing "ddl and insert report rows changed"
      (sq/execute! db "create table t (i integer, r real, s text, b blob)")
      (is (= 2
             (:rows-changed
              (sq/execute! db ["insert into t values (?, ?, ?, ?), (?, ?, ?, ?)"
                               1 1.5 "a" (byte-array [1 2 3])
                               2 2.5 nil nil])))))
    (testing "values come back typed per cell, NULL as nil"
      (let [[r1 r2] (sq/query db "select * from t order by i")]
        (is (= [1 1.5 "a"] [(:i r1) (:r r1) (:s r1)]))
        (is (= [1 2 3] (vec (:b r1))))
        (is (= [2 2.5 nil nil] [(:i r2) (:r r2) (:s r2) (:b r2)]))))
    (testing "multibyte text round trip: byte length, not char count"
      (is (= [{:s "héllo wörld ✓"}]
             (sq/query db ["select ? s" "héllo wörld ✓"]))))
    (testing "booleans bind as integers"
      (is (= [{:v 1}] (sq/query db ["select ? v" true]))))
    (testing "bad sql throws with the sqlite message"
      (is (thrown-with-msg? Exception #"sqlite3:"
                            (sq/query db "select nope from nothing"))))
    (testing "a failing statement leaves the connection usable"
      (is (thrown-with-msg? Exception #"sqlite3:"
                            (sq/query db ["select nope from nothing where x = ?" 1])))
      (is (= [{:one 1}] (sq/query db "select 1 one"))))))

(deftest create-function-test
  (sq/with-conn [db nil]
    (testing "a Clojure fn is callable from SQL"
      (sq/create-function! db "plus2" 1 #(+ % 2))
      (is (= [{:v 42}] (sq/query db "select plus2(40) v"))))
    (testing "string in, string out, multibyte"
      (sq/create-function! db "shout" 1 #(str (str/upper-case %) "!"))
      (is (= [{:v "HÉLLO!"}] (sq/query db ["select shout(?) v" "héllo"]))))
    (testing "functions apply over rows and nil flows through"
      (sq/execute! db "create table t (s text)")
      (sq/execute! db ["insert into t values (?), (?), (?)" "a" "b" nil])
      (sq/create-function! db "tag" 1 #(some->> % (str "x-")))
      (is (= [{:v "x-a"} {:v "x-b"} {:v nil}]
             (sq/query db "select tag(s) v from t"))))
    (testing "variadic nargs -1"
      (sq/create-function! db "sum_all" -1 (fn [& xs] (reduce + 0 xs)))
      (is (= [{:v 6}] (sq/query db "select sum_all(1, 2, 3) v"))))
    (testing "an exception in the fn becomes a SQL error, connection survives"
      (sq/create-function! db "boom" 0 #(throw (ex-info "kapow" {})))
      (is (thrown-with-msg? Exception #"kapow"
                            (sq/query db "select boom()")))
      (is (= [{:one 1}] (sq/query db "select 1 one"))))
    (testing "deterministic opt registers fine"
      (sq/create-function! db "det" 1 inc {:deterministic true})
      (is (= [{:v 2}] (sq/query db "select det(1) v"))))))

(deftest rowid-and-transaction-test
  (sq/with-conn [db nil]
    (sq/execute! db "create table t (id integer primary key, s text)")
    (testing "execute! reports the generated rowid"
      (is (= 1 (:last-insert-rowid (sq/execute! db ["insert into t (s) values (?)" "a"]))))
      (is (= 2 (:last-insert-rowid (sq/execute! db ["insert into t (s) values (?)" "b"])))))
    (testing "with-transaction commits and returns the body value"
      (is (= :done (sq/with-transaction db
                     (sq/execute! db ["insert into t (s) values (?)" "c"])
                     :done)))
      (is (= [{:n 3}] (sq/query db "select count(*) n from t"))))
    (testing "a throw rolls back everything since begin"
      (is (thrown-with-msg? Exception #"kaboom"
                            (sq/with-transaction db
                              (sq/execute! db ["insert into t (s) values (?)" "d"])
                              (throw (ex-info "kaboom" {})))))
      (is (= [{:n 3}] (sq/query db "select count(*) n from t"))))))

(deftest create-aggregate-test
  (sq/with-conn [db nil]
    (sq/execute! db "create table m (grp text, v integer)")
    (sq/execute! db ["insert into m values (?,?), (?,?), (?,?), (?,?)"
                     "a" 2 "a" 3 "b" 5 "b" 7])
    (testing "reduce-style aggregate over group by"
      (sq/create-aggregate! db "product" {:init 1 :step (fn [acc v] (* acc v))})
      (is (= [{:grp "a" :p 6} {:grp "b" :p 35}]
             (sq/query db "select grp, product(v) p from m group by grp order by grp"))))
    (testing ":finish maps the accumulator, zero rows give (finish init)"
      (sq/create-aggregate! db "cnt2"
                            {:init 0
                             :step (fn [acc _] (inc acc))
                             :finish #(* 2 %)})
      (is (= [{:c 8}] (sq/query db "select cnt2(v) c from m")))
      (is (= [{:c 0}] (sq/query db "select cnt2(v) c from m where v > 100"))))
    (testing "an exception in step becomes a SQL error"
      (sq/create-aggregate! db "bad" {:init 0 :step (fn [_ _] (throw (ex-info "agg-boom" {})))})
      (is (thrown-with-msg? Exception #"agg-boom"
                            (sq/query db "select bad(v) from m"))))))

(deftest nargs-default-test
  (sq/with-conn [db nil]
    (testing "create-function! without nargs is variadic"
      (sq/create-function! db "plus" (fn [& xs] (reduce + 0 xs)))
      (is (= [{:a 3 :b 6}] (sq/query db "select plus(1,2) a, plus(1,2,3) b"))))))

(deftest interrupt-test
  (sq/with-conn [db nil]
    (testing "interrupt! from another thread aborts a running query"
      ;; sqlite3_interrupt is a no-op when no statement is running, so wait
      ;; until the query calls started before interrupting
      (let [started (promise)
            _ (sq/create-function! db "started" 1 #(do (deliver started true) %))
            fut (future
                  (try (sq/query db "with recursive c(x) as
                                     (select started(1) union all select x+1 from c limit 100000000)
                                     select count(*) n from c")
                       :finished
                       (catch clojure.lang.ExceptionInfo e (ex-data e))))]
        (try
          (when (is (true? (deref started 10000 :timeout)))
            (sq/interrupt! db)
            (is (= {:code 9 :extended-code 9}
                   (select-keys (deref fut 10000 :timeout) [:code :extended-code]))))
          ;; the limit bounds the query: wait for it so with-conn never
          ;; closes the connection under a running statement
          (finally @fut))))))

(deftest open-v2-test
  (testing "read-only refuses writes but reads"
    (let [path (str (System/getProperty "java.io.tmpdir")
                    "/babashka-sqlite-ro-" (System/currentTimeMillis) ".db")]
      (sq/execute! path "create table k (v integer)")
      (sq/execute! path "insert into k values (7)")
      (let [db (sq/open path {:read-only true})]
        (try
          (is (= [{:v 7}] (sq/query db "select * from k")))
          (is (thrown-with-msg? Exception #"sqlite3:"
                                (sq/execute! db "insert into k values (8)")))
          (finally (sq/close! db)))))))

(defn- tmp-db-path [label]
  (let [path (str (System/getProperty "java.io.tmpdir")
                  "/babashka-sqlite-" label "-" (System/nanoTime) ".db")]
    (.deleteOnExit (java.io.File. path))
    path))

(defn- error-of
  "Calls f and returns the ex-data and message of the ex-info it throws, or
  :no-error."
  [f]
  (try (f) :no-error
       (catch clojure.lang.ExceptionInfo e
         (assoc (ex-data e) :message (ex-message e)))))

(defn- codes [err]
  (select-keys err [:code :extended-code]))

(deftest error-code-test
  (testing "a syntax error carries SQLITE_ERROR"
    (sq/with-conn [db nil]
      (let [err (error-of #(sq/query db "select nope from nothing"))]
        (is (= {:code 1 :extended-code 1} (codes err)))
        (is (= "select nope from nothing" (:sql err))))))
  (testing "a UNIQUE violation carries SQLITE_CONSTRAINT and SQLITE_CONSTRAINT_UNIQUE"
    (sq/with-conn [db nil]
      (sq/execute! db "create table u (v text unique)")
      (sq/execute! db "insert into u values ('a')")
      (is (= {:code 19 :extended-code 2067}
             (codes (error-of #(sq/execute! db "insert into u values ('a')")))))))
  (testing "binding past the last parameter carries SQLITE_RANGE"
    (sq/with-conn [db nil]
      (let [err (error-of #(sq/query db ["select ?" 1 2]))]
        (is (= {:code 25 :extended-code 25} (codes err)))
        (is (= 2 (:param err))))))
  (testing "a write lock held by another connection gives SQLITE_BUSY"
    (let [path (tmp-db-path "busy")]
      (sq/with-conn [a path]
        (sq/with-conn [b path]
          (sq/execute! a "create table t (i integer)")
          (sq/execute! b "pragma busy_timeout = 0")
          (sq/execute! a "begin immediate")
          (try
            (is (= {:code 5 :extended-code 5}
                   (codes (error-of #(sq/execute! b "begin immediate")))))
            (finally (sq/execute! a "rollback")))))))
  (testing "a write on a read-only connection gives SQLITE_READONLY"
    (let [path (tmp-db-path "ro")]
      (sq/execute! path "create table k (v integer)")
      (let [db (sq/open path {:read-only true})]
        (try
          (is (= {:code 8 :extended-code 8}
                 (codes (error-of #(sq/execute! db "insert into k values (1)")))))
          (finally (sq/close! db))))))
  (testing "opening a missing file read-only gives SQLITE_CANTOPEN"
    (let [path (tmp-db-path "missing")
          err (error-of #(sq/open path {:read-only true}))]
      (is (= {:code 14 :extended-code 14} (codes err)))
      (is (= path (:path err)))))
  (testing "an exception in a SQL function gives SQLITE_ERROR"
    (sq/with-conn [db nil]
      (sq/create-function! db "boom" 0 #(throw (ex-info "kapow" {})))
      (let [err (error-of #(sq/query db "select boom()"))]
        (is (= {:code 1 :extended-code 1} (codes err)))
        (is (re-find #"kapow" (:message err))))))
  (testing "a refused registration reports its own code, not an earlier error"
    (sq/with-conn [db nil]
      ;; leaves "no such column" in the connection's error state
      (error-of #(sq/query db "select nope"))
      ;; a function name over 255 bytes is refused by every sqlite build
      (let [err (error-of #(sq/create-function! db (apply str (repeat 300 "x")) 1 identity))]
        (is (= {:code 21 :extended-code 21} (codes err)))
        (is (not (re-find #"no such column" (:message err))))))))

(deftest path-test
  (testing "a string db opens and closes around the call"
    (let [path (str (System/getProperty "java.io.tmpdir")
                    "/babashka-sqlite-test-" (System/currentTimeMillis) ".db")]
      (sq/execute! path "create table k (answer integer)")
      (sq/execute! path "insert into k values (42)")
      (is (= [{:answer 42}] (sq/query path "select * from k"))))))

(defn- refused-registration
  "Returns a function that registers something this sqlite refuses, or nil
  when it refuses none of them. Which registrations get rejected depends on
  the build: winsqlite3 raises SQLITE_MAX_FUNCTION_ARG, so it accepts an
  argument count that other builds refuse. The 255-byte limit on a function
  name is a constant in sqlite's core, so it holds everywhere."
  []
  (sq/with-conn [probe nil]
    (first (for [f [#(sq/create-function! % (apply str (repeat 300 "x")) 1 identity)
                    #(sq/create-function! % "too_wide" 200 identity)]
                 :when (try (f probe) false (catch Exception _ true))]
             f))))

(deftest failed-registration-test
  (if-let [refuse! (refused-registration)]
    (sq/with-conn [db nil]
      (testing "a registration that sqlite refuses does not keep its callbacks"
        (dotimes [_ 20]
          (is (thrown? Exception (refuse! db))))
        ;; each failure closed its own arena, so nothing accumulated
        (is (zero? (count @(:arenas db)))))
      (testing "a registration that succeeds is still released by close!"
        (sq/create-function! db "ok" 1 inc)
        (is (= 1 (count @(:arenas db))))
        (is (= [{:v 2}] (sq/query db "select ok(1) v")))))
    (println "failed registration skipped: this sqlite refused none of the probes")))

(deftest multi-statement-test
  (sq/with-conn [db nil]
    (testing "execute! with two statements throws and runs neither"
      (let [err (error-of #(sq/execute! db "create table a (i integer); create table b (i integer)"))]
        (is (re-find #"execute-batch!" (str (:message err))))
        (is (= "create table a (i integer); create table b (i integer)" (:sql err))))
      (is (= [] (sq/query db "select name from sqlite_master"))))
    (testing "query with two statements throws, with or without parameters"
      (is (re-find #"execute-batch!" (str (:message (error-of #(sq/query db "select 1 x; select 2 y"))))))
      (is (re-find #"execute-batch!" (str (:message (error-of #(sq/query db ["select ? x; select 2 y" 1])))))))
    (testing "multibyte text before the second statement"
      (is (re-find #"execute-batch!" (str (:message (error-of #(sq/query db "select 'é✓' s; select 2"))))))
      (is (= [{:s "é✓"}] (sq/query db "select 'é✓' s;"))))
    (testing "multibyte text whose extra UTF-8 bytes outnumber the trailing statement"
      ;; five 3-byte characters add 10 bytes; the tail " select 2" is 9 characters
      (is (re-find #"execute-batch!" (str (:message (error-of #(sq/query db "select '✓✓✓✓✓' s; select 2"))))))
      (is (re-find #"execute-batch!" (str (:message (error-of #(sq/query db "select '✓✓✓✓✓' s;select 2")))))))
    (testing "a trailing comment after multibyte text reaches the byte-offset tail check"
      ;; '✓✓' adds 4 bytes; a character count would cut " /*x*/" to " /"
      (is (= [{:s "✓✓"}] (sq/query db "select '✓✓' s; /*x*/"))))
    (testing "whitespace, comments and semicolons after the last statement are allowed"
      (doseq [sql ["select 1 one; " "select 1 one;\n" "select 1 one; -- done\n"
                   "select 1 one /* done */" "select 1 one;;" "select 1 one; /* unterminated"
                   "; select 1 one" "-- lead;\nselect 1 one"]]
        (is (= [{:one 1}] (sq/query db sql)) sql)))
    (testing "rejected SQL changes no connection setting, in either position"
      ;; these pragmas take effect when sqlite prepares them, before any step
      (doseq [[check sql] [["pragma cache_size" "select 1; pragma cache_size = 1234"]
                           ["pragma cache_size" "pragma cache_size = 1234; select 1"]
                           ["pragma foreign_keys" "select 1; pragma foreign_keys = 1"]
                           ["pragma foreign_keys" "pragma foreign_keys = 1; select 1"]
                           ["select 'a' like 'A' v" "select 1; pragma case_sensitive_like = 1"]
                           ["select 'a' like 'A' v" "pragma case_sensitive_like = 1; select 1"]]]
        ;; a fresh connection per case, so an earlier case cannot have set
        ;; the value already
        (sq/with-conn [c nil]
          (let [before (sq/query c check)]
            (is (re-find #"execute-batch!" (str (:message (error-of #(sq/execute! c sql))))) sql)
            (is (= before (sq/query c check)) sql)))))
    (testing "semicolons inside literals, identifiers, comments and trigger bodies"
      (is (= [{:s "a;b"}] (sq/query db "select 'a;b' s")))
      (is (= [{(keyword "x;y") 1}] (sq/query db "select 1 \"x;y\"")))
      (is (= [{:one 1}] (sq/query db "select 1 /* ; */ one")))
      (is (= [{:one 1}] (sq/query db "select 1 one -- ; select 2\n")))
      (sq/execute! db "create table src (i integer)")
      (sq/execute! db "create table log (i integer)")
      (sq/execute! db "create trigger copy after insert on src begin insert into log values (new.i); insert into log values (new.i * 10); end;")
      (sq/execute! db ["insert into src values (?)" 2])
      (is (= [{:i 2} {:i 20}] (sq/query db "select i from log order by i"))))))

(deftest nul-in-sql-test
  (sq/with-conn [db nil]
    (testing "SQL text with a NUL character throws before anything runs"
      (doseq [[label f] [["execute!" #(sq/execute! db "create table a (x)\u0000; create table b (x)")]
                         ["query" #(sq/query db "select 1 v;\u0000 select 2")]
                         ["execute-batch!" #(sq/execute-batch! db "create table c (x);\u0000 create table d (x)")]]]
        (let [err (error-of f)]
          (is (re-find #"NUL" (str (:message err))) label)
          (is (string? (:sql err)) label)))
      (is (= [] (sq/query db "select name from sqlite_master"))))))

(deftest execute-batch-test
  (sq/with-conn [db nil]
    (testing "a script of DDL and inserts runs every statement and returns nil"
      (is (nil? (sq/execute-batch! db "create table a (i integer);
                                       create table b (s text);
                                       insert into a values (1), (2);
                                       -- a comment between statements
                                       insert into b values ('é✓');")))
      (is (= [{:n 2}] (sq/query db "select count(*) n from a")))
      (is (= [{:s "é✓"}] (sq/query db "select s from b"))))
    (testing "rows from a select in the script are discarded"
      (is (nil? (sq/execute-batch! db "select * from a; insert into a values (3)")))
      (is (= [{:n 3}] (sq/query db "select count(*) n from a"))))
    (testing "a failing statement throws with codes; statements before it stay applied"
      (let [sql "insert into a values (4); insert into nope values (1); insert into a values (5)"
            err (error-of #(sq/execute-batch! db sql))]
        (is (= {:code 1 :extended-code 1} (codes err)))
        (is (re-find #"no such table: nope" (:message err)))
        (is (= sql (:sql err))))
      (is (= [{:i 4}] (sq/query db "select i from a where i > 3"))))
    (testing "an empty or comment-only script does nothing"
      (is (nil? (sq/execute-batch! db "")))
      (is (nil? (sq/execute-batch! db "  -- nothing here\n"))))
    (testing "a path opens and closes a connection for the script"
      (let [path (tmp-db-path "batch")]
        (sq/execute-batch! path "create table k (v integer); insert into k values (7)")
        (is (= [{:v 7}] (sq/query path "select v from k")))))))

(defn- close-stmt [st] (.close ^java.lang.AutoCloseable st))

(deftest prepare-test
  (sq/with-conn [db nil]
    (sq/execute! db "create table t (id integer primary key, s text unique)")
    (testing "execute! runs a prepared insert many times with new parameters"
      (with-open [ins (sq/prepare db "insert into t (id, s) values (?, ?)")]
        (is (= {:rows-changed 1 :last-insert-rowid 1} (sq/execute! ins [1 "a"])))
        (is (= {:rows-changed 1 :last-insert-rowid 2} (sq/execute! ins [2 "b"])))
        (dotimes [i 50] (sq/execute! ins [(+ 10 i) (str "x" i)])))
      (is (= [{:n 52}] (sq/query db "select count(*) n from t"))))
    (testing "query runs a prepared select, with and without parameters"
      (with-open [one (sq/prepare db "select s from t where id = ?")
                  all (sq/prepare db "select count(*) n from t")]
        (is (= [{:s "a"}] (sq/query one [1])))
        (is (= [{:s "b"}] (sq/query one [2])))
        (is (= [] (sq/query one [999])))
        (is (= [{:n 52}] (sq/query all)))
        (is (= [{:n 52}] (sq/query all [])))
        (is (map? (sq/execute! all)))))
    (testing "bindings do not carry over: a parameter left unbound is NULL"
      (with-open [st (sq/prepare db "select ?1 a, ?2 b")]
        (is (= [{:a 1 :b 2}] (sq/query st [1 2])))
        (is (= [{:a 3 :b nil}] (sq/query st [3])))))
    (testing "a failed step leaves the statement usable"
      (with-open [ins (sq/prepare db "insert into t (id, s) values (?, ?)")]
        (let [err (error-of #(sq/execute! ins [100 "a"]))]
          (is (= {:code 19 :extended-code 2067} (codes err)))
          (is (= "insert into t (id, s) values (?, ?)" (:sql err))))
        (is (= 1 (:rows-changed (sq/execute! ins [101 "fresh"]))))))
    (testing "a failed bind leaves the statement usable"
      (with-open [st (sq/prepare db "select ? v")]
        (let [err (error-of #(sq/query st [1 2]))]
          (is (= {:code 25 :extended-code 25} (codes err)))
          (is (= "select ? v" (:sql err))))
        ;; the failed run bound 1 to the first slot before the second failed
        (is (= [{:v nil}] (sq/query st)))
        (is (= [{:v 7}] (sq/query st [7])))
        (is (re-find #"cannot bind" (str (:message (error-of #(sq/query st [(Object.)]))))))
        (is (= [{:v 8}] (sq/query st [8])))))
    (testing "a failed step clears the bindings too"
      (sq/create-function! db "fail_on_one" 1 #(if (= 1 %) (throw (ex-info "one" {})) %))
      (with-open [st (sq/prepare db "select fail_on_one(?) v")]
        (is (re-find #"one" (str (:message (error-of #(sq/query st [1]))))))
        (is (= [{:v nil}] (sq/query st)))))
    (testing "column names follow a schema change"
      (sq/execute! db "create table w (a integer)")
      (sq/execute! db "insert into w values (1)")
      (with-open [st (sq/prepare db "select * from w")]
        (is (= [{:a 1}] (sq/query st)))
        (sq/execute! db "alter table w add column b integer")
        (is (= [{:a 1 :b nil}] (sq/query st)))))
    (testing "a closed statement throws, and closing twice does nothing"
      (let [st (sq/prepare db "select 1 one")]
        (is (= [{:one 1}] (sq/query st)))
        (close-stmt st)
        (close-stmt st)
        (is (re-find #"closed" (str (:message (error-of #(sq/query st))))))
        (is (re-find #"closed" (str (:message (error-of #(sq/execute! st []))))))))
    (testing "prepare checks its SQL like query does"
      (is (re-find #"execute-batch!" (str (:message (error-of #(sq/prepare db "select 1; select 2"))))))
      (is (re-find #"NUL" (str (:message (error-of #(sq/prepare db "select 1\u0000"))))))
      (is (= {:code 1 :extended-code 1} (codes (error-of #(sq/prepare db "select nope from nothing")))))
      (is (re-find #"no statement" (str (:message (error-of #(sq/prepare db ""))))))
      (is (re-find #"no statement" (str (:message (error-of #(sq/prepare db "  -- nothing\n")))))))
    (testing "prepare needs a connection from open"
      (is (re-find #"connection" (str (:message (error-of #(sq/prepare nil "select 1"))))))
      (is (re-find #"connection" (str (:message (error-of #(sq/prepare (tmp-db-path "prepare") "select 1")))))))
    (testing "query without SQL needs a statement"
      (is (re-find #"statement" (str (:message (error-of #(sq/query db))))))))
  (testing "the same name works inside with-transaction"
    (sq/with-conn [db nil]
      (sq/execute! db "create table k (v integer)")
      (with-open [ins (sq/prepare db "insert into k values (?)")]
        (sq/with-transaction db (dotimes [i 100] (sq/execute! ins [i]))))
      (is (= [{:n 100}] (sq/query db "select count(*) n from k"))))))

(deftest prepare-interrupt-test
  (sq/with-conn [db nil]
    (let [started (promise)
          _ (sq/create-function! db "started" 1 #(do (deliver started true) %))
          st (sq/prepare db "with recursive c(x) as
                             (select started(1) union all select x+1 from c
                              limit coalesce(?, 3))
                             select count(*) n from c")
          fut (future
                (try (sq/query st [100000000]) :finished
                     (catch clojure.lang.ExceptionInfo e (ex-data e))))]
      (try
        (testing "interrupt! aborts a running prepared statement"
          (when (is (true? (deref started 10000 :timeout)))
            (sq/interrupt! db)
            (is (= {:code 9 :extended-code 9}
                   (select-keys (deref fut 10000 :timeout) [:code :extended-code])))))
        (finally @fut))
      (testing "the interrupted statement runs again, with its bindings cleared"
        ;; left bound, the limit would still be 100000000
        (is (= [{:n 3}] (sq/query st))))
      (close-stmt st))))

(deftest prepare-threads-test
  (sq/with-conn [db nil]
    (testing "two threads share one statement; every result matches its parameters"
      (with-open [st (sq/prepare db "select ? a, ? b")]
        (let [run (fn [k] (future (every? (fn [i] (= [{:a k :b i}] (sq/query st [k i])))
                                          (range 2000))))
              a (run 1)
              b (run 2)]
          (is (true? (deref a 60000 :timeout)))
          (is (true? (deref b 60000 :timeout))))))))

(deftest prepare-reentry-test
  (sq/with-conn [db nil]
    (let [mode (atom nil)
          self (atom nil)
          _ (sq/create-function! db "reenter" 1
                                 (fn [x]
                                   (case @mode
                                     :query (sq/query @self [x])
                                     :close (close-stmt @self)
                                     nil)
                                   x))
          st (sq/prepare db "select reenter(?) v")]
      (reset! self st)
      (testing "a SQL function cannot run the statement it runs inside"
        (reset! mode :query)
        (is (re-find #"running" (str (:message (error-of #(sq/query st [1]))))))
        (reset! mode nil)
        (is (= [{:v 2}] (sq/query st [2]))))
      (testing "a SQL function cannot close the statement it runs inside"
        (reset! mode :close)
        (is (re-find #"running" (str (:message (error-of #(sq/query st [3]))))))
        (reset! mode nil)
        (is (= [{:v 4}] (sq/query st [4]))))
      (close-stmt st))))

(deftest close-test
  (testing "close! finalizes the connection's open statements"
    (let [db (sq/open nil)
          a (sq/prepare db "select 1 one")
          b (sq/prepare db "select 2 two")]
      (is (= [{:one 1}] (sq/query a)))
      (is (nil? (sq/close! db)))
      (is (re-find #"closed" (str (:message (error-of #(sq/query a))))))
      (is (re-find #"closed" (str (:message (error-of #(sq/query b))))))
      (close-stmt a)))
  (testing "a statement closed before close! is not finalized again"
    (let [db (sq/open nil)
          a (sq/prepare db "select 1 one")]
      (close-stmt a)
      (is (nil? (sq/close! db)))))
  (testing "close! inside a SQL function throws, and the connection stays usable"
    ;; before, close! returned normally here and the next call crashed the process
    (let [db (sq/open nil)]
      (try
        (sq/create-function! db "closeit" 1 (fn [x] (sq/close! db) x))
        (sq/create-function! db "plus1" 1 inc)
        (is (re-find #"running" (str (:message (error-of #(sq/query db "select closeit(1) v"))))))
        (is (= [{:v 2}] (sq/query db "select plus1(1) v")))
        (finally (sq/close! db))))))

(deftest commit-failure-test
  ;; rollback-journal mode: a reader's SHARED lock blocks the writer's commit
  (let [path (tmp-db-path "commit")
        _ (sq/execute! path "create table t (i integer)")
        a (sq/open path)
        b (sq/open path)]
    (try
      (testing "execute! with RETURNING counts its row when it completes"
        (is (= 1 (:rows-changed (sq/execute! a "insert into t values (0) returning i")))))
      (sq/execute! a "pragma busy_timeout = 50")
      (sq/execute! b "begin")
      (sq/query b "select count(*) n from t")
      (testing "a write that cannot commit throws instead of reporting success"
        (is (= 5 (:code (error-of #(sq/execute! a "insert into t values (1) returning i")))))
        (with-open [st (sq/prepare a "insert into t values (?) returning i")]
          (is (= 5 (:code (error-of #(sq/execute! st [2])))))
          (sq/execute! b "commit")
          (testing "and the statement runs again once the lock is gone"
            (is (= 1 (:rows-changed (sq/execute! st [3])))))))
      (is (= [{:i 0} {:i 3}] (sq/query a "select i from t order by i")))
      (finally (sq/close! a) (sq/close! b)))))

(ffi/defcfn ^:private raw-prepare "sqlite3_prepare_v2" [:pointer :string :int :pointer :pointer] :int)
(ffi/defcfn ^:private raw-finalize "sqlite3_finalize" [:pointer] :int)

(deftest close-guard-test
  (testing "close! refuses while another thread runs a query, and leaves everything usable"
    (let [db (sq/open nil)
          entered (promise)
          release (promise)]
      (sq/create-function! db "hold" 1 (fn [x] (deliver entered true) (deref release 3000 :timeout) x))
      (let [sibling (sq/prepare db "select 2 two")
            fut (future (sq/query db "select hold(1) v"))]
        (try
          (when (is (true? (deref entered 10000 :timeout)))
            (let [t0 (System/nanoTime)
                  err (error-of #(sq/close! db))]
              (is (re-find #"running" (str (:message err))))
              ;; refused at once, not after the hold times out
              (is (< (/ (- (System/nanoTime) t0) 1e6) 1000))))
          (finally (deliver release true)))
        (is (= [{:v 1}] (deref fut 10000 :timeout)))
        (is (= [{:two 2}] (sq/query sibling)))
        (is (nil? (sq/close! db))))))
  (testing "close! twice does nothing; a closed connection throws"
    (let [db (sq/open nil)]
      (is (nil? (sq/close! db)))
      (is (nil? (sq/close! db)))
      (is (re-find #"closed" (str (:message (error-of #(sq/query db "select 1"))))))
      (is (re-find #"closed" (str (:message (error-of #(sq/prepare db "select 1"))))))
      (is (re-find #"closed" (str (:message (error-of #(sq/execute-batch! db "select 1"))))))
      (is (re-find #"closed" (str (:message (error-of #(sq/create-function! db "f" 1 inc))))))
      (is (re-find #"closed" (str (:message (error-of #(sq/create-aggregate! db "agg" 1 {:init 0 :step + :finish identity}))))))
      (is (re-find #"closed" (str (:message (error-of #(sq/interrupt! db))))))))
  (testing "a failed sqlite3_close throws with its code and keeps the functions alive"
    (let [db (sq/open nil)]
      (sq/create-function! db "plus1" 1 inc)
      (with-open [arena (ffi/confined-arena)]
        ;; a statement this library does not know about keeps sqlite3_close busy
        (let [pstmt (ffi/alloc arena :pointer)
              _ (is (zero? (raw-prepare (:db db) "select 1" -1 pstmt ffi/null)))
              raw (ffi/read pstmt :pointer)]
          (is (= {:code 5 :extended-code 5} (codes (error-of #(sq/close! db)))))
          (is (= [{:v 2}] (sq/query db "select plus1(1) v")))
          (raw-finalize raw)))
      (is (nil? (sq/close! db))))))
