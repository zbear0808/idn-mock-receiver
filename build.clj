(ns build
  (:require [clojure.tools.build.api :as b]))

(def lib 'idn-mock-receiver/idn-mock-receiver)
;; Also read by .github/workflows/build.yml for jpackage --app-version
(def version (.trim ^String (slurp "VERSION")))
(def class-dir "target/classes")
(def uber-file (format "target/%s-%s-standalone.jar" (name lib) version))

(def platforms #{:win :mac :mac-arm :linux})

(defn clean [_]
  (b/delete {:path "target"}))

(defn uber
  "A standalone JAR with the JavaFX of one platform:
   clj -T:build uber :platform :mac-arm (or :mac, :win, :linux)

   Only idn-mock.main is compiled ahead of time. It loads the viewer, and so
   cljfx and JavaFX, when it opens the window, so the build needs no display."
  [{:keys [platform]}]
  (when-not (platforms platform)
    (throw (ex-info (str "Give :platform, one of " platforms) {:platform platform})))
  (clean nil)
  (let [basis (b/create-basis {:project "deps.edn" :aliases [platform]})]
    (b/copy-dir {:src-dirs ["src" "resources"] :target-dir class-dir})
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
    (println "Built" uber-file)))
