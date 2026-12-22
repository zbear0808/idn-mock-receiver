(ns idn-mock.reflection-check
  "Loads every namespace in src/ (and gpu/, when the :sim alias puts it on
   the classpath) and fails on any reflection, boxed-math or case warning,
   on a file that doesn't set *warn-on-reflection* and *unchecked-math*
   :warn-on-boxed, on the calls that box without a warning (silent), and on
   a namespace that won't load. A file that doesn't opt in is never checked
   for boxing, so the opt-in is checked too.
   clj -M:<platform>:reflection, or clj -M:<platform>:sim:reflection; not a
   test."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.walk :as walk]))

(def opt-in
  ["(set! *warn-on-reflection* true)" "(set! *unchecked-math* :warn-on-boxed)"])

(def warning
  #"(Reflection|Boxed math|Performance) warning, (idn_mock/[^:]+):\d+:\d+ - .*")

(defn- silent
  "Calls in form that box their numbers with no compiler warning:
   bit-test, which has no inline form, and a comparison of three numbers
   or more, which goes through the variadic arity (an ArraySeq and a boxed
   number each). Both were a third of the IDN decoder's garbage."
  [form]
  (let [found (volatile! [])]
    (walk/prewalk (fn [x]
                    (when (and (seq? x) (symbol? (first x))
                               (or (= 'bit-test (first x))
                                   (and (#{'< '<= '> '>= '==} (first x)) (< 3 (count x)))))
                      (vswap! found conj [(:line (meta x)) x]))
                    x)
                  form)
    @found))

(defn- silent-in [^java.io.File f]
  (with-open [r (clojure.lang.LineNumberingPushbackReader. (io/reader f))]
    (binding [*read-eval* false]
      (loop [acc []]
        (let [form (read {:eof ::eof :read-cond :allow} r)]
          (if (= ::eof form)
            acc
            (recur (into acc (for [[line x] (silent form)]
                               (str (.getPath f) ":" line " - " (pr-str (take 4 x))
                                    (if (= 'bit-test (first x))
                                      ": bit-test boxes; test the bit with bit-and"
                                      ": a comparison of 3 numbers boxes; join two with and")))))))))))

(defn- dirs []
  ;; gpu/ needs jWebGPU, which only :sim brings
  (cond-> ["src"]
    (io/resource "idn_mock/gpu.clj") (conj "gpu")))

(defn- files [dir]
  (sort-by str (for [^java.io.File f (file-seq (io/file dir))
                     :when (str/ends-with? (.getName f) ".clj")]
                 f)))

(defn- ns-of [dir ^java.io.File f]
  (-> (subs (.getPath f) (inc (count dir)))
      (str/replace #"\.clj$" "") (str/replace #"[/\\]" ".") (str/replace "_" "-") symbol))

(defn- load-all [nses]
  (let [err (java.io.StringWriter.)
        failed (binding [*err* (java.io.PrintWriter. err true)]
                 (into [] (keep #(try (require %) nil (catch Throwable t [% t]))) nses))]
    {:lines (distinct (str/split-lines (str err))) :failed failed}))

(defn -main [& _]
  (let [fs (for [d (dirs) f (files d)] [d f])
        missing (for [[_ ^java.io.File f] fs
                      :let [lines (set (map str/trim (str/split-lines (slurp f))))]
                      :when (not-every? lines opt-in)]
                  (str (.getPath f) " doesn't set " (str/join " and " opt-in) " after its ns form"))
        {:keys [lines failed]} (load-all (map (fn [[d f]] (ns-of d f)) fs))
        found (filter #(re-matches warning %) lines)
        errors (concat missing
                       (mapcat (fn [[_ f]] (silent-in f)) fs)
                       (for [[n ^Throwable t] failed] (str "Didn't load " n ": " (.getMessage t)))
                       (when (seq found)
                         (cons "Hint the call, or coerce the operands with long or double:" found)))]
    (run! println errors)
    (println (if (seq errors)
               "Reflection check failed."
               (str "Reflection check passed: " (count fs) " files in " (str/join ", " (dirs))
                    ", no reflection or boxed math.")))
    (flush)
    (shutdown-agents)
    (System/exit (if (seq errors) 1 0))))
