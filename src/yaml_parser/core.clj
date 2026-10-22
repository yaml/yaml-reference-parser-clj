(ns yaml-parser.core
  "Public API for the YAML reference parser."
  (:require [clojure.string :as str]
            [yaml-parser.grammar]
            [yaml-parser.canonical :as canonical]
            [yaml-parser.prelude :refer [name*]]
            [yaml-parser.parser :as parser]
            [yaml-parser.receiver :as receiver]))

(defn make-parser
  "Create a parser with a receiver and per-parse production replacements.
  Production keys use the hyphenated names from the YAML specification."
  [receiver {:keys [productions]}]
  (when-not (or (nil? productions) (map? productions))
    (throw (ex-info ":productions must be a map" {})))
  (let [overrides
        (reduce
         (fn [result [key replacement]]
           (when-not (contains? canonical/PRODUCTIONS key)
             (throw (ex-info "Unknown YAML production" {:production key})))
           (when-not (fn? replacement)
             (throw (ex-info "Production replacement must be a function"
                             {:production key})))
           (let [trace (str/replace (name key) "-" "_")]
             (assoc result trace (name* trace replacement nil))))
         {} (or productions {}))]
    (parser/make-parser receiver
      (when (seq overrides)
        {:productions overrides :grammar canonical/TOP}))))

(defn parse
  "Parse a YAML string and return a vector of YAML event maps.
  Optional :productions replaces specification rules for this parse only."
  ([yaml] (parse yaml {}))
  ([yaml options]
   (let [receiver (receiver/make-receiver-with-callbacks)
         parser (make-parser receiver options)]
     (parser/parse parser (or yaml ""))
     @(:events receiver))))

(def parse-yaml
  "Alias for parse, kept for compatibility with the original Clojure port."
  parse)
