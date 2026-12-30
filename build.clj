(ns build
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.java.io :as io]
            [clojure.tools.build.api :as b])
  (:import [java.nio.file Files StandardCopyOption CopyOption]
           [java.util.zip ZipEntry ZipFile ZipOutputStream]))

(def lib 'idn-mock-receiver/idn-mock-receiver)
;; Also read by .github/workflows/build.yml for jpackage --app-version
(def version (.trim ^String (slurp "VERSION")))
(def class-dir "target/classes")
(def uber-file (format "target/%s-%s-standalone.jar" (name lib) version))

(def platforms
  "Each JavaFX alias, and its jWebGPU natives' name."
  {:win "windows_x64" :mac "mac_x64" :mac-arm "mac_arm64" :linux "linux_x64"})

(defn- gpu-deps
  "deps.edn's :sim deps, the 3D view's GPU binding, with one platform's
   natives: each is some 10 MB."
  [platform]
  (into {}
        (filter (fn [[lib _]]
                  (let [[_ natives] (str/split (name lib) #"-wgpu_")]
                    (or (nil? natives) (= natives (platforms platform))))))
        (get-in (edn/read-string (slurp "deps.edn")) [:aliases :sim :extra-deps])))

(defn clean [_]
  (b/delete {:path "target"}))

(defn- entry-names [jar]
  (with-open [z (ZipFile. (io/file jar))]
    (mapv #(.getName ^ZipEntry %) (enumeration-seq (.entries z)))))

(defn- restore-case!
  "Give the uberjar's entries the names they have in the jars they came
   from. b/uber unpacks those to disk, and where that ignores case (macOS,
   Windows) jWebGPU's com/github/xpenatan/jParser and .../jparser become one
   folder, and the classes of one of them aren't found."
  [uber-file basis]
  (let [jars (filter #(str/ends-with? % ".jar") (mapcat :paths (vals (:libs basis))))
        names (into #{} (comp (mapcat entry-names) (remove #(str/ends-with? % "/"))) jars)
        by-lower (into {} (map (juxt str/lower-case identity)) names)
        right (fn [n] (if (contains? names n) n (get by-lower (str/lower-case n) n)))
        tmp (io/file (str uber-file ".tmp"))]
    (with-open [in (ZipFile. (io/file uber-file))
                out (ZipOutputStream. (io/output-stream tmp))]
      (doseq [^ZipEntry e (enumeration-seq (.entries in))
              :when (not (.isDirectory e))]
        (.putNextEntry out (doto (ZipEntry. ^String (right (.getName e))) (.setTime (.getTime e))))
        (with-open [i (.getInputStream in e)] (io/copy i out))
        (.closeEntry out)))
    (Files/move (.toPath tmp) (.toPath (io/file uber-file))
                (into-array CopyOption [StandardCopyOption/REPLACE_EXISTING]))))

(defn uber
  "A standalone JAR with the JavaFX of one platform:
   clj -T:build uber :platform :mac-arm (or :mac, :win, :linux)

   Only idn-mock.main is compiled ahead of time. It loads the viewer, and so
   cljfx and JavaFX, when it opens the window, so the build needs no display;
   and the window loads the 3D view, and jWebGPU, when it first shows it."
  [{:keys [platform]}]
  (when-not (platforms platform)
    (throw (ex-info (str "Give :platform, one of " (set (keys platforms))) {:platform platform})))
  (clean nil)
  (let [basis (b/create-basis {:project "deps.edn" :aliases [platform]
                               :extra {:deps (gpu-deps platform)}})]
    (b/copy-dir {:src-dirs ["src" "gpu" "resources"] :target-dir class-dir})
    (b/compile-clj {:basis basis :ns-compile '[idn-mock.main] :class-dir class-dir})
    (b/uber {:class-dir class-dir
             :uber-file uber-file
             :basis basis
             :main 'idn-mock.main
             ;; java -jar then calls JavaFX's and jWebGPU's natives without the
             ;; JDK's restricted-method warning, as --enable-native-access does
             :manifest {"Enable-Native-Access" "ALL-UNNAMED"
                        "Implementation-Title" (name lib)
                        "Implementation-Version" version}
             :conflict-handlers {"META-INF/.*\\.SF$" :ignore
                                 "META-INF/.*\\.DSA$" :ignore
                                 "META-INF/.*\\.RSA$" :ignore}})
    (restore-case! uber-file basis)
    (println "Built" uber-file)))
