(ns dev
  "Development entry point: the application plus an nREPL.

     bb dev                         ; or: clojure -M:dev -m dev
                                    ; the app on {{port}} + nREPL on {{nrepl-port}}
     bb dev 7790                    ; on another port: the app on 7790, nREPL on 7791
     PORT=7790 bb dev               ; the same (NREPL_PORT sets the nREPL's on its own)

   From a REPL (yours, or the one `bb dev` opens on {{nrepl-port}}):

     (start!)    ; the app on $PORT, else {{port}}; returns its URL; idempotent
     (stop!)     ; stops it — open SSE streams close, so their flows stop too
     (restart!)  ; after changing routes or middleware (the router is built at start)

   These touch only the HTTP server, never the nREPL you are connected
   through. Component code needs no restart: handlers, machines and render fns
   are resolved through vars on every event — re-evaluate a namespace and the
   next click uses it.

   The HTTP wiring lives in `{{top/ns}}.{{main/ns}}.web.core` (the `web` base)."
  (:require
   [hyperfiddle.rcf]
   [nrepl.server :as nrepl]
   [taia.ds.datastar.interface :as ds]
   [{{top/ns}}.{{main/ns}}.web.core :as web]))

(comment
  (start!)
  (stop!)
  (restart!)
  (running?)

  nil) ; repl entrypoint

(def default-port {{port}})
(def default-nrepl-port {{nrepl-port}})

(defn ports
  "The ports `bb dev [port]` starts on: {:port :nrepl-port}. The port is its
   argument, else $PORT, else {{port}}; the nREPL's is $NREPL_PORT, else {{nrepl-port}}
   on the default port and the next one up on another. `env` is the
   environment, as (System/getenv)."
  [arg env]
  (let [port (or (some-> arg parse-long) (some-> (get env "PORT") parse-long) default-port)]
    {:port       port
     :nrepl-port (or (some-> (get env "NREPL_PORT") parse-long)
                     (if (= port default-port) default-nrepl-port (inc port)))}))

(defonce !url (atom nil))
(defonce !port (atom nil))
(defonce !nrepl (atom nil))

(defn- port-in-use?
  "Whether `e`, or one of its causes, is a failure to bind a port."
  [e]
  (some #(instance? java.net.BindException %) (take-while some? (iterate ex-cause e))))

(defn- on-port
  "Runs `f`, which binds `port` for `what`; when that port is taken, throws an
   ex-info saying so and how to use another one."
  [port what f]
  (try
    (f)
    (catch Throwable e
      (throw (if (port-in-use? e)
               (ex-info (str what " cannot start: port " port " is already in use.\n"
                             "  What holds it: lsof -nP -iTCP:" port " -sTCP:LISTEN\n"
                             "  Another port:  bb dev <port>, or PORT=<port> bb dev"
                             " (the nREPL takes the next one up, or $NREPL_PORT)")
                        {::port-in-use port}
                        e)
               e)))))

(defn running?
  "The app's URL while it is up, else nil."
  []
  @!url)

(defn stop!
  "Stops the app. Idempotent; the nREPL keeps running."
  []
  (web/stop!)
  (when @!url (println "{{main}} stopped"))
  (reset! !url nil)
  nil)

(defn start!
  "Starts the app on `port` (default: $PORT, else {{port}}) with RCF enabled,
   and returns its URL. Restarts it if it is already up."
  ([] (start! (:port (ports nil (System/getenv)))))
  ([p]
   (hyperfiddle.rcf/enable!)
   (reset! !port p)
   (reset! !url (on-port p "The app" #(web/start! p)))))

(defn restart!
  "stop! then start! on the port it last started on."
  []
  (stop!)
  (if-let [p @!port] (start! p) (start!)))

(defn start-nrepl!
  "Starts the nREPL on `p` (default: see `ports`) and writes .nrepl-port.
   Idempotent."
  ([] (start-nrepl! (:nrepl-port (ports nil (System/getenv)))))
  ([p]
   (when-not @!nrepl
     (reset! !nrepl (on-port p "The nREPL" #(nrepl/start-server :port p)))
     (spit ".nrepl-port" p)
     (println (str "nREPL on " p)))
   p))

(defn stop-nrepl!
  "Stops the nREPL — and with it a REPL connected through it."
  []
  (when-let [n @!nrepl]
    (nrepl/stop-server n)
    (reset! !nrepl nil)))

(defn -main
  "`bb dev [port]`: the app and the nREPL (see `ports`). A port already in
   use ends it with a message saying which, instead of a stack trace."
  [& [arg]]
  (let [{:keys [port nrepl-port]} (ports arg (System/getenv))]
    (try
      (start! port)
      (start-nrepl! nrepl-port)
      (catch clojure.lang.ExceptionInfo e
        (when-not (::port-in-use (ex-data e)) (throw e))
        (binding [*out* *err*] (println (ex-message e)))
        (System/exit 1)))
    @(promise)))

(comment
  ;; With the live counter page open (no `&user=` → you are "demo-user"):
  ;; who can be reached, as {component-id [user-id …]}
  (ds/connections)

  ;; a server EVENT into that tab's flow; its render is pushed down its stream.
  ;; A server event has no signals, so it brings the count as its params.
  (ds/send-event! "live1" "demo-user" "increment" {:count 2}) ; the tab shows 3

  ;; send-ui! pushes a hand-built fragment instead of an event; :broadcast
  ;; reaches every tab connected under the component-id.
  (ds/send-ui! "live1" "demo-user"
               [[:broadcast [:div#live1 [:h2 "Pushed from the REPL"]] {:d*/selector "#live1"}]]))
