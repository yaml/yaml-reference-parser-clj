(ns yaml-parser.parser
  (:refer-clojure :exclude [chars])
  (:require [clojure.string :as str]
            [yaml-parser.prelude :refer :all]))

;; Forward declarations
(declare auto-detect auto-detect-indent trace-start trace-flush call invoke)

#?(:clj (set! *warn-on-reflection* true))

;; Input string access. On the JVM these inline to direct String calls
;; (no RT.nth type dispatch, no reflective codePointAt); elsewhere they
;; are the portable nth forms they replace.
#?(:clj (defmacro char-at [s i]
          `(.charAt ~(vary-meta s assoc :tag 'String) (int ~i)))
   :glj (defn char-at [s i] (nth s i))
   :lg (defn char-at [s i] (nth s i)))

#?(:clj (defmacro cp-at [s i]
          `(Character/codePointAt ~(vary-meta s assoc :tag 'String)
                                  (int ~i)))
   :glj (defn cp-at [s i] (int (nth s i)))
   :lg (defn cp-at [s i] (int (nth s i))))

;; Indexable input for char-at and cp-at: the input string itself on
;; :clj and :lg, and on :glj the vector of chars built once per parse
;; (Glojure strings are UTF-8 Go strings, so nth on them is O(n)).
(defn- input* [parser]
  #?(:clj (p-get parser :input)
     :glj (p-get parser :chars)
     :lg (p-get parser :input)))

;; Text of the input between two char positions. On :glj subs on a Go
;; string rescans the prefix on every call (O(pos), and it decodes
;; UTF-8 rune by rune once the input has any non-ASCII text), which
;; made callback text extraction quadratic in the input size. Instead
;; slice the string by byte offsets: char positions are byte offsets
;; when the input is pure ASCII, otherwise through the char-to-byte
;; offset table built once per parse.
(defn- text-between [parser pos end]
  #?(:clj (subs (p-get parser :input) pos end)
     :glj (if-let [offsets (p-get parser :offsets)]
            (go/slice (p-get parser :input) (nth offsets pos) (nth offsets end))
            (go/slice (p-get parser :input) pos end))
     :lg (subs (p-get parser :input) pos end)))

;; Char index to UTF-8 byte offset table (n+1 entries) for :glj.
#?(:glj (defn- byte-offsets [chars]
          (let [n (count chars)]
            (loop [i 0 b 0 acc (transient [0])]
              (if (< i n)
                (let [c (int (nth chars i))
                      b (+ b (cond (< c 0x80) 1
                                   (< c 0x800) 2
                                   (< c 0x10000) 3
                                   :else 4))]
                  (recur (inc i) b (conj! acc b)))
                (persistent! acc))))))

;; TRACE flag from environment
(def TRACE
  #?(:clj (Boolean/parseBoolean (or (env "TRACE") "false"))
     :glj (= (os.Getenv "TRACE") "true")
     :lg (= (env "TRACE") "true")))

;; Packrat memoization of flow-context rules. Disabled under TRACE
;; (memo hits skip subtree execution, which would change trace output)
;; and via YAML_PARSER_NO_MEMO=1 (A/B escape hatch).
(def MEMO
  (and (not TRACE) (nil? (env "YAML_PARSER_NO_MEMO"))))

;; Fast paths in call skip per-frame bookkeeping (state frame, receive
;; dispatch, memo gate) for calls whose dispatch node is nil, i.e.
;; where no receiver callback can fire. Disabled under TRACE (frames
;; feed trace output) and via YAML_PARSER_NO_FAST=1 (A/B escape hatch).
(def FAST
  (and (not TRACE) (nil? (env "YAML_PARSER_NO_FAST"))))

;; Lookahead gates: generated rules whose every alternative starts
;; with a known small character set (see GATE-FIRST in
;; util/generate-yaml-grammar) check the next codepoint via ahead?
;; and fail without executing their combinator subtree when it cannot
;; match. Disabled under TRACE (pruned subtrees would change trace
;; output) and via YAML_PARSER_NO_GATE=1 (A/B escape hatch).
(def GATE
  (and (not TRACE) (nil? (env "YAML_PARSER_NO_GATE"))))

;; Parse state frame. :node is the frame's precomputed receiver
;; dispatch node (see build-cb-roots/frame-node); :full marks subtrees
;; whose exact frame-stack shape is load-bearing (set* ancestor walks,
;; p/match scans), disabling the frameless fast path inside them.
;; Frames form a linked stack through :parent (nil at the bottom); the
;; parser's :state holds the top frame or nil when the stack is empty,
;; so a push or pop is one allocation with no vector copying.
;; :direct is precomputed at push time: true when the frame's dispatch
;; node is not extensible and the frame is not :full, which is the
;; condition under which invoke may apply a rule without a frame.
#?(:clj
   (defrecord StateFrame [name node doc lvl beg end m t full parent
                          direct])
   :default
   (defn ->StateFrame [name node doc lvl beg end m t full parent direct]
     {:name name
      :node node
      :doc doc
      :lvl lvl
      :beg beg
      :end end
      :m m
      :t t
      :full full
      :parent parent
      :direct direct}))

;; Default state when stack is empty
(def default-state
  (->StateFrame nil nil false 0 0 nil nil nil false nil true))

;; Packrat memo table (see memo-key below).
(defn- new-memo []
  #?(:clj (java.util.HashMap. 2048) :glj {} :lg {}))

;; Parser state - uses volatiles for mutable state. On :clj the holder
;; is a record so the per-call field reads are direct.
(defn make-parser
  ([receiver] (make-parser receiver {}))
  ([receiver {:keys [productions grammar token-trace]}]
  (let [fields {:receiver (volatile! receiver)
                :productions (volatile! productions)
                :token-trace (volatile! token-trace)
                :grammar (volatile! grammar)
                :input (volatile! "")
                :chars (volatile! nil)
                :offsets (volatile! nil)
                :pos (volatile! 0)
                :end (volatile! 0)
                :state (volatile! nil)
                :memo (volatile! (new-memo))
                :cb-roots (volatile! {})
                :cb-roots-all (volatile! {})
                :cb-roots-base (volatile! {})
                :cb-chains (volatile! #{})
                :trace-num (volatile! 0)
                :trace-line (volatile! 0)
                :trace-on (volatile! true)
                :trace-off (volatile! 0)
                :trace-info (volatile! ["" "" "" 0])}
        parser #?(:clj (map->Parser fields) :default fields)]
    ;; Link parser to receiver (stores parser directly in the receiver copy, not as atom)
    (p-swap! parser :receiver assoc :parser parser)
    parser)))

;; State management
(defn state-curr [parser]
  (or (p-get parser :state) default-state))

(defn state-prev [parser]
  (:parent (p-get parser :state)))

;; The frame stack as a vector, bottom frame first, for the rare walks
;; that index it (set*); state-relink! stores such a vector back after
;; the frames from index lo up have been replaced.
(defn- state-frames [parser]
  (loop [f (p-get parser :state) acc ()]
    (if f
      (recur (:parent f) (conj acc f))
      (vec acc))))

(defn- state-relink! [parser frames ^long lo]
  (let [n (count frames)]
    (loop [i lo
           parent (:parent (nth frames lo))]
      (if (< i n)
        (recur (inc i) (assoc (nth frames i) :parent parent))
        (p-set! parser :state parent)))))

;; (callback-rules is defined in prelude.cljc, folded into the rule flags.)

;; Frame-shape-sensitive subtrees. set* writes :m/:t into ancestor
;; frames positionally and stops at the s_l_block_scalar frame; p/match
;; scans for the deepest frame with :end set in block scalar headers
;; and in the canonical s_indent_lt/le productions.
;; Entering this rule sets :full on the frame (inherited like :doc),
;; which keeps every descendant on the slow path so the stack shape
;; those readers see is unchanged.
;; (full-frame-roots is defined in prelude.cljc, folded into the rule flags.)

;; Block scalar CONTENT has no set*/match readers (they all live in the
;; header, fully parsed before content starts), so clear :full there.
;; (full-frame-clears is defined in prelude.cljc, folded into the rule flags.)

;; Rules that must always get a real state frame even when their
;; dispatch node is nil: memoized rules need the slow path's memo
;; hook, l_bare_document carries the :doc flag the-end reads, and the
;; :full roots/clears must exist to toggle the flag. Callback anchors
;; need no entry here: a live dispatch node already forces the slow
;; path, and when a scalar-mode rule's node is pruned (see
;; scalar-mode-rules in receiver.cljc) its frame is intentionally
;; skippable.
;; (frame-required-rules is defined in prelude.cljc, folded into the rule flags.)

;; Receiver callback routing. Dispatch is resolved once per state
;; frame at push time: a frame whose rule name contains "_" is an
;; anchor and gets its node from cb-roots (nil unless the rule is in
;; callback-rules); a combinator frame extends its parent's node,
;; caching the resolved child per distinct chain in :kids. The chain
;; name matches the old scan-and-mangle scheme: anchor name joined
;; with the paren-stripped (or chr->hex) frame names above it.
;; :ext marks nodes whose chain is a proper prefix of some callback
;; key: real frames must exist below them so descendant chains resolve
;; exactly (both extension and the reset at rule frames). Below
;; non-:ext nodes every descendant chain is dead, so frames there are
;; pure bookkeeping and the frameless fast path may skip them.
(defn- build-cb-roots [receiver prefixes]
  (let [callbacks (:callbacks receiver)]
    (reduce (fn [acc name]
              (assoc acc name
                     (make-node name
                                (contains? prefixes name)
                                (get callbacks (str "try__" name))
                                (get callbacks (str "got__" name))
                                (get callbacks (str "not__" name)))))
            {}
            callback-rules)))

;; Set of every proper chain prefix of a callback key, e.g.
;; "got__c_flow_sequence__all__x5b" contributes "c_flow_sequence" and
;; "c_flow_sequence__all". A frame whose chain has no callbacks of its
;; own and is not on the way to one (not in this set) gets a nil node,
;; so receive exits immediately for the whole dead subtree.
(defn- callback-chain-prefixes [callbacks]
  (reduce (fn [acc k]
            (let [chain (str/replace k #"^(?:try|got|not)__" "")
                  parts (str/split chain #"__")]
              (loop [i 1 acc acc]
                (if (< i (count parts))
                  (recur (inc i) (conj acc (str/join "__" (take i parts))))
                  acc))))
          #{}
          (keys callbacks)))

(defn- frame-node [parser parent-node name ^long flags]
  (if (pos? (bit-and flags FLAG-ANCHOR))
    (when (pos? (bit-and flags FLAG-CBROOT))
      (get (p-get parser :cb-roots) name))
    (when parent-node
      (let [kids (nd-get parent-node :kids)
            k (get @kids name ::miss)]
        (if (identical? k ::miss)
          (let [mangled (if-let [[_ c] (re-matches #"chr\((.)\)" name)]
                          (str "x" (hex-char c))
                          (str/replace name #"\(.*" ""))
                chain (str (nd-get parent-node :chain) "__" mangled)
                callbacks (:callbacks (p-get parser :receiver))
                try-cb (get callbacks (str "try__" chain))
                got-cb (get callbacks (str "got__" chain))
                not-cb (get callbacks (str "not__" chain))
                ext (contains? (p-get parser :cb-chains) chain)
                node (when (or try-cb got-cb not-cb ext)
                       (make-node chain ext try-cb got-cb not-cb))]
            (vswap! kids assoc name node)
            node)
          k)))))

;; The dispatch node for a call of rule r under frame curr. On the JVM
;; each Rule keeps a one-entry cache: the node is a pure function of
;; the parent node (of the current cb-roots map for anchor rules), so
;; a hit skips the kids map lookup. The entry is one immutable pair,
;; so concurrent parses sharing a rule value only ever see a
;; consistent pair.
(defn- node-for [parser r curr ^long flags]
  #?(:bb (frame-node parser (sf-get curr :node) (rule-trace r) flags)
     :clj
     (let [key (if (pos? (bit-and flags FLAG-ANCHOR))
                 (when (pos? (bit-and flags FLAG-CBROOT))
                   (p-get parser :cb-roots))
                 (sf-get curr :node))]
       (when key
         (let [^objects c (rule-ncache r)
               e (aget c 0)]
           (if (and e (identical? (.key ^clojure.lang.MapEntry e) key))
             (.val ^clojure.lang.MapEntry e)
             (let [node (frame-node parser (sf-get curr :node)
                                    (rule-trace r) flags)]
               (aset c 0 (clojure.lang.MapEntry. key node))
               node)))))
     :default (frame-node parser (sf-get curr :node) (rule-trace r) flags)))

(defn state-push
  ([parser name]
   (let [curr (state-curr parser)
         flags (rule-flags name)]
     (state-push parser name
                 (frame-node parser (sf-get curr :node) name flags)
                 flags)))
  ([parser name node ^long flags]
   (let [parent (p-get parser :state)
         curr (or parent default-state)
         full (cond
                (pos? (bit-and flags FLAG-FULL-CLEAR)) false
                (pos? (bit-and flags FLAG-FULL-ROOT)) true
                :else (sf-get curr :full))]
     (p-set! parser :state
             (->StateFrame name
                           node
                           (if (pos? (bit-and flags FLAG-DOC))
                             true
                             (sf-get curr :doc))
                           (inc (long (sf-get curr :lvl)))
                           (p-get parser :pos)
                           nil
                           (sf-get curr :m)
                           (sf-get curr :t)
                           full
                           parent
                           (and (not full)
                                (not (and node (nd-get node :ext)))))))))

(defn state-pop [parser]
  (let [child (p-get parser :state)
        parent (sf-get child :parent)]
    (p-set! parser :state
            (when parent
              #?(:clj (let [^StateFrame p parent]
                        (StateFrame. (.-name p) (.-node p) (.-doc p)
                                     (.-lvl p) (sf-get child :beg)
                                     (p-get parser :pos) (.-m p) (.-t p)
                                     (.-full p) (.-parent p) (.-direct p)))
                 :default (assoc (assoc parent :beg (:beg child))
                                 :end (p-get parser :pos)))))))

(defn receive [parser receiver-fn pos]
  (let [curr-pos (p-get parser :pos)
        text (if (<= pos curr-pos)
               (text-between parser pos curr-pos)
               "")]
    (receiver-fn (p-get parser :receiver)
                 {:text text
                  :state (state-curr parser)
                  :start pos})))

;; Fire the try/got/not handler of a dispatch node, if any.
(defmacro receive-cb [parser node field pos]
  `(let [n# ~node]
     (when n#
       (when-let [f# (nd-get n# ~field)]
         (receive ~parser f# ~pos)))))

;; Memoization support. A memo record stores the parse outcome of a
;; whitelisted rule at a position: {:value :end-pos :events :entry-vols
;; :exit-vols}. Events are the net delta appended to the receiver frame
;; active at rule entry (the try/got/not cache brackets balance within
;; the call, so all committed events land in that frame). The receiver
;; volatiles below are the only mutable receiver state reachable from
;; flow-rule handlers; a hit is valid only when their current values
;; equal the recorded entry snapshot.
(defn- memo-vols [receiver]
  [(r-get receiver :anchor) (r-get receiver :tag)
   (r-get receiver :tag-map) (r-get receiver :tag-handle)
   (r-get receiver :document-start) (r-get receiver :document-end)
   (r-get receiver :in-scalar) (r-get receiver :first)])

(defn- memo-restore-vols! [receiver vols]
  (r-set! receiver :anchor (nth vols 0))
  (r-set! receiver :tag (nth vols 1))
  (r-set! receiver :tag-map (nth vols 2))
  (r-set! receiver :tag-handle (nth vols 3))
  (r-set! receiver :document-start (nth vols 4))
  (r-set! receiver :document-end (nth vols 5))
  (r-set! receiver :in-scalar (nth vols 6))
  (r-set! receiver :first (nth vols 7)))

;; Memo keys are one packed long: pos (28 bits), memo rule id (5),
;; the two rule arguments (13 each; an indent n offset by 2, or a
;; context string id), then the top? and doc? bits. A call whose
;; arguments do not fit is simply not memoized. On :clj the table is
;; a mutable java.util.HashMap so a miss costs one hash probe.
(def ^:private context-ids
  {"block-in" 1 "block-out" 2 "block-key" 3
   "flow-in" 4 "flow-out" 5 "flow-key" 6})

;; Memoization only pays for calls in the flow-key context: the
;; implicit-key alternatives of ns_flow_pair and the block implicit
;; key re-parse the same flow node at the same position, and nested
;; flow collections repeat that at every level (exponential without
;; the memo). Measured over the yaml-test-suite inputs plus the bench
;; files, 174 of 183 memo hits had a flow-key argument, and every hit
;; on the deeply nested flow inputs did; block files got no hits at
;; all, so calls in the other contexts skip the probe and the store.
(def ^:private ^:const memo-context-id 6)

(defn- memo-arg-code
  "Pack one memo rule argument into 13 bits, or -1 if it does not fit."
  ^long [a]
  (cond
    (nil? a) 0
    (number? a) (let [v (+ (long a) 2)]
                  (if (< 0 v 8192) v -1))
    :else (case a
            "block-in" 1 "block-out" 2 "block-key" 3
            "flow-in" 4 "flow-out" 5 "flow-key" 6
            -1)))

(defn- memo-key
  ^long [^long pos ^long id ^long c1 ^long c2]
  (bit-or pos
          (bit-shift-left id 28)
          (bit-shift-left c1 33)
          (bit-shift-left c2 46)))

(defn- memo-get [parser key]
  #?(:clj (let [^java.util.HashMap m (p-get parser :memo)] (.get m key))
     :glj (get (p-get parser :memo) key)
     :lg (get (p-get parser :memo) key)))

(defn- memo-put! [parser key entry]
  #?(:clj (let [^java.util.HashMap m (p-get parser :memo)]
            (.put m key entry))
     :glj (p-swap! parser :memo assoc key entry)
     :lg (p-swap! parser :memo assoc key entry)))

;; Number of open receiver cache levels (see receiver push-event).
(defn- cache-depth ^long [receiver]
  (+ (count (r-get receiver :cache))
     (if (r-get receiver :ctop) 1 0)))

(defn- memo-frame-len [receiver top?]
  (if top?
    (count (r-get receiver :events))
    (count (r-get receiver :ctop))))

(defn- memo-delta [receiver top? base]
  (let [frame (if top?
                (r-get receiver :events)
                (r-get receiver :ctop))]
    (subvec frame base)))

(defn- memo-replay! [parser receiver top? hit]
  (p-set! parser :pos (:end-pos hit))
  (when (pos? (count (:events hit)))
    (if top?
      (r-swap! receiver :events into (:events hit))
      (r-swap! receiver :ctop into (:events hit))))
  (memo-restore-vols! receiver (:exit-vols hit))
  (:value hit))

;; Forward declarations for grammar functions
(declare call)

(defn- call-arg
  "Evaluate one rule argument: nested rule calls and rule vectors are
  called for their value, anything else is passed through."
  [parser a]
  (if (or (vector? a) (fn? a))
    (invoke parser a "any")
    a))

(defn- check-type! [trace type value]
  (when (if (or (identical? type "boolean") (= type "boolean"))
          (not (or (nil? value)
                   (true? value)
                   (false? value)))
          (and (not= type "any")
               (not= (typeof* value) type)))
    (FAIL (str "Calling '" trace "' returned '" (typeof* value)
               "' instead of '" type "'"))))

(defn- production [parser func]
  (if-let [overrides (p-get parser :productions)]
    (if-let [r (rule-of func)]
      (get overrides (rule-trace r) func)
      func)
    func))

;; The central call mechanism
(defn- call-rule
  [parser func type]
   (let [fvec (when (vector? func) func)
         func (production parser (if fvec (nth fvec 0) func))]
     ;; If func is a number or string, return it directly
     (cond
       (number? func) func
       (string? func) func
       :else
       (do
         (when-not (fn? func)
           (FAIL (str "Bad call type '" (typeof* func) "' for '" func "'")))

         (let [r (rule-of func)
               func (rule-fn r func)
               trace (or (when r (rule-trace r)) (str func))
               flags #?(:bb (long (or (:flags r) (rule-flags trace)))
                        :clj (if r (rule-bits r) (rule-flags trace))
                        :default (long (or (:flags r)
                                           (rule-flags trace))))
               curr (state-curr parser)
               node (if (and r (rule-trace r))
                      (node-for parser r curr flags)
                      (frame-node parser (sf-get curr :node) trace flags))
               ;; Frameless additionally requires the parent node to be
               ;; non-extensible: a skipped frame's descendants resolve
               ;; their chains against the nearest real ancestor, so
               ;; skipping a frame under an :ext node would let inner
               ;; combinators of unrelated rules reconnect to a live
               ;; chain and fire its callbacks (rule frames reset
               ;; chains; that reset must be preserved by a real
               ;; frame). Leaves have no descendants, so their own nil
               ;; node suffices.
               fast (when (and FAST (nil? node))
                      (cond
                        (and r (rule-leaf? r)) :leaf
                        (and (sf-get curr :direct)
                             (zero? (bit-and flags FLAG-FRAMED)))
                        :frameless
                        :else nil))
               ;; Rule vectors carry the arguments after the function;
               ;; the common arities are applied directly so no
               ;; argument vector is built per call.
               nargs (if fvec
                       (long (vcount fvec))
                       1)
               gate (when r (rule-gate r))
               bool-type? (or (identical? type "boolean")
                              (= type "boolean"))]
           (if (and gate
                    (not (gate parser))
                    ;; A failed gate skips the frame and the memo probe
                    ;; only when the rule itself has no try/not
                    ;; callbacks to fire; otherwise the body gate fails
                    ;; inside the frame exactly as before.
                    (or (nil? node)
                        (and (nil? (nd-get node :cb-try))
                             (nil? (nd-get node :cb-not)))))
             (do
               (when COUNT
                 (count! trace)
                 (count! :path/gated))
               false)
             (do
           (when COUNT
             (count! trace)
             (count! (case fast
                       :leaf :path/leaf
                       :frameless :path/frameless
                       :path/slow)))
           (case fast
             ;; Leaf fast path: chr/rng/chars matchers make no nested
             ;; calls and no callback can fire here, so skip the frame,
             ;; receive dispatch and memo gate. Inside :full subtrees
             ;; the parent frame still gets the :beg/:end update
             ;; state-pop would have written, because the p/match scan
             ;; there depends on it; nothing reads them elsewhere.
             :leaf
             (if (sf-get curr :full)
               (let [pos0 (p-get parser :pos)
                     value (func parser)]
                 (when-let [top (p-get parser :state)]
                   (p-set! parser :state
                           (assoc top :beg pos0 :end (p-get parser :pos))))
                 value)
               (func parser))

             ;; Frameless fast path: combinators and plain rules where
             ;; no callback can fire, outside frame-shape-sensitive
             ;; (:full) subtrees and not in frame-required-rules.
             ;; Everything they or their subtrees observe (:doc, :m,
             ;; :t via inheritance; pos via volatiles) is unaffected
             ;; by the missing frame.
             :frameless
             (let [value (let [v (case nargs
                                    1 (func parser)
                                    2 (func parser
                                            (call-arg parser (nth fvec 1)))
                                    3 (func parser
                                            (call-arg parser (nth fvec 1))
                                            (call-arg parser (nth fvec 2)))
                                    (FAIL (str "Too many arguments for '"
                                               trace "'")))]
                           (if (or (fn? v) (vector? v))
                             (invoke parser v)
                             v))]
               (when-not (identical? type "any") (check-type! trace type value))
               value)

             ;; Slow path: full frame, receive dispatch, memoization
             (do
               (state-push parser trace node flags)

               (let [a1 (when (> nargs 1) (call-arg parser (nth fvec 1)))
                     a2 (when (> nargs 2) (call-arg parser (nth fvec 2)))
                     pos (p-get parser :pos)
                     receiver (when MEMO (p-get parser :receiver))
                     memo? (and MEMO
                                bool-type?
                                (nil? (p-get parser :token-trace))
                                (pos? (bit-and flags FLAG-MEMO))
                                (nil? (r-get receiver :callback)))
                     c1 (if memo? (memo-arg-code a1) 0)
                     c2 (if memo? (memo-arg-code a2) 0)
                     memo? (and memo?
                                (or (== c1 memo-context-id)
                                    (== c2 memo-context-id)))
                     ;; A missing memo id (a build whose runtime drops
                     ;; function metadata) disables memoization for the
                     ;; call rather than packing a nil key.
                     memo-id (when memo?
                               (or (when r (rule-memo-id r))
                                   (get memo-rule-ids trace)))
                     memo? (and memo? memo-id
                                (< nargs 4) (>= c1 0) (>= c2 0)
                                (< (long pos) 268435456))
                     top? (when memo? (nil? (r-get receiver :ctop)))
                     key (when memo?
                           (bit-or
                            (memo-key pos memo-id c1 c2)
                            (if top? (bit-shift-left 1 59) 0)
                            (if (sf-get (state-curr parser) :doc)
                              (bit-shift-left 1 60)
                              0)))
                     entry-vols (when memo? (memo-vols receiver))
                     hit (when memo?
                           (let [h (memo-get parser key)]
                             (when (and h (= (:entry-vols h) entry-vols))
                               h)))
                     _ (when (and COUNT hit)
                          (count! :path/memo-hit)
                          (count! (str "hit/" trace "/" a1 "/" a2)))
                     value
                     (if hit
                       (memo-replay! parser receiver top? hit)
                       (let [depth (when memo? (cache-depth receiver))
                             base (when memo? (memo-frame-len receiver top?))
                             _ (receive-cb parser node :cb-try pos)
                             value (let [v (case nargs
                                              1 (func parser)
                                              2 (func parser a1)
                                              3 (func parser a1 a2)
                                              (FAIL (str "Too many arguments "
                                                         "for '" trace "'")))]
                                     (if (or (fn? v) (vector? v))
                                       (invoke parser v)
                                       v))]
                         (when-not (identical? type "any") (check-type! trace type value))

                         ;; Handle result
                         (when bool-type?
                           (if value
                             (receive-cb parser node :cb-got pos)
                             (receive-cb parser node :cb-not pos)))

                         ;; The cache-depth check guards against a rule
                         ;; that leaves the receiver frame stack
                         ;; unbalanced; such a result cannot be replayed
                         ;; from its entry frame.
                         (when (and memo?
                                    (= depth (cache-depth receiver)))
                           (memo-put! parser key
                                   {:value value
                                    :end-pos (p-get parser :pos)
                                    :events (memo-delta receiver top? base)
                                    :entry-vols entry-vols
                                    :exit-vols (memo-vols receiver)}))
                         value))]

                 (state-pop parser)
                 value))))))))))

(defn call
  ([parser func] (call parser func "boolean"))
  ([parser func type]
   (if-let [trace (p-get parser :token-trace)]
     (let [{:keys [matches]} @trace
           start (p-get parser :pos)
           rule (rule-of (if (vector? func) (first func) func))
           name (when rule (rule-trace rule))
           tracked? (contains? (:rules @trace) name)
           opened (when tracked? (:clock (vswap! trace update :clock (fnil inc 0))))
           value (call-rule parser func type)
           end (p-get parser :pos)]
       (if (or (false? value) (nil? value) (< end start))
         (vswap! trace assoc :matches matches)
         (do
           (when tracked?
             (let [closed (:clock (vswap! trace update :clock inc))]
               (vswap! trace update :matches conj [name start end opened closed])))
           (when (>= end (:end @trace))
             (vswap! trace assoc :end end :prefix (:matches @trace)))))
       value)
     (call-rule parser func type))))

(defn- probe [parser f]
  (if-let [trace (p-get parser :token-trace)]
    (do
      (p-set! parser :token-trace nil)
      (try (invoke parser f)
           (finally (p-set! parser :token-trace trace))))
    (invoke parser f)))

;; Node-to-node invocation. When the current frame's dispatch node is
;; not extensible and the frame is not :full, call would take the leaf
;; or frameless path for any rule that is neither framed nor a callback
;; anchor, and that path does nothing observable but apply the function
;; (the frame it skips is dead bookkeeping, see call). So apply it here
;; directly and skip the call prologue. Everything else (framed rules,
;; callback anchors, live dispatch nodes, :full subtrees, plain values)
;; goes through call as before.
(defn invoke
  ([parser f] (invoke parser f "boolean"))
  ([parser f type]
  (let [fvec (when (vector? f) f)
        func (production parser (if fvec (nth fvec 0) f))
        r (rule-of func)]
    (if (and FAST
             (nil? (p-get parser :token-trace))
             r
             (rule-direct? r)
             (let [top (p-get parser :state)]
               (or (nil? top) (sf-get top :direct))))
      ;; A rule function returns either its value or the combinator
      ;; tree to run (a constructor); the loop applies trees until a
      ;; value comes back. The frame condition checked above holds
      ;; for every iteration (rule functions leave the frame stack
      ;; as they found it), so only the tree's own flags are checked.
      (loop [fvec fvec func func r r]
        (when COUNT
          (count! (rule-trace r))
          (count! :path/direct))
        (let [gate (rule-gate r)]
          (if (and gate (not (gate parser)))
            false
            (let [func (rule-fn r func)
                  v (if fvec
                      (case (long (vcount fvec))
                        2 (func parser (call-arg parser (nth fvec 1)))
                        3 (func parser
                                (call-arg parser (nth fvec 1))
                                (call-arg parser (nth fvec 2)))
                        (FAIL (str "Too many arguments for '"
                                   (rule-trace r) "'")))
                      (func parser))]
              (if (or (fn? v) (vector? v))
                (let [fvec (when (vector? v) v)
                      func (production parser (if fvec (nth fvec 0) v))
                      r (rule-of func)]
                  (if (and r
                           (rule-direct? r))
                    (recur fvec func r)
                    (call parser v type)))
                v)))))
      (call parser f type)))))

;; Special functions - internal versions
(defn start-of-line* [parser]
  (let [pos (long (p-get parser :pos))
        input (input* parser)]
    (or (== pos 0)
        (>= pos (long (p-get parser :end)))
        (ch= (char-at input (dec pos)) \newline))))

(defn end-of-stream* [parser]
  (>= (p-get parser :pos) (p-get parser :end)))

#?(:lg nil
   :default
   (defn- doc-end-marker?
     "True when input at pos starts with --- or ... followed by
     whitespace or end of input. Equivalent to the regex
     ^(?:---|\\.\\.\\.)((?=\\s)|$) without the per-call pattern
     compile and full-suffix substring. input is the indexable input
     (see input*)."
     [input pos]
     (let [len #?(:clj (.length ^String input) :glj (count input))]
       (and (<= (+ pos 3) len)
            (let [c (char-at input pos)]
              (and (or (ch= c \-) (ch= c \.))
                   (ch= c (char-at input (inc pos)))
                   (ch= c (char-at input (+ pos 2)))))
            (or (= (+ pos 3) len)
                (let [c (char-at input (+ pos 3))]
                  ;; Java \s is [ \t\n\x0B\f\r]
                  (or (ch= c \space) (ch= c \tab) (ch= c \newline)
                      (ch= c \return) (ch= c \formfeed)
                      (ch= c (char 11)))))))))

(defn the-end [parser]
  (or (end-of-stream* parser)
      (and (:doc (state-curr parser))
           (start-of-line* parser)
           (if-let [rule (get (p-get parser :productions) "c_forbidden")]
             (let [pos (p-get parser :pos)
                   state (p-get parser :state)]
               ;; Evaluate the production as lookahead without recursing into
               ;; the document-boundary guard in its character matchers.
               (try
                 (p-set! parser :state (assoc state :doc false))
                 (boolean (call parser rule))
                 (finally
                   (p-set! parser :pos pos)
                   (p-set! parser :state state))))
             #?(:clj (doc-end-marker? (input* parser) (p-get parser :pos))
              :glj (doc-end-marker? (input* parser) (p-get parser :pos))
              :lg (let [remaining (subs (p-get parser :input) (p-get parser :pos))
                        prefix (re-find #"^(?:---|\.\.\.)" remaining)]
                    (when prefix
                      (let [after (subs remaining (count prefix))]
                        (or (empty? after)
                            (re-find #"^\s" after))))))))))

;; Range tables are flat [lo0 hi0 lo1 hi1 ...] sorted vectors of
;; inclusive codepoint bounds, computed at grammar-generation time.
;; Scanners and gates convert theirs once at construction with
;; range-table: a long array on :clj so every bound read is an
;; unboxed aget, the vector itself elsewhere.
(defn range-table [v]
  #?(:clj (long-array v) :default (vec v)))

(defn- rng-at ^long [r ^long i]
  #?(:clj (aget ^longs r i) :default (nth r i)))

(defn- rng-count ^long [r]
  #?(:clj (alength ^longs r) :default (count r)))

;; Codepoint membership in a range table, shared by the gate
;; predicates and fused scanners below.
(defn- in-ranges? [^long cp r ^long n]
  (loop [i 0]
    (if (< i n)
      (if (< cp (rng-at r i))
        false
        (or (<= cp (rng-at r (+ i 1)))
            (recur (+ i 2))))
      false)))

;; Lookahead-gate predicate: true when the next codepoint falls in
;; the range table r (built once per rule with range-table) and
;; the-end does not hold. With GATE off it always answers true, so
;; gated rules behave exactly as ungated ones. Not a combinator:
;; called directly by generated rule bodies, consumes nothing, fires
;; no callbacks.
(defn ahead? [parser r]
  (if GATE
    (when-not (the-end parser)
      (in-ranges? (cp-at (input* parser) (p-get parser :pos))
                  r (rng-count r)))
    true))

;; Skip-ahead lookahead gate: true when the first content codepoint
;; after any run of blanks (space/tab/CR/LF) and comment lines falls
;; in ranges. Used to gate rules whose FIRST set sits behind a
;; separation (s-l+block-scalar: after s-separate and optional
;; properties the next char must be one of | > ! &). The skip is a
;; permissive superset of every separation the subtree could perform,
;; and both land on the same first non-blank non-comment character,
;; so the gate never rejects an input the subtree could match; where
;; the skip is sloppier than the real separation (indent limits, doc
;; markers, badly placed '#'), it errs toward true and the subtree
;; fails normally. False at end of input (the gated rules all need a
;; real character). With GATE off it always answers true.
(defn ahead-skip? [parser r]
  (if GATE
    (let [input (input* parser)
          end (long (p-get parser :end))
          n (rng-count r)]
      (loop [i (long (p-get parser :pos))]
        (if (>= i end)
          false
          (let [ch (char-at input i)]
            (cond
              (or (ch= ch \space) (ch= ch \tab)
                  (ch= ch \newline) (ch= ch \return))
              (recur (inc i))

              (ch= ch \#)
              (recur (long (loop [j (inc i)]
                             (if (and (< j end)
                                      (not (ch= (char-at input j) \newline)))
                               (recur (inc j))
                               j))))

              :else
              (in-ranges? (cp-at input i) r n))))))
    true))

;; In-line lookahead gate: true at a line start, or when the next
;; codepoint after any spaces/tabs on the current line falls in
;; ranges. Used to gate s-l+block-collection, whose every successful
;; path requires one of: a zero-width separation at a line start, a
;; line break or comment ending the current line (both the separation
;; and s-l-comments paths), or an in-line '!' / '&' node property. A
;; plain in-line value character fails all of them, so the gate
;; rejecting it never blocks a would-succeed parse. False at end of
;; input (the gated rule needs real collection content). With GATE
;; off it always answers true.
(defn ahead-inline? [parser r]
  (if GATE
    (let [input (input* parser)
          end (long (p-get parser :end))
          pos (long (p-get parser :pos))
          n (rng-count r)]
      (or (zero? pos)
          (ch= (char-at input (dec pos)) \newline)
          (loop [i pos]
            (if (>= i end)
              false
              (let [ch (char-at input i)]
                (if (or (ch= ch \space) (ch= ch \tab))
                  (recur (inc i))
                  (in-ranges? (cp-at input i) r n)))))))
    true))

;; Continuation gate for s-ns-plain-next-line(n,c), called with the
;; rule's n and the ns-char range table. The rule can only match when
;; the rest of the current line is blanks followed by a line break
;; (s-flow-folded starts with an optional in-line separation and a
;; b-break) and the first line after any run of blank lines has at
;; least n leading spaces (s-flow-line-prefix needs s-indent(n)) and
;; then, after in-line whites, a ns-char (ns-plain-char(c) is a
;; subset of ns-char: the '#' alternative needs a preceding ns-char,
;; impossible right after the prefix). A line with fewer than n
;; leading spaces and any non-blank content fails both l-empty and
;; s-flow-line-prefix, so the rule fails there too. Where the check
;; is looser than the rule (indicators, document markers, tabs in
;; the indent, the-end) it answers true and the subtree fails
;; normally. No receiver callback can fire in that subtree outside
;; scalar mode (the l-empty, ns-char and s-white callbacks are
;; scalar-mode-only, see receiver.cljc, and plain scalars never sit
;; inside block scalar content), so skipping it loses no event.
;; With GATE off it always answers true.
(defn plain-next-line? [parser n r]
  (if GATE
    (let [input (input* parser)
          end (long (p-get parser :end))
          n (long n)
          rn (rng-count r)
          i (long (loop [i (long (p-get parser :pos))]
                    (if (and (< i end)
                             (let [ch (char-at input i)]
                               (or (ch= ch \space) (ch= ch \tab))))
                      (recur (inc i))
                      i)))
          j (long (if (>= i end)
                    -1
                    (let [ch (char-at input i)]
                      (cond
                        (ch= ch \newline) (inc i)
                        (ch= ch \return)
                        (if (and (< (inc i) end)
                                 (ch= (char-at input (inc i)) \newline))
                          (+ i 2)
                          (inc i))
                        :else -1))))]
      (if (neg? j)
        false
        (loop [i j]
          (let [k (long (loop [k i]
                          (if (and (< k end) (ch= (char-at input k) \space))
                            (recur (inc k))
                            k)))
                m (long (loop [m k]
                          (if (and (< m end)
                                   (let [ch (char-at input m)]
                                     (or (ch= ch \space) (ch= ch \tab))))
                            (recur (inc m))
                            m)))]
            (if (>= m end)
              false
              (let [ch (char-at input m)]
                (cond
                  (ch= ch \newline) (recur (inc m))
                  (ch= ch \return)
                  (recur (if (and (< (inc m) end)
                                  (ch= (char-at input (inc m)) \newline))
                           (+ m 2)
                           (inc m)))
                  :else (and (>= (- k i) n)
                             (in-ranges? (cp-at input m) r rn)))))))))
    true))

;; Grammar-callable versions (return functions). The wrappers carry no
;; per-call state, so each is built once and shared.
(def ^:private start-of-line-rule
  (name* "start_of_line"
    (fn [p] (start-of-line* p))
    "start_of_line"))

(defn start-of-line [parser]
  start-of-line-rule)

(def ^:private end-of-stream-rule
  (name* "end_of_stream"
    (fn [p] (end-of-stream* p))
    "end_of_stream"))

(defn end-of-stream [parser]
  end-of-stream-rule)

(def ^:private empty-rule*
  (name* "empty"
    (fn [p] true)
    "empty"))

(defn empty-rule [parser]
  empty-rule*)

;; Character matching primitives. Rule bodies reconstruct their
;; combinator trees on every invocation, so these matchers are cached
;; by their construction args (they don't capture the parser). The
;; caches are bounded by the distinct chars/ranges in the grammar.
;; Matchers carry :leaf metadata: they consume at most one codepoint,
;; make no nested calls, and are eligible for call's leaf fast path.
;; Public because the generated grammar marks fused class rules too.
(defn leaf* [f]
  (leaf-rule f))

;; Generated rule bodies are combinator trees that depend only on the
;; rule arguments (n, c, t and a set-m rule's detected m), so each rule
;; keeps one tree per distinct argument set. The key is one packed
;; long: 20 bits per argument, a number offset by 2 or a small id for
;; the context and chomping strings. An argument that does not fit
;; simply rebuilds the tree. On :clj the table is a mutable
;; java.util.HashMap so a lookup is one probe with no key allocation
;; beyond the boxed long.
(def ^:private body-arg-ids
  {"block-in" 1 "block-out" 2 "block-key" 3
   "flow-in" 4 "flow-out" 5 "flow-key" 6
   "strip" 7 "clip" 8 "keep" 9})

(defn- body-arg-code ^long [a]
  (cond
    (nil? a) 0
    (number? a) (let [v (+ (long a) 2)]
                  (if (< 0 v 1048576) v -1))
    :else (case a
            "block-in" 1 "block-out" 2 "block-key" 3
            "flow-in" 4 "flow-out" 5 "flow-key" 6
            "strip" 7 "clip" 8 "keep" 9
            -1)))

(defn- body-key ^long [^long c1 ^long c2 ^long c3]
  (if (or (neg? c1) (neg? c2) (neg? c3))
    -1
    (bit-or c1 (bit-shift-left c2 20) (bit-shift-left c3 40))))

(defn body-cache []
  #?(:clj (java.util.HashMap.) :default (volatile! {})))

(defn- body-lookup [cache ^long key]
  (when-not (neg? key)
    #?(:clj (.get ^java.util.HashMap cache key)
       :default (get @cache key))))

(defn- body-store! [cache ^long key body]
  (when-not (neg? key)
    #?(:clj (.put ^java.util.HashMap cache key body)
       :default (vswap! cache assoc key body)))
  body)

(defn body-get
  ([cache a]
   (body-lookup cache (body-key (body-arg-code a) 0 0)))
  ([cache a b]
   (body-lookup cache (body-key (body-arg-code a) (body-arg-code b) 0)))
  ([cache a b c]
   (body-lookup cache (body-key (body-arg-code a) (body-arg-code b)
                                (body-arg-code c)))))

(defn body-put!
  ([cache a body]
   (body-store! cache (body-key (body-arg-code a) 0 0) body))
  ([cache a b body]
   (body-store! cache (body-key (body-arg-code a) (body-arg-code b) 0)
                body))
  ([cache a b c body]
   (body-store! cache (body-key (body-arg-code a) (body-arg-code b)
                                (body-arg-code c))
                body)))

;; Mark a rule with a lookahead gate predicate (see GATE-FIRST and
;; friends in util/generate-yaml-grammar). call and invoke run it
;; before doing any per-call work; the generated body keeps its own
;; copy of the gate for the targets without function metadata.
(defn gate* [f pred]
  (gate-rule f pred))

;; Fused ns-plain-first(c) leaf (see gen-plain-first-rule in the
;; generator): one codepoint from fr (ns-char minus c-indicator), or
;; one of ? : - followed by a codepoint in safe (ns-plain-safe(c),
;; looked at but not consumed). Equivalent to the spec's any/but/chk
;; tree including the the-end guard; fusing the ns-char reference is
;; sound for the same reason as in plain-in-line (its callback is
;; scalar-mode-only and plain scalars never occur inside block scalar
;; content).
(defn plain-first [parser fr safe]
  (let [fr (range-table fr)
        frn (rng-count fr)
        safe (range-table safe)
        sn (rng-count safe)]
    (leaf*
     (name* "plain-first"
       (fn plain-first-fn [p]
         (when-not (the-end p)
           (let [input (input* p)
                 end (long (p-get p :end))
                 pos (long (p-get p :pos))
                 cp (cp-at input pos)]
             (cond
               (in-ranges? cp fr frn)
               (do (p-set! p :pos (+ pos #?(:clj (Character/charCount cp)
                                            :glj 1
                                            :lg 1)))
                   true)

               (and (or (== cp 0x3F) (== cp 0x3A) (== cp 0x2D))
                    (< (inc pos) end)
                    (in-ranges? (cp-at input (inc pos)) safe sn))
               (do (p-set! p :pos (inc pos))
                   true)

               :else false))))
       "plain-first"))))

;; Fused nb-ns-plain-in-line(c) scanner: ( s-white* ns-plain-char(c) )*
;; as one leaf matcher. safe is the context's ns-plain-safe class,
;; ns-ranges the ns-char class (for the '#' lookbehind); both computed
;; at generation time. Semantics mirror the combinator tree exactly:
;; whites (SP/TAB) are consumed greedily per iteration and dropped
;; when no plain char follows (the rep2/all backtrack); a plain char
;; is safe-minus-':'/'#', or '#' preceded by an ns-char (codePointAt
;; on the preceding index, matching the chk('<=') quirk for astral
;; chars), or ':' followed by a safe char; the doc-end-marker guard
;; runs at the would-be plain-char position, where the original's
;; leaf matchers would have hit their the-end guard (whites need no
;; guard: mid-line positions are never line starts, and a marker line
;; makes the iteration fail and backtrack identically). Fusing
;; s-white/ns-char references is sound here despite FUSE-BARRIER:
;; their callbacks are scalar-mode-only (receiver.cljc
;; scalar-mode-rules) and plain scalars cannot occur inside block
;; scalar content, so those callbacks are always pruned during this
;; scan.
(defn plain-in-line [parser safe ns-ranges]
  (let [safe (range-table safe)
        sn (rng-count safe)
        ns-ranges (range-table ns-ranges)
        nn (rng-count ns-ranges)]
    (leaf*
     (name* "plain+"
       (fn plain-in-line-fn [p]
         (let [input (input* p)
               end (long (p-get p :end))
               doc (:doc (state-curr p))]
           (loop [pos (long (p-get p :pos))]
             (let [q (long (loop [i pos]
                               (if (< i end)
                                 (let [ch (char-at input i)]
                                   (if (or (ch= ch \space) (ch= ch \tab))
                                     (recur (inc i))
                                     i))
                                 i)))
                   w (if (or (>= q end)
                             (and doc
                                  (or (zero? q)
                                      (ch= (char-at input (dec q)) \newline))
                                  #?(:clj (doc-end-marker? input q)
                                     :glj (doc-end-marker? input q)
                                     :lg (re-find #"^(?:---|\.\.\.)(\s|$)"
                                                  (subs input q)))))
                       0
                       (let [cp (cp-at input q)]
                         (cond
                           (and (in-ranges? cp safe sn)
                                (not (== cp 0x3A))
                                (not (== cp 0x23)))
                           #?(:clj (Character/charCount cp) :glj 1 :lg 1)

                           (= cp 0x23)
                           (if (and (pos? q)
                                    (in-ranges?
                                     (cp-at input (dec q))
                                     ns-ranges nn))
                             1
                             0)

                           (= cp 0x3A)
                           (if (and (< (inc q) end)
                                    (in-ranges?
                                     (cp-at input (inc q))
                                     safe sn))
                             1
                             0)

                           :else 0)))]
               (if (zero? w)
                 (do (p-set! p :pos pos)
                     true)
                 (recur (+ q (long w))))))))
       "plain+"))))

;; Fused single-quoted content scanner, covering nb-single-one-line
;; (keep true: nb-single-char*) and nb-ns-single-in-line (keep false:
;; ( s-white* ns-single-char )*, trailing whites dropped) as one leaf
;; matcher. ranges is the nb-single-char class (nb-json minus "'",
;; whites included); a "''" pair is one quoted quote and commits like
;; any non-white char. Guards mirror the original leaves: end/marker
;; check per position, and the doubled-quote lookahead needs only the
;; end bound (its position is never a line start, the previous char
;; is "'"). Always succeeds (both reps are min 0), leaving pos at the
;; last committed match.
(defn squo-scan [parser ranges keep]
  (let [ranges (range-table ranges)
        n (rng-count ranges)]
    (leaf*
     (name* "squo+"
       (fn squo-scan-fn [p]
         (let [input (input* p)
               end (long (p-get p :end))
               doc (:doc (state-curr p))
               finish (fn [cur commit]
                        (p-set! p :pos (if keep cur commit))
                        true)]
           (loop [commit (long (p-get p :pos))
                  cur (long (p-get p :pos))]
             (if (or (>= cur end)
                     (and doc
                          (or (zero? cur)
                              (ch= (char-at input (dec cur)) \newline))
                          #?(:clj (doc-end-marker? input cur)
                             :glj (doc-end-marker? input cur)
                             :lg (re-find #"^(?:---|\.\.\.)(\s|$)"
                                          (subs input cur)))))
               (finish cur commit)
               (let [cp (cp-at input cur)]
                 (cond
                   (= cp 0x27)
                   (if (and (< (inc cur) end)
                            (ch= (char-at input (inc cur)) \'))
                     (recur (+ cur 2) (+ cur 2))
                     (finish cur commit))

                   (in-ranges? cp ranges n)
                   (let [nxt (+ cur #?(:clj (Character/charCount cp)
                                       :glj 1
                                       :lg 1))]
                     (if (or keep
                             (not (or (= cp 0x20) (= cp 0x9))))
                       (recur nxt nxt)
                       (recur commit nxt)))

                   :else
                   (finish cur commit)))))))
       "squo+"))))

;; True when the k chars at from..from+k-1 are all inside ranges and
;; in bounds. Used for the \x/\u/\U hex runs in dquo-scan; hex digits
;; are BMP so per-index codePointAt is exact.
(defn- range-run? [input from k end ranges n]
  (loop [i 0]
    (if (= i k)
      true
      (let [pos (+ from i)]
        (if (and (< pos end)
                 (in-ranges? (cp-at input pos)
                             ranges n))
          (recur (inc i))
          false)))))

;; Fused double-quoted content scanner, covering nb-double-one-line
;; (keep true: nb-double-char*) and nb-ns-double-in-line (keep false:
;; ( s-white* ns-double-char )*, trailing whites dropped). ranges is
;; the nb-double-char class (nb-json minus '\\' and '"'), esc the
;; single-char escape set, hex the ns-hex-digit class; all computed at
;; generation time. At '\\' the escape is validated inline: one
;; single-set char, or x/u/U with exactly 2/4/8 hex digits; on an
;; invalid escape the scan ends with the backslash unconsumed, exactly
;; where the original rep stopped (s-double-escaped then reclaims a
;; trailing '\\' before a line break in multi-line context). Escape
;; interior positions are never line starts (previous char is '\\',
;; x/u/U, or a hex digit), so only end-of-stream bounds are checked
;; there; the per-position end/marker guard runs where the original
;; leaves ran theirs. Escapes count as non-white chars and commit any
;; pending whites. Always succeeds (both reps are min 0).
(defn dquo-scan [parser ranges esc hex keep]
  (let [ranges (range-table ranges)
        n (rng-count ranges)
        esc (range-table esc)
        en (rng-count esc)
        hex (range-table hex)
        hn (rng-count hex)]
    (leaf*
     (name* "dquo+"
       (fn dquo-scan-fn [p]
         (let [input (input* p)
               end (long (p-get p :end))
               doc (:doc (state-curr p))
               finish (fn [cur commit]
                        (p-set! p :pos (if keep cur commit))
                        true)]
           (loop [commit (long (p-get p :pos))
                  cur (long (p-get p :pos))]
             (if (or (>= cur end)
                     (and doc
                          (or (zero? cur)
                              (ch= (char-at input (dec cur)) \newline))
                          #?(:clj (doc-end-marker? input cur)
                             :glj (doc-end-marker? input cur)
                             :lg (re-find #"^(?:---|\.\.\.)(\s|$)"
                                          (subs input cur)))))
               (finish cur commit)
               (let [cp (cp-at input cur)]
                 (cond
                   (= cp 0x5C)
                   (let [q (inc cur)
                         c2 (when (< q end)
                              (cp-at input q))
                         w (cond
                             (nil? c2) 0
                             (in-ranges? c2 esc en) 2
                             (and (= c2 0x78)
                                  (range-run? input (inc q) 2 end hex hn)) 4
                             (and (= c2 0x75)
                                  (range-run? input (inc q) 4 end hex hn)) 6
                             (and (= c2 0x55)
                                  (range-run? input (inc q) 8 end hex hn)) 10
                             :else 0)]
                     (if (zero? w)
                       (finish cur commit)
                       (let [nxt (+ cur (long w))]
                         (recur nxt nxt))))

                   (in-ranges? cp ranges n)
                   (let [nxt (+ cur #?(:clj (Character/charCount cp)
                                       :glj 1
                                       :lg 1))]
                     (if (or keep
                             (not (or (= cp 0x20) (= cp 0x9))))
                       (recur nxt nxt)
                       (recur commit nxt)))

                   :else
                   (finish cur commit)))))))
       "dquo+"))))

;; Fused s-indent(<n) / s-indent(<=n). The spec productions read
;; s-space{m} with m < n (resp. <= n), but the reference parser's
;; combinator tree computes m via p/match, which returns the LAST
;; completed sub-match: the final zero-width failed s-space iteration
;; that ended the rep. So len is always 0 and the actual, suite-
;; validated semantics are: when 0 < n (resp. 0 <= n) consume the
;; whole space run, otherwise consume nothing; always succeed (the
;; p/may wrapper). consume bakes that comparison in at construction.
;; No the-end guard is needed: a doc-end marker line never starts
;; with a space, so the marker can never cut a space run.
(defn indent-cmp [parser consume]
  (leaf*
   (name* "indent-cmp"
     (fn indent-cmp-fn [p]
       (when consume
         (let [input (input* p)
               end (long (p-get p :end))]
           (loop [i (long (p-get p :pos))]
             (if (and (< i end) (ch= (char-at input i) \space))
               (recur (inc i))
               (p-set! p :pos i)))))
       true)
     "indent-cmp")))

;; Fused s-separate-in-line: s-white+ | start-of-line as one leaf.
(defn sep-in-line [parser]
  (leaf*
   (name* "sep+"
     (fn sep-in-line-fn [p]
       (let [input (input* p)
             end (long (p-get p :end))
             pos (long (p-get p :pos))
             w (loop [i pos]
                 (if (and (< i end)
                          (let [ch (char-at input i)]
                            (or (ch= ch \space) (ch= ch \tab))))
                   (recur (inc i))
                   (- i pos)))]
         (cond
           (pos? w) (do (p-set! p :pos (+ pos w)) true)
           (or (zero? pos)
               (ch= (char-at input (dec pos)) \newline)) true
           :else false)))
     "sep+")))

;; Fused s-l-comments scanner:
;;   ( s-b-comment | start-of-line ) l-comment*
;;   s-b-comment ::= ( s-separate-in-line c-nb-comment-text? )? b-comment
;;   l-comment   ::= s-separate-in-line c-nb-comment-text? b-comment
;; nb-ranges is the nb-char class for comment text. Semantics mirror
;; the combinator tree exactly: the optional group in s-b-comment
;; commits once the separation matches (rep(0,1) does not retry with
;; zero iterations, so separation followed by neither comment nor
;; break fails the whole alternative); l-comment* stops at the first
;; failure or at a zero-width success (EOF after the final newline,
;; the rep's no-progress guard). The doc-end-marker guard applies at
;; each line position exactly where the original leaf matchers ran
;; the-end: a marker line fails both the break and the comment
;; matchers but still satisfies start-of-line, matching the original
;; backtrack. No rule in this subtree has receiver callbacks; the
;; whites cross the s-white FUSE-BARRIER on the same scalar-mode
;; argument as the other fused scanners.
;; Core of the s-l-comments scan, shared by comments-scan and
;; sep-lines: returns the position after the comment block, or nil
;; when s-l-comments would fail at pos.
(defn- comments* [input end doc nb-ranges nn pos]
  (let [end (long end)
        line-start? (fn [pos]
                             (or (zero? pos)
                                 (ch= (char-at input (dec pos)) \newline)))
               marker? (fn [pos]
                         (and doc (line-start? pos)
                              #?(:clj (doc-end-marker? input pos)
                                 :glj (doc-end-marker? input pos)
                                 :lg (re-find #"^(?:---|\.\.\.)(\s|$)"
                                              (subs input pos)))))
               ;; s-separate-in-line: whites+ (guarded by the marker
               ;; check at entry, like the original per-char leaves),
               ;; or zero-width at a line start. Returns end pos or
               ;; nil; a zero-width success returns pos itself.
               sep-end (fn [pos]
                         (let [w (if (marker? pos)
                                   0
                                   (loop [i pos]
                                     (if (and (< i end)
                                              (let [ch (char-at input i)]
                                                (or (ch= ch \space)
                                                    (ch= ch \tab))))
                                       (recur (inc i))
                                       (- i pos))))]
                           (when (or (pos? w) (line-start? pos))
                             (+ pos w))))
               ;; optional c-nb-comment-text; always returns a pos
               text-end (fn [pos]
                          (if (and (< pos end)
                                   (ch= (char-at input pos) \#)
                                   (not (marker? pos)))
                            (loop [i (inc pos)]
                              (if (< i end)
                                (let [cp (cp-at input i)]
                                  (if (in-ranges? cp nb-ranges nn)
                                    (recur (+ i #?(:clj (Character/charCount cp)
                                                   :glj 1
                                                   :lg 1)))
                                    i))
                                i))
                            pos))
               ;; b-comment: b-break or end of input; nil on failure
               brk-end (fn [pos]
                         (cond
                           (>= pos end) pos
                           (marker? pos) nil
                           (ch= (char-at input pos) \newline) (inc pos)
                           (ch= (char-at input pos) \return)
                           (if (and (< (inc pos) end)
                                    (ch= (char-at input (inc pos)) \newline))
                             (+ pos 2)
                             (inc pos))
                           :else nil))
        ;; l-comment: separation required, then text?, then
        ;; break/EOF; all-or-nothing
        comment-line (fn [pos]
                       (when-let [s (sep-end pos)]
                         (brk-end (text-end s))))
        pos0 (long pos)
        ;; s-b-comment: the (separation text?) group is
        ;; optional but commits once the separation matches
        ;; (rep(0,1) takes the iteration and never retries
        ;; with zero), so a bare break at pos0 is only tried
        ;; when the separation itself failed.
        p1 (or (if-let [s (sep-end pos0)]
                 (brk-end (text-end s))
                 (brk-end pos0))
               (when (line-start? pos0) pos0))]
    (when p1
      (loop [pos (long p1)]
        (let [r (comment-line pos)]
          (if (and r (> (long r) pos))
            (recur (long r))
            pos))))))

(defn comments-scan [parser nb-ranges]
  (let [nb-ranges (range-table nb-ranges)
        nn (rng-count nb-ranges)]
    (leaf*
     (name* "comments+"
       (fn comments-scan-fn [p]
         (when-let [r (comments* (input* p) (p-get p :end)
                                 (:doc (state-curr p))
                                 nb-ranges nn (p-get p :pos))]
           (p-set! p :pos r)
           true))
       "comments+"))))

;; Fused s-separate-lines(n):
;;   ( s-l-comments s-flow-line-prefix(n) ) | s-separate-in-line
;; where s-flow-line-prefix(n) = s-indent(n) s-separate-in-line?.
;; After a successful comment block the position is at a line start;
;; the prefix needs a run of at least n spaces there (s-indent
;; consumes exactly n) followed by any further whites (the optional
;; in-line separation; with n = 0 its zero-width start-of-line branch
;; makes it succeed regardless). When either part fails, the plain
;; in-line separation is retried from the original position, exactly
;; like the ordered choice. A doc-end-marker line yields zero
;; available spaces naturally (markers start with '-' or '.'), and
;; whites can never be cut short by a marker, so no marker checks are
;; needed beyond the ones inside comments*.
(defn sep-lines [parser n nb-ranges]
  (let [nb-ranges (range-table nb-ranges)
        nn (rng-count nb-ranges)
        n (long n)]
    (leaf*
     (name* "sep-lines"
       (fn sep-lines-fn [p]
         (let [input (input* p)
               end (long (p-get p :end))
               pos0 (long (p-get p :pos))
               white-run (fn [pos]
                           (loop [i (long pos)]
                             (if (and (< i end)
                                      (let [ch (char-at input i)]
                                        (or (ch= ch \space) (ch= ch \tab))))
                               (recur (inc i))
                               i)))]
           (or (when-let [c (comments* input end
                                       (:doc (state-curr p))
                                       nb-ranges nn pos0)]
                 (let [c (long c)
                       sp (loop [i c]
                            (if (and (< i (min end (+ c n)))
                                     (ch= (char-at input i) \space))
                              (recur (inc i))
                              (- i c)))]
                   (when (= sp n)
                     (p-set! p :pos (white-run (+ c n)))
                     true)))
               (let [w (white-run pos0)]
                 (cond
                   (> w pos0) (do (p-set! p :pos w) true)
                   (or (zero? pos0)
                       (ch= (char-at input (dec pos0)) \newline)) true
                   :else false)))))
       "sep-lines"))))

;; Fused b-break matcher: (b-carriage-return b-line-feed) |
;; b-carriage-return | b-line-feed as a single leaf. Equivalent to the
;; spec's combinator tree including its per-position the-end guards:
;; after CR is consumed, LF is consumed only if the-end does not hold
;; at the intermediate position (where the original all(cr,lf) would
;; have had its lf fail and backtracked to the bare cr alternative).
;; Leaf-safe: no nested calls, no callback chain passes through
;; b_break (it is an anchor name outside callback-rules, so its frame
;; resets chains to dead).
(defn brk [parser]
  (leaf*
   (name* "brk"
     (fn brk-fn [p]
       (when-not (the-end p)
         (let [c (char-at (input* p) (p-get p :pos))]
           (cond
             (ch= c \return)
             (do (p-swap! p :pos inc)
                 (when (and (not (the-end p))
                            (ch= (char-at (input* p) (p-get p :pos)) \newline))
                   (p-swap! p :pos inc))
                 true)

             (ch= c \newline)
             (do (p-swap! p :pos inc)
                 true)

             :else nil))))
     "brk")))

(def ^:private chr-cache (volatile! {}))

(defn chr [parser char]
  (or (get @chr-cache char)
      (let [trace (str "chr(" (stringify char) ")")
            c (first char)
            f (leaf*
               (name* trace
                 (fn chr-fn [p]
                   (when-not (the-end p)
                     (when (ch= (char-at (input* p) (p-get p :pos))
                              #?(:clj (.charValue ^Character c)
                                 :glj c
                                 :lg c))
                       (p-swap! p :pos inc)
                       true)))
                 trace))]
        (vswap! chr-cache assoc char f)
        f)))

(def ^:private rng-cache (volatile! {}))

(defn rng [parser low high]
  (or (get @rng-cache [low high])
      (let [trace (str "rng(" (stringify low) "," (stringify high) ")")
            lo #?(:clj (Character/codePointAt ^String low 0)
                  :glj (int (first low))
                  :lg (int (first low)))
            hi #?(:clj (Character/codePointAt ^String high 0)
                  :glj (int (first high))
                  :lg (int (first high)))
            f (leaf*
               (name* trace
                 (fn rng-fn [p]
                   (when-not (the-end p)
                     (let [input (input* p)
                           pos (p-get p :pos)
                           cp (cp-at input pos)]
                       (when (and (>= cp lo) (<= cp hi))
                         (p-swap! p :pos + #?(:clj (Character/charCount cp)
                                                :glj 1
                                                :lg 1))
                         true))))
                 trace))]
        (vswap! rng-cache assoc [low high] f)
        f)))

;; Fused rep over a character class: scans codepoints in ranges (same
;; representation as chars) up to max (nil = unbounded), succeeding
;; when at least min matched, else resetting pos. Equivalent to
;; (rep min max <class matcher>) including the per-position the-end
;; guard, in a single call.
(defn chars-rep
  ;; The 5-arity trace override lets a fused rep keep the frame name
  ;; the plain combinator would have had ("rep"/"rep2"), so receiver
  ;; chain callbacks anchored on that frame (e.g.
  ;; got__l_nb_literal_text__all__rep2) still resolve and fire with
  ;; the same matched text. A live node forces the slow path, so the
  ;; leaf mark is inert exactly when the callback needs the frame.
  ([parser min max ranges] (chars-rep parser min max ranges "chars+"))
  ([parser min max ranges trace]
   (let [ranges (range-table ranges)
         n (rng-count ranges)
         min (long min)
         ;; nil max is unbounded: limit -1 is never reached by cnt.
         ;; A negative max stops the scan at once like the original
         ;; (and max (>= cnt max)) test did.
         limit (long (cond (nil? max) -1
                           (neg? (long max)) 0
                           :else max))]
    (leaf*
     (name* trace
       (fn chars-rep-fn [p]
         (let [input (input* p)
               end (long (p-get p :end))
               pos0 (long (p-get p :pos))
               doc (:doc (state-curr p))]
           (loop [pos pos0
                  cnt 0]
             (if (or (== cnt limit)
                     (>= pos end)
                     (and doc
                          (or (zero? pos)
                              (ch= (char-at input (dec pos)) \newline))
                          #?(:clj (doc-end-marker? input pos)
                             :glj (doc-end-marker? input pos)
                             :lg (re-find #"^(?:---|\.\.\.)(\s|$)"
                                          (subs input pos)))))
               (do (p-set! p :pos pos)
                   (or (>= cnt min)
                       (do (p-set! p :pos pos0) false)))
               (let [cp (cp-at input pos)
                     w (long (loop [i 0]
                               (if (< i n)
                                 (if (< cp (rng-at ranges i))
                                   0
                                   (if (<= cp (rng-at ranges (+ i 1)))
                                     #?(:clj (Character/charCount cp)
                                        :glj 1
                                        :lg 1)
                                     (recur (+ i 2))))
                                 0)))]
                 (if (zero? w)
                   (do (p-set! p :pos pos)
                       (or (>= cnt min)
                           (do (p-set! p :pos pos0) false)))
                   (recur (+ pos w) (inc cnt))))))))
       trace)))))

;; Fused character-class matcher. ranges is a flat, sorted,
;; non-overlapping vector [lo0 hi0 lo1 hi1 ...] of inclusive codepoint
;; bounds, computed at grammar-generation time from the spec's
;; chr/rng/any/but class algebra (see util/generate-yaml-grammar).
;; Matches one codepoint with rng semantics (codePointAt + charCount
;; advance, astral-aware), guarded by the-end. Constructed once per
;; site by the generated rule templates, so no cache is needed. The
;; constant trace name has no underscore, so frame-node treats it as
;; a chain element; no callback chain contains "chars".
(defn chars [parser ranges]
  (let [ranges (range-table ranges)
        n (rng-count ranges)]
    (leaf*
     (name* "chars"
       (fn chars-fn [p]
         (when-not (the-end p)
           (let [input (input* p)
                 pos (long (p-get p :pos))
                 cp (cp-at input pos)]
             (loop [i 0]
               (when (< i n)
                 (if (< cp (rng-at ranges i))
                   nil
                   (if (<= cp (rng-at ranges (+ i 1)))
                     (do (p-set! p :pos
                                 (+ pos #?(:clj (Character/charCount cp)
                                           :glj 1
                                           :lg 1)))
                         true)
                     (recur (+ i 2)))))))))
       "chars"))))

;; Combinators
(defn all [parser & funcs]
  (let [fv (vec funcs)
        n (count fv)]
    (name* "all"
      (fn all-fn [p]
        (let [pos (p-get p :pos)]
          (loop [i 0]
            (if (< i n)
              (let [f (nth fv i)]
                (when-not f
                  (FAIL "*** Missing function in all group:" funcs))
                (if (invoke p f)
                  (recur (inc i))
                  (do
                    (p-set! p :pos pos)
                    false)))
              true))))
      "all")))

(defn any [parser & funcs]
  (let [fv (vec funcs)
        n (count fv)]
    (name* "any"
      (fn any-fn [p]
        (loop [i 0]
          (if (< i n)
            (if (invoke p (nth fv i))
              true
              (recur (inc i)))
            false)))
      "any")))

(defn may [parser func]
  (name* "may"
    (fn may-fn [p]
      (invoke p func)
      true)
    "may"))

;; Repetition. The bounds are normalized once at construction: a
;; negative max never matches, a nil max is unbounded (limit -1 is
;; never reached by the count), so the loop compares longs only.
;; The count never exceeds the limit, so success needs just count
;; >= min at every exit.
(defn rep [parser min max func]
  (let [trace (if TRACE (str "rep(" min "," max ")") "rep")
        min (long min)
        bad? (and max (neg? (long max)))
        limit (long (if (nil? max) -1 max))]
    (name* trace
      (fn rep-fn [p]
        (if bad?
          false
          (let [pos-start (p-get p :pos)]
            (loop [count 0
                   pos (long pos-start)]
              (if (== count limit)
                (or (>= count min)
                    (do (p-set! p :pos pos-start) false))
                (if-not (invoke p func)
                  (or (>= count min)
                      (do (p-set! p :pos pos-start) false))
                  (let [np (long (p-get p :pos))]
                    (if (== np pos)
                      (or (>= count min)
                          (do (p-set! p :pos pos-start) false))
                      (recur (inc count) np)))))))))
      trace)))

(defn rep2 [parser min max func]
  (let [trace (if TRACE (str "rep2(" min "," max ")") "rep2")
        min (long min)
        bad? (and max (neg? (long max)))
        limit (long (if (nil? max) -1 max))]
    (name* trace
      (fn rep2-fn [p]
        (if bad?
          false
          (let [pos-start (p-get p :pos)]
            (loop [count 0
                   pos (long pos-start)]
              (if (== count limit)
                (or (>= count min)
                    (do (p-set! p :pos pos-start) false))
                (if-not (invoke p func)
                  (or (>= count min)
                      (do (p-set! p :pos pos-start) false))
                  (let [np (long (p-get p :pos))]
                    (if (== np pos)
                      (or (>= count min)
                          (do (p-set! p :pos pos-start) false))
                      (recur (inc count) np)))))))))
      trace)))

(defn but [parser & funcs]
  (let [fv (vec funcs)
        n (count fv)]
    (name* "but"
      (fn but-fn [p]
        (when-not (the-end p)
          (let [pos1 (p-get p :pos)]
            (when (invoke p (nth fv 0))
              (let [pos2 (p-get p :pos)]
                (p-set! p :pos pos1)
                (loop [i 1]
                  (if (< i n)
                    (if (probe p (nth fv i))
                      (do
                        (p-set! p :pos pos1)
                        false)
                      (recur (inc i)))
                    (do
                      (p-set! p :pos pos2)
                      true))))))))
      "but")))

(defn chk [parser type expr]
  (let [trace (if TRACE (str "chk(" type "," (stringify expr) ")") "chk")]
    (name* trace
      (fn chk-fn [p]
        (let [pos (p-get p :pos)]
          (when (= type "<=")
            (p-swap! p :pos dec))
          (let [ok (probe p expr)]
            (p-set! p :pos pos)
            (if (= type "!")
              (not ok)
              ok))))
      trace)))

(defn case* [parser var map]
  (let [trace (if TRACE (str "case(" var "," (stringify map) ")") "case")]
    (name* trace
      (fn case-fn [p]
        (let [rule (get map var)]
          (when-not rule
            (FAIL (str "Can't find '" var "' in:") map))
          (invoke p rule)))
      trace)))

;; Construction-time case*: inside a cached rule body the dispatch key
;; is a constant, so the lookup happens once when the tree is built
;; and the target node replaces the case node entirely (same FAIL on
;; a missing key, just earlier).
(defn case-at [parser var map]
  (let [rule (get map var)]
    (when-not rule
      (FAIL (str "Can't find '" var "' in:") map))
    rule))

(defn flip [parser var map]
  (let [value (get map var)]
    (when-not value
      (FAIL (str "Can't find '" var "' in:") map))
    (if (string? value)
      value
      (call parser value "number"))))

(defn set* [parser var expr]
  (let [trace (str "set('" var "'," (stringify expr) ")")]
    (name* trace
      (fn set-fn [p]
        (let [value (call p expr "any")]
          (if (= value -1)
            false
            (let [value (if (= value "auto-detect")
                          (auto-detect p)
                          value)]
              ;; Update state-prev, then propagate to parent scopes
              (let [frames (state-frames p)
                    size (count frames)
                    k (keyword var)]
                (when (>= size 2)
                  (let [prev (nth frames (- size 2))
                        frames (assoc frames (- size 2) (assoc prev k value))]
                    (if (= (:name prev) "all")
                      (state-relink! p frames (- size 2))
                      (loop [i 3 frames frames]
                        (let [idx (- size i 1)]
                          (if (< i size)
                            (let [st (nth frames idx)
                                  frames (assoc frames idx (assoc st k value))]
                              (if (= (:name st) "s_l_block_scalar")
                                (state-relink! p frames idx)
                                (recur (inc i) frames)))
                            (state-relink! p frames (inc idx)))))))))
              true))))
      trace)))

(defn max* [parser max-val]
  (let [trace (if TRACE (str "max(" max-val ")") "max")]
    (name* trace
      (fn max-fn [p] true)
      trace)))

(defn exclude [parser rule]
  (name* "exclude"
    (fn exclude-fn [p] true)
    "exclude"))

(defn add [parser x y]
  (let [trace (if TRACE (str "add(" x "," (stringify y) ")") "add")]
    (name* trace
      (fn add-fn [p]
        (let [y-val (if (fn? y) (call p y "number") y)]
          (when-not (number? y-val)
            (FAIL (str "y is '" (stringify y-val) "', not number in 'add'")))
          (+ x y-val)))
      trace)))

(defn sub [parser x y]
  (let [trace (if TRACE (str "sub(" x "," y ")") "sub")]
    (name* trace
      (fn sub-fn [p]
        (- x y))
      trace)))

(def ^:private match-rule
  (name* "match"
    (fn match-fn [p]
      ;; Scan from the top frame down to (not including) the bottom one.
      (loop [f (p-get p :state)]
        (when-let [parent (:parent f)]
          (if (:end f)
            (let [{:keys [beg end]} f]
              ;; Handle case where beg > end (return empty string like JS)
              (if (<= beg end)
                (text-between p beg end)
                ""))
            (do
              (when (nil? (:parent parent))
                (FAIL "Can't find match"))
              (recur parent))))))
    "match"))

(defn match [parser]
  match-rule)

(defn len [parser str-val]
  (name* "len"
    (fn len-fn [p]
      (let [s (if (string? str-val) str-val (call p str-val "string"))]
        (count s)))
    "len"))

(defn ord [parser str-val]
  (name* "ord"
    (fn ord-fn [p]
      (let [s (if (string? str-val) str-val (call p str-val "string"))]
        (- (int (first s)) 48)))
    "ord"))

(defn if* [parser test do-if-true]
  (name* "if"
    (fn if-fn [p]
      (let [test-val (if (instance? Boolean test) test (call p test "boolean"))]
        (if test-val
          (do
            (invoke p do-if-true)
            true)
          false)))
    "if"))

(defn lt [parser x y]
  (let [trace (if TRACE (str "lt(" (stringify x) "," (stringify y) ")") "lt")]
    (name* trace
      (fn lt-fn [p]
        (let [x-val (if (number? x) x (call p x "number"))
              y-val (if (number? y) y (call p y "number"))]
          (< x-val y-val)))
      trace)))

(defn le [parser x y]
  (let [trace (if TRACE (str "le(" (stringify x) "," (stringify y) ")") "le")]
    (name* trace
      (fn le-fn [p]
        (let [x-val (if (number? x) x (call p x "number"))
              y-val (if (number? y) y (call p y "number"))]
          (<= x-val y-val)))
      trace)))

(def ^:private m-rule
  (name* "m"
    (fn m-fn [p]
      (:m (state-curr p)))
    "m"))

(defn m [parser]
  m-rule)

(def ^:private t-rule
  (name* "t"
    (fn t-fn [p]
      (:t (state-curr p)))
    "t"))

(defn t [parser]
  t-rule)

;; Auto-detect indent
(defn- scan-spaces
  "Index of the first non-space char at or after pos."
  [^String input pos len]
  (loop [i (long pos)]
    (if (and (< i len)
             (= #?(:clj (.charAt input i)
                   :glj (char-at input i)
                   :lg (char-at input i))
                \space))
      (recur (inc i))
      i)))

(defn auto-detect-indent
  "Equivalent to matching ^((?:\\ *(?:\\#.*)?\\n)*)(\\ *) at pos:
  skip leading blank/comment lines (group 1, pre), then count the
  spaces at the start of the next line (group 2, m-raw)."
  [parser n]
  (when COUNT (count! :auto-detect-indent))
  (let [pos (long (p-get parser :pos))
        ^String input (input* parser)
        len #?(:clj (.length input)
               :glj (count input)
               :lg (count input))
        in-seq (and (> pos 0)
                    (let [c #?(:clj (.charAt input (dec pos))
                               :glj (char-at input (dec pos))
                               :lg (char-at input (dec pos)))]
                      (or (ch= c \-) (ch= c \?) (ch= c \:))))
        [pre-len m-raw]
        (loop [line-start pos]
          (let [sp-end (scan-spaces input line-start len)
                ;; A pre line is spaces, an optional #comment, then \n
                nl (cond
                     (and (< sp-end len)
                          (= #?(:clj (.charAt input sp-end)
                                :glj (char-at input sp-end)
                                :lg (char-at input sp-end))
                             \newline))
                     sp-end

                     (and (< sp-end len)
                          (= #?(:clj (.charAt input sp-end)
                                :glj (char-at input sp-end)
                                :lg (char-at input sp-end))
                             \#))
                     (let [j (loop [j sp-end]
                               (if (and (< j len)
                                        (not=
                                         #?(:clj (.charAt input j)
                                            :glj (char-at input j)
                                            :lg (char-at input j))
                                         \newline))
                                 (recur (inc j))
                                 j))]
                       (when (< j len) j))

                     :else nil)]
            (if nl
              (recur (inc (long nl)))
              [(- line-start pos) (- sp-end line-start)])))
        m (if (and in-seq (zero? pre-len))
            (if (= n -1) (inc m-raw) m-raw)
            (- m-raw n))]
    (if (< m 0) 0 m)))

(defn auto-detect
  "Auto-detect indentation. Can take n as parameter or get it from state.
  Equivalent to matching ^.*\\n((?:\\ *\\n)*)(\\ *)(.?) at pos: skip the
  rest of the current line, collect all-space lines (group 1, pre; its
  longest line is max-empty), then the indent of the first content line
  (group 2) and whether any content follows on it (group 3)."
  ([parser] (auto-detect parser (:m (state-curr parser))))
  ([parser n]
   (when COUNT (count! :auto-detect))
   (let [^String input (input* parser)
         pos (long (p-get parser :pos))
         len #?(:clj (.length input)
                :glj (count input)
                :lg (count input))
         n (or n 0)
         first-nl (loop [i pos]
                    (cond
                      (>= i len) nil
                      (= #?(:clj (.charAt input i)
                            :glj (char-at input i)
                            :lg (char-at input i))
                         \newline) i
                      :else (recur (inc i))))
         [max-empty g2-len g3?]
         (if first-nl
           (loop [line-start (inc (long first-nl))
                  max-len 0]
             (let [sp-end (long (scan-spaces input line-start len))]
               (if (and (< sp-end len)
                        (= #?(:clj (.charAt input sp-end)
                              :glj (char-at input sp-end)
                              :lg (char-at input sp-end))
                           \newline))
                 (recur (inc sp-end) (max max-len (- sp-end line-start)))
                 [max-len (- sp-end line-start) (< sp-end len)])))
           [0 0 false])
         m (if g3?
             (- g2-len n)
             ;; No content line: smallest k such that pre has no run of
             ;; k spaces, minus n and 1; i.e. longest space run minus n
             (- max-empty n))]
     (when (and (> m 0)
                ;; Some all-space line is indented deeper than m + n,
                ;; i.e. spaces found after the detected indent
                (>= max-empty (+ m n 1)))
       (die "Spaces found after indent in auto-detect (5LLU)"))
     (if (zero? m) 1 m))))

;; Receiver dispatch tables, built once per distinct callbacks map
;; rather than per parse. Everything in the entry (chain prefixes,
;; root nodes, their :cbs handler fns) is a pure function of the
;; receiver's :callbacks and :scalar-mode-rules, which are static defs
;; shared by every receiver instance, so one entry serves all parses
;; and the :kids chain-resolution caches inside the nodes stay warm
;; across documents. Cache misses on the shared :kids volatiles are
;; idempotent (equal chain -> equal node), so a lost update under
;; concurrent parses only costs a recomputation.
(def ^:private cb-dispatch-cache (volatile! {}))

(defn- cb-dispatch [receiver]
  (let [callbacks (:callbacks receiver)
        scalar-rules (or (:scalar-mode-rules receiver) #{})
        k [callbacks scalar-rules]]
    (or (get @cb-dispatch-cache k)
        (let [prefixes (callback-chain-prefixes callbacks)
              all-roots (build-cb-roots receiver prefixes)
              ;; Roots whose handlers only act during block scalar
              ;; parsing start out pruned; the receiver swaps :cb-roots
              ;; between base and all on :in-scalar transitions. Pruned
              ;; rules run frameless.
              base-roots (reduce (fn [acc r] (assoc acc r nil))
                                 all-roots
                                 scalar-rules)
              entry {:prefixes prefixes
                     :all-roots all-roots
                     :base-roots base-roots}]
          (vswap! cb-dispatch-cache assoc k entry)
          entry))))

;; The grammar namespace requires this one, so TOP is resolved lazily;
;; once is enough.
(def ^:private grammar-top
  (delay #?(:clj @(requiring-resolve 'yaml-parser.grammar/TOP)
            :glj @(requiring-resolve 'yaml-parser.grammar/TOP)
            :lg @(resolve 'yaml-parser.grammar/TOP))))

;; Main parse function
(defn parse [parser input]
  (let [trace (p-get parser :token-trace)
        input (if (or (some-> trace deref :real-eof)
                      (empty? input)
                      (str/ends-with? input "\n"))
                input
                (str input "\n"))]
    (p-set! parser :input input)
    #?(:glj (let [chars (vec input)]
              (p-set! parser :chars chars)
              (p-set! parser :offsets
                       (when (not= (go/len input) (count chars))
                         (byte-offsets chars)))))
    (p-set! parser :end (count input))
    (p-set! parser :pos 0)
    (p-set! parser :state nil)
    (p-set! parser :memo (new-memo))
    (let [receiver (p-get parser :receiver)
          {:keys [prefixes all-roots base-roots]} (cb-dispatch receiver)]
      (p-set! parser :cb-chains prefixes)
      (p-set! parser :cb-roots-all all-roots)
      (p-set! parser :cb-roots-base base-roots)
      (p-set! parser :cb-roots
               (if (some-> (:in-scalar receiver) deref)
                 all-roots
                 base-roots)))

    (when TRACE
      (p-set! parser :trace-on (not (trace-start parser))))

    (let [grammar (or (p-get parser :grammar) @grammar-top)]
      (try
        (let [ok (call parser grammar)]
          (trace-flush parser)
          (when-not ok
            (throw (ex-info "Parser failed" {})))
          (when (< (p-get parser :pos) (p-get parser :end))
            (throw (ex-info "Parser finished before end of input" {})))
          true)
        (catch #?(:clj Exception :glj go/any :lg Exception) e
          (trace-flush parser)
          (throw e))))))

;; Trace support (stubs for now)
(defn trace-start [parser]
  (or (env "TRACE_START") ""))

(defn trace-flush [parser]
  ;; TODO: implement full trace support
  nil)
