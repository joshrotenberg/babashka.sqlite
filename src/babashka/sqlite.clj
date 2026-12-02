(ns babashka.sqlite
  "Use SQLite from babashka through babashka.ffi. Pass SQL as a string or
  as a [sql & params] vector:

      (require '[babashka.sqlite :as sq])
      (sq/query \"app.db\" [\"select * from users where name = ?\" \"rich\"])

  A string file path opens and closes a connection for each call. nil uses an
  in-memory database. Keep one connection open for multiple operations:

      (sq/with-conn [db \"app.db\"]
        (sq/execute! db \"create table t (i integer, s text)\")
        (sq/query db \"select * from t\"))

  query and execute! run one statement. execute-batch! runs a script of
  several. prepare returns a statement to run many times with query and
  execute!.

  query returns a vector of row maps with keyword column names. Result values
  use longs, doubles, strings, byte arrays, and nil for the corresponding
  SQLite storage classes.

  When SQLite rejects an open, a statement, a parameter binding, or a function
  registration, the ex-info thrown holds :code (the primary SQLite result
  code, such as 5 for SQLITE_BUSY), :extended-code (such as 2067 for
  SQLITE_CONSTRAINT_UNIQUE), and the context of the call (:sql, :param,
  :path, or :function). For execute-batch!, :sql is the whole script.

  Errors that this library raises itself carry no codes: a value it cannot
  bind ({:value v}), SQL with more than one statement or a NUL character,
  empty SQL given to prepare ({:sql sql}), and a closed connection or
  statement."
  (:require [babashka.ffi :as ffi :refer [defcfn]]))

(ffi/load-library {:mac "libsqlite3.dylib"
                   :linux "libsqlite3.so.0"
                   ;; winsqlite3.dll ships with Windows itself
                   :windows ["sqlite3.dll" "winsqlite3.dll"]})

(defcfn ^:private c-initialize "sqlite3_initialize" [] :int)
(defcfn ^:private c-close "sqlite3_close" [:pointer] :int)
(defcfn ^:private c-errmsg "sqlite3_errmsg" [:pointer] :string)
(defcfn ^:private c-extended-errcode "sqlite3_extended_errcode" [:pointer] :int)
(defcfn ^:private c-errstr "sqlite3_errstr" [:int] :string)
(defcfn ^:private c-busy-timeout "sqlite3_busy_timeout" [:pointer :int] :int)
(defcfn ^:private c-prepare "sqlite3_prepare_v2" [:pointer :pointer :int :pointer :pointer] :int)
(defcfn ^:private c-exec "sqlite3_exec" [:pointer :string :pointer :pointer :pointer] :int)
(defcfn ^:private c-complete "sqlite3_complete" [:string] :int)
(defcfn ^:private c-finalize "sqlite3_finalize" [:pointer] :int)
(defcfn ^:private c-reset "sqlite3_reset" [:pointer] :int)
(defcfn ^:private c-clear-bindings "sqlite3_clear_bindings" [:pointer] :int)
(defcfn ^:private c-step "sqlite3_step" [:pointer] :int)
(defcfn ^:private c-changes "sqlite3_changes" [:pointer] :int)
(defcfn ^:private c-last-insert-rowid "sqlite3_last_insert_rowid" [:pointer] :int64)
(defcfn ^:private c-aggregate-context "sqlite3_aggregate_context" [:pointer :int] :pointer)
(defcfn ^:private c-column-count "sqlite3_column_count" [:pointer] :int)
(defcfn ^:private c-column-name "sqlite3_column_name" [:pointer :int] :string)
(defcfn ^:private c-column-type "sqlite3_column_type" [:pointer :int] :int)
(defcfn ^:private c-column-int64 "sqlite3_column_int64" [:pointer :int] :int64)
(defcfn ^:private c-column-double "sqlite3_column_double" [:pointer :int] :double)
(defcfn ^:private c-column-text "sqlite3_column_text" [:pointer :int] :string)
(defcfn ^:private c-column-blob "sqlite3_column_blob" [:pointer :int] :pointer)
(defcfn ^:private c-column-bytes "sqlite3_column_bytes" [:pointer :int] :int)
(defcfn ^:private c-bind-int64 "sqlite3_bind_int64" [:pointer :int :int64] :int)
(defcfn ^:private c-bind-double "sqlite3_bind_double" [:pointer :int :double] :int)
(defcfn ^:private c-bind-text "sqlite3_bind_text" [:pointer :int :string :int :pointer] :int)
(defcfn ^:private c-bind-blob "sqlite3_bind_blob" [:pointer :int :pointer :int :pointer] :int)
(defcfn ^:private c-bind-null "sqlite3_bind_null" [:pointer :int] :int)
(defcfn ^:private c-open-v2 "sqlite3_open_v2" [:string :pointer :int :pointer] :int)
(defcfn ^:private c-create-function "sqlite3_create_function_v2"
  [:pointer :string :int :int :pointer :pointer :pointer :pointer :pointer] :int)
(defcfn ^:private c-value-type "sqlite3_value_type" [:pointer] :int)
(defcfn ^:private c-value-int64 "sqlite3_value_int64" [:pointer] :int64)
(defcfn ^:private c-value-double "sqlite3_value_double" [:pointer] :double)
(defcfn ^:private c-value-text "sqlite3_value_text" [:pointer] :string)
(defcfn ^:private c-value-blob "sqlite3_value_blob" [:pointer] :pointer)
(defcfn ^:private c-value-bytes "sqlite3_value_bytes" [:pointer] :int)
(defcfn ^:private c-result-int64 "sqlite3_result_int64" [:pointer :int64] :void)
(defcfn ^:private c-result-double "sqlite3_result_double" [:pointer :double] :void)
(defcfn ^:private c-result-text "sqlite3_result_text" [:pointer :string :int :pointer] :void)
(defcfn ^:private c-result-blob "sqlite3_result_blob" [:pointer :pointer :int :pointer] :void)
(defcfn ^:private c-result-null "sqlite3_result_null" [:pointer] :void)
(defcfn ^:private c-result-error "sqlite3_result_error" [:pointer :string :int] :void)

;; SQLITE_TRANSIENT: sqlite must copy text and blob buffers during the bind
;; call, because the buffers babashka.ffi passes are freed when it returns.
;; It is the pseudo pointer (void*)-1, not a real address, so it is written
;; as a raw one
(def ^:private sqlite-transient (ffi/segment -1))

(defcfn version
  "Returns the SQLite library version."
  "sqlite3_libversion" [] :string)

;; builds compiled with SQLITE_OMIT_AUTOINIT (common for standalone
;; Windows dlls) crash in sqlite3_open unless the library is initialized
(defonce ^:private initialized (delay (c-initialize)))

(defn- sqlite-error
  "Builds the ex-info for a SQLite call on db that returned rc. data is the
  caller's context. Adds :code (the primary result code) and :extended-code.

  The connection's message and extended code describe the most recent failed
  call, which is usually this one. Some calls, such as
  sqlite3_create_function_v2 with bad arguments, fail without recording an
  error, so the connection still holds an older one. When its primary code
  does not match rc, the message and code come from rc instead."
  [db rc data]
  (let [ext (c-extended-errcode db)
        [msg ext] (if (= (bit-and ext 0xff) (bit-and rc 0xff))
                    [(c-errmsg db) ext]
                    [(c-errstr rc) rc])]
    (ex-info (str "sqlite3: " msg)
             (assoc data :code (bit-and ext 0xff) :extended-code ext))))

(def ^:private SQLITE-OPEN-READONLY 0x1)
(def ^:private SQLITE-OPEN-READWRITE 0x2)
(def ^:private SQLITE-OPEN-CREATE 0x4)

(defn open
  "Opens a SQLite connection. A nil path creates an in-memory database for
  this connection. A file path opens or creates a database.

  Use the connection from one thread at a time. The connection has a five-second
  busy timeout. The :read-only option opens an existing database without write
  access. The :flags option sets raw SQLITE_OPEN_* flags instead. Returns a
  connection for use with query, execute!, execute-batch!, prepare,
  create-function!, create-aggregate!, interrupt!, and close!."
  ([path] (open path nil))
  ([path {:keys [read-only flags]}]
   @initialized
   (with-open [arena (ffi/confined-arena)]
     (let [pdb (ffi/alloc arena :pointer)
           flags (or flags
                     (if read-only
                       SQLITE-OPEN-READONLY
                       (bit-or SQLITE-OPEN-READWRITE SQLITE-OPEN-CREATE)))
           rc (c-open-v2 (or path ":memory:") pdb flags ffi/null)
           db (ffi/read pdb :pointer)]
       (when-not (zero? rc)
         ;; read the error before close releases the handle
         (let [e (sqlite-error db rc {:path path})]
           (c-close db)
           (throw e)))
       (c-busy-timeout db 5000)
       ;; one shared arena per registered function: sqlite calls a callback
       ;; on whichever thread runs the statement, so it cannot be confined,
       ;; and a registration that fails closes its own arena instead of
       ;; leaving the stubs behind. close! closes whatever is left.
       ;; :statements holds the open statements from prepare, for close!.
       ;; :state counts the runs in progress, and goes negative once the
       ;; connection is closed, so close! can refuse while any run is in
       ;; progress.
       {:db db :arenas (atom []) :statements (atom #{})
        :state (atom 0)}))))

(declare finalize-statement!)

(def ^:private closed-state
  "Added to a connection's :state when it closes. Far below any run count,
  so the state stays negative while runs that started too late back out."
  (quot Long/MIN_VALUE 2))

(defmacro ^:private in-run
  "Evaluates body as one run on conn. close! refuses while any run is in
  progress. Throws when conn is closed."
  [conn & body]
  `(let [state# (:state ~conn)]
     (when (and state# (neg? (swap! state# inc)))
       (swap! state# dec)
       (throw (ex-info "sqlite3: connection is closed" {})))
     (try ~@body
          (finally (when state# (swap! state# dec))))))

(defn close!
  "Closes a connection from open. Closes its open statements from prepare
  first and releases its registered functions. Returns nil. Closing a
  closed connection does nothing; any other call on it throws.

  Throws, and leaves the connection open, while a query, statement or
  batch on the connection is in progress: when a SQL function calls
  close!, or another thread is using the connection. Throws with :code and
  :extended-code when SQLite refuses to close the connection; statements
  from prepare are closed by then."
  [{:keys [db arenas statements state]}]
  ;; one atomic step decides: closed already, busy, or ours to close.
  ;; Nothing is finalized or released unless no run is in progress.
  (let [claimed? (or (nil? state) (compare-and-set! state 0 closed-state))]
    (cond
      (and (not claimed?) (neg? @state)) nil
      (not claimed?)
      (throw (ex-info "sqlite3: cannot close a connection while a statement on it is running" {}))
      :else
      (do
        (when statements
          (doseq [st @statements] (finalize-statement! st))
          (reset! statements #{}))
        (let [rc (c-close db)]
          (when-not (zero? rc)
            ;; read the error while close! still owns the connection, then
            ;; give it back; it stays open, so its callbacks must stay alive
            (let [e (sqlite-error db rc {})]
              (when state (swap! state - closed-state))
              (throw e))))
        (when arenas
          ;; releases every callback that create-function! and
          ;; create-aggregate! allocated
          (doseq [a @arenas] (.close ^java.lang.AutoCloseable a))
          (reset! arenas []))
        nil))))

(defmacro with-conn
  "Opens a database for the enclosed code. Closes the connection after the
  code finishes. Returns the result of the enclosed code. Use nil for an
  in-memory database.

      (with-conn [db \"app.db\"]
        (query db \"select * from users\"))"
  [[sym path] & body]
  `(let [~sym (open ~path)]
     (try ~@body
          (finally (close! ~sym)))))

(defn- blob-bytes
  "Copies the n-byte blob at pointer p into a byte array. sqlite gives a
  NULL pointer for an empty blob."
  ^bytes [n p]
  (if (pos? n)
    ;; a pointer from C has size 0; give it the blob's size first
    (ffi/read-array (ffi/reinterpret p n) :byte n)
    (byte-array 0)))

;; sqlite types values per cell, not per column
(defn- column-value [stmt i]
  (case (c-column-type stmt i)
    1 (c-column-int64 stmt i)
    2 (c-column-double stmt i)
    3 (c-column-text stmt i)
    4 (blob-bytes (c-column-bytes stmt i) (c-column-blob stmt i))
    5 nil))

(defn- bind-params! [db stmt sql params]
  (doseq [[i v] (map-indexed vector params)]
    (let [i (inc i)
          rc (cond
               (nil? v) (c-bind-null stmt i)
               (boolean? v) (c-bind-int64 stmt i (if v 1 0))
               (integer? v) (c-bind-int64 stmt i v)
               (float? v) (c-bind-double stmt i v)
               ;; nbytes -1: read the UTF-8 C string up to its NUL. Text
               ;; with embedded NUL characters is not supported.
               (string? v) (c-bind-text stmt i v -1 sqlite-transient)
               (bytes? v) (with-open [arena (ffi/confined-arena)]
                            (let [n (alength ^bytes v)
                                  p (ffi/alloc arena (max n 1))]
                              (ffi/write-array p :byte v)
                              (c-bind-blob stmt i p n sqlite-transient)))
               :else (throw (ex-info (str "sqlite3: cannot bind " (type v))
                                     {:value v})))]
      (when-not (zero? rc)
        (throw (sqlite-error db rc {:sql sql :param v}))))))

(def ^:private SQLITE-ROW 100)
(def ^:private SQLITE-DONE 101)

(defn- blank-sql?
  "True when s holds only whitespace, comments and semicolons, as sqlite's
  tokenizer reads them. An unterminated /* comment runs to the end."
  [^String s]
  (let [n (.length s)]
    (loop [i 0]
      (if (>= i n)
        true
        (let [c (.charAt s i)
              next-is (fn [ch] (and (< (inc i) n) (= ch (.charAt s (inc i)))))]
          (cond
            ;; sqlite's whitespace: space and \t \n \v \f \r
            (or (= c \space) (<= 9 (int c) 13) (= c \;)) (recur (inc i))
            (and (= c \-) (next-is \-))
            (let [j (.indexOf s "\n" (+ i 2))] (if (neg? j) true (recur (inc j))))
            (and (= c \/) (next-is \*))
            (let [j (.indexOf s "*/" (+ i 2))] (if (neg? j) true (recur (+ j 2))))
            :else false))))))

(defn- check-nul!
  "Throws when sql holds a NUL character. sqlite stops reading SQL at a
  NUL, so whatever follows it would be dropped without an error."
  [^String sql]
  (when-not (neg? (.indexOf sql "\u0000"))
    (throw (ex-info "sqlite3: SQL contains a NUL character" {:sql sql}))))

(defn- more-than-one-statement [sql]
  (ex-info (str "sqlite3: SQL has more than one statement. "
                "query and execute! run one; use execute-batch! for several")
           {:sql sql}))

(defn- check-sql!
  "Throws when sql holds a NUL character or more than one statement.

  Runs before sqlite sees the SQL, because sqlite applies some pragmas
  (flags such as foreign_keys, cache_size, case_sensitive_like) while
  preparing them, so preparing a statement in order to reject it can
  already change the connection. sqlite3_complete finds where the first
  statement ends: it reads string literals, quoted identifiers, comments
  and trigger bodies the way the parser does."
  [^String sql]
  (check-nul! sql)
  (loop [from 0]
    (let [i (.indexOf sql ";" (int from))]
      (when-not (neg? i)
        (let [head (subs sql 0 (inc i))]
          ;; a head of only semicolons and comments is not a statement
          (if (and (pos? (c-complete head)) (not (blank-sql? head)))
            (when-not (blank-sql? (subs sql (inc i)))
              (throw (more-than-one-statement sql)))
            (recur (inc i))))))))

(defn- prepare!
  "Prepares sql, which must hold one statement, into pstmt. Throws before
  sqlite sees the SQL when it holds a NUL or more than one statement.

  The SQL is copied into arena memory with an explicit byte length, because
  sqlite returns the tail as a pointer into that buffer. The tail is checked
  once more after preparing, in case sqlite3_complete and the parser ever
  disagree."
  [arena db sql pstmt]
  (check-sql! sql)
  (let [b (.getBytes ^String sql java.nio.charset.StandardCharsets/UTF_8)
        n (alength b)
        p (ffi/alloc arena (max n 1))
        ptail (ffi/alloc arena :pointer)
        _ (ffi/write-array p :byte b)
        rc (c-prepare db p n pstmt ptail)]
    (when-not (zero? rc)
      (throw (sqlite-error db rc {:sql sql})))
    (let [used (- (ffi/address (ffi/read ptail :pointer)) (ffi/address p))
          left (- n used)]
      ;; the caller finalizes the prepared statement
      (when (and (pos? left)
                 (not (blank-sql? (String. b (int used) (int left)
                                           java.nio.charset.StandardCharsets/UTF_8))))
        (throw (more-than-one-statement sql))))))

(defn- step-stmt
  "Binds params to the prepared stmt and runs it. Returns the row maps when
  collect-rows? is true, otherwise the execute! result. Column names are
  read on every run: a schema change can change them, and sqlite prepares
  the statement again inside sqlite3_step when that happens."
  [db stmt sql params collect-rows?]
  (bind-params! db stmt sql params)
  (if collect-rows?
    (let [cols (delay (mapv (fn [i] [(keyword (c-column-name stmt i)) i])
                            (range (c-column-count stmt))))]
      (loop [rows (transient [])]
        (let [rc (c-step stmt)]
          (cond
            (= SQLITE-ROW rc)
            (recur (conj! rows (into {} (map (fn [[k i]] [k (column-value stmt i)]))
                                     @cols)))
            (= SQLITE-DONE rc) (persistent! rows)
            :else (throw (sqlite-error db rc {:sql sql}))))))
    ;; step to the end: a write with RETURNING commits, and can fail to
    ;; commit, only when the statement completes
    (loop []
      (let [rc (c-step stmt)]
        (cond
          (= SQLITE-ROW rc) (recur)
          (= SQLITE-DONE rc) {:rows-changed (c-changes db)
                              :last-insert-rowid (c-last-insert-rowid db)}
          :else (throw (sqlite-error db rc {:sql sql})))))))

(defn- run* [conn q collect-rows?]
  (in-run conn
            (with-open [arena (ffi/confined-arena)]
              (let [[sql & params] (if (string? q) [q] q)
                    db (:db conn)
                    pstmt (ffi/alloc arena :pointer)]
                (try
                  (prepare! arena db sql pstmt)
                  (step-stmt db (ffi/read pstmt :pointer) sql params collect-rows?)
                  (finally
                    ;; finalizing a NULL statement (failed prepare) is a no-op
                    (c-finalize (ffi/read pstmt :pointer))))))))

(defprotocol ^:private PreparedStatement
  (-run [st params collect-rows?])
  (-finalize! [st]))

(defn- finalize-statement! [st] (-finalize! st))

(defn- statement? [x]
  (and (not (map? x)) (satisfies? PreparedStatement x)))

(defn prepare
  "Prepares sql once for many runs. Returns a statement to pass to query or
  execute! in place of a connection, with a vector of parameter values in
  place of the SQL:

      (with-open [ins (prepare db \"insert into t values (?, ?)\")]
        (doseq [[a b] rows]
          (execute! ins [a b])))

  conn is a connection from open. The SQL holds one statement, checked as
  in query; empty or comment-only SQL throws. Every run starts with fresh bindings: a parameter that a run
  does not bind is NULL. A run that throws, or is interrupted, leaves the
  statement ready for the next run.

  Close the statement with .close or with-open. Closing it again does
  nothing, and running a closed statement throws. close! on the connection
  closes its open statements. One thread at a time runs a statement; a
  second thread waits. A SQL function cannot run or close the statement it
  is called from."
  [conn sql]
  (when-not (map? conn)
    (throw (ex-info "sqlite3: prepare needs a connection from open" {:sql sql})))
  ;; one run from preparing to registering the handle, so close! cannot
  ;; finalize the other statements in between and miss this one
  (in-run conn
  (let [db (:db conn)
        stmt (with-open [arena (ffi/confined-arena)]
               (let [pstmt (ffi/alloc arena :pointer)]
                 (try
                   (prepare! arena db sql pstmt)
                   (ffi/read pstmt :pointer)
                   (catch Throwable e
                     ;; prepare! can throw after sqlite prepared the statement
                     (c-finalize (ffi/read pstmt :pointer))
                     (throw e)))))
        ;; empty or comment-only SQL prepares to a NULL statement
        _ (when (ffi/null? stmt)
            (throw (ex-info "sqlite3: SQL holds no statement" {:sql sql})))
        lock (Object.)
        ;; nil once finalized
        vstmt (volatile! stmt)
        ;; true while a run is in progress. The lock is reentrant, so this
        ;; is what stops a SQL function from re-entering its own statement.
        running (volatile! false)
        statements (:statements conn)
        st (reify
             PreparedStatement
             (-run [_ params collect-rows?]
               (in-run conn
                         (locking lock
                           (let [s @vstmt]
                             (when-not s
                               (throw (ex-info "sqlite3: statement is closed" {:sql sql})))
                             (when @running
                               (throw (ex-info "sqlite3: statement is already running" {:sql sql})))
                             (vreset! running true)
                             (try
                               (step-stmt db s sql params collect-rows?)
                               (finally
                                 ;; after a completed run reset returns 0; after
                                 ;; a failed one it repeats the error just thrown
                                 (c-reset s)
                                 (c-clear-bindings s)
                                 (vreset! running false)))))))
             (-finalize! [_]
               (locking lock
                 (when @running
                   (throw (ex-info "sqlite3: cannot close a statement while it is running"
                                   {:sql sql})))
                 (when-let [s @vstmt]
                   (vreset! vstmt nil)
                   (c-finalize s))
                 nil))
             java.lang.AutoCloseable
             (close [this]
               (-finalize! this)
               (when statements (swap! statements disj this))
               nil))]
    (when statements (swap! statements conj st))
    st)))

(def ^:private SQLITE-UTF8 1)
(def ^:private SQLITE-DETERMINISTIC 0x800)

(defn- decode-value [pv]
  (case (c-value-type pv)
    1 (c-value-int64 pv)
    2 (c-value-double pv)
    3 (c-value-text pv)
    4 (blob-bytes (c-value-bytes pv) (c-value-blob pv))
    5 nil))

(defn- set-result! [ctx v]
  (cond
    (nil? v) (c-result-null ctx)
    (boolean? v) (c-result-int64 ctx (if v 1 0))
    (integer? v) (c-result-int64 ctx v)
    (float? v) (c-result-double ctx v)
    (string? v) (c-result-text ctx v -1 sqlite-transient)
    (bytes? v) (with-open [arena (ffi/confined-arena)]
                 (let [n (alength ^bytes v)
                       p (ffi/alloc arena (max n 1))]
                   (ffi/write-array p :byte v)
                   (c-result-blob ctx p n sqlite-transient)))
    :else (c-result-error ctx (str "cannot return " (type v) " from a function") -1)))

(defn- decode-args [argc argv]
  ;; argv comes from C with size 0; it holds argc pointers
  (let [argv (ffi/reinterpret argv (* 8 argc))]
    (mapv (fn [i] (decode-value (ffi/read argv :pointer (* 8 i))))
          (range argc))))

(defn- register! [{:keys [db arenas] :as conn} arena name nargs deterministic xfunc xstep xfinal]
  (try
    ;; one run through reading the error and keeping the arena, so close!
    ;; cannot free the connection or drain the arenas in between
    (in-run conn
            (let [rc (c-create-function db name nargs
                                        (cond-> SQLITE-UTF8 deterministic (bit-or SQLITE-DETERMINISTIC))
                                        ffi/null
                                        (or xfunc ffi/null)
                                        (or xstep ffi/null)
                                        (or xfinal ffi/null)
                                        ffi/null)]
              (when-not (zero? rc)
                (throw (sqlite-error db rc {:function name})))
              (swap! arenas conj arena)
              conn))
    (catch Throwable e
      ;; a closed connection or a refused registration: sqlite did not take
      ;; the callbacks, so nothing can call them
      (.close ^java.lang.AutoCloseable arena)
      (throw e))))

(defn create-function!
  "Registers f on conn as a SQL function. SQL calls the function by name.
  Returns conn.

  f receives longs, doubles, strings, byte arrays, and nil. It can return these
  values or a boolean. An exception from f becomes a SQL error.

  Pass nargs before f to require a fixed argument count. If you omit nargs,
  the function accepts any number of arguments.

  The :deterministic option declares that f always returns the same result for
  the same arguments. SQLite can then cache or optimize calls. The registration
  lasts until close! closes conn."
  ([conn name f] (create-function! conn name -1 f nil))
  ([conn name nargs-or-f f-or-opts]
   (if (fn? nargs-or-f)
     (create-function! conn name -1 nargs-or-f f-or-opts)
     (create-function! conn name nargs-or-f f-or-opts nil)))
  ([conn name nargs f {:keys [deterministic]}]
   (let [arena (ffi/shared-arena)
         xfunc (ffi/callback
                arena
                (fn [ctx argc argv]
                  ;; an exception crossing the C boundary would abort the
                  ;; process: everything is caught and reported to sqlite
                  (try
                    (set-result! ctx (apply f (decode-args argc argv)))
                    (catch Throwable e
                      (c-result-error ctx (str (ex-message e)) -1))))
                [:pointer :int :pointer] :void)]
     (register! conn arena name nargs deterministic xfunc nil nil))))

(defn create-aggregate!
  "Registers a reduce-style aggregate on conn. SQL calls the aggregate by name.
  Returns conn.

      (create-aggregate! db \"product\"
        {:init 1
         :step (fn [acc v] (* acc v))})

  :init is the initial accumulator value. :step receives the accumulator and
  the values from one row. It returns the next accumulator. :finish converts
  the final accumulator to the SQL result. Its default is identity.

  For zero rows, the :finish function receives the :init value. Pass the
  required argument count before spec. If you omit the count, the aggregate
  accepts any number of arguments. :deterministic has the same meaning as in
  create-function!.

  The aggregate keeps separate state for each group. An exception from :step
  or :finish becomes a SQL error."
  ([conn name spec] (create-aggregate! conn name -1 spec))
  ([conn name nargs {:keys [init step finish deterministic]}]
   (let [arena (ffi/shared-arena)
         finish (or finish identity)
         states (atom {})
         next-id (atom 0)
         ;; sqlite3_aggregate_context gives an 8-byte per-group slot; it
         ;; holds an id into states, since the accumulator is a Clojure
         ;; value that cannot live in C memory
         slot-id (fn [ctx]
                   (let [slot (ffi/reinterpret (c-aggregate-context ctx 8) 8)
                         id (ffi/read slot :int64)]
                     (if (zero? id)
                       (let [id (swap! next-id inc)]
                         (ffi/write slot :int64 id)
                         (swap! states assoc id init)
                         id)
                       id)))
         xstep (ffi/callback
                arena
                (fn [ctx argc argv]
                  (try
                    (let [id (slot-id ctx)
                          args (decode-args argc argv)]
                      (swap! states update id #(apply step % args)))
                    (catch Throwable e
                      (c-result-error ctx (str (ex-message e)) -1))))
                [:pointer :int :pointer] :void)
         xfinal (ffi/callback
                 arena
                 (fn [ctx]
                   (try
                     ;; nbytes 0: only look up the slot. NULL when step
                     ;; never ran (zero rows)
                     (let [slot (c-aggregate-context ctx 0)
                           id (if (ffi/null? slot) 0 (ffi/read (ffi/reinterpret slot 8) :int64))
                           acc (if (zero? id) init (get @states id init))]
                       (swap! states dissoc id)
                       (set-result! ctx (finish acc)))
                     (catch Throwable e
                       (c-result-error ctx (str (ex-message e)) -1))))
                 [:pointer] :void)]
     (register! conn arena name nargs deterministic nil xstep xfinal))))

(defn- call-with-conn [db-or-path f]
  (if (map? db-or-path)
    (f db-or-path)
    (with-conn [db db-or-path] (f db))))

(defn query
  "Runs a query and returns a vector of maps. Each map is one result row.
  Column names are keywords. SQL NULL values become nil.

  db can be a connection from open, a database file path, or nil. q can be a
  SQL string or a vector. The vector starts with SQL. Each ? in SQL uses the
  next value in the vector. The SQL holds one statement: a second one
  throws. Use execute-batch! for a script. A file path or nil opens and closes a connection
  for this call.

  db can also be a statement from prepare. q is then a vector of parameter
  values, and can be left out when the statement has none."
  ([st]
   (when-not (statement? st)
     (throw (ex-info "sqlite3: query without SQL needs a statement from prepare" {})))
   (-run st nil true))
  ([db q]
   (if (statement? db)
     (-run db q true)
     (call-with-conn db (fn [db] (run* db q true))))))

(defn execute!
  "Runs a statement to completion and returns
  {:rows-changed n :last-insert-rowid id}. Rows the statement returns, as
  with RETURNING, are discarded; use query to read them.

  :rows-changed is the number of rows that the most recent INSERT, UPDATE
  or DELETE on the connection changed; other statements leave it as it was.
  :last-insert-rowid is the row ID from the most recent insert on the
  connection. db and q accept the same values as query, including a
  statement from prepare."
  ([st]
   (when-not (statement? st)
     (throw (ex-info "sqlite3: execute! without SQL needs a statement from prepare" {})))
   (-run st nil false))
  ([db q]
   (if (statement? db)
     (-run db q false)
     (call-with-conn db (fn [db] (run* db q false))))))

(defn execute-batch!
  "Runs every statement in sql, in order, and returns nil. Use it for a
  script, such as a schema with several create statements.

  sql is a string and takes no parameters. Rows that statements return are
  discarded. Execution stops at the first statement that fails, and the
  exception carries :code, :extended-code, and :sql, which holds the whole
  script. execute-batch! does not undo
  the statements before it: in autocommit mode each one is already
  committed, and inside a transaction they follow that transaction, so a
  rollback, including one from an ON CONFLICT ROLLBACK clause, undoes them.
  SQL with a NUL character throws before anything runs. db is a connection
  from open, a database file path, or nil."
  [db sql]
  (check-nul! sql)
  (call-with-conn db
                  (fn [conn]
                    (in-run conn
                              (let [db (:db conn)
                                    rc (c-exec db sql ffi/null ffi/null ffi/null)]
                                (when-not (zero? rc)
                                  (throw (sqlite-error db rc {:sql sql})))
                                nil)))))

(defmacro with-transaction
  "Evaluates body in an immediate transaction on db. Commits when body returns
  and returns its result. Rolls back when body throws.

  An immediate transaction takes the write lock before body starts. The
  transaction owns db until body finishes. All statements in body must use db."
  [db & body]
  `(let [db# ~db]
     (execute! db# "begin immediate")
     (try
       (let [res# (do ~@body)]
         (execute! db# "commit")
         res#)
       (catch Throwable e#
         (execute! db# "rollback")
         (throw e#)))))

(defcfn interrupt!
  "Interrupts the running query on db. Call this function from another thread.
  The interrupted query throws an exception. Returns nil. Throws when db is
  closed."
  "sqlite3_interrupt" [:pointer] :void
  interrupt-native
  [{:keys [db] :as conn}]
  ;; counted as a run, so close! cannot free the handle during the call
  (in-run conn (interrupt-native db))
  nil)
