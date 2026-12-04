# 8 · Live weather

`live.live-weather` — [`live_weather.clj`](../../bases/examples/src/taia/ds/examples/components/live/live_weather.clj),
[`live_weather_controller.clj`](../../bases/examples/src/taia/ds/examples/components/live/live_weather_controller.clj)
(the lookup is example 6's [`weather_api.clj`](../../bases/examples/src/taia/ds/examples/components/weather/weather_api.clj)).

[Example 6](06-weather.md) as a **connected** component: its INIT enters the state with the
`:invoke` directly. A connection's flow renders every step (see
[Connected components](../connected-components.md#the-component-flow)), so the INIT is answered
with the `:fetching` render, a spinner. The `:src` runs in the flow's invoke proc, and the state
it lands in, `:loaded` or `:failed`, is pushed down the stream when it returns. Then the server keeps
it fresh with `send-event!`.

![A connected weather card: INIT takes it to :fetching, a state with an :invoke; the spinner answers the INIT down the stream, the :src runs in the invoke proc, [:on-done …] comes back to the controller and the weather is pushed down the stream](../img/connected-invoke-flow.gif)

**State machine**

```mermaid
stateDiagram-v2
  direction LR
  [*] --> fetching : INIT / city (signals, else Barcelona), start the refresher
  fetching --> loaded : fetch-weather! ok / keep weather
  fetching --> failed : fetch-weather! failed / keep error
  loaded --> fetching : REFRESH {city} (server) / SEARCH (browser)
  failed --> fetching : REFRESH {city} (server) / SEARCH (browser)
```

INIT, REFRESH and SEARCH are all on the machine's own `:on`: a click starts from the tab's signals
and a server event from the initial state, and any of them can come in any state.

**What to look at**

- **No skeleton, no LOAD.** Example 6 is one-shot: a request gets one answer, the last step's, so
  a fetch in INIT would hold back the first paint, and it renders a skeleton that posts LOAD
  instead. Here INIT goes straight to `:fetching`: two renders from one event, the spinner first.
- **The server refreshes it.** INIT starts a refresher (a virtual thread, one per tab) that sends
  `(ds/send-event! cid user "refresh" {:city …})` every 30 s. Each REFRESH shows the spinner, then
  the new weather, with no click. `send-event!` answers false once the tab's stream has closed, and
  that stops the refresher. A reconnect keeps it, since the new stream has the same address.
- **Where the city lives.** In `:memory`, bound to the input, like example 6. A server event has
  no signals, so the refresher has to know the city itself: `!watched`, the app's own storage,
  which the invoke writes when a lookup for a known user succeeds. A REFRESH has no user, and it
  re-fetches the same city.
- **A search is still one-shot.** The search bar posts to `/ds/nds/…`, a flow of its own, answered
  once, at its last step. So, as in example 6, `data-indicator` shows "fetching…" while it is in
  flight. Its `?user=` reaches the same tab's `!watched` entry, so the next refresh fetches the city
  just searched.
- **Where the data lives.** The weather and the error are top-level ctx, derived data, re-fetched
  on demand. `:via` says which event fetched it, "connected", "refreshed by the server" or
  "your search", and the card shows it.

**Try it**: open `?example=live-weather`. To refresh it from a REPL while the page is open
(as `demo-user`, unless you added `&user=…`):

```clojure
(taia.ds.datastar.interface/connections)                         ; => {"liveweather1" ["demo-user"]}
(taia.ds.datastar.interface/send-event! "liveweather1" "demo-user" "refresh" {:city "Oslo"})
```

The tab shows the spinner, then Oslo. The next refresh goes back to the tab's own city, since a
server event does not change `!watched`.

**Caveat**: the INIT's spinner is written as the stream opens, and the renders after it go
through the connection's write queue. A `:src` that answered faster than that write could, in
principle, arrive first.

**Spec**: block 8 in `examples_test.clj` (the machine through a headless flow, the refresher
stubbed) and `e2e/tests/live-weather.spec.ts` (against the fake weather, refreshing every 2 s).
