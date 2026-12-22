(ns idn-mock.addons
  "Add-on jars: each brings unit kinds (idn-mock.unit.api) and is loaded at
   start, from the add-ons folder (addons-dir), from files given on the
   command line, and from descriptors on the classpath (an add-on run from
   its own checkout). docs/ADDONS.md is the guide.

   A jar has idn-mock-addon.edn at its root,
   {:id :acme/thing-addon :name \"…\" :version \"…\" :kinds [acme.thing/kind]},
   read as EDN and never evaluated. Each jar gets a classloader of its own
   whose parent is the app's, so the app's Clojure and idn-mock.unit.api are
   the ones used; a jar that bundles either is refused, as Clojure
   namespaces are global to the process. An add-on loads all or nothing."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [idn-mock.kinds :as kinds])
  (:import [clojure.lang DynamicClassLoader]
           [java.io File InputStream]
           [java.net URI URL URLClassLoader URLConnection URLStreamHandler URLStreamHandlerFactory]
           [java.util.zip ZipEntry ZipFile]))

(set! *warn-on-reflection* true)
(set! *unchecked-math* :warn-on-boxed)

(def descriptor-name "idn-mock-addon.edn")

(defn addons-dir
  "The add-ons folder: the idn-mock.addons-dir property, or IdnMock/addons
   in the home folder."
  ^File []
  (io/file (or (System/getProperty "idn-mock.addons-dir")
               (str (System/getProperty "user.home") File/separator "IdnMock" File/separator "addons"))))

(defn addon-file?
  "A file the folder loads: a .jar (any case) whose name doesn't start with
   a dot (macOS's ._ files)."
  [^File f]
  (let [n (.getName f)]
    (and (.isFile f)
         (not (str/starts-with? n "."))
         (str/ends-with? (str/lower-case n) ".jar"))))

(defn- descriptor-problem [d]
  (cond
    (not (map? d)) "it isn't a map"
    (not (qualified-keyword? (:id d))) ":id must be a qualified keyword"
    (not (and (vector? (:kinds d)) (every? qualified-symbol? (:kinds d))))
    ":kinds must be a vector of qualified symbols"
    (empty? (:kinds d)) ":kinds is empty: name at least one kind's var"
    (and (some? (:name d)) (not (string? (:name d)))) ":name must be a string"
    (and (some? (:version d)) (not (string? (:version d)))) ":version must be a string"))

(defn- read-descriptor
  "{:descriptor d} or {:error e} from the stream in."
  [^InputStream in label]
  (let [text (with-open [in in] (slurp in :encoding "UTF-8"))
        d (try {:value (edn/read-string text)}
               (catch Exception e {:error (str "Can't read " descriptor-name " in " label ": " (ex-message e))}))]
    (cond
      (:error d) d
      (nil? (:value d)) {:error (str "Bad " descriptor-name " in " label ": it is empty")}
      :else (if-let [p (descriptor-problem (:value d))]
              {:error (str "Bad " descriptor-name " in " label ": " p)}
              {:descriptor (:value d)}))))

(defn- read-jar
  "{:descriptor d} or {:error e} for the jar file f."
  [^File f]
  (let [label (.getName f)]
    (try
      (with-open [z (ZipFile. f)]
        (let [names (map #(.getName ^ZipEntry %) (enumeration-seq (.entries z)))]
          (cond
            (some #(str/starts-with? % "clojure/") names)
            {:error (str label " bundles Clojure; build it with Clojure as a provided dependency")}

            (some #(str/starts-with? % "idn_mock/") names)
            {:error (str label " has files under idn_mock/: add-on namespaces must not start with idn-mock., and the mock must be provided, not bundled")}

            :else
            (if-let [e (.getEntry z descriptor-name)]
              (read-descriptor (.getInputStream z e) label)
              {:error (str "No " descriptor-name " in " label)}))))
      (catch Exception e
        {:error (str "Can't read " label ": " (ex-message e))}))))

(def ^:private ^URLStreamHandlerFactory uncached-jars
  "jar: URLs whose connections keep out of the JVM's cache of open jar files.
   Clojure's require reads a namespace through its resource URL, and a jar
   file that went into that cache stays open after its loader is closed:
   Windows keeps it locked, and a jar put in its place is read from the old
   file."
  (reify URLStreamHandlerFactory
    (createURLStreamHandler [_ protocol]
      (when (= "jar" protocol)
        (proxy [URLStreamHandler] []
          (openConnection [^URL u]
            ;; The URL again, with the JDK's own jar handler
            (doto ^URLConnection (.openConnection (.toURL (URI/create (.toExternalForm u))))
              (.setUseCaches false))))))))

(defn- jar-loader
  "A classloader of jar file f alone, under parent, that lets go of f when
   closed."
  ^URLClassLoader [^File f ^ClassLoader parent]
  (URLClassLoader. ^"[Ljava.net.URL;" (into-array URL [(.toURL (.toURI f))]) parent uncached-jars))

(defn- root-message [^Throwable e]
  (let [root (last (take-while some? (iterate #(.getCause ^Throwable %) e)))]
    (or (ex-message root) (str (class root)))))

(defn- forget-failed-load!
  "A namespace whose load threw is marked loaded all the same; unmark it so
   a later try loads it again."
  [ns-sym]
  (when-not (find-ns ns-sym)
    (dosync (commute @#'clojure.core/*loaded-libs* disj ns-sym))))

(defn- resolve-kinds
  "{:kinds [[sym value] ...]} or {:error e}: each symbol's namespace
   required through loader, then its var read."
  [syms ^ClassLoader loader]
  (let [thread (Thread/currentThread)
        before (.getContextClassLoader thread)]
    (.setContextClassLoader thread loader)
    (try
      (with-bindings {clojure.lang.Compiler/LOADER (DynamicClassLoader. loader)}
        (reduce (fn [acc sym]
                  (let [ns-sym (symbol (namespace sym))]
                    (forget-failed-load! ns-sym)
                    (if-let [error (try (require ns-sym) nil
                                        (catch Throwable e
                                          (str "Could not load " ns-sym ": " (root-message e))))]
                      (reduced {:error error})
                      (if-let [v (find-var sym)]
                        (if (map? @v)
                          (update acc :kinds conj [sym @v])
                          (reduced {:error (str "Kind var " sym " holds " (pr-str @v) ", not a kind map")}))
                        (reduced {:error (str "Kind var " sym " is not defined")})))))
                {:kinds []}
                syms))
      (finally (.setContextClassLoader thread before)))))

(defn- register-all!
  "Register every kind, or none: {:ids [...]} or {:error e}."
  [ks addon loader]
  (try {:ids (kinds/register-all! (mapv second ks) addon loader)}
       (catch clojure.lang.ExceptionInfo e {:error (ex-message e)})))

(defn- descriptor-keys [d]
  (select-keys d [:id :name :version]))

(defn- load-source
  "The status of loading one source: {:source :file} (a jar) or {:source
   :url :loader} (a descriptor on the classpath)."
  [{:keys [source ^File file ^URL url loader parent]} loaded]
  (let [{:keys [descriptor error]} (if file
                                     (read-jar file)
                                     (try (read-descriptor (.openStream url) source)
                                          (catch Exception e {:error (str "Can't read " source ": " (ex-message e))})))
        status (fn [state e] (cond-> (merge (descriptor-keys descriptor) {:source source :state state})
                               e (assoc :error e)))]
    (cond
      error (status :failed error)

      (contains? loaded (:id descriptor))
      (status :failed (str "Add-on " (:id descriptor) " is already loaded from " (get loaded (:id descriptor))))

      :else
      (let [^ClassLoader cl (if file (jar-loader file parent) loader)
            {:keys [kinds error]} (try (resolve-kinds (:kinds descriptor) cl)
                                       (catch Throwable e {:error (str "Could not load " source ": " (root-message e))}))
            result (if error {:error error} (register-all! kinds (:id descriptor) cl))]
        (if-let [e (:error result)]
          (do (when file (.close ^URLClassLoader cl))
              (status :failed e))
          (assoc (status :loaded nil) :kinds (:ids result)))))))

(defn- classpath-sources [^ClassLoader loader]
  (for [^URL url (enumeration-seq (.getResources loader descriptor-name))]
    {:source (str url) :url url :loader loader}))

(defn- file-sources [files parent]
  (for [^File f files]
    {:source (.getAbsolutePath f) :file f :parent parent}))

(defn load-all!
  "Load every add-on, and return a status for each tried, in order: the
   classpath's descriptors, the folder's jars by name, then files. Never
   throws. A status is {:source :state :id :name :version}, with :kinds
   (their ids) when :loaded, :error when :failed.

   opts: :dir (default addons-dir; a folder that isn't there has no
   add-ons), :files (jars given by path), :classpath? (default true)."
  ([] (load-all! {}))
  ([{:keys [dir files classpath?] :or {classpath? true}}]
   (let [context (or (.getContextClassLoader (Thread/currentThread)) (ClassLoader/getSystemClassLoader))
         ^File dir (io/file (or dir (addons-dir)))
         in-dir (when (.isDirectory dir)
                  (sort-by #(.getName ^File %) (filter addon-file? (.listFiles dir))))
         missing (for [f files :let [f (io/file f)] :when (not (.isFile f))]
                   {:source (.getAbsolutePath f) :state :failed :error (str "No add-on file " (.getAbsolutePath f))})
         sources (concat (when classpath? (classpath-sources context))
                         (file-sources in-dir context)
                         (file-sources (filter #(.isFile ^File %) (map io/file files)) context))]
     (:statuses
      (reduce (fn [{:keys [loaded] :as acc} source]
                (let [s (try (load-source source loaded)
                             (catch Throwable e
                               {:source (:source source) :state :failed :error (root-message e)}))]
                  (cond-> (update acc :statuses conj s)
                    (= :loaded (:state s)) (assoc-in [:loaded (:id s)] (:source s)))))
              {:statuses (vec missing) :loaded {}}
              sources)))))

(defn describe
  "One line for status s."
  [{:keys [id name version source state kinds error]}]
  (case state
    :loaded (str "Add-on " (or name id) (when version (str " " version)) " loaded from " source
                 ": kinds " (str/join ", " kinds))
    (str "Add-on " (if id (str (or name id) " ") "") "from " source " failed: " error)))
