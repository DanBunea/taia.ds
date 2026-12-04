(ns taia.ds.examples.components.live.live-weather
  "Example 8 — Live weather (a connected component whose INIT invokes).

   The page mounts it with `@post('/ds/nds-connect/…/init')`: the stream opens,
   and so does the component's flow, which renders every step. INIT goes
   straight to `:fetching`, so the spinner answers the INIT; the `:src` runs in
   the flow's invoke proc, and `:loaded` (or `:failed`) is pushed down the
   stream when it returns. Compare example 6, a one-shot component, which needs
   a skeleton that posts LOAD to get the same first paint.

   Then the server keeps it fresh: a REFRESH every so often, sent with
   `send-event!`, shows the spinner and the new weather with no click. A search
   is a one-shot `@post` to /ds/nds/…, answered once, at its last step: the
   `data-indicator` spinner covers it, as in example 6.

   The weather is top-level ctx, not `:memory`; only the city is in the store."
  (:require
   [taia.ds.datastar.interface :as ds]
   [taia.ds.examples.inspect :as inspect]))

(def quick-picks ["Barcelona" "Oslo" "Tokyo" "Lima"])

(defn- post
  "The Datastar expression that posts `event` to this component, as a one-shot
   event. It always sends `?user=` from `$user`, the page-level signal the home
   page seeds, so a search reaches the same tab's refresher; `query` adds more.

     (post \"lw1\" \"search\" \"city=Oslo\")
     ;; => \"@post('/ds/nds/live.live-weather/lw1/search?user='+$user+'&city=Oslo')\""
  ([cid event] (post cid event nil))
  ([cid event query]
   (str "@post('/ds/nds/live.live-weather/" cid "/" event "?user='+$user" (when query (str "+'&" query "'")) ")")))

(def ^:private busy "_liveWeatherBusy")

(defn- search-bar [cid]
  (list
   [:div.row {:style {:margin-top "1rem"}}
    [:input {:type "text" :placeholder "City" :data-testid "city" :style {:flex 1}
             "data-bind" (str cid ".city")
             "data-on:keydown" (str "evt.key==='Enter' && " (post cid "search"))}]
    [:button {:type "button" :data-testid "search" :data-indicator busy
              "data-attr:disabled" (str "$" busy)
              "data-on:click" (post cid "search")} "Look up"]
    [:span.muted {:data-testid "busy" "data-show" (str "$" busy)} "fetching…"]]
   (into [:div.row {:style {:margin-top ".5rem"}}]
         (for [city quick-picks]
           [:button.secondary {:type "button" :data-testid (str "pick-" city) :data-indicator busy
                               "data-attr:disabled" (str "$" busy)
                               "data-on:click" (post cid "search" (str "city=" city))} city]))))

(defn- fetching [{:keys [city]}]
  [:div.row {:data-testid "fetching" :style {:min-height "7rem"}}
   [:div.spinner]
   [:p.muted (str "Fetching the weather in " city "…")]])

(defn- loaded [{:keys [place temperature wind condition observed-at]} via]
  [:div {:data-testid "weather" :style {:min-height "7rem"}}
   [:p.muted {:data-testid "place"} place]
   [:p.big {:data-testid "temperature"} (str temperature " °C")]
   [:p (str condition " · wind " wind " km/h")]
   [:p.muted (str "Observed " observed-at " · " via " · data by open-meteo.com")]])

(defn- failed [error]
  [:div {:style {:min-height "7rem"}}
   [:p.error {:data-testid "error"} error]])

(defn live-weather [{:keys [component-id state memory via] :as ctx}]
  [:div.card {:id component-id :data-signals (ds/ctx->data-signals ctx)}
   [:h2 "Live weather"]
   (case state
     :fetching (fetching memory)
     :loaded   (loaded (:weather ctx) via)
     :failed   (failed (:error ctx))
     [:p.muted (str "state: " (pr-str state))])
   (search-bar component-id)
   [:p.muted "State: " [:code {:data-testid "state"} (pr-str state)]
    " · the server refreshes it every so often, down this tab's stream"]
   (inspect/state-pre ctx)])
