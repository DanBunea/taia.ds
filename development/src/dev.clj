(ns dev
  "Development entry point: the examples application plus an nREPL.

     bb dev                         ; or: clojure -M:dev -m dev
                                    ; examples app on 7788 + nREPL on 7789
     bb dev 7790                    ; on another port: examples app on 7790, nREPL on 7791
     PORT=7790 bb dev               ; the same (NREPL_PORT sets the nREPL's on its own)

   From a REPL (yours, or the one `bb dev` opens on 7789):

     (start!)    ; examples app on $PORT, else 7788; returns the examples URL; idempotent
     (stop!)     ; stops it — open SSE streams close, so their flows stop too
     (restart!)  ; after changing routes or middleware (the router is built at start)

   These touch only the HTTP server, never the nREPL you are connected
   through. Component code needs no restart: handlers, machines and render fns
   are resolved through vars on every event.

   The HTTP wiring lives in `taia.ds.examples.core` (the `examples` base), which
   is also the reference for how an application base mounts the library."
  (:require
   [hyperfiddle.rcf]
   [nrepl.server :as nrepl]
   [taia.ds.datastar.interface :as ds]
   [taia.ds.examples.core :as examples]))

(comment
  (start!)
  (stop!)
  (restart!)
  (running?)

  nil) ; repl entrypoint

(def default-port 7788)
(def default-nrepl-port 7789)

(defn ports
  "The ports `bb dev [port]` starts on: {:port :nrepl-port}. The port is its
   argument, else $PORT, else 7788; the nREPL's is $NREPL_PORT, else 7789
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
  "The examples URL while the app is up, else nil."
  []
  @!url)

(defn stop!
  "Stops the examples app. Idempotent; the nREPL keeps running."
  []
  (examples/stop!)
  (when @!url (println "taia.ds examples stopped"))
  (reset! !url nil)
  nil)

(defn start!
  "Starts the examples app on `port` (default: $PORT, else 7788) with RCF
   enabled, and returns the examples URL. Restarts it if it is already up."
  ([] (start! (:port (ports nil (System/getenv)))))
  ([p]
   (hyperfiddle.rcf/enable!)
   (reset! !port p)
   (reset! !url (on-port p "The examples app" #(examples/start! p)))))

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
  ;; With the countdown page open (no `&user=` → you are "demo-user"): send
  ;; a server EVENT to that tab's flow; its render is pushed down its stream.
  ;; More in the countdown and live-counter controllers' comment blocks.
  (ds/connections) ; who can be reached: {component-id [user-id …]}
  (ds/send-event! "countdown1" "demo-user" "start" {})
  (ds/send-event! "live1" "demo-user" "INCREMENT" {:count 5 :state :displayed})

  ;; send-ui! pushes a hand-built fragment instead of an event; :broadcast
  ;; reaches every tab connected under the component-id.
  (ds/send-ui! "live1" "demo-user"
               [[:broadcast [:div#live1 [:h2 "Pushed from the REPL"]] {:d*/selector "#live1"}]]))
