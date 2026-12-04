(ns build
  "Build the taia.ds library jar from projects/taia-ds.

   clojure -T:build jar              ; target/taia.ds-<version>.jar
   clojure -T:build install          ; + install into ~/.m2
   clojure -T:build deploy           ; + deploy to Clojars (CLOJARS_USERNAME / CLOJARS_PASSWORD)

   The version is `version`, below: bump it for a release. Pass :version
   \"x.y.z\" to build another one locally. `deploy` refuses a version unless:
   - the README pins it;
   - the template's :taia-version is it;
   - the CHANGELOG has a \"## <version>\" heading;
   - the working tree is clean and HEAD is tagged v<version> (cljdoc reads
     the docs from that tag)."
  (:require
   [clojure.edn :as edn]
   [clojure.string :as str]
   [clojure.tools.build.api :as b]
   [deps-deploy.deps-deploy :as dd]))

(def lib 'io.github.danbunea/taia.ds)
(def scm-url "https://github.com/DanBunea/taia.ds")
(def project-deps "projects/taia-ds/deps.edn")
(def class-dir "target/classes")

(def version
  "The version `jar`, `install` and `deploy` build: the last release until
   the next one bumps it."
  "0.6.0")

(defn- version-of [opts] (or (some-> (:version opts) str) version))

(defn- git [& args]
  (try (b/git-process {:git-args (vec args)}) (catch Exception _ nil)))

(defn- changelog-has-heading?
  "Whether CHANGELOG.md has a `## <v>` heading."
  [v]
  (let [heading (re-pattern (str "(?m)^## " (java.util.regex.Pattern/quote v) "(\\s|$)"))]
    (boolean (re-find heading (slurp "CHANGELOG.md")))))

(defn- release-problems
  "Why `v` cannot be deployed from here: [] when it can."
  [v]
  (let [tagged (git "rev-parse" "-q" "--verify" (str "refs/tags/v" v "^{commit}"))]
    (cond-> []
      (not (str/includes? (slurp "README.md") (str "{:mvn/version \"" v "\"}")))
      (conj (str "README.md does not pin " v))

      (not= v (:taia-version (edn/read-string (slurp "template/resources/taia/app/template.edn"))))
      (conj (str "template.edn's :taia-version is not " v))

      (not (changelog-has-heading? v))
      (conj (str "CHANGELOG.md has no \"## " v "\" heading"))

      (seq (git "status" "--porcelain"))
      (conj "the working tree has uncommitted changes")

      (not (and tagged (= tagged (git "rev-parse" "HEAD"))))
      (conj (str "HEAD is not tagged v" v " (git tag v" v " && git push origin v" v ")")))))

(defn- jar-file [v] (format "target/%s-%s.jar" (name lib) v))

(defn- basis
  "Basis of the library project; :local/root bricks resolve relative to it."
  []
  (b/with-project-root "projects/taia-ds"
    (b/create-basis {:project "deps.edn"})))

(defn- brick-paths
  "Source/resource dirs of every :local/root brick the project depends on."
  [basis]
  (->> (:libs basis) vals (filter :local/root) (mapcat :paths) vec))

(defn- maven-only-basis
  "The pom must list Maven libraries only; local bricks are inlined in the jar."
  [basis]
  (let [maven? (comp not :local/root val)]
    (-> basis
        (update :deps #(into {} (filter maven?) %))
        (update :libs #(into {} (filter maven?) %)))))

(defn clean [_] (b/delete {:path "target"}))

(defn jar [opts]
  (let [v     (version-of opts)
        basis (basis)
        paths (brick-paths basis)
        jar   (jar-file v)]
    (clean nil)
    (b/write-pom {:class-dir class-dir
                  :lib lib
                  :version v
                  :basis (maven-only-basis basis)
                  :scm {:url scm-url
                        :connection (str "scm:git:" scm-url ".git")
                        :developerConnection "scm:git:git@github.com:DanBunea/taia.ds.git"
                        :tag (str "v" v)}
                  :pom-data [[:description "Server-side UI component framework over Datastar SSE (hierarchical state machines, discovery by naming convention, async push)."]
                             [:url scm-url]
                             [:licenses
                              [:license
                               [:name "Eclipse Public License 2.0"]
                               [:url "https://www.eclipse.org/legal/epl-2.0/"]]]]})
    (b/copy-dir {:src-dirs paths :target-dir class-dir})
    (b/jar {:class-dir class-dir :jar-file jar})
    (let [pom (slurp (b/pom-path {:class-dir class-dir :lib lib}))]
      (when (str/includes? pom "<groupId>poly</groupId>")
        (throw (ex-info "pom.xml lists local bricks; refusing to publish" {:pom pom}))))
    (println "Built" jar)
    (assoc opts :version v :jar-file jar)))

(defn install [opts]
  (let [{:keys [version jar-file]} (jar opts)]
    (b/install {:basis (basis) :lib lib :version version :jar-file jar-file :class-dir class-dir})
    (println "Installed" lib version "into ~/.m2")))

(defn deploy [opts]
  (let [v (version-of opts)]
    (when-let [problems (seq (release-problems v))]
      (throw (ex-info (str "Not deploying " v ":\n  - " (str/join "\n  - " problems)) {:version v}))))
  (let [{:keys [jar-file]} (jar opts)]
    (dd/deploy {:installer :remote
                :artifact (b/resolve-path jar-file)
                :pom-file (b/pom-path {:class-dir class-dir :lib lib})})))
