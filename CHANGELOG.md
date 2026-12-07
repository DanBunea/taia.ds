# Changelog

## 0.6.1 — 2026-12-07

### Upgrading from 0.6.0

- **A full write queue now closes all of that user's streams**, not only the one whose write
  overflowed. Give every connection a page keeps open its own `data-on:ds-reconnect` marker, or the
  others stay closed until a reload.
- **A one-shot render's `[:broadcast …]` is now delivered** to every stream connected under the
  event's component-id, the sender's included. Before, the one-shot path dropped it. A render that
  returned one by mistake now reaches users.

### Changes

- Fix: a full per-user write queue retires the queue and closes every stream of that user. The
  queue is shared by all the user's streams, so when it fills (its consumer is stuck in a write on a
  half-dead socket) all of them have lost writes, not just the one that overflowed; before, the
  others stayed open and out of step with the server. Now the queue is closed and emptied (the
  writes it held never run), each of the user's registered streams is unregistered, its flow
  stopped, and closed, and `::user-write-queue-full` carries `:streams-closed`. A stream that
  registers meanwhile (a reconnect) gets a fresh queue, never the full one; a racing second
  overflow on the same queue does nothing.
- Fix: a stale stream is closed on a virtual thread of its own, never on the caller's. Closing
  takes the stream's lock, which a write blocked on a half-dead socket holds until the socket times
  out, and the caller can be a flow's drain, the ui-loop or the heartbeat, which serve every user.
- Fix: a write is queued only for the stream registered under its (component-id, user), and checks
  that again when it runs: a write for a stream that closed, was replaced or overflowed meanwhile
  is not written.
- Fix: a user's queue no longer outlives their last stream when an overflow had already removed
  it, and a consumer thread that starts after its queue was dropped no longer leaves an entry
  without a queue (which made every later write for that user a no-op).
- Fix: `[:broadcast hiccup opts]` in a one-shot (`/ds/nds/…`) render is sent to the streams
  connected under its component-id (`broadcast!` in the connected-component handler). It used to
  be dropped, while the docs pointed to a `broadcast-to-connections` that no longer existed.
- Docs: [Connected components](docs/connected-components.md#the-reconnect-watchdog),
  [Components](docs/components.md), [Gotchas](docs/gotchas.md) and
  [Migrating](docs/migration.md#behaviour-that-differs-from-the-in-app-copy) describe both.

## 0.6.0 — 2026-12-04

Invokes run off the controller, in a proc of their own, and a connected component renders every
step: a state with an `:invoke` shows while its `:src` runs. The machine is now stepped by
[taia.state-machines](https://github.com/DanBunea/taia.state-machines) 0.2.7.

### Upgrading from 0.5.x

- Nothing to change in a one-shot component: it still answers with one render, its last step's.
- A **connected** component now renders the states it passes through, not only where it lands. An
  INIT or a `send-event!` that enters a state with an `:invoke` pushes that state's render first
  (render something for it: a spinner), then the state the invoke lands in. A one-shot component
  that loads on open can stay as it is; a connected one can drop its skeleton + LOAD and go
  straight to the invoke ([example 8](docs/examples/08-live-weather.md)).
- A slow `:src` no longer holds up a connection's flow: `send-event!`s that arrive while it runs
  are handled meanwhile. Its `:on-done` comes back with the ctx it started from, so the state it
  lands in should not re-render from that ctx what those events rendered since.
- `io.github.danbunea/taia.state-machines` comes in as a dependency (with the jar's pom).
- **The `taia.ds.state-machines.*` namespaces are gone**: the state machines are that library now.
  Rename the requires: `taia.ds.state-machines.interface` → `taia.state-machines.core`, and
  `taia.ds.state-machines.test-helpers` / `.interface.test-helpers` →
  `taia.state-machines.test-helpers` (`test-machine` is the same).

### Changes

- **Invokes run in a proc of their own.** The component flow has a third proc, `:invoke`, in a
  cycle with the controller: the controller takes one step at a time and hands an `:invoke`'s
  `:src` to it; its outcome comes back as the next step. Both are taia.state-machines' flow steps
  (`io.github.danbunea/taia.state-machines` 0.2.7, a new dependency), each `:src` run under the
  sender's trace.
- **A connected component renders every step.** Its flow is `:async?`: a state with an `:invoke`
  is pushed down the stream while its `:src` runs, then where it lands. The connect's INIT answers
  with its first render; the ones after it go down the stream. One-shot events are unchanged: one
  render, the last step's.
- Example 8, **Live weather** (`live.live-weather`): example 6 as a connected component. INIT
  goes straight to the state with the `:invoke`, so the spinner answers it and the weather comes
  down the stream (no skeleton, no LOAD); a server-side refresher sends REFRESH with
  `send-event!`.
- Docs: the component-flow animations draw the `:invoke` proc (idle for the counters), and a third
  one, `connected-invoke-flow.gif`, follows a connected component's INIT into a state with an
  `:invoke`: the spinner first, the `:src` in `:invoke`, the landed state down the stream.
- `bb dev [port]` (also `PORT` / `NREPL_PORT`), in taia.ds and in the template: another port when
  7788 is taken, the nREPL on the next one up. A port already in use now stops `bb dev` with a
  message naming it and how to pick another, instead of a `BindException`.
- Build: the version is `version` in `build.clj` (it was `0.1.<git commit count>`, so a plain
  `bb jar` built 0.1.42 after 0.5.0). `bb deploy` refuses a version the README, `template.edn`,
  the CHANGELOG and the `v<version>` tag on HEAD do not all agree on.
- The `state-machines` brick is removed; taia.ds uses taia.state-machines for `transition`,
  the flow steps and `test-machine`.
- Internal: `domain.event/transition` is replaced by `machine-input` / `with-from-state` (the
  controller steps itself); `fn-name` moved to `process-event.common`.

## 0.5.0 — 2026-12-02

Datastar 1.0.5 (the bundled `datastar.js`) with the Clojure SDK 1.0.0-RC13, and three reconnect
fixes. Each fix came with a test that reproduced the bug first (`e2e/tests/sse-reconnect.spec.ts`,
`e2e/tests/live-counter.spec.ts`; `helpers/connections.ts` counts a page's connections).

### Upgrading from 0.4.x

- Nothing to change in a taia.ds app: the API is the same, and `datastar.js` and `sse-reconnect.js`
  come from the jar.
- Datastar's own 1.0 changes reach your markup. Same method + same URL now cancel each other
  page-wide (RC8: per element). The retry options changed. A morph that changes a bound input's
  value updates its signal. See [Gotchas](docs/gotchas.md) and, coming from an app on RC8,
  [Migrating](docs/migration.md#coming-from-an-app-on-datastar-rc8).

### Fixes

- **Re-opening a live connection no longer loops.** Datastar dispatches the new fetch's `started`
  before the replaced one's `finished`, so the watchdog took the replacement for a death and
  reconnected 2 s later, replacing the live stream again, forever. On RC8, one `ds-reconnect` on a
  live stream opened 5 connections in 6.5 s. `sse-reconnect.js` now counts in-flight fetches per
  element. It also no longer reconnects twice when retries run out (`retries-failed` and
  `finished`).
- **A replaced stream is closed.** A new connection under the same (component-id, user) used to
  stop the old flow but leave the old stream open, unregistered (no pushes, no heartbeat), until
  the server's idle timeout. If that ended in an error, Datastar retried it with its old URL and
  took the slot back. The replaced stream now gets a `datastar-nds-superseded` event and is
  closed, on a virtual thread of its own. With Datastar 1.0 this matters on one element too: a
  connection re-opened with a different URL no longer cancels the old one by itself.
- **Two tabs of the same user don't fight over the connection.** A superseded stream's element goes
  dormant instead of reconnecting. It takes the connection back when its tab becomes visible or
  its window gets focus.

### Other changes

- The e2e console guard drops RC8's retry messages: Datastar 1.x reports retries as events, and
  gives up with a `FetchFailed` `pageerror`, which is never ignored.
- Docs no longer describe Datastar by RC8 behaviour. `sse-reconnect.js` no longer claims Datastar
  reopens a cleanly closed stream: it never does.

## 0.4.1 — 2026-11-26

- Fix: a full per-user write queue closes the stream instead of only unregistering it. Before, the
  entry was removed but the socket stayed open, so every later write for it (heartbeats included)
  was dropped and the browser sat on an open, silent stream: the end of a burst (a final render,
  a `data-init` that moves the machine on) never arrived. Now the stream is closed, its fetch ends,
  and an element carrying `data-on:ds-reconnect` reconnects and re-renders. See
  [Connected components](docs/connected-components.md#the-reconnect-watchdog).
- The queue holds 1024 writes (`user-write-buffer`, was 100): one burst of pushes reaches 100+
  writes in a few ms, which overflowed 100 even for a healthy client.

## 0.4.0 — 2026-11-25

### Upgrading from 0.3.x

- **Move a connected component's clicks to `/ds/nds/…`.** A request on `/ds/nds-connect/…` now always opens a connection, whatever its method and event. A click POSTed there would open a stream of its own on the button, and that stream would replace the page's connection as the one `send-event!` reaches.
- **`handler-connected-component-event` is removed.** Mount the connect handler once, on any method, and drop the `:post` route (a route map that still names it fails to compile, which points at the clicks to move):
  ```clojure
  ["/nds-connect"
   ["/:component/:component-id/:event" {:handler ds/handler-connected-component-connect}]]
  ```

### Connected components

- `/ds/nds-connect/…` has one job: opening a connection for `send-event!`. Every request there, on any method (`@get` or `@post`) and with any event, answers with an SSE stream, starts a new flow, runs its event through it, and registers stream and flow under (component-id, user), replacing and stopping whatever was there. `send-event!` runs server events through that flow, one after the other.
- Browser events don't go through a connection's flow any more: nothing is kept between events, so a one-shot flow renders the same. The POST-into-the-flow path of 0.3.0 is gone (`handler-connected-component-event`), and with it the observer's `:nds-connect-event` route.
- Behaviour that does not change, now written down in [Connected components](docs/connected-components.md#the-reconnect-watchdog): a reconnect is a new connection and a new flow; server events sent while a stream is down are dropped, not queued; there is one connection per (component-id, user), not per tab.
- Docstrings and docs no longer say a connected flow holds the ctx (it has kept nothing between events since 0.3.0).

### Examples and template

- The live counter's and the countdown's clicks are one-shot POSTs to `/ds/nds/…`; the examples app and the template mount nds-connect once, on any method. The template pins 0.4.0.
- The home page mounts a child in a wrapper (`#<cid>-mount`) around `#<cid>`, and a connected child's mount POSTs its INIT and carries `data-on:ds-reconnect`, so the reconnect watchdog re-opens a dropped connection. The marker cannot sit on `#<cid>` itself: the render's morph drops attributes it does not produce ([Gotchas](docs/gotchas.md)). The watchdog example in [Connected components](docs/connected-components.md#the-reconnect-watchdog) had that mistake; it now uses a wrapper.
- README animation: the click on the live counter runs in a flow of its own; the REPL's `send-event!` goes through the connection's flow.

## 0.3.2 — 2026-11-24

- A deps-new template, `taia/app`. `clojure -Tnew create :template io.github.danbunea/taia.ds%template%taia/app :name acme/shop` generates a Polylith workspace with async Jetty, reitit, `bb dev` with an nREPL, RCF tests, `poly check`, an uberjar (`bb uberjar`), and the counter and live counter ready to edit. See `docs/new-project.md`. `bb template-test` generates a project and runs its checks. The generated project also has inline RCF tests for each action, machine and render fn, and Playwright specs for both components under the console guard (`bb e2e-test`).
- `taia.ds.state-machines.interface.test-helpers/test-machine`: the declarative machine runner on the interface, so a base in a Polylith workspace that has the brick can use it (`poly check` rejects `taia.ds.state-machines.test-helpers` there). `taia.ds.state-machines.test-helpers` stays, with the same fn.
- Examples: the counter and live counter carry inline tests: each controller action, the machine with `test-machine` (target and action trace per state and event), and the render fn with its collaborators spied. `inspect/state-pre` is tested too. The live counter's REPL helpers `inc!` / `reset!` are gone: a server event from the REPL is `ds/send-event!` itself.

## 0.3.1 — 2026-11-24

A docs release: the library code is the same as 0.3.0.

- cljdoc: `doc/cljdoc.edn` sets `:cljdoc/languages ["clj"]`. The library is JVM-only, and cljdoc's ClojureScript analysis of the `.cljc` interface (which requires `.clj` handlers) failed the whole API import, so 0.2.0 and 0.3.0 have articles but no API pages on cljdoc. 0.3.1 is the first with them.
- Examples: the live counter keeps its count in the tab's `:memory` (no server atom, no `send-ui!` broadcast). A click carries it in the signals; a server event — `(ds/send-event! "live1" user "increment" {:count n})`, e.g. from the REPL — sends it as params. The controller's REPL helpers `inc!` / `reset!` now take and send the count too. Its e2e spec now checks two users counting independently.
- README animations: the first no longer has a `send-event!` step (the second covers it); the second shows the REPL sending the memory as params, with no server state.

## 0.3.0 — 2026-11-24

### Upgrading from 0.2.0

- **Mount the new POST route on the connected path** to send a connected component's clicks through its flow (optional; nothing breaks without it):
  ```clojure
  ["/nds-connect"
   ["/:component/:component-id/:event" {:get  {:handler ds/handler-connected-component-connect}
                                        :post {:handler ds/handler-connected-component-event}}]]
  ```
- **`process-component-event`'s result no longer carries `:request`.** It keeps its signature and still returns `:ctx` and `:html`; it now throws an `ex-info` with `::timeout` after 30 s.
- **A server event starts from the machine's initial state** — nothing is kept between events — so send what its action needs as params (`(ds/send-event! cid user "tick" {:remaining 4})`), and handle an event that can arrive in any state on the machine's own `:on` ([Gotchas](docs/gotchas.md)).

### The component flow

- Every event runs through a `clojure.core.async.flow` of two procs, `:controller` (the state machine) and `:view` (the render fn), between an `:in-chan` and an `:out-chan`. The machine and render fn are resolved once, when the flow is built.
- The code is layered: the use case `taia.ds.datastar.use-cases.process-event` (with `process-event.controller`, `.view` and `.common`), the pure rules in `domain.ctx` and `domain.event`, and a new adapter, `adapters.handlers.request`, that turns a Ring request into the flow's message — the use case and the domain see plain data only. `pipeline.clj` is gone.
- A one-shot event (`/ds/nds/…`) gets a flow of its own: about 200 µs per event against 100 µs for the plain pipeline, with no thread or heap growth (proc loops run on virtual threads).

### Connected components

- A connected component's flow lives as long as its SSE stream; clicks and server events go in through the same in-chan. Nothing is kept between events: a click starts from the tab's signals, a server event from the machine's initial state and its params, and whatever an action adds for a render is gone once it is sent (no per-connection memory).
- New `handler-connected-component-event`: `POST /ds/nds-connect/<component>/<component-id>/<event>` runs through the stream's flow and is answered with the render; without an open stream it falls back to the one-shot handler.
- New `send-event!`: a server event to a connection's flow; its render is pushed down the stream. New `connections`: who has an open stream, `{component-id [user-id …]}` — look there when `send-event!` answers false.
- New `start-component-flow!`, `run-flow-event!` and `stop-component-flow!`: drive a flow headless, e.g. to test a connected component in process.
- `!connections` entries are `{:sse-gen :flow}`; whoever removes an entry (on-close, a stale write, a reconnect) stops its flow.
- Observer: a POST through a connected flow reports `:route :nds-connect-event`.

### Examples

- 7 · Countdown (`live.countdown`): a connected component driven by server events, with its article, spec block and e2e spec.
- The live counter's clicks POST to the nds-connect path, so a click and a server event go through the same in-chan.
- REPL helpers in the connected examples' comment blocks: the live counter's `(inc!)` / `(reset!)`, and `send-event!` / `connections` snippets.

### Development

- `dev`: `start!` / `stop!` / `restart!` touch only the HTTP server, never the nREPL you are connected through; a lazy `user` ns offers the same; Jetty logs at WARN in development.
- `bb coverage`: the unit tests under Cloverage, an HTML report in `target/coverage/`; `bb coverage <ns-prefix>` reports only those namespaces.
- The tests follow one style throughout ([Testing](docs/testing.md#how-the-tests-are-written)): one function per test, collaborators spied with `spy/called-once-with?`, values written inline, threads one step per line. 114 test blocks, 748 assertions.

### Docs

- README: two animated diagrams (a click through the component flow; a click and a REPL event through a connected component's one in-chan), generated by `scripts/component_flow_svg.clj` (`bb component-flow-gif`), and a "What you write" section.
- Connected components: the flow, `send-event!` with params, the POST route, and what a server event starts from.

## 0.2.0 — 2026-11-10

- Examples: the examples home page is now itself a component (`home.home`, with a controller). There is no page route any more: a GET on `/ds/nds/home.home/home/init?example=<name>` renders it, and `start!` returns that URL. `layout.clj` → `components/home/` (the registry lives in the controller).
- README: "If you know re-frame" and "If you know XState" sections; a Mermaid state diagram in every example walkthrough and in `docs/state-machines.md`.
- The `datastar` brick no longer ships example components: `adapters.components.counter.*` and `html-page` are gone from the jar. The discovery tests moved to the brick's `test` dir and define the component they resolve in memory.
- The default component search path is now `[]` (was `["taia.ds.datastar.adapters.components"]`, which named nothing). Applications must call `set-component-search-paths!` at startup — they already had to.
- `logging`: the REPL debugging helpers `debug`, `log->`, `log->>` and `dbg` are gone; `levels` is private. The interface is `trace`, `trace-when`, `trace-enabled?`, `warn`, `with-context`, `local-context`, `flatten-ctx`, `log-level`, `set-log-level!`, `safe-for-log`.

## 0.1.0 — 2026-11-09

- Extracted from the application it was developed in, as a standalone Polylith workspace.
- Bricks: `datastar`, `state-machines`, `logging`, `extensions`, renamed under `taia.ds.*`.
- `datastar.js` (v1.0.0-RC.8) and `sse-reconnect.js` shipped as classpath resources under `datastar/js/`.
- `examples` base + `projects/examples`: six components (counter, live counter, signup form, wizard, TodoMVC, weather via Open-Meteo) with walkthroughs in `docs/examples/` and an in-process test suite; `bb dev` serves them.
- `bb e2e-test`: Playwright suite against the examples app (`e2e/`), with a console-error guard and a two-user SSE fan-out spec.
- README animation of one counter event end to end (`docs/img/counter-flow.svg`, GIF rendered by `bb flow-gif`).
- Docs: getting started, components, state machines, connected components, testing, gotchas, migration; `doc/cljdoc.edn`; generated `docs/api.md` (`bb api-index`).
- Interface additions: `ctx->data-signals`, `html-response`.
- Connected counter example renders its initial state as a `:patch` (the previous `:broadcast` effect was ignored by the initial-render path, so the example never rendered).
- Example page head is generic (no application stylesheets); discovery tests no longer depend on application components.
