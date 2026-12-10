(ns build
  "Build tasks: `clojure -T:build jar`, `clojure -T:build deploy`."
  (:require
   [clojure.tools.build.api :as b]))

(def lib 'io.github.robertluo/clj-petri)
(def version (format "0.1.%s" (b/git-count-revs nil)))
(def class-dir "target/classes")
(def jar-file (format "target/%s-%s.jar" (name lib) version))
(def basis (delay (b/create-basis {:project "deps.edn"})))

(def pom-data
  [[:description "Coloured Time Petri Nets as data, for Clojure and ClojureScript."]
   [:url "https://github.com/robertluo/clj-petri"]
   [:licenses
    [:license
     [:name "MIT License"]
     [:url "https://opensource.org/licenses/MIT"]]]])

(defn clean [_]
  (b/delete {:path "target"}))

(defn jar [_]
  (clean nil)
  (b/write-pom {:class-dir class-dir
                :lib       lib
                :version   version
                :basis     @basis
                :src-dirs  ["src"]
                :scm       {:url                 "https://github.com/robertluo/clj-petri"
                            :connection          "scm:git:https://github.com/robertluo/clj-petri.git"
                            :developerConnection "scm:git:ssh://git@github.com/robertluo/clj-petri.git"
                            :tag                 (str "v" version)}
                :pom-data  pom-data})
  (b/copy-dir {:src-dirs ["src"] :target-dir class-dir})
  (b/jar {:class-dir class-dir :jar-file jar-file})
  (println "Built" jar-file))

(defn deploy
  "Builds the jar and deploys it to Clojars. Needs CLOJARS_USERNAME and
  CLOJARS_PASSWORD (a deploy token) in the environment."
  [_]
  (jar nil)
  ((requiring-resolve 'deps-deploy.deps-deploy/deploy)
   {:installer      :remote
    :artifact       (b/resolve-path jar-file)
    :pom-file       (b/pom-path {:lib lib :class-dir class-dir})
    :sign-releases? false}))
