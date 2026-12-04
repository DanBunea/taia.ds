(ns taia.ds.examples.components.live.live-weather-controller
  "State machine for example 8, a connected component whose INIT invokes.

   INIT     → :fetching at once: no skeleton, no second request. A
              connection's flow renders every step, so the :fetching render
              (a spinner) answers the INIT, and the state the invoke lands in,
              :loaded or :failed, is pushed down the stream after it. INIT also
              starts the tab's refresher.
   REFRESH  a server event the refresher sends every `refresh-ms`. A server
            event has no signals, so it brings the city as its params; it goes
            back to :fetching, and the tab shows the spinner, then the new
            weather, with no click.
   SEARCH   a click: a one-shot event in a flow of its own, rendered once, at
            its last step, so the page shows Datastar's in-flight indicator
            meanwhile (as in example 6).

   All three are handled on the machine's `:on`: a click starts from the
   tab's signals, a server event from the initial state, and either may come
   in any state.

   The refresher has to know the tab's city, and nothing is kept between
   events: it lives in `!watched`, the app's own storage, which the invoke
   writes when a lookup for a known user succeeds (INIT and SEARCH; a REFRESH
   has no user, and re-fetches the same city)."
  (:require
   [taia.ds.datastar.interface :as ds]
   [taia.ds.examples.components.weather.weather-api :as api]))

(def default-city "Barcelona")

(defn refresh-ms
  "The gap between two REFRESHes: 30 s, or 2 s against the fake weather (the
   e2e runs)."
  []
  (if (api/fake?) 2000 30000))

(defonce ^{:doc "The city each tab watches: {[component-id user-id] city}."}
  !watched
  (atom {}))

(defonce ^:private !refreshing (atom #{}))

(defn- tab-key
  "The tab an event came from: [component-id user-id], the key of `!watched`
   and of the tab's refresher."
  [ctx]
  [(:component-id ctx) (get-in ctx [:logged-user :user/id])])

(defn start-refresher!
  "Unless one already runs for this tab: a REFRESH every `refresh-ms`, with
   the tab's watched city, on a virtual thread. It stops once the tab's stream
   has closed (send-event! answers false); across a reconnect it keeps going,
   since send-event! reaches the new stream."
  [component-id user-id]
  (let [k [component-id user-id]
        ;; claim the tab: only the caller that adds it starts the thread
        [before _] (swap-vals! !refreshing conj k)]
    (when-not (contains? before k)
      (Thread/startVirtualThread
       (fn []
         (try
           (loop []
             (Thread/sleep (long (refresh-ms)))
             (when (ds/send-event! component-id user-id "refresh" {:city (get @!watched k default-city)})
               (recur)))
           (finally
             (swap! !refreshing disj k)
             (swap! !watched dissoc k))))))
    nil))

(defn- connect
  "INIT: the city from the tab's signals (a reconnect has one), else the
   default; and the tab's refresher."
  [ctx _]
  (let [[component-id user-id] (tab-key ctx)]
    (start-refresher! component-id user-id))
  (-> ctx
      (update-in [:memory :city] #(if (seq %) % default-city))
      (assoc :via "connected")))

(defn- capture-city
  "The action for REFRESH and SEARCH: it records `via`, which event fetched the
   weather, and takes the event's `city` param, when it has one, into
   `[:memory :city]`, where the invoke reads it."
  [via]
  (fn [ctx {:keys [city]}]
    (cond-> (assoc ctx :via via)
      (seq city) (assoc-in [:memory :city] city))))

(defn fetch-weather!
  "The invoke: the weather in the city in :memory; for a known user, that
   city is now the one the tab's refresher sends."
  [ctx]
  (let [city    (get-in ctx [:memory :city])
        weather (api/fetch-current-weather city)
        [_ user-id :as k] (tab-key ctx)]
    (when user-id (swap! !watched assoc k city))
    weather))

(def machine
  {:id      :live-weather
   :initial :idle
   :on      {:INIT    {:target :fetching :actions connect}
             :REFRESH {:target :fetching :actions (capture-city "refreshed by the server")}
             :SEARCH  {:target :fetching :actions (capture-city "your search")}}
   :states  {:idle     {}
             :fetching {:invoke {:id       :fetch-weather
                                 :src      fetch-weather!
                                 :on-done  {:target :loaded :actions (fn [ctx weather] (assoc ctx :weather weather))}
                                 :on-error {:target :failed :actions (fn [ctx err] (assoc ctx :error (:message err)))}}}
             :loaded   {}
             :failed   {}}})

(comment
  ;; REPL, with the app running (`bb dev`) and the page open:
  ;;   http://localhost:7788/ds/nds/home.home/home/init?example=live-weather
  (ds/connections) ; => {"liveweather1" ["demo-user"] …}
  @!watched        ; => {["liveweather1" "demo-user"] "Barcelona"}

  ;; a REFRESH, the way the refresher sends it: the spinner, then the weather
  (ds/send-event! "liveweather1" "demo-user" "refresh" {:city "Oslo"})
  )
