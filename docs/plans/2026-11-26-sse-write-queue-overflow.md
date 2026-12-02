# Plan: a full per-user write queue must close the user's streams, not only unregister one

Status: **to do**. Port of the fix made in tbc.polylith, Story 35-8 T10 and its code review (branch
`claude/bank-statement-matching-issue-d270fe`). Not done here yet: this file is the plan.

## The problem

`connected_component_handler.clj` serialises every SSE write of one user on one channel, drained by
one virtual thread. The channel is per USER: all that user's streams (one per connected component)
share it.

```
send-replies! / handle-flow-render! / send-heartbeat!
  └─ enqueue-write!  = (offer! ch (traced-write …))      ; non-blocking, µs
        ch = (chan 100)                                   ; ensure-user-chan!, line ~114
           └─ start-user-consumer!  (<!! ch) → write-fn   ; blocking socket write, ms
                 └─ d*/patch-elements! on sse-gen → browser
```

The producer is much faster than the consumer. One LLM turn pushes one patch per streamed token
plus several per tool row, so **100+ writes in a few milliseconds**. With a buffer of 100,
`offer!` fails in the middle of a burst even for a healthy client.

What happens next is the actual bug (`enqueue-write!`, line ~304):

```clojure
(when-not (offer! ch (traced-write component-id user-id write-fn))
  (log/trace ::user-write-queue-full …)
  (remove-connection-if-current! component-id user-id sse-gen))   ; unregister + stop flow, NO close
```

- The registry entry is removed (and its flow stopped), but **the socket stays open**.
- Every later write for that `[component-id user-id]` finds no entry and is dropped. That includes
  the heartbeat, because `send-heartbeat!` walks the registry.
- The browser sees a stream that is open and silent. It has no `onclose`, so Datastar does not
  retry. `sse-reconnect.js` rescues it only if the connecting element has the
  `data-on:ds-reconnect` marker **and** the tab is visible **and** 40 s of silence pass.
  Otherwise it stays stuck until a manual reload.
- `docs/connected-components.md` already says "an entry whose stream is dead but not yet noticed".
  This is how a live stream gets into that state on purpose.

### How it showed in tbc.polylith

A Ramon chat stayed on its Stop button for 5+ minutes after the turn had finished on the server
(3 of 13 turns in a replay of a month of bank statements). The final reply bubble carries a
`data-init` that posts `COMPLETION_DONE`; it was among the dropped writes, so the component's FSM
never left `:completion-ongoing`. Local Tempo showed `user-write-queue-full` in exactly the
3 stuck turns, and no `sse-write` spans after `llm-reply-received`.

### What the first fix got wrong (found in tbc's code review)

The first tbc fix (a bigger buffer + `d*/close-sse!` on a full queue) had two defects of its own.
Don't port that version:

1. **The close blocked shared threads.** Datastar RC8's `SSEGenerator`: `send-event!` holds the
   generator's `ReentrantLock` for the whole blocking socket write, and `close-sse!` takes the
   same lock. The queue fills exactly when the user's consumer is stuck in such a write (a
   half-dead socket), so closing inline parked the caller — the shared ui-loop thread or the
   heartbeat thread — up to Jetty's idle timeout (200 s): no user got any push meanwhile.
2. **It closed whichever stream wrote next, and kept the full queue.** The queue is per user, so
   once full, every write for ANY of that user's streams failed and closed that stream — healthy
   ones too. And `unregister-connection!`'s guarded remove then returned false, so the full
   channel and its parked thread were never destroyed: a reconnecting stream got the same full
   queue back (close/reconnect loop), and the ≤ buffer queued thunks still rendered HTML for dead
   streams.

## The fix (as done in tbc.polylith)

File: `components/datastar/src/ds/adapters/handlers/connected_component_handler.clj`.

1. **A bigger buffer, named and explained.** A healthy client drains a burst in milliseconds, so
   only a consumer stuck in a write should ever fill it.

   ```clojure
   (def user-write-buffer
     "How many writes may wait for one user (all their streams share one queue). One agent
      turn pushes a burst — every streamed token is a patch, a tool row's render several
      more — that reaches 100+ in a few ms. A healthy client drains such a burst in
      milliseconds; a full queue means the user's consumer is stuck in a write."
     1024)
   ```

2. **Never close on the caller's thread.**

   ```clojure
   (defn- close-quietly! [component-id user-id sse-gen]     ; logs ::stale-stream-close-failed, never throws
     (try (d*/close-sse! sse-gen) nil
          (catch Throwable e (log/trace ::stale-stream-close-failed […] nil))))

   (defn- close-stream-async! [component-id user-id sse-gen]
     (Thread/startVirtualThread #(close-quietly! component-id user-id sse-gen)))

   (defn- close-stale-stream! [component-id user-id sse-gen] ; identity-guarded
     (when (remove-connection-if-current! component-id user-id sse-gen)
       (close-stream-async! component-id user-id sse-gen)
       true))
   ```

3. **A full queue retires the queue and closes all the user's streams.**

   ```clojure
   (defn- drop-user-chan! [user-id ch]   ; identity-guarded remove, then close! + poll! drain
     …)                                  ; the old consumer stops after the write it is in

   (defn- user-queue-overflowed! [component-id user-id full-ch]
     (let [behind (vec (user-streams user-id @!connections))]   ; snapshot first
       (when (drop-user-chan! user-id full-ch)                  ; only one racing caller acts
         (let [closed (count (filter (fn [[cid g]] (close-stale-stream! cid user-id g)) behind))]
           (log/trace ::user-write-queue-full [… :streams-closed closed] nil))
         (when (user-has-connections? user-id @!connections)    ; a reconnect meanwhile
           (ensure-user-chan! user-id)))))                      ; → a FRESH queue
   ```

4. **The registry decides whether a write happens.** `enqueue-write!` queues only while the stream
   is the registered one, creates the queue lazily, and the queued thunk checks again before it
   writes — so a write for a stream that has since closed, failed or overflowed renders nothing:

   ```clojure
   (defn- enqueue-write! [component-id user-id sse-gen write-fn]
     (when (current-stream? component-id user-id sse-gen)
       (let [ch     (ensure-user-chan! user-id)
             traced (traced-write component-id user-id write-fn)]
         (when-not (offer! ch (fn [] (when (current-stream? component-id user-id sse-gen) (traced))))
           (user-queue-overflowed! component-id user-id ch)))))
   ```

   Smaller changes in the same file: `ensure-user-chan!` attaches `:thread` only to its own entry;
   `unregister-connection!` removes the user's queue whenever no stream is left, even when its
   guarded remove failed; `register-connection!` writes the registry entry before the queue.

5. **Recovery** is the existing reconnect path, and only that: RC8 **never** retries a clean close.
   An element with `data-on:ds-reconnect` reconnects at once (`sse-reconnect.js` sees the fetch
   finish), and its INIT re-renders from the server's state. In tbc the chat's INIT hatch in
   `:completion-ongoing` reloads the messages from Datomic, and the reloaded final bubble posts
   `COMPLETION_DONE`. **Trade-off:** a healthy stream of the same user WITHOUT the marker (e.g. a
   Home page tab) also lost writes and stays closed until a reload — closing it is the honest
   signal; keeping it would leave it silently out of step.

Result in tbc: the replay re-run had 0 stuck turns out of 13, and no `user-write-queue-full` since.

## Port steps for taia.ds

Same shape. taia.ds differs from tbc only in the registry entry (`{:sse-gen … :flow …}`) and in
`remove-connection-if-current!` also stopping the flow, which is already the right thing here.
`user-streams` must read the `:sse-gen` out of each entry.

1. `connected_component_handler.clj`: `user-write-buffer`; `ensure-user-chan!` with
   `(chan user-write-buffer)` and the own-entry `:thread`; `drop-user-chan!`, `close-quietly!`,
   `close-stream-async!`, `close-stale-stream!`, `user-streams`, `current-stream?`,
   `user-queue-overflowed!`; `enqueue-write!` as above; `unregister-connection!` /
   `register-connection!` as above. Docstrings: the namespace's, the buffer's, the heartbeat's.
2. RCF tests (spies, no atoms; stub `send-heartbeat!` in every test that registers fake streams —
   the real heartbeat loop calls `enqueue-write!` on the shared registry):
   - **a burst fits:** 300 writes, no consumer → the stream stays registered, `close-sse!` not
     called;
   - **full queue:** every stream of that user is unregistered and closed (a healthy one on
     another component too), another user is untouched, the old channel is closed and empty, its
     held write never runs, the user has no queue left, a reconnect gets a fresh queue;
   - **off-thread close:** `close-sse!` redefined to block on an unrealised promise →
     `enqueue-write!` (in a future) still returns within 2 s;
   - **a throwing close is swallowed;**
   - **identity guard:** `close-stale-stream!` on an old stream leaves a newer one registered and
     open;
   - **writes for a closed stream:** a queued thunk for a stream that has since unregistered does
     not call its write fn; a write for an unregistered stream is not even queued.
3. Docs:
   - `docs/connected-components.md` § The reconnect watchdog, bullet "Server events in the gap": a
     user whose queue overflows has ALL their streams closed; only the `data-on:ds-reconnect`
     marker turns that into a reconnect (RC8 never reopens a clean close);
   - `sse-reconnect.js`'s header if it says RC8 auto-reconnects a clean close (tbc's did — wrong);
   - `docs/gotchas.md`: "A UI that never gets the end of a burst": look for
     `::user-write-queue-full` (`:streams-closed`) in the traces;
   - `CHANGELOG.md`: a 0.4.1 entry (fix: the write queue is 1024; a full one retires the queue and
     closes the user's streams off-thread).
4. Verify: `bb test`, the e2e suite (the live-counter and countdown specs exercise pushes), then
   `bb jar`. The README pin and `template.edn` `:taia-version` change on release.

## Not in scope

- `!ui-chan` is also `(chan 100)` and is fed with `put!`. A full buffer parks the puts there instead
  of dropping them, so it is a different failure (more than 1024 pending puts throws). tbc did not
  change it; look at it separately if a trace ever shows it.
- Making the buffer size configurable. A var is enough until a consumer needs another number.
- Two known windows, judged acceptable in tbc: a write a reconnecting stream queues onto the old
  queue in the instant before it is retired is lost (its INIT render goes direct, not through the
  queue); the old consumer may finish one more write to a stream between the drain and the
  unregister.
