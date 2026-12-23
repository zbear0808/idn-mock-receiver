(ns idn-mock.addons-test
  "Add-on jars built here, from the toy kind's source under another name,
   loaded the way the mock loads them: from a folder, from a file, all or
   nothing, and refused when they'd break the app."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [idn-mock.addons :as addons]
            [idn-mock.kinds :as kinds]
            [idn-mock.toy-kind :as toy]
            [idn-mock.unit.api :as api]
            [idn-mock.units :as units])
  (:import [java.io File]
           [java.net DatagramPacket DatagramSocket InetAddress]
           [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]
           [java.util.zip ZipEntry ZipOutputStream]))

(defn- temp-dir ^File []
  (.toFile (Files/createTempDirectory "idn-mock-addons" (make-array FileAttribute 0))))

(defn- jar!
  "A jar at dir/name holding entries, {path text}."
  ^File [^File dir name entries]
  (let [f (io/file dir name)]
    (with-open [z (ZipOutputStream. (io/output-stream f))]
      (doseq [[path text] entries]
        (.putNextEntry z (ZipEntry. ^String path))
        (.write z (.getBytes ^String text "UTF-8"))
        (.closeEntry z)))
    f))

(defn- toy-source
  "The toy kind's source as namespace ns-name with kind id."
  [ns-name id]
  (-> (slurp (io/resource "idn_mock/toy_kind.clj"))
      (str/replace "idn-mock.toy-kind" ns-name)
      (str/replace ":toy/points" (str id))))

(defn- path-of [ns-name]
  (str (-> ns-name (str/replace "-" "_") (str/replace "." "/")) ".clj"))

(defn- addon-jar!
  "An add-on jar of the toy kind, as ns-name with kind id, under addon id."
  ^File [dir file-name addon-id ns-name kind-id]
  (jar! dir file-name {"idn-mock-addon.edn" (pr-str {:id addon-id :name "Toy add-on" :version "0.1.0"
                                                      :kinds [(symbol ns-name "kind")]})
                       (path-of ns-name) (toy-source ns-name kind-id)}))

(defn- only [statuses] (first (filter :source statuses)))

(deftest loads-a-jar-from-the-folder-test
  (let [dir (temp-dir)]
    (addon-jar! dir "toy.jar" :acme/toy-addon "acme.folder.unit" :acme/folder-toy)
    (jar! dir "._toy.jar" {})
    (spit (io/file dir "notes.txt") "not an add-on")
    (try
      (let [statuses (addons/load-all! {:dir dir :classpath? false})]
        (testing "one status: the dot file and the text file aren't add-ons"
          (is (= 1 (count statuses))))
        (testing "it loaded, with its kind"
          (is (= {:id :acme/toy-addon :name "Toy add-on" :version "0.1.0" :state :loaded :kinds [:acme/folder-toy]}
                 (dissoc (only statuses) :source)))
          (is (str/starts-with? (addons/describe (only statuses)) "Add-on Toy add-on 0.1.0 loaded from ")))
        (testing "and its kind starts units like any other"
          (let [u (units/start! [{:name "Bench" :kind :acme/folder-toy}])
                r (first (:units u))]
            (try
              (with-open [s (DatagramSocket. 0 (InetAddress/getLoopbackAddress))]
                (let [^bytes b (toy/datagram [[0.25 0.0 1.0 1.0 1.0]])]
                  (.send s (DatagramPacket. b (alength b) (InetAddress/getLoopbackAddress) (int (:port r))))))
              (is (api/wait-for! #(= 0.25 (some-> @(:streams r) first val :points ffirst)) 3000))
              (finally (units/stop! u)))))
        (testing "a kind id another add-on has: the add-on fails"
          (let [again (only (addons/load-all! {:files [(addon-jar! (temp-dir) "toy-copy.jar" :acme/copy-addon "acme.copy.unit" :acme/folder-toy)]
                                               :dir (temp-dir) :classpath? false}))]
            (is (= :failed (:state again)))
            (is (= "Kind id :acme/folder-toy is already taken by :acme/toy-addon" (:error again)))))
        (testing "two jars with one add-on id: the second fails"
          (let [d (temp-dir)
                _ (addon-jar! d "a.jar" :acme/twice "acme.twice-a.unit" :acme/twice-a)
                _ (addon-jar! d "b.jar" :acme/twice "acme.twice-b.unit" :acme/twice-b)
                [a b] (addons/load-all! {:dir d :classpath? false})]
            (is (= :loaded (:state a)))
            (is (str/starts-with? (:error b) "Add-on :acme/twice is already loaded from "))
            (kinds/unregister! :acme/twice-a))))
      (finally
        (kinds/unregister! :acme/folder-toy)))))

(deftest refuses-what-would-break-the-app-test
  (let [dir (temp-dir)
        fail-of (fn [f] (let [s (only (addons/load-all! {:files [f] :dir (temp-dir) :classpath? false}))]
                          (is (= :failed (:state s)))
                          (:error s)))]
    (testing "no descriptor"
      (is (= "No idn-mock-addon.edn in empty.jar" (fail-of (jar! dir "empty.jar" {"a.txt" "x"})))))
    (testing "a descriptor that isn't EDN, or the wrong shape"
      (is (str/starts-with? (fail-of (jar! dir "bad.jar" {"idn-mock-addon.edn" "{:id"})) "Can't read idn-mock-addon.edn in bad.jar"))
      (is (= "Bad idn-mock-addon.edn in shape.jar: :id must be a qualified keyword"
             (fail-of (jar! dir "shape.jar" {"idn-mock-addon.edn" "{:id :toy :kinds [a/b]}"}))))
      (is (= "Bad idn-mock-addon.edn in kinds.jar: :kinds must be a vector of qualified symbols"
             (fail-of (jar! dir "kinds.jar" {"idn-mock-addon.edn" "{:id :a/b :kinds [b]}"}))))
      (is (= "Bad idn-mock-addon.edn in none.jar: :kinds is empty: name at least one kind's var"
             (fail-of (jar! dir "none.jar" {"idn-mock-addon.edn" "{:id :a/b :kinds []}"}))))
      (is (= "Bad idn-mock-addon.edn in nil.jar: it is empty"
             (fail-of (jar! dir "nil.jar" {"idn-mock-addon.edn" ""})))))
    (testing "Clojure or the mock bundled"
      (is (str/includes? (fail-of (jar! dir "clj.jar" {"idn-mock-addon.edn" "{:id :a/b :kinds [a/b]}" "clojure/core.clj" ""}))
                         "bundles Clojure"))
      (is (str/includes? (fail-of (jar! dir "mock.jar" {"idn-mock-addon.edn" "{:id :a/b :kinds [a/b]}" "idn_mock/units.clj" ""}))
                         "has files under idn_mock/")))
    (testing "a namespace that throws"
      (is (= "Could not load acme.throws: no"
             (fail-of (jar! dir "throws.jar" {"idn-mock-addon.edn" "{:id :a/throws :kinds [acme.throws/kind]}"
                                              "acme/throws.clj" "(ns acme.throws) (throw (ex-info \"no\" {}))"})))))
    (testing "a var that isn't there"
      (is (= "Kind var acme.novar/kind is not defined"
             (fail-of (jar! dir "novar.jar" {"idn-mock-addon.edn" "{:id :a/novar :kinds [acme.novar/kind]}"
                                             "acme/novar.clj" "(ns acme.novar)"})))))
    (testing "a kind that breaks the contract, and all or nothing"
      (let [e (fail-of (jar! dir "half.jar" {"idn-mock-addon.edn" (pr-str {:id :a/half :kinds '[acme.good.unit/kind acme.broken/kind]})
                                             (path-of "acme.good.unit") (toy-source "acme.good.unit" :acme/good)
                                             "acme/broken.clj" "(ns acme.broken) (def kind {:id :acme/broken :name \"Broken\"})"}))]
        (is (str/starts-with? e "Kind :acme/broken: missing :start!"))
        (is (not (contains? (kinds/ids) :acme/good)) "the good kind isn't left registered")))
    (testing "a file that isn't there"
      (is (str/starts-with? (fail-of (io/file dir "gone.jar")) "No add-on file ")))))

(deftest addons-on-the-classpath-test
  (testing "a descriptor on the classpath loads, as an add-on run from its checkout does"
    (let [dir (temp-dir)
          _ (spit (io/file dir "idn-mock-addon.edn") (pr-str {:id :acme/cp-addon :kinds '[acme.cp.unit/kind]}))
          _ (io/make-parents (io/file dir (path-of "acme.cp.unit")))
          _ (spit (io/file dir (path-of "acme.cp.unit")) (toy-source "acme.cp.unit" :acme/cp-toy))
          loader (java.net.URLClassLoader. (into-array java.net.URL [(.toURL (.toURI dir))])
                                           (.getContextClassLoader (Thread/currentThread)))
          thread (Thread/currentThread)
          before (.getContextClassLoader thread)]
      (.setContextClassLoader thread loader)
      (try
        (let [s (first (filter #(= :acme/cp-addon (:id %)) (addons/load-all! {:dir (temp-dir)})))]
          (is (= :loaded (:state s)))
          (is (= [:acme/cp-toy] (:kinds s))))
        (finally
          (.setContextClassLoader thread before)
          (kinds/unregister! :acme/cp-toy))))))

(deftest the-guide-shows-the-toy-kind-test
  ;; A Windows checkout's line ends are CRLF
  (let [lf #(str/replace % "\r\n" "\n")
        guide (lf (slurp "docs/ADDONS.md"))
        section (subs guide (str/index-of guide "## 7. A minimal kind"))
        start (+ (str/index-of section "```clojure\n") (count "```clojure\n"))
        block (subs section start (str/index-of section "```" start))
        toy-file (lf (slurp (io/resource "idn_mock/toy_kind.clj")))
        renamed (-> (subs toy-file (inc (str/index-of toy-file "\n")))
                    (str/replace "idn-mock.toy-kind" "acme.mock.unit")
                    (str/replace ":toy/points" ":acme/thing")
                    (str/replace "idn-mock-toy-rx" "acme-thing-rx"))]
    (is (= renamed block) "docs/ADDONS.md §7 is test/idn_mock/toy_kind.clj, renamed: change both")))

(deftest a-kinds-threads-see-its-jar-test
  (let [dir (temp-dir)
        src "(ns acme.res.unit (:require [clojure.java.io :as io]))
(def kind {:id :acme/res :name \"Res\" :ports (fn [_] []) :stop! (fn [_]) :status (fn [_] \"\")
           :start! (fn [o] (let [p (promise)]
                             (doto (Thread. #(deliver p (some-> (io/resource \"acme/res.txt\") slurp))) (.setDaemon true) (.start))
                             {:unit (select-keys o [:name :services]) :host \"127.0.0.1\" :port 0 :streams (atom {}) :found p}))})"
        f (jar! dir "res.jar" {"idn-mock-addon.edn" "{:id :acme/res-addon :kinds [acme.res.unit/kind]}"
                              "acme/res/unit.clj" src
                              "acme/res.txt" "here"})]
    (try
      (is (= :loaded (:state (only (addons/load-all! {:files [f] :dir (temp-dir) :classpath? false})))))
      (let [u (units/start! [{:name "R" :kind :acme/res}])]
        (try
          (is (= "here" (deref (:found (first (:units u))) 2000 nil))
              "a thread its :start! starts finds the jar's resources")
          (finally (units/stop! u))))
      (finally (kinds/unregister! :acme/res)))))

(deftest a-var-that-isnt-a-kind-test
  (let [dir (temp-dir)
        s (only (addons/load-all! {:files [(jar! dir "nilvar.jar" {"idn-mock-addon.edn" (pr-str {:id :a/nilvar :kinds '[acme.nilvar-good.unit/kind acme.nilvar/kind]})
                                                                    (path-of "acme.nilvar-good.unit") (toy-source "acme.nilvar-good.unit" :acme/nilvar-good)
                                                                    "acme/nilvar.clj" "(ns acme.nilvar) (def kind nil)"})]
                                   :dir (temp-dir) :classpath? false}))]
    (is (= "Kind var acme.nilvar/kind holds nil, not a kind map" (:error s)))
    (is (not (contains? (kinds/ids) :acme/nilvar-good)) "nothing registered")))

(deftest a-failed-classpath-addon-leaves-the-loader-open-test
  (let [dir (temp-dir)
        _ (spit (io/file dir "idn-mock-addon.edn") (pr-str {:id :acme/cp-fail :kinds '[acme.cpfail.unit/kind]}))
        _ (io/make-parents (io/file dir (path-of "acme.cpfail.unit")))
        ;; :idn is taken: the add-on fails
        _ (spit (io/file dir (path-of "acme.cpfail.unit")) (toy-source "acme.cpfail.unit" :idn))
        _ (spit (io/file dir "keep.txt") "still here")
        loader (java.net.URLClassLoader. (into-array java.net.URL [(.toURL (.toURI dir))])
                                         (.getContextClassLoader (Thread/currentThread)))
        thread (Thread/currentThread)
        before (.getContextClassLoader thread)]
    (.setContextClassLoader thread loader)
    (try
      (is (= :failed (:state (first (filter #(= :acme/cp-fail (:id %)) (addons/load-all! {:dir (temp-dir)}))))))
      (is (some? (.getResource loader "keep.txt")) "the classpath's loader isn't the add-on's to close")
      (finally (.setContextClassLoader thread before)))))

(deftest a-failed-jar-lets-go-of-its-file-test
  ;; The loader reads its jar through uncached connections, so closing it
  ;; closes the file: Windows can then replace or delete a jar that failed,
  ;; and no platform reads a replaced jar's old contents from a cache
  (let [dir (temp-dir)
        descriptor (pr-str {:id :acme/again :kinds '[acme.again.unit/kind]})
        f (jar! dir "again.jar" {"idn-mock-addon.edn" descriptor
                                 (path-of "acme.again.unit") "(ns acme.again.unit) (throw (ex-info \"first try\" {}))"})
        load! #(only (addons/load-all! {:files [f] :dir (temp-dir) :classpath? false}))]
    (try
      (is (= "Could not load acme.again.unit: first try" (:error (load!))))
      (testing "the failed jar's file can go"
        (is (.delete f)))
      (testing "and a fixed jar in its place loads, read afresh"
        (jar! dir "again.jar" {"idn-mock-addon.edn" descriptor
                               (path-of "acme.again.unit") (toy-source "acme.again.unit" :acme/again)})
        (is (= {:state :loaded} (select-keys (load!) [:state :error])))
        (is (contains? (kinds/ids) :acme/again))
        (is (false? (.getUseCaches (.openConnection (.getResource ^ClassLoader (kinds/loader (kinds/kind :acme/again)) "idn-mock-addon.edn"))))
            "its connections are uncached"))
      (finally (kinds/unregister! :acme/again)))))
