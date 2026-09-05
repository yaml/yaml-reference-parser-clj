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

;; Look up the trace name of a function: the :trace key that name*
;; puts in the function metadata (Glojure attaches metadata to compiled
;; single-arity fns through a lang.MetaFn wrapper).
(defn func-name [f]
  (when (fn? f)
    (:trace (meta f))))

;; True only under the Clojure JVM compiler, where a rule value is a
;; Rule object and the state holders are read through typed field
;; access (see the macros below). babashka reads the :clj branches for
;; JVM string access, but its interpreter cannot define an IFn deftype
;; or call Volatile methods, so for rules and state it takes the
;; portable forms like Glojure and let-go.
(def ^:const DIRECT #?(:bb false :clj true :default false))

;; name* wraps a rule function with its descriptor: the trace name plus
;; the precomputed rule flags and memo id, which call and invoke read
;; without any per-call lookup.
;; A rule value on the JVM: the function plus its descriptor fields in
;; one object. It is invoked through IFn with no argument seq (with-meta
;; on a fn returns a RestFn that applies the fn through a seq on every
;; call) and readable through IMeta for the trace and debug paths.
;; Elsewhere (and under babashka) the descriptor is the function
;; metadata map.
#?(:bb nil
   :clj
   (deftype Rule [^clojure.lang.IFn f trace name ^long flags memo-id
                  leaf gate ^objects ncache]
     clojure.lang.Fn
     clojure.lang.IFn
     (invoke [_ a] (.invoke f a))
     (invoke [_ a b] (.invoke f a b))
     (invoke [_ a b c] (.invoke f a b c))
     (applyTo [_ args] (.applyTo f args))
     clojure.lang.IMeta
     (meta [_] {:trace trace :name name :flags flags :memo-id memo-id
                :leaf leaf :gate gate}))
   :default nil)

;; A callback dispatch node (see build-cb-roots and frame-node in the
;; parser namespace): the mangled chain name, whether the chain is a
;; proper prefix of some callback key, the try/got/not handlers and the
;; cache of child nodes keyed by rule name. A record on the JVM so the
;; call path reads its fields directly; a map elsewhere.
#?(:clj (defrecord Node [chain ext cb-try cb-got cb-not kids])
   :default nil)

(defn make-node [chain ext cb-try cb-got cb-not]
  #?(:clj (Node. chain ext cb-try cb-got cb-not (volatile! {}))
     :default {:chain chain :ext ext :cb-try cb-try :cb-got cb-got
               :cb-not cb-not :kids (volatile! {})}))

;; Mutable parser and receiver state. On the JVM the holders are
;; records whose fields are volatiles and the p-get/p-set!/p-swap! and
;; r-get/r-set!/r-swap! macros below read and write them through direct
;; field access with no deref dispatch or keyword lookup; elsewhere the
;; holders are plain maps of volatiles and the same macros expand to
;; the keyword forms.
#?(:clj
   (defrecord Parser [receiver input chars offsets pos end state memo
                      cb-roots cb-roots-all cb-roots-base cb-chains
                      trace-num trace-line trace-on trace-off trace-info])
   :default nil)

#?(:clj
   (defrecord Receiver [scalar-mode-rules events cache ctop anchor tag
                        tag-map tag-handle document-start document-end
                        parser in-scalar first callback callbacks])
   :default nil)

(defn- vol-field
  "Form reading the volatile in field of the record holder, typed."
  [cls holder field]
  (with-meta (list (symbol (str ".-" (name field)))
                   (with-meta holder {:tag cls}))
             {:tag 'clojure.lang.Volatile}))

(defn- vol-get-form [cls holder field]
  (let [h (gensym "h")]
    `(let [~h ~holder] (.deref ~(vol-field cls h field)))))

(defn- vol-set-form [cls holder field val]
  (let [h (gensym "h")]
    `(let [~h ~holder] (.reset ~(vol-field cls h field) ~val))))

(defn- vol-swap-form [cls holder field f args]
  (let [h (gensym "h")
        v (with-meta (gensym "v") {:tag 'clojure.lang.Volatile})]
    `(let [~h ~holder
           ~v ~(vol-field cls h field)]
       (.reset ~v (~f (.deref ~v) ~@args)))))

(defmacro p-get [parser field]
  (if DIRECT
    (vol-get-form `Parser parser field)
    `(deref (~field ~parser))))

(defmacro p-set! [parser field val]
  (if DIRECT
    (vol-set-form `Parser parser field val)
    `(vreset! (~field ~parser) ~val)))

(defmacro p-swap! [parser field f & args]
  (if DIRECT
    (vol-swap-form `Parser parser field f args)
    `(vswap! (~field ~parser) ~f ~@args)))

(defmacro r-get [receiver field]
  (if DIRECT
    (vol-get-form `Receiver receiver field)
    `(deref (~field ~receiver))))

(defmacro r-set! [receiver field val]
  (if DIRECT
    (vol-set-form `Receiver receiver field val)
    `(vreset! (~field ~receiver) ~val)))

(defmacro r-swap! [receiver field f & args]
  (if DIRECT
    (vol-swap-form `Receiver receiver field f args)
    `(vswap! (~field ~receiver) ~f ~@args)))

;; Field read of a parser StateFrame record (defined in the parser
;; namespace, so the hint names the class directly).
(defmacro sf-get [frame field]
  (if DIRECT
    (let [f (with-meta (gensym "f")
              {:tag 'yaml_parser.parser.StateFrame})]
      `(let [~f ~frame]
         (~(symbol (str ".-" (name field))) ~f)))
    `(~field ~frame)))

;; Char equality without boxing on the JVM: a char local from char-at
;; and a char literal compare as ints, so no Character is allocated
;; and no Util.equiv dispatch runs.
(defmacro ch= [a b]
  (if DIRECT
    `(== (int ~a) ~(if (char? b) (int b) `(int ~b)))
    `(= ~a ~b)))

(defmacro nd-get [node field]
  (if DIRECT
    `(~(symbol (str ".-" (munge (name field))))
      ~(vary-meta node assoc :tag 'yaml_parser.prelude.Node))
    `(~field ~node)))

;; Count of a vector local: a direct Counted call on the JVM.
(defmacro vcount [v]
  (if DIRECT
    `(.count ~(vary-meta v assoc :tag 'clojure.lang.Counted))
    `(count ~v)))

(defn name* [name func trace]
  (when COUNT (count! :name*))
  (let [t (or trace name)
        desc {:trace t
              :name name
              :flags (rule-flags t)
              :memo-id (get memo-rule-ids t)}]
    #?(:bb (with-meta func desc)
       :clj (Rule. func t name (:flags desc) (:memo-id desc)
                   nil nil (object-array 1))
       :default (with-meta func desc))))

;; Rule descriptor access for call and invoke. rule-of returns the
;; descriptor of a rule value (nil for anything else) and the accessors
;; read one field of it; on the JVM they expand to field reads.
(defmacro rule-of [f]
  (if DIRECT
    `(let [f# ~f] (when (instance? Rule f#) f#))
    `(meta ~f)))

(defmacro rule-trace [r]
  (if DIRECT `(let [r# ~r] (.-trace ^Rule r#)) `(:trace ~r)))

(defmacro rule-bits [r]
  (if DIRECT `(let [r# ~r] (.-flags ^Rule r#)) `(:flags ~r)))

(defmacro rule-memo-id [r]
  (if DIRECT `(let [r# ~r] (.-memo-id ^Rule r#)) `(:memo-id ~r)))

(defmacro rule-leaf? [r]
  (if DIRECT `(let [r# ~r] (.-leaf ^Rule r#)) `(:leaf ~r)))

(defmacro rule-gate [r]
  (if DIRECT `(let [r# ~r] (.-gate ^Rule r#)) `(:gate ~r)))

;; True when rule r may be applied without a frame: neither the
;; FRAMED nor the CBROOT flag is set (see invoke in the parser
;; namespace).
(defmacro rule-direct? [r]
  (if DIRECT
    `(zero? (bit-and (rule-bits ~r) FLAG-VIA-CALL))
    `(let [flags# (:flags ~r)]
       (and flags# (zero? (bit-and (long flags#) FLAG-VIA-CALL))))))

;; The function to apply for rule r, or func when r is nil: on the JVM
;; the function wrapped by the Rule, so call and invoke skip the
;; Rule.invoke hop; elsewhere the rule is the function itself.
(defmacro rule-fn [r func]
  (if DIRECT `(let [r# ~r] (if r# (.-f ^Rule r#) ~func)) func))

;; JVM only: the one-entry dispatch node cache (see node-for in the
;; parser namespace).
(defmacro rule-ncache [r]
  `(let [r# ~r] (.-ncache ^Rule r#)))

;; Mark a rule as a leaf matcher, or attach a lookahead gate (see
;; leaf* and gate* in the parser namespace).
(defn leaf-rule [f]
  #?(:bb (vary-meta f assoc :leaf true)
     :clj (let [^Rule r f]
            (Rule. (.-f r) (.-trace r) (.-name r) (.-flags r)
                   (.-memo-id r) true (.-gate r) (object-array 1)))
     :default (vary-meta f assoc :leaf true)))

(defn gate-rule [f pred]
  #?(:bb (vary-meta f assoc :gate pred)
     :clj (let [^Rule r f]
            (Rule. (.-f r) (.-trace r) (.-name r) (.-flags r)
                   (.-memo-id r) (.-leaf r) pred (object-array 1)))
     :default (vary-meta f assoc :gate pred)))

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
