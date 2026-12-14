(ns yaml-parser.core-test
  (:require [clojure.test :refer [deftest is run-tests testing]]
            [yaml-parser.core :as yaml-parser]
            [yaml-parser.parser :as p]
            [yaml-parser.tokens :as tokens]
            [yaml-parser.canonical :as g]))

(deftest parses-simple-mapping-events
  (testing "a simple block mapping"
    (is (= [{:event "stream_start"}
            {:event "document_start"}
            {:event "mapping_start" :flow false}
            {:event "scalar" :value "name"}
            {:event "scalar" :value "YAML"}
            {:event "mapping_end"}
            {:event "document_end"}
            {:event "stream_end"}]
           (yaml-parser/parse "name: YAML\n")))))

(deftest normalizes-missing-final-newline
  (testing "input without trailing newline"
    (is (= (yaml-parser/parse "name: YAML\n")
           (yaml-parser/parse "name: YAML")))))

(deftest parses-flow-sequence-events
  (testing "a flow sequence"
    (is (= [{:event "stream_start"}
            {:event "document_start"}
            {:event "sequence_start" :flow true}
            {:event "scalar" :value "a"}
            {:event "scalar" :value "b"}
            {:event "sequence_end"}
            {:event "document_end"}
            {:event "stream_end"}]
           (yaml-parser/parse "[a, b]\n")))))

(deftest memoizes-nested-flow-sequences
  (testing "nested flow sequence"
    (is (= [{:event "stream_start"}
            {:event "document_start"}
            {:event "sequence_start" :flow true}
            {:event "sequence_start" :flow true}
            {:event "scalar" :value "a"}
            {:event "sequence_end"}
            {:event "sequence_end"}
            {:event "document_end"}
            {:event "stream_end"}]
           (yaml-parser/parse "[[a]]\n")))))

(deftest replays-anchor-tag-alias-events
  (testing "anchors, aliases and tags inside a flow sequence"
    (is (= [{:event "stream_start"}
            {:event "document_start"}
            {:event "sequence_start" :flow true}
            {:event "scalar" :value "a" :anchor "x"}
            {:event "alias" :name "x"}
            {:event "scalar" :value "b" :tag "tag:yaml.org,2002:str"}
            {:event "sequence_end"}
            {:event "document_end"}
            {:event "stream_end"}]
           (yaml-parser/parse "[&x a, *x, !!str b]\n")))))

(deftest parses-flow-sequence-as-mapping-key
  (testing "flow sequence as an implicit block mapping key"
    (is (= [{:event "stream_start"}
            {:event "document_start"}
            {:event "mapping_start" :flow false}
            {:event "sequence_start" :flow true}
            {:event "scalar" :value "a"}
            {:event "sequence_end"}
            {:event "scalar" :value "b"}
            {:event "mapping_end"}
            {:event "document_end"}
            {:event "stream_end"}]
           (yaml-parser/parse "[a]: b\n")))))

(deftest parses-multiple-documents-with-flow-content
  (testing "two explicit documents each holding a flow sequence"
    (is (= [{:event "stream_start"}
            {:event "document_start" :explicit true}
            {:event "sequence_start" :flow true}
            {:event "scalar" :value "a"}
            {:event "sequence_end"}
            {:event "document_end"}
            {:event "document_start" :explicit true}
            {:event "sequence_start" :flow true}
            {:event "scalar" :value "b"}
            {:event "sequence_end"}
            {:event "document_end"}
            {:event "stream_end"}]
           (yaml-parser/parse "--- [a]\n--- [b]\n")))))

(deftest folds-multiline-flow-scalar
  (testing "a plain scalar folded across lines inside a flow sequence"
    (is (= [{:event "stream_start"}
            {:event "document_start"}
            {:event "sequence_start" :flow true}
            {:event "scalar" :value "a b"}
            {:event "sequence_end"}
            {:event "document_end"}
            {:event "stream_end"}]
           (yaml-parser/parse "[a\n b]\n")))))

(deftest parses-deeply-nested-flow-in-linear-time
  (testing "20-deep nested flow sequence (exponential without memoization)"
    (let [depth 20
          yaml (str (apply str (repeat depth "["))
                    (apply str (repeat depth "]"))
                    "\n")
          start (System/nanoTime)
          events (yaml-parser/parse yaml)
          secs (/ (- (System/nanoTime) start) 1e9)]
      (is (= (+ 4 (* 2 depth)) (count events)))
      (is (= depth (count (filter #(= "sequence_start" (:event %)) events))))
      (is (= depth (count (filter #(= "sequence_end" (:event %)) events))))
      ;; Generous bound: unmemoized this is 2^20 work (minutes)
      (is (< secs 10)))))

(deftest production-overrides-are-local
  (let [options {:productions
                 {:ns-plain-one-line
                  (fn [parser c]
                    (p/all parser (p/chr parser "@")
                           (g/ns_plain_one_line parser c)))}}
        events (yaml-parser/parse "&x !!str @a" options)]
    (is (= {:event "scalar" :value "@a" :anchor "x"
            :tag "tag:yaml.org,2002:str"} (nth events 2)))
    (is (thrown? Exception (yaml-parser/parse "@a")))
    (is (= "a" (:value (nth (yaml-parser/parse "a") 2))))))

(deftest document-boundary-production-is-configurable
  (let [events (yaml-parser/parse "foo\n--- bar"
                 {:productions {:c-forbidden (constantly false)}})]
    (is (= ["foo --- bar"]
           (mapv :value (filter #(= "scalar" (:event %)) events))))))

(deftest rejects-invalid-overrides
  (doseq [productions [42 {:missing identity} {:s-space true}]]
    (is (thrown? Exception
          (yaml-parser/parse "a" {:productions productions})))))

(deftest token-stream-covers-the-entire-source
  (doseq [source ["" "a: b" "hello: 世界 😀\r\n"
                  "# comment\r\n" "a:\n  - b # comment\n"
                  "[a, b]# adjacent comment"]]
    (let [{:keys [tokens]} (tokens/scan source)]
      (is (= source (apply str (map :text tokens))))
      (is (= (map :start tokens)
             (take (count tokens) (cons 0 (map :end tokens)))))
      (is (= (.codePointCount ^String source 0 (count source))
             (:end (last tokens) 0))))))

(deftest token-stream-follows-successful-productions
  (let [source "- x\r\n- [a, \"\\U0001F600\"]"
        {:keys [tokens events]} (tokens/scan source)]
    (is (= (yaml-parser/parse source) events))
    (is (= ["B" "W" "P" "n" "B" "W" "L" "P" "C" "W" "Q" "E" "Q" "l"]
           (mapv :code tokens)))
    (is (= ["ns-esc-32-bit"] (keep :variant tokens))))
  (is (= ["P"] (mapv :code (:tokens (tokens/scan "-1")))))
  (let [{:keys [tokens error]} (tokens/scan "[a, b]# bad")]
    (is (string? error))
    (is (= ["unparsed" "# bad"] ((juxt :token :text) (last tokens))))))

(deftest lexical-signature-keeps-source-and-structure
  (let [source "apple:  banana   # comment\n"
        {:keys [lex error]} (tokens/scan source true)]
    (is (nil? error))
    (is (= source (apply str (keep :text lex))))
    (is (= "=:_=_#=$" (apply str (map :code (filter :text lex)))))
    (is (= "YDNMPNV=vn:_NV=vn_C#=c$pmndy" (apply str (map :code lex))))
    (is (= ["  " "   "] (mapv :text (filter #(= "_" (:code %)) lex)))))
  (doseq [[source expected] [["a: &x b" "=:_&=_="]
                             ["a: !x b" "=:_!=_="]
                             ["a: *x" "=:_*="]]]
    (is (= expected (apply str (map :code (filter :text
                                                  (:lex (tokens/scan source true)))))))))

(deftest lexical-mode-uses-actual-eof
  (let [source "- |+\n   "
        leaves (filter :text (:lex (tokens/scan source true)))]
    (is (= source (apply str (map :text leaves))))
    (is (= 8 (:end (last leaves))))
    (is (= 1 (count (filter #(= "\n" (:text %)) leaves)))))
  (let [{:keys [lex error]} (tokens/scan "[a,b]# bad" true)]
    (is (string? error))
    (is (= "=REST" (:alias (last (filter :text lex)))))
    (is (= "[a,b]# bad" (apply str (keep :text lex))))))

(deftest lexical-aliases-follow-the-source
  (let [source "a: |2+\r\n  one\rb: 'it''s' # note\n"
        {:keys [lex error]} (tokens/scan source true)]
    (is (nil? error))
    (is (= source (apply str (keep :text lex))))
    (is (= ["=INUM" "^PLUS" "^CRLF" "=NL"
            "^SQUOT" "^SQUOT" "^SQUOT" "^SQUOT"
            "+CMNT" "^HASH" "-CMNT" "^LF"]
           (filter #{"=INUM" "^PLUS" "^CRLF" "=NL" "^SQUOT"
                     "+CMNT" "^HASH" "-CMNT" "^LF"}
                   (map :alias lex)))))
  (let [source "\"one \\\n two\""
        leaves (filter :text (:lex (tokens/scan source true)))]
    (is (= source (apply str (keep :text leaves))))
    (is (= ["^DQUOT" "=TEXT" "^BACK" "^LF" "=WS" "=TEXT" "^DQUOT"]
           (mapv :alias leaves)))))

(deftest lexical-directives-and-tag-handles
  (let [source (str "%YAML 1.2\r\n%TAG !e! tag:example.org,2026:\r"
                    "---\n!e!item value\n")
        {:keys [lex error]} (tokens/scan source true)
        signature (apply str (map :code lex))]
    (is (nil? error))
    (is (= source (apply str (keep :text lex))))
    (is (clojure.string/starts-with? signature
          "YDU%=_=↵uU%=_H!=!h_X=x←uB"))
    (is (clojure.string/includes? signature "TH!=!h=t"))
    (is (= ["+STR" "-STR"] (mapv :alias [(first lex) (last lex)])))))

(deftest lexical-scopes-wrap-every-document
  (let [source "--- a\n...\n--- b\n--- c\n"
        {:keys [lex error]} (tokens/scan source true)
        doc-tokens (filter #{"+DOC" "=HEAD" "=FOOT" "-DOC"} (map :alias lex))]
    (is (nil? error))
    (is (= source (apply str (keep :text lex))))
    (is (= ["+DOC" "=HEAD" "-DOC" "=FOOT"
            "+DOC" "=HEAD" "-DOC" "+DOC" "=HEAD" "-DOC"]
           doc-tokens))))

(defn -main [& _]
  (let [{:keys [fail error]} (run-tests 'yaml-parser.core-test)]
    (System/exit (+ fail error))))
