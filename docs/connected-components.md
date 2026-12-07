# Connected components and push

A one-shot component answers a request and is done. A **connected** component opens an SSE stream
the server can write to for as long as the page lives.

## Opening the stream

```clojure
[:div {:id "live1-mount" "data-init" "@post('/ds/nds-connect/live.live-counter/live1/init')"}
 [:div {:id "live1"} "…"]]
```

The nds-connect path has **one job: opening a connection** that the server can later reach with
`send-event!` (and `send-ui!`). Mount it once, on any method:

```clojure
["/nds-connect"
 ["/:component/:component-id/:event" {:handler ds/handler-connected-component-connect}]]
```

**Every request on it opens a connection**, whatever its method (`@get` or `@post`; `@post` sends
the signals as a JSON body instead of a query parameter) and whatever its event (`init` is a
convention, not a rule). `handler-connected-component-connect` answers with an SSE stream, starts
a new **flow** for the component (below), registers the stream and the flow under
`[component-id user-id]` (the user from `[:params :logged-user :user/id]`), runs the request's event
through the flow and sends the render down the stream as a patch. The stream then stays open; the
server heartbeats every **15 s**. A new connection for the same `[component-id user-id]` replaces
the old one and stops the old one's flow, so the last connection opened is the one `send-event!`
reaches.

The handler is async only — `[req respond raise]`.

## The component flow

Every event — one-shot or connected — runs through a `clojure.core.async.flow` of three procs:

```
in-chan ──▶ :controller ──:to-view──▶ :view ──▶ out-chan
            (state machine,            (render)
             one step at a time)
              │ :to-invoke   ▲ :from-invoke
              ▼              │
            :invoke  (a state's :src, off the controller)
```

The controller takes one step at a time. A step that enters a state with an `:invoke` hands it to
the `:invoke` proc, whose outcome (`:on-done` / `:on-error`) comes back as the next step. A
one-shot event is rendered once, at its last step. A connection's flow renders **every step**:
a state with an `:invoke` is pushed down the stream while its `:src` runs (a spinner, say), then
where it lands. The connect's INIT answers with its first render; the ones after it go down the
stream like a `send-event!`'s.

![A connected weather card: INIT takes it to :loading, a state with an :invoke; the spinner answers the INIT down the stream, the :src runs in the invoke proc, [:on-done …] comes back to the controller and the forecast is pushed down the stream](img/connected-invoke-flow.gif)

(The card is simplified for the diagram; [example 8, Live weather](examples/08-live-weather.md) runs it for real.)

The machine and the render fn are resolved once, when the flow is built. A one-shot event
(`/ds/nds/…`) gets a flow of its own, which is stopped as soon as it answers. A connection's flow
lives as long as its stream: it runs the event that opened the connection, then every
`send-event!` addressed to it, one after the other.

**Nothing is kept between events**, one-shot or connected. A browser event starts from the
tab's signals (its `:state` and `:memory`). A server event has no request and no signals: it
starts from the machine's initial state, and brings what it needs as its params. Whatever an
action adds to the ctx for a render (a result list, say) is rendered, sent, and gone; nothing
grows on the server per connection. That is why browser events don't need the connection's flow.

## Clicks

Clicks on a connected component are ordinary one-shot events on `/ds/nds/…`:

```clojure
[:button {"data-on:click" "@post('/ds/nds/live.countdown/countdown1/start')"} "Start"]
```

Each runs in a flow of its own, from the tab's signals, and is answered with the render (HTML, or
a one-shot SSE for an effects list). Don't send them to `/ds/nds-connect/…`: a request there opens
a connection of its own, which then stays open on the clicked element and replaces the page's
connection as the one `send-event!` reaches.

## Server events

```clojure
(ds/send-event! "countdown1" "alice" "tick" {:remaining 4})   ; => true, or false with no open stream
```

![The live counter: a click is a one-shot event in a flow of its own; a REPL send-event! goes through the connection's flow; both run INCREMENT, the click from the tab's signals, the REPL with the memory as params; the count goes 1, 2, 3, the last render over the open stream](img/repl-event-flow.gif)

It goes through the flow of that user's connection, after any event already in it, from the
machine's initial state with its params; its render is pushed down that user's stream, on the same ordered write queue as `send-ui!`. The sender's mulog context travels
with it. This is the counterpart of `send-ui!` that keeps the component's own render fn as the
single source of markup: send the *event*, not the patch.

### What a server event starts from

Since a server event starts from the machine's initial state, handle it where that state can see
it (on the machine's own `:on`, for an event that can arrive in any state) and send what its
action needs as params. The countdown's ticker sends `{:remaining 4}`, `{:remaining 3}`, … and
its TICK, handled at the machine level, sets `:remaining` from them. State that must be shared
or outlive a tab lives in your own storage, and actions read it. The live counter's count is the
tab's, in `:memory`: a server event sends it as params, `{:count 2}`.

## Pushing

```clojure
(ds/send-ui! component-id user-id
             [[:patch [:div#live1 …] {:d*/selector "#live1"}]])              ; this user's stream

(ds/send-ui! component-id user-id
             [[:broadcast [:div#live1 …] {:d*/selector "#live1"}]])          ; every user under component-id
```

`send-ui!` is fire-and-forget: it queues on a channel, a consumer writes to each stream on that
user's own write queue, and a failed write evicts the connection. The calling user must have an
open stream (`:broadcast` is resolved from the registry, so it reaches everyone else too). A
one-shot render (a click on `/ds/nds/…`) can return `[:broadcast …]` too: it reaches every stream
under the event's component-id the same way ([Components](components.md)). The
caller's mulog context travels with the message, so pushes trace under the originating work.

Where pushes come from in practice: a background job, an LLM agent's output handler, another
user's request. Prefer `send-event!` when the push is a render of the component itself: it
keeps the component's own render fn as the single source of markup.

## The reconnect watchdog

Datastar never reopens a stream that closes cleanly. It retries an errored one `retryMaxCount`
(10) times and then gives up, and since 1.0 that budget covers the request's whole life: a
successful reconnect doesn't refill it. Safari can also kill a stream silently. `sse-reconnect.js`
(shipped in the jar) watches every element marked `data-on:ds-reconnect`, whatever method its fetch
uses. When that fetch ends for good (closed, or out of retries), the page is restored from BFCache,
or the tab becomes visible after 40 s of silence, it dispatches `ds-reconnect` on the element 2 s
later. It reconnects only if nothing else on the element took over in the meantime. Re-opening a
live stream replaces it once, it doesn't loop. Opt in on the element that opens the connection:

```clojure
[:div {:id                     "live1-mount"
       "data-init"            "@post('/ds/nds-connect/live.live-counter/live1/init')"
       "data-on:ds-reconnect" "@post('/ds/nds-connect/live.live-counter/live1/init')"}
 [:div {:id "live1"} "…"]]
```

**Put the marker on a wrapper, never on the component's own root.** The component renders
`#live1`, and the morph drops every attribute the render does not produce: a
`data-on:ds-reconnect` on `#live1` is gone after the first render, and the watchdog never fires.

A reconnect re-sends its request (INIT here) **in whatever state the component is**, so every
displayable state must handle that event (an empty map is enough).

What a reconnect means on the server:

- **A new connection is a new flow.** The reconnect registers the new stream and its flow under
  `[component-id user-id]`, replacing the old entry and stopping the old flow. The old stream's
  late close cannot evict the new one. Nothing is lost: the flow kept nothing.
- **Server events in the gap are dropped, not queued.** With no entry, `send-event!` answers
  false; with an entry whose stream is dead but not yet noticed, it answers true and the render
  goes to the dead stream. Send each server event with everything it needs as params (the countdown's
  `{:remaining n}`), so the next one sets the page right; the reconnect's request re-renders from the
  tab's own signals.
- **A client too slow for its write queue gets all its streams closed.** A user's writes, for
  every component-id they have open, wait in one queue of `user-write-buffer` (1024) writes. A
  healthy client drains a burst of pushes in milliseconds, so only a dead or stalled one fills it.
  Then the write is dropped and the queue retired with what it still held, and **every** stream of
  that user is unregistered (its flow stopped) and closed, not only the one whose write
  overflowed: they all shared the queue, so they all lost writes and are out of step with the
  server. Each fetch ends, and the `data-on:ds-reconnect` marker turns that into a reconnect whose
  request re-renders; the reconnects get a fresh queue. Without the marker nothing reopens them:
  Datastar doesn't reopen a clean close. A write queued for a stream that has since closed, been
  replaced or overflowed is not written.
- **One stream per `[component-id user-id]`, not per tab.** Two tabs of the same user on the
  same component-id share the slot. The last connection opened wins, and pushes go to that tab
  only. The stream it replaced is **superseded**: the server sends it a `datastar-nds-superseded`
  event and closes it, so it doesn't sit open, unregistered, until the idle timeout. The
  watchdog reads that event and puts the element to sleep instead of reconnecting. Reconnecting
  would take the slot back, and the two tabs would trade it every 2 s. The sleeping element
  reconnects (and takes the slot back) when its tab becomes visible or its window gets focus, or
  when anything on it opens a new request.
- **Re-opening a connection with another URL is fine.** If an element opens its connection again
  with a changed query (a session id, a `since`), the server supersedes the element's own older
  stream. The new one is alive, so the element stays awake. Datastar 1.0 itself cancels a request
  only when another with the same method and the same URL starts, so without the server's close
  the old stream would stay open.

## Observing

```clojure
(ds/set-observer! (fn [m] …))   ; nil removes it
```

Both handlers report plain maps with bounded labels and no component-id:
`{:type :event :route :nds|:nds-connect :component … :event … :outcome … :seconds …}`
(`:nds-connect` is the render of the event that opened a connection),
`{:type :sse-opened :component …}`, `{:type :sse-closed :component … :seconds …}`. Observer
errors are swallowed; it must never fail a request. Plug Prometheus, mulog or a println in here.
