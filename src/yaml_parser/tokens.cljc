(ns yaml-parser.tokens
  "Source tokens from the canonical grammar. Offsets are zero-based and half-open."
  (:require [clojure.string :as str]
            [yaml-parser.canonical :as canonical]
            [yaml-parser.parser :as parser]
            [yaml-parser.prelude :refer [rule-of rule-trace]]
            [yaml-parser.receiver :as receiver]))

;; Codes belong to token kinds. A rule can emit several kinds at different
;; positions, and a kind can be emitted by several rules.
(def ^:private kinds
  {:bom "U", :document-start "D", :document-end "d",
   :sequence-entry "B", :key "K", :value "V", :comma "C",
   :flow-sequence-start "L", :flow-sequence-end "l",
   :flow-mapping-start "M", :flow-mapping-end "m",
   :anchor "A", :alias "a", :tag "T", :directive "R",
   :literal-header "H", :folded-header "h",
   :indentation-indicator "J", :chomping-indicator "j",
   :indentation "I", :space "W", :tab "w",
   :line-feed "N", :carriage-return "r", :crlf "n",
   :comment "G", :plain-text "P", :single-quote "S", :double-quote "Q",
   :single-quoted-text "s", :double-quoted-text "q", :escape "E",
   :block-text "F", :text "X", :unparsed "Z"})

;; Each row names its owning production and the part of its match it emits.
;; Larger priorities win when source spans nest.
(def ^:private emissions
  {:c-byte-order-mark          [[:bom :whole 10]]
   :c-directives-end           [[:document-start :whole 10]]
   :c-document-end             [[:document-end :whole 10]]
   :c-sequence-entry           [[:sequence-entry :whole 10]]
   :c-l-block-seq-entry        [[:sequence-entry :first 10]]
   :c-mapping-key              [[:key :whole 10]]
   :c-l-block-map-explicit-key [[:key :first 10]]
   :ns-flow-map-entry          [[:key :first-question 10]]
   :ns-flow-pair               [[:key :first-question 10]]
   :c-mapping-value            [[:value :whole 10]]
   :l-block-map-explicit-value [[:value :after-indent 10]]
   :c-l-block-map-implicit-value [[:value :first 10]]
   :c-ns-flow-map-empty-key-entry [[:value :first 10]]
   :c-ns-flow-map-separate-value [[:value :first 10]]
   :c-ns-flow-map-adjacent-value [[:value :first 10]]
   :c-collect-entry            [[:comma :whole 10]]
   :ns-s-flow-seq-entries      [[:comma :commas 0]]
   :ns-s-flow-map-entries      [[:comma :commas 0]]
   :c-flow-sequence            [[:flow-sequence-start :first 10]
                                [:flow-sequence-end :last 10]]
   :c-flow-mapping             [[:flow-mapping-start :first 10]
                                [:flow-mapping-end :last 10]]
   :c-ns-anchor-property       [[:anchor :whole 20]]
   :c-ns-alias-node             [[:alias :whole 20]]
   :c-ns-tag-property          [[:tag :whole 20]]
   :ns-yaml-directive          [[:directive :from-percent 20]]
   :ns-tag-directive           [[:directive :from-percent 20]]
   :ns-reserved-directive      [[:directive :from-percent 20]]
   :c-l+literal                [[:literal-header :first 10]]
   :c-l+folded                 [[:folded-header :first 10]]
   :c-indentation-indicator    [[:indentation-indicator :whole 10]]
   :c-chomping-indicator       [[:chomping-indicator :whole 10]]
   :s-indent                   [[:indentation :whole 8]]
   :s-indent-less-than         [[:indentation :whole 8]]
   :s-indent-less-or-equal     [[:indentation :whole 8]]
   :s-separate-in-line         [[:space :whitespace 5] [:tab :whitespace 5]]
   :s-flow-line-prefix         [[:space :whitespace 4] [:tab :whitespace 4]]
   :b-break                    [[:line-feed :break 9] [:carriage-return :break 9]
                                [:crlf :break 9]]
   :c-nb-comment-text          [[:comment :whole 20]]
   :ns-plain                   [[:plain-text :whole 1]]
   :c-single-quoted            [[:single-quote :first 10] [:single-quote :last 10]
                                [:single-quoted-text :inside 1]]
   :c-double-quoted            [[:double-quote :first 10] [:double-quote :last 10]
                                [:double-quoted-text :inside 1]]
   :c-ns-esc-char              [[:escape :whole 20]]
   :c-quoted-quote             [[:escape :whole 20]]
   :s-double-escaped           [[:escape :backslash-break 20]]
   :l-literal-content          [[:block-text :whole 1]]
   :l-folded-content           [[:block-text :whole 1]]})

(def ^:private lexical-emissions
  (merge emissions
    {:l-directive             [[:directive-indicator :first 20]]
     :ns-yaml-directive       [[:meta :yaml-keyword 20]]
     :ns-tag-directive        [[:meta :tag-keyword 20]]
     :ns-reserved-directive   []
     :ns-directive-name       [[:meta :whole 20]]
     :ns-directive-parameter  [[:meta :whole 20]]
     :ns-yaml-version         [[:meta :whole 20]]
     :ns-tag-prefix           [[:meta :whole 20]]
     :c-tag-handle            [[:tag-handle :whole 20]]
     :c-ns-tag-property       []
     :c-ns-shorthand-tag      [[:meta :whole 19]]
     :c-verbatim-tag          [[:tag :whole 20]]
     :c-non-specific-tag      [[:tag :whole 20]]}))

(def ^:private rule-names
  (into {} (map (fn [[name f]] [(rule-trace (rule-of f)) name]))
        canonical/PRODUCTIONS))

(defn production-chart
  "Rows for the canonical productions and the tokens they can emit directly."
  []
  {:tokens (mapv (fn [[kind code]] {:token (name kind) :code code})
                 (sort-by val kinds))
   :productions
   (mapv (fn [rule]
           (let [tokens (get emissions rule)]
             (cond-> {:production (name rule)
                      :emits (mapv name (distinct (map first tokens)))}
               (str/starts-with? (name rule) "ns-esc-")
               (assoc :classifies ["escape"]))))
         (sort (keys canonical/PRODUCTIONS)))})

(defn- char-kind [text]
  (case text
    " " :space
    "\t" :tab
    "\n" :line-feed
    "\r" :carriage-return
    "\r\n" :crlf
    :text))

(defn- emit-spans [rules input [trace start end]]
  (let [rule (get rule-names trace)
        size (count input)
        end (min end size)]
    (when (< start end)
      (for [[kind part priority] (get rules rule)
            [lo hi] (case part
                      :whole [[start end]]
                      :first [[start (inc start)]]
                      :first-question (when (and (= "?" (subs input start (inc start)))
                                                 (or (= (inc start) end)
                                                     (re-matches #"\s"
                                                       (subs input (inc start)
                                                                  (+ start 2)))))
                                        [[start (inc start)]])
                      :after-indent (let [lo (or (first (drop-while
                                                       #(= " " (subs input % (inc %)))
                                                       (range start end))) end)]
                                      [[lo (min (inc lo) end)]])
                      :last [[(dec end) end]]
                      :inside [[(inc start) (dec end)]]
                      :from-percent [[(max 0 (dec start)) end]]
                      :yaml-keyword [[start (+ start 4)]]
                      :tag-keyword [[start (+ start 3)]]
                      :whitespace (map (fn [i] [i (inc i)]) (range start end))
                      :commas (for [i (range start end)
                                    :when (= "," (subs input i (inc i)))]
                                [i (inc i)])
                      :backslash-break
                      (when-let [index (str/index-of (subs input start end) "\\")]
                        (let [lo (+ start index)
                              width (if (str/starts-with? (subs input lo end)
                                                          "\\\r\n") 3 2)]
                          [[lo (min end (+ lo width))]]))
                      :break [[start end]])
            :when (< lo hi)
            :when (or (not (#{:whitespace :break} part))
                      (= kind (char-kind (subs input lo hi))))]
        {:kind kind :production rule :start lo :end hi :priority priority}))))

(defn- code-points [^String text]
  #?(:clj (.codePointCount text 0 (.length text))
     :default (count text)))

(defn- source-tokens [rules input matches limit]
  (let [size (count input)
        spans (->> matches (mapcat (partial emit-spans rules input))
                   (sort-by (juxt :priority :start :end :production)))
        owners (reduce (fn [v {:keys [start end] :as span}]
                         (reduce #(assoc %1 %2 span) v (range start (min end limit))))
                       (vec (repeat size nil))
                       spans)
        variants (into {} (keep (fn [[trace start end]]
                                  (let [rule (get rule-names trace)]
                                    (when (str/starts-with? (name rule) "ns-esc-")
                                      [(dec start) rule]))))
                       matches)]
    (loop [start 0 offset 0 tokens []]
      (if (>= start size)
        tokens
        (let [owner (nth owners start)
              kind (or (:kind owner)
                       (if (>= start limit) :unparsed
                           (char-kind (subs input start (inc start)))))
              end (cond
                    (= kind :unparsed) size
                    (and (nil? owner) (= kind :carriage-return)
                         (< (inc start) limit)
                         (nil? (nth owners (inc start)))
                         (= "\n" (subs input (inc start) (+ start 2)))) (+ start 2)
                    :else
                    (loop [i (inc start)]
                      (if (and (< i limit)
                               (if owner
                                 (= owner (nth owners i))
                                 (and (nil? (nth owners i))
                                      (= kind (char-kind (subs input i (inc i)))))))
                        (recur (inc i)) i)))
              kind (if (and (= kind :carriage-return) (= end (+ start 2))
                            (= "\r\n" (subs input start end))) :crlf kind)
              text (subs input start end)
              next-offset (+ offset (code-points text))]
          (recur end next-offset
                 (conj tokens
                       (cond-> {:token (name kind) :code (get kinds kind)
                                :start offset :end next-offset :text text}
                         (:production owner) (assoc :production (name (:production owner)))
                         (and (= kind :escape) (contains? variants start))
                         (assoc :variant (name (get variants start)))))))))))

(def ^:private marker-rules
  {:l-any-document ["D" "d"]
   :s-l+block-collection ["N" "n"]
   :ns-flow-yaml-node ["N" "n"]
   :c-flow-json-node ["N" "n"]
   :ns-flow-node ["N" "n"]
   :e-node ["N" "n"]
   :l+block-mapping ["M" "m"]
   :ns-l-compact-mapping ["N" "M" "m" "n"]
   :l+block-sequence ["S" "s"]
   :ns-l-compact-sequence ["N" "S" "s" "n"]
   :c-flow-mapping ["M" "m"]
   :c-flow-sequence ["S" "s"]
   :ns-l-block-map-entry ["P" "p"]
   :ns-flow-map-entry ["P" "p"]
   :ns-flow-pair ["M" "P" "p" "m"]
   :ns-plain ["V" "v"]
   :e-scalar ["V" "v"]
   :c-double-quoted ["V" "v"]
   :c-single-quoted ["V" "v"]
   :s-l+block-scalar ["N" "n"]
   :c-l+literal ["V" "v"]
   :c-l+folded ["V" "v"]
   :c-ns-esc-char ["E" "e"]
   :c-quoted-quote ["E" "e"]
   :s-double-escaped ["E" "e"]
   :c-nb-comment-text ["C" "c"]
   :l-directive ["U" "u"]
   :c-ns-properties ["O" "o"]
   :c-ns-anchor-property ["A" "a"]
   :c-ns-tag-property ["T" "t"]
   :c-tag-handle ["H" "h"]
   :ns-tag-prefix ["X" "x"]
   :c-ns-alias-node ["R" "r"]})

(def ^:private aliases
  {"Y" "+STR", "y" "-STR", "D" "+DOC", "d" "-DOC", "N" "+NODE", "n" "-NODE",
   "M" "+MAP", "m" "-MAP", "S" "+SEQ", "s" "-SEQ",
   "P" "+PAIR", "p" "-PAIR", "V" "+VAL", "v" "-VAL",
   "E" "+ESC", "e" "-ESC", "C" "+CMNT", "c" "-CMNT",
   "U" "+DIR", "u" "-DIR", "O" "+PROP", "o" "-PROP",
   "A" "+ANCH", "a" "-ANCH", "T" "+TAG", "t" "-TAG",
   "R" "+ALI", "r" "-ALI", "H" "+TAGH", "h" "-TAGH", "X" "+TAGX", "x" "-TAGX",
   "=" "=TEXT", "↓" "=NL", "·" "=FOLD", "0" "=INUM",
   "_" "=WS", "→" "=IND", "^" "=BOM", "B" "=HEAD", "b" "=FOOT", "Z" "=REST",
   "2" "^HEX2", "4" "^HEX4", "8" "^HEX8",
   "'" "^SQUOT", "\"" "^DQUOT", "?" "^QMARK", ":" "^COLON",
   "-" "^DASH", "+" "^PLUS", "[" "^LSQAR", "]" "^RSQAR",
   "{" "^LCURL", "}" "^RCURL", "," "^COMMA", "|" "^PIPE", ">" "^GT",
   "&" "^AMPER", "!" "^BANG", "*" "^STAR", "<" "^LT", "%" "^PCT",
   "\\" "^BACK", "#" "^HASH", "$" "^LF", "←" "^CR", "↵" "^CRLF"})

(def ^:private break-codes
  {"\n" "$", "\r" "←", "\r\n" "↵"})

(defn- standalone-documents [matches]
  (let [documents (->> matches
                       (filter #(#{:l-any-document :l-explicit-document}
                                  (get rule-names (first %))))
                       (sort-by #(nth % 3)))]
    (loop [documents (seq documents) enclosing-end -1 standalone #{}]
      (if-let [[trace _ _ opened closed] (first documents)]
        (if (= :l-any-document (get rule-names trace))
          (recur (next documents) closed standalone)
          (recur (next documents) enclosing-end
                 (cond-> standalone (> opened enclosing-end) (conj opened))))
        standalone))))

(defn- markers [input matches limit]
  (let [standalone (standalone-documents matches)]
    (for [[trace start end opened closed] matches
          :let [production (get rule-names trace)
                codes (if (standalone opened)
                        ["D" "d"]
                        (get marker-rules production))]
          :when (and codes (<= end limit))
          [index code] (map-indexed vector codes)
          :let [begin? (< index (quot (count codes) 2))
                position (if begin? start end)
                offset (code-points (subs input 0 position))]]
      {:code code :alias (get aliases code) :start offset :end offset
       :production (name production) :order [(if begin? opened closed) index]})))

(def ^:private leaf-codes
  {"bom" "^", "document-start" "B", "document-end" "b",
   "space" "_", "tab" "_", "indentation" "→",
   "line-feed" "$", "carriage-return" "←", "crlf" "↵",
   "plain-text" "=", "single-quoted-text" "=", "double-quoted-text" "=",
   "block-text" "=", "text" "=", "meta" "=", "unparsed" "Z",
   "indentation-indicator" "0"})

(defn- leaf-part [leaf relative text code token]
  (let [start (+ (:start leaf) relative)]
    (assoc leaf :code code :token token :start start
                :end (+ start (code-points text)) :text text)))

(defn- tag-handle-leaves [{:keys [text] :as leaf}]
  (let [size (count text)
        body (when (> size 2) (subs text 1 (dec size)))]
    (cond-> [(leaf-part leaf 0 "!" "!" "tag-indicator")]
      body (conj (leaf-part leaf 1 body "=" "meta"))
      (> size 1) (conj (leaf-part leaf (dec size) "!" "!" "tag-indicator")))))

(defn- split-syntax-leaf [{:keys [token text] :as leaf}]
  (let [head (subs text 0 1)
        tail (subs text 1)
        indicator (leaf-part leaf 0 head head (str token "-indicator"))]
    (cond
      (and (= token "escape") (= text "''"))
      [indicator (leaf-part leaf 1 tail "'" "single-quote")]

      (and (= token "tag") (str/starts-with? tail "<")
                           (str/ends-with? tail ">"))
      (let [body (subs tail 1 (dec (count tail)))]
        (cond-> [indicator (leaf-part leaf 1 "<" "<" "verbatim-tag-start")]
          (seq body) (conj (leaf-part leaf 2 body "=" "meta"))
          true (conj (leaf-part leaf (+ 2 (code-points body))
                                     ">" ">" "verbatim-tag-end"))))

      (and (= token "escape") (seq tail)
           (#{"x" "u" "U"} (subs tail 0 1)))
      (let [prefix (subs tail 0 1)
            width (get {"x" "2" "u" "4" "U" "8"} prefix)
            digits (subs tail 1)]
        [indicator (leaf-part leaf 1 prefix width "escape-width")
         (leaf-part leaf 2 digits "=" "meta")])

      (and (= token "escape") (contains? break-codes tail))
      [indicator (leaf-part leaf 1 tail (get break-codes tail) "line-break")]

      (seq tail) [indicator (leaf-part leaf 1 tail "=" "meta")]
      :else [indicator])))

(defn- scan-leaves [tokens]
  (mapcat
    (fn [{:keys [token text] :as leaf}]
      (if-let [kind (get leaf-codes token)]
        [(assoc leaf :code kind)]
        (case token
          ("anchor" "tag" "alias" "comment" "escape")
          (split-syntax-leaf leaf)
          "tag-handle" (tag-handle-leaves leaf)
          [(assoc leaf :code (subs text 0 1))])))
    tokens))

(defn- annotate-break [breaks leaf]
  (let [role (get breaks [(:start leaf) (:end leaf)])]
    (cond-> leaf
      (and role (= (:code leaf) (get break-codes (:text leaf))))
      (assoc :code role))))

(defn- token-positions [input]
  (loop [runs (re-seq #"\r\n|\r|\n|[^\r\n]+" input)
         line 1 column 1 positions [[1 1]]]
    (if-let [run (first runs)]
      (case run
        "\r\n" (recur (next runs) (inc line) 1
                       (conj positions [line (inc column)] [(inc line) 1]))
        ("\r" "\n") (recur (next runs) (inc line) 1
                           (conj positions [(inc line) 1]))
        (let [end (+ column (code-points run))]
          (recur (next runs) line end
                 (into positions (map #(vector line %) (range (inc column)
                                                              (inc end)))))))
      positions)))

(defn- with-positions [input tokens]
  (let [positions (token-positions input)]
    (mapv (fn [{:keys [start end] :as token}]
            (let [[line column] (nth positions start)
                  [last-line last-column] (nth positions end)
                  from (str line ":" column)]
              (assoc token :pos (cond
                                  (= start end) from
                                  (= line last-line) (str from "-" last-column)
                                  :else (str from "-" last-line ":" last-column)))))
          tokens)))

(defn- stream-marker [code offset]
  {:code code :alias (get aliases code) :start offset :end offset})

(defn- lex-tokens [input matches limit]
  (let [breaks (into {} (keep (fn [[trace start end]]
                               (when-let [code (case trace
                                                 "b_as_line_feed" "↓"
                                                 "b_as_space" "·"
                                                 nil)]
                                 [[(code-points (subs input 0 start))
                                   (code-points (subs input 0 end))] code])))
                     matches)
        leaves (map (partial annotate-break breaks)
                    (scan-leaves (source-tokens lexical-emissions input matches limit)))
        ordered (sort-by (juxt :start #(if (:order %) 0 1) :order)
                         (concat (markers input matches limit) leaves))]
    (conj (reduce
      (fn [result item]
        (let [code (:code item)
              item (if (:alias item)
                     item
                     (assoc item :alias (get aliases code)))
              previous (peek result)]
          (if (and (= code "_") (= "_" (:code previous))
                   (= (:start item) (:end previous)))
            (conj (pop result)
                  (assoc previous :end (:end item)
                                  :text (str (:text previous) (:text item))))
            (conj result (dissoc item :order)))))
      [(stream-marker "Y" 0)] ordered)
      (stream-marker "y" (code-points input)))))

(defn scan
  "Return lossless tokens, successful productions and events, or a diagnostic.
  On rejection, the furthest matched prefix is provisional."
  ([input] (scan input false))
  ([input real-eof]
   (let [input (or input "")
        trace (volatile! {:rules rule-names :matches [] :end 0 :prefix []
                          :real-eof real-eof})
        receiver (receiver/make-receiver-with-callbacks)
        p (parser/make-parser receiver {:grammar canonical/TOP :token-trace trace})
        error (try (parser/parse p input)
                   nil
                   (catch #?(:clj Exception :glj go/any :lg Exception) e
                     #?(:glj (or (ex-message e) (fmt.Sprintf "%v" e))
                        :default (.getMessage e))))
        {:keys [matches prefix end]} @trace
        matches (if error prefix matches)
        limit (if error (min end (count input)) (count input))]
    (cond-> {:tokens (source-tokens emissions input matches limit)
             :productions (vec (sort (set (map #(name (get rule-names (first %)))
                                              matches))))}
      error (assoc :error error
                   :error-offset (code-points (subs input 0 limit)))
      real-eof (assoc :lex (with-positions input (lex-tokens input matches limit)))
      (not error) (assoc :events @(:events receiver))))))
