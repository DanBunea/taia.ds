// Reconnect watchdog for persistent /ds/nds-connect/ SSE streams.
//
// Datastar never reopens a stream the server closes cleanly (the fetch just
// ends: "finished") — the server does that on purpose, e.g. when a user's
// write queue overflowed. It retries an erroring one only `retryMaxCount`
// times ("retries-failed", then "finished"; since 1.0 that budget is for the
// request's whole life, a successful reconnect does not refill it). And Safari
// can kill a stream with NO error at all (tab suspension, HTTP/3 stalls,
// BFCache restores) — Datastar never notices, so it never retries.
// Any element carrying a `data-on:ds-reconnect` attribute (whose expression
// re-opens the nds-connect connection, by @get or @post) opts into this
// watchdog: once the element has started a fetch, the watchdog re-dispatches
// `ds-reconnect` on it whenever its stream dies terminally or goes silent.
//
// One exception: a stream the server closed because ANOTHER connection took
// its place (the same user opened the component elsewhere — another tab; one
// connection per component-id and user). The server says so first, with a
// `datastar-nds-superseded` event; the element then goes dormant instead of
// reconnecting, and wakes (reconnects) when its tab gets the user's attention
// again: the tab becomes visible or the window gets focus. Reconnecting at
// once would take the connection back, and the two tabs would trade it every
// couple of seconds.
(function () {
  var RECONNECT_DELAY_MS = 2000;
  // Server heartbeats every 15s on every open stream; this is two missed
  // heartbeats plus grace.
  var SILENCE_LIMIT_MS = 40000;
  var SELECTOR = '[data-on\\:ds-reconnect]';

  // Per element, two counters. WeakMap keys survive BFCache (the page heap is
  // preserved); a full reload starts clean, where the streams are
  // re-established by their normal triggers anyway. Entries are never
  // deleted: reconnectAll() relies on `generations.has(el)`.
  //
  // inFlight: fetches started and not yet finished. When a new fetch on the
  // element replaces a live one, Datastar dispatches the NEW fetch's "started"
  // BEFORE the old one's "finished" (the abort only resolves the old fetch's
  // promise; its "finished" comes a microtask later). Counting in-flight
  // fetches makes that "finished" harmless whatever the order: a fetch is
  // still running, so the element is alive.
  //
  // generations: bumped on every "started". A death that is followed, within
  // the delay, by another fetch that also died schedules two timers; only the
  // newest may reconnect.
  var inFlight = new WeakMap();
  var generations = new WeakMap();
  // superseded: the server announced that the element's stream was taken
  // over; read by the next "finished". dormant: the element waits for the
  // user's attention instead of reconnecting.
  var superseded = new WeakMap();
  var dormant = new WeakMap();
  var lastSse = Date.now();

  function marked(el) {
    return el instanceof Element && el.hasAttribute('data-on:ds-reconnect');
  }

  function reconnect(el) {
    if (el && el.isConnected && marked(el)) {
      el.dispatchEvent(new CustomEvent('ds-reconnect'));
    }
  }

  function reconnectAll() {
    document.querySelectorAll(SELECTOR).forEach(function (el) {
      if (generations.has(el)) reconnect(el);
    });
  }

  function wakeDormant() {
    document.querySelectorAll(SELECTOR).forEach(function (el) {
      if (dormant.get(el)) {
        dormant.delete(el);
        reconnect(el);
      }
    });
  }

  document.addEventListener('datastar-fetch', function (evt) {
    lastSse = Date.now();
    var detail = evt.detail || {};
    var el = detail.el;
    if (!marked(el)) return;
    if (detail.type === 'datastar-nds-superseded') {
      superseded.set(el, true);
      return;
    }
    if (detail.type === 'started') {
      inFlight.set(el, (inFlight.get(el) || 0) + 1);
      generations.set(el, (generations.get(el) || 0) + 1);
      // a new fetch on the element (a click, a manual reconnect) wakes it
      dormant.delete(el);
      return;
    }
    // "error"/"retrying" are Datastar's own retry loop. "retries-failed" is
    // always followed by "finished" for the same fetch, so "finished" — the
    // end of the fetch, whatever ended it — is the only event that matters.
    if (detail.type === 'finished') {
      // clamped: Datastar can dispatch "finished" without "started" (a fetch
      // that fails before it starts, e.g. no URL)
      var live = Math.max(0, (inFlight.get(el) || 0) - 1);
      inFlight.set(el, live);
      if (superseded.get(el)) {
        superseded.delete(el);
        // Another fetch on this element is still running: the superseded
        // stream was an older one of the element's own (re-opened with
        // another URL), and its replacement is alive. Otherwise another tab
        // has the connection: wait for the user.
        if (live === 0) {
          dormant.set(el, true);
          return;
        }
      }
      var gen = generations.get(el) || 0;
      setTimeout(function () {
        if ((inFlight.get(el) || 0) === 0 && (generations.get(el) || 0) === gen) {
          reconnect(el);
        }
      }, RECONNECT_DELAY_MS);
    }
  });

  // Any signal patch (heartbeats included) proves some stream is alive.
  document.addEventListener('datastar-signal-patch', function () {
    lastSse = Date.now();
  });

  // BFCache restore: the DOM comes back intact but every fetch is dead.
  window.addEventListener('pageshow', function (evt) {
    if (evt.persisted) reconnectAll();
  });

  // Tab re-focus after a Safari suspension: the stream can be silently dead
  // (stalled, no error — datastar never retries). Give live streams a moment
  // to flush queued events, then treat prolonged signal silence as death.
  document.addEventListener('visibilitychange', function () {
    if (document.hidden) return;
    wakeDormant();
    setTimeout(function () {
      if (!document.hidden && Date.now() - lastSse > SILENCE_LIMIT_MS) {
        reconnectAll();
      }
    }, 3000);
  });

  // The user is back on this tab: a dormant element takes its connection back.
  window.addEventListener('focus', wakeDormant);
})();
