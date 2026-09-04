(ns yaml-parser.prelude
  (:require [clojure.string :as str]))

;; Environment access - returns nil (falsy) when not set
(defn env [key]
  #?(:clj (not-empty (System/getenv key))
     :glj (not-empty (os.Getenv key))
     :lg (not-empty (System/getenv key))))

;; Type checking predicates
(defn is-null? [x] (nil? x))
(defn is-boolean? [x] (or (true? x) (false? x)))
(defn is-number? [x] (number? x))
(defn is-string? [x] (string? x))
(defn is-function? [x] (fn? x))
(defn is-array? [x] (or (vector? x) (seq? x)))
(defn is-object? [x] (map? x))

(defn typeof* [value]
  (cond
    (nil? value) "null"
    (or (true? value) (false? value)) "boolean"
    (number? value) "number"
    (string? value) "string"
    (keyword? value) "string"  ;; Keywords treated as strings
    (symbol? value) "string"   ;; Symbols treated as strings
    (fn? value) "function"
    (or (vector? value) (seq? value)) "array"
    (map? value) "object"
    :else (throw (ex-info "Unknown type" {:value value}))))

;; Call-count instrumentation flag (YAML_PARSER_COUNT=1). When set,
;; the engine tallies per-rule call counts, call-path buckets and
;; construction churn into call-stats (see parser.cljc and name*
;; below); bench/run-bench reports them. Load-time resolved for the
;; same reason as DEBUG below.
(def COUNT (env "YAML_PARSER_COUNT"))

;; Global tally map; keys are rule trace strings plus keyword buckets
;; (:path/leaf, :path/frameless, :path/slow, :path/memo-hit, :name*,
;; :auto-detect, :auto-detect-indent). Lives here so name* can count
;; construction churn without a dependency cycle.
(def call-stats (volatile! {}))

(defn count! [k]
  (vswap! call-stats update k (fnil inc 0)))

(defn reset-call-stats! []
  (vreset! call-stats {}))

;; Rule classification. These tables track rule names in the generated
;; grammar. name* folds them into a flags bitmask on the function
;; metadata once per rule, so call does not consult them per call.

;; Rules safe for memoization: flow-context productions whose results
;; depend only on (pos, args, doc flag, receiver-cache depth) plus the
;; receiver volatiles snapshotted in memo-vol-keys. Their subtrees never
;; call set*/auto-detect or read state :m/:t (block-only machinery).
;; Must track rule names in the generated grammar (like callback-rules).
(def memo-rules
  #{"c_flow_sequence" "ns_s_flow_seq_entries" "ns_flow_seq_entry"
    "c_flow_mapping" "ns_s_flow_map_entries" "ns_flow_map_entry"
    "ns_flow_map_explicit_entry" "ns_flow_map_implicit_entry"
    "ns_flow_map_yaml_key_entry" "c_ns_flow_map_empty_key_entry"
    "c_ns_flow_map_json_key_entry" "c_ns_flow_map_separate_value"
    "c_ns_flow_map_adjacent_value"
    "ns_flow_pair" "ns_flow_pair_entry" "ns_flow_pair_yaml_key_entry"
    "c_ns_flow_pair_json_key_entry"
    "ns_s_implicit_yaml_key" "c_s_implicit_json_key"
    "ns_flow_node" "c_flow_json_node" "ns_flow_yaml_node"
    "ns_flow_content" "c_flow_json_content" "ns_flow_yaml_content"
    "ns_plain" "c_single_quoted" "c_double_quoted"
    ;; (s_l_comments and s_separate_lines left out: fused into
    ;; p/comments-scan and p/sep-lines, one leaf call each, cheaper
    ;; than the memo gate.)
    "s_l_flow_in_block"})

;; Set of anchor rule names that have receiver callbacks.
;; Frames of rules outside this set carry a nil dispatch node, so
;; receive exits with a single map lookup for the ~85% of calls
;; where no callback can match.
(def callback-rules
  #{"l_yaml_stream" "ns_yaml_version" "c_tag_handle" "ns_tag_prefix"
    "c_directives_end" "c_document_end" "c_flow_mapping" "c_flow_sequence"
    "l_block_mapping" "l_block_sequence" "ns_l_compact_mapping"
    "ns_l_compact_sequence" "ns_flow_pair" "ns_l_block_map_implicit_entry"
    "c_l_block_map_explicit_entry" "c_ns_flow_map_empty_key_entry"
    "ns_plain" "c_single_quoted" "c_double_quoted" "l_empty"
    "l_nb_literal_text" "c_l_literal" "ns_char" "s_white"
    "s_nb_folded_text" "s_nb_spaced_text" "c_l_folded" "e_scalar"
    "s_l_block_collection" "c_ns_anchor_property" "c_ns_tag_property"
    "c_ns_alias_node"})

;; Memo rule index, packed into the memo key by the parser.
(def memo-rule-ids (zipmap (sort memo-rules) (range)))

;; Frame-shape-sensitive subtrees. set* writes :m/:t into ancestor
;; frames positionally and stops at the s_l_block_scalar frame; p/match
;; scans for the deepest frame with :end set, at its one remaining
;; grammar site (c_indentation_indicator, inside s_l_block_scalar;
;; s_indent_lt/le are fused into p/indent-cmp and no longer read it).
;; Entering this rule sets :full on the frame (inherited like :doc),
;; which keeps every descendant on the slow path so the stack shape
;; those readers see is unchanged.
(def full-frame-roots
  #{"s_l_block_scalar"})

;; Block scalar CONTENT has no set*/match readers (they all live in the
;; header, fully parsed before content starts), so clear :full there.
(def full-frame-clears
  #{"l_literal_content" "l_folded_content"})

;; Rules that must always get a real state frame even when their
;; dispatch node is nil: memoized rules need the slow path's memo
;; hook, l_bare_document carries the :doc flag the-end reads, and the
;; :full roots/clears must exist to toggle the flag. Callback anchors
;; need no entry here: a live dispatch node already forces the slow
;; path, and when a scalar-mode rule's node is pruned (see
;; scalar-mode-rules in receiver.cljc) its frame is intentionally
;; skippable.
(def frame-required-rules
  (-> memo-rules
      (into full-frame-roots)
      (into full-frame-clears)
      (conj "l_bare_document")))

;; Rule flag bits (see rule-flags).
(def ^:const FLAG-ANCHOR 1)     ; rule name (contains _), not a combinator
(def ^:const FLAG-MEMO 2)       ; in memo-rules
(def ^:const FLAG-FRAMED 4)     ; in frame-required-rules
(def ^:const FLAG-FULL-ROOT 8)  ; in full-frame-roots
(def ^:const FLAG-FULL-CLEAR 16) ; in full-frame-clears
(def ^:const FLAG-DOC 32)       ; l_bare_document: frame carries :doc
(def ^:const FLAG-CBROOT 64)    ; in callback-rules: has a dispatch node

;; Rules that always go through call (see invoke in parser.cljc).
(def ^:const FLAG-VIA-CALL (bit-or FLAG-FRAMED FLAG-CBROOT))

(defn rule-flags
  "Bitmask of the classification flags for a rule trace name."
  ^long [trace]
  (cond-> 0
    (str/includes? trace "_") (bit-or FLAG-ANCHOR)
    (contains? memo-rules trace) (bit-or FLAG-MEMO)
    (contains? frame-required-rules trace) (bit-or FLAG-FRAMED)
    (contains? full-frame-roots trace) (bit-or FLAG-FULL-ROOT)
    (contains? full-frame-clears trace) (bit-or FLAG-FULL-CLEAR)
    (= trace "l_bare_document") (bit-or FLAG-DOC)
    (contains? callback-rules trace) (bit-or FLAG-CBROOT)))

;; Sentinel keyword used to retrieve the name from a name*-wrapped function.
;; Only needed for Gloat (JVM uses metadata instead).
#?(:glj (def GET-NAME-SENTINEL :yamlstar/get-name))

;; Look up the trace name of a function.
;; On JVM: reads :trace from function metadata (set by with-meta in name*).
;; On Glojure: calls the function with GET-NAME-SENTINEL (since (meta f) = nil).
;; On let-go: reads function metadata, like the JVM.
(defn func-name [f]
  (when (fn? f)
    #?(:clj (:trace (meta f))
       :glj (try
              (let [result (f GET-NAME-SENTINEL)]
                (when (string? result) result))
              (catch go/any _ nil))
       :lg (:trace (meta f)))))

;; Creates a named function.
;; On JVM: wraps func with metadata {:trace trace :name name}.
;; On Glojure: returns a multi-arity closure; called with GET-NAME-SENTINEL
;; returns trace. On let-go: attaches metadata, like the JVM.
(defn name* [name func trace]
  (when COUNT (count! :name*))
  #?(:clj (let [t (or trace name)]
            (with-meta func {:trace t
                             :name name
                             :flags (rule-flags t)
                             :memo-id (get memo-rule-ids t)}))
     :glj (let [the-trace (or trace name)]
            (fn
              ([a] (if (= a GET-NAME-SENTINEL)
                     the-trace
                     (func a)))
              ([a b] (func a b))
              ([a b c] (func a b c))))
     :lg (let [t (or trace name)]
            (with-meta func {:trace t
                             :name name
                             :flags (rule-flags t)
                             :memo-id (get memo-rule-ids t)}))))

;; Unicode helpers
(defn from-code-point [cp]
  #?(:clj (String. (int-array [cp]) 0 1)
     :glj (str (char cp))
     :lg (str (char cp))))

;; String helpers
(defn stringify [o]
  (cond
    (= o "\ufeff") "\\uFEFF"
    (fn? o) (str "@" (or (func-name o) "fn"))
    (map? o) (pr-str (keys o))
    (or (vector? o) (seq? o)) (str "[" (str/join "," (map stringify o)) "]")
    (string? o) o
    :else (pr-str o)))

(defn hex-char [chr]
  #?(:clj (format "%x" (int (first chr)))
     :glj (fmt.Sprintf "%x" (int (first chr)))
     :lg (format "%x" (int (first chr)))))

;; Debug and error functions
(defn warn [msg]
  #?(:clj (binding [*out* *err*] (println msg))
     :glj (fmt.Fprintln os.Stderr msg)
     :lg (binding [*out* *err*] (println msg))))

(defn die [msg]
  (throw (ex-info msg {})))

(defn die* [msg]
  (die msg))

(defn debug [msg]
  (warn (str ">>> " msg)))

;; Resolved once at load time; a getenv per rule invocation is a
;; measurable cost in the hot path.
(def DEBUG (env "DEBUG"))

(defn debug-rule [name & args]
  (when DEBUG
    (let [args-str (str/join "," (map stringify args))]
      (debug (str name "(" args-str ")")))))

(defn FAIL [& args]
  (doseq [o args]
    (prn o))
  (die (str "FAIL '" (or (first args) "???") "'")))

;; Timer (for performance measurement)
(defn timer
  ([] #?(:clj (System/nanoTime)
         :glj 0
         :lg (System/nanoTime)))
  ([start] #?(:clj (/ (- (System/nanoTime) start) 1000000000.0)
              :glj 0.0
              :lg (/ (- (System/nanoTime) start) 1000000000.0))))
